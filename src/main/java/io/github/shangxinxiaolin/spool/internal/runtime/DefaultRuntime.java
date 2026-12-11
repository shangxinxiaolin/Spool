package io.github.shangxinxiaolin.spool.internal.runtime;

import io.github.shangxinxiaolin.spool.api.Agent;
import io.github.shangxinxiaolin.spool.api.RunHandle;
import io.github.shangxinxiaolin.spool.api.Runtime;
import io.github.shangxinxiaolin.spool.api.config.Options;
import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.config.RunOptions;
import io.github.shangxinxiaolin.spool.api.config.ToolOptions;
import io.github.shangxinxiaolin.spool.api.config.WorkerOptions;
import io.github.shangxinxiaolin.spool.api.control.Client;
import io.github.shangxinxiaolin.spool.api.control.Worker;
import io.github.shangxinxiaolin.spool.api.error.ErrorCodes;
import io.github.shangxinxiaolin.spool.api.error.PayloadTooLargeException;
import io.github.shangxinxiaolin.spool.api.error.ValidationException;
import io.github.shangxinxiaolin.spool.api.step.ToolHandler;
import io.github.shangxinxiaolin.spool.internal.client.DefaultClient;
import io.github.shangxinxiaolin.spool.internal.db.StoreExecutor;
import io.github.shangxinxiaolin.spool.internal.id.UuidV7;
import io.github.shangxinxiaolin.spool.internal.registry.AgentDefinition;
import io.github.shangxinxiaolin.spool.internal.registry.Registry;
import io.github.shangxinxiaolin.spool.internal.sched.WorkerLoop;
import io.github.shangxinxiaolin.spool.internal.worker.DefaultWorker;
import io.github.shangxinxiaolin.spool.journal.codec.Codec;
import io.github.shangxinxiaolin.spool.journal.codec.RawJson;
import io.github.shangxinxiaolin.spool.llm.Provider;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.model.Run;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The runtime over one store. It owns the store executor that every worker and the client share,
 * the registry that is frozen when the first worker is built, and the workers to drain on close.
 */
public final class DefaultRuntime implements Runtime {

    private static final Logger LOG = LoggerFactory.getLogger(DefaultRuntime.class);

    /** Beyond drain timeout and grace, how long closing waits for a worker that will not stop. */
    private static final Duration CLOSE_SLACK = Duration.ofSeconds(5);

    private final Options options;
    private final Store store;
    private final StoreExecutor db;
    private final Registry registry = new Registry();
    private final LocalWorkers workers = new LocalWorkers();
    private final DefaultClient client;
    private final List<DefaultWorker> built = new CopyOnWriteArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    private DefaultRuntime(Options options) {
        this.options = options;
        this.store = options.store();
        this.db = StoreExecutor.forStore(store, "ar-db");
        this.client = new DefaultClient(store, db, options, workers);
    }

    /**
     * Creates a runtime. Refuses a database whose schema version differs from what this build
     * carries: a worker must not run on a schema it does not know, older or newer. Migration is
     * the caller's explicit step.
     */
    public static DefaultRuntime create(Options options) {
        Objects.requireNonNull(options, "options");
        Store store = options.store();
        int applied = store.schemaVersion();
        int supported = store.supportedSchemaVersion();
        if (applied != supported) {
            throw new IllegalStateException("the database is at schema version " + applied
                    + " but this build carries " + supported + "; migrate it first");
        }
        return new DefaultRuntime(options);
    }

    @Override
    public void register(String agentType, Agent agent, RegisterOptions registerOptions) {
        ensureOpen();
        registry.registerAgent(agentType, agent, registerOptions);
    }

    @Override
    public void registerTool(String name, ToolHandler handler, ToolOptions toolOptions) {
        ensureOpen();
        registry.registerTool(name, handler, toolOptions);
    }

    @Override
    public void registerProvider(Provider provider) {
        ensureOpen();
        registry.registerProvider(provider);
    }

    @Override
    public RunHandle start(RunOptions runOptions) {
        ensureOpen();
        Objects.requireNonNull(runOptions, "runOptions");
        AgentDefinition agent = registry.agent(runOptions.agentType());
        if (agent == null) {
            throw new IllegalArgumentException("agent '" + runOptions.agentType() + "' is not registered");
        }
        String input = checkJson(runOptions.input(), "the run input");
        String metadata = checkJson(runOptions.metadata(), "the run metadata");
        Instant now = db.call(store::clock);
        Instant deadline = runOptions.timeout() == null ? null : now.plus(runOptions.timeout());
        String id = blank(runOptions.id()) ? UuidV7.next() : runOptions.id();
        String key = blank(runOptions.idempotencyKey()) ? null : runOptions.idempotencyKey();
        // a run enters the queue of the agent it names
        Run run = Run.pending(id, agent.type(), agent.options().version(), agent.options().queue(),
                runOptions.sessionId(), input, key, runOptions.priority(), deadline,
                runOptions.maxSteps(), runOptions.maxTokens(), metadata);
        Run created = db.call(() -> store.createRun(run));
        return new DefaultRunHandle(client, created.id());
    }

    @Override
    public Worker newWorker(WorkerOptions workerOptions) {
        ensureOpen();
        Objects.requireNonNull(workerOptions, "workerOptions");
        // from the first worker on, every worker must see the same registered code
        registry.freeze();
        WorkerLoop loop = new WorkerLoop(options, workerOptions, store, registry, db);
        workers.add(loop);
        DefaultWorker worker = new DefaultWorker(loop);
        built.add(worker);
        return worker;
    }

    @Override
    public Client client() {
        return client;
    }

    /**
     * Closes every worker built by this runtime, waits for each one to drain, then closes the
     * store executor and the store. Waiting is bounded: a worker that will not stop is logged
     * and left alone rather than blocking the shutdown of its host.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (DefaultWorker worker : built) {
            worker.close();
        }
        Duration grace = options.interruptGrace().plus(CLOSE_SLACK);
        for (DefaultWorker worker : built) {
            // a worker that was built but never run has nothing to drain, and never will
            if (worker.hasStarted()) {
                worker.awaitTermination(grace.plus(worker.drainTimeout()));
                if (!worker.isTerminated()) {
                    LOG.warn("a worker did not stop in time;"
                            + " its remaining runs stay RUNNING until their leases expire");
                }
            }
        }
        db.close();
        store.close();
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("the runtime is closed");
        }
    }

    /** A JSON value within the size limit; {@code null} means JSON {@code null}. */
    private String checkJson(String text, String what) {
        String body = text == null ? "null" : text;
        int bytes = Codec.utf8Length(body);
        if (bytes > options.maxPayloadBytes()) {
            throw new PayloadTooLargeException(bytes, options.maxPayloadBytes());
        }
        try {
            RawJson.of(body);
        } catch (RuntimeException e) {
            throw new ValidationException(ErrorCodes.INVALID_ARGUMENT, what + " is not valid JSON");
        }
        return body;
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }
}
