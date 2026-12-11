package io.github.shangxinxiaolin.spool.api;

import io.github.shangxinxiaolin.spool.api.config.Options;
import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.config.RunOptions;
import io.github.shangxinxiaolin.spool.api.config.ToolOptions;
import io.github.shangxinxiaolin.spool.api.config.WorkerOptions;
import io.github.shangxinxiaolin.spool.api.control.Client;
import io.github.shangxinxiaolin.spool.api.control.Worker;
import io.github.shangxinxiaolin.spool.api.step.ToolHandler;
import io.github.shangxinxiaolin.spool.llm.Provider;

/**
 * Facade over registration, run creation, workers and the control-plane client. Build one per
 * database, register agents before starting a worker, and close it when the embedding application
 * shuts down. The runtime never registers a JVM shutdown hook on its own.
 */
public interface Runtime extends AutoCloseable {

    /** Creates a runtime over the store in {@code options}. */
    static Runtime create(Options options) {
        return io.github.shangxinxiaolin.spool.internal.runtime.DefaultRuntime.create(options);
    }

    /** Registers an agent function under {@code agentType}. Must happen before a worker starts. */
    void register(String agentType, Agent agent, RegisterOptions options);

    /** Registers a tool handler. {@code options.version()} is mandatory and enters the fingerprint. */
    void registerTool(String name, ToolHandler handler, ToolOptions options);

    /** Registers a model provider. {@code provider.name()} is what an {@code LlmCall} refers to. */
    void registerProvider(Provider provider);

    /** Creates a {@code PENDING} run. A repeated idempotency key returns the existing run. */
    RunHandle start(RunOptions options);

    /** Builds a worker that claims only the versions registered on this runtime. */
    Worker newWorker(WorkerOptions options);

    /** Control-plane client. Its writes take no lease. */
    Client client();

    /** Closes every worker built by this runtime and then the store. */
    @Override
    void close();
}
