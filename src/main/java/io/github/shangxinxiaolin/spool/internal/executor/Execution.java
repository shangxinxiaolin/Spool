package io.github.shangxinxiaolin.spool.internal.executor;

import io.github.shangxinxiaolin.spool.api.config.DriftPolicy;
import io.github.shangxinxiaolin.spool.api.config.RetryPolicy;
import io.github.shangxinxiaolin.spool.api.error.ErrorCodes;
import io.github.shangxinxiaolin.spool.api.error.StepException;
import io.github.shangxinxiaolin.spool.api.error.ValidationException;
import io.github.shangxinxiaolin.spool.api.error.control.Cancelled;
import io.github.shangxinxiaolin.spool.api.error.control.ContinueAsNew;
import io.github.shangxinxiaolin.spool.api.error.control.ControlSignal;
import io.github.shangxinxiaolin.spool.api.error.control.Suspended;
import io.github.shangxinxiaolin.spool.internal.executor.support.Errors;
import io.github.shangxinxiaolin.spool.internal.id.UuidV7;
import io.github.shangxinxiaolin.spool.internal.registry.AgentDefinition;
import io.github.shangxinxiaolin.spool.journal.codec.Codec;
import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.codec.RawJson;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;
import io.github.shangxinxiaolin.spool.store.Tx;
import io.github.shangxinxiaolin.spool.store.TxAction;
import io.github.shangxinxiaolin.spool.store.error.LeaseLostException;
import io.github.shangxinxiaolin.spool.store.model.Projection;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * One execution fragment of a run: everything that exists between a claim and the run's next
 * suspension or end. It runs on one virtual thread and never outlives it. The fragment starts by
 * reading the projection once, calls the agent function from its first line, and ends by writing
 * exactly one of five outcomes: a terminal state, a suspension, a cancellation, a continuation,
 * or nothing at all when the lease was lost. Nothing is cached between fragments; the database
 * holds the state.
 *
 * <p>Ownership is fenced: every write goes through {@link #fenced}, which fails with
 * {@link LeaseLostException} once another worker has taken the run over. Such a fragment ends
 * without writing anything.
 *
 * <p>The fragment's thread is the only thread that writes for the run, and a cancel beats every
 * write but its own: once a cancel request is seen under the run lock, the fragment records
 * nothing but the cancellation.
 */
public final class Execution {

    private static final Logger LOG = LoggerFactory.getLogger(Execution.class);

    /** Reason recorded in {@code RUN_CANCELLED} when the executor ends the run; the request carries the original. */
    private static final String CANCELLED = "cancelled";

    /** Why a fragment stops before its run ended on its own: nothing yet, a cancel, or a worker giving it up. */
    private static final int LIVE = 0;
    private static final int CANCELLING = 1;
    private static final int ABANDONED = 2;

    private final ExecutorContext context;
    private final Run run;
    private final String ownerId;
    private final Runnable onDone;
    private final long epoch;
    private final String runId;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger stop = new AtomicInteger();
    private final AtomicBoolean waitsCreated = new AtomicBoolean();
    private final ConcurrentMap<Integer, StepResult> steps = new ConcurrentHashMap<>();

    private volatile int maxRecorded;
    private volatile boolean closed;
    private volatile Thread fragmentThread;
    private AgentDefinition definition;
    private RecordedError budgetFailure;

    /** The control signal this fragment is propagating; only the fragment's thread touches it. */
    private ControlSignal raised;

    Execution(ExecutorContext context, Run run, String ownerId, Runnable onDone) {
        this.context = context;
        this.run = run;
        this.ownerId = ownerId;
        this.onDone = onDone;
        this.epoch = run.ownerEpoch();
        this.runId = run.id();
    }

    /** Runs the fragment on the calling thread until the run is suspended or has ended. */
    void execute() {
        fragmentThread = Thread.currentThread();
        try {
            if (!load()) {
                return;
            }
            definition = context.registry().agent(run.agentType());
            if (definition == null) {
                endFailed(Errors.unhandled(new IllegalStateException(
                        "agent '" + run.agentType() + "' is not registered")));
                return;
            }
            finish(definition.agent().run(new StepEngine(this), run.input()));
        } catch (Suspended signal) {
            // the wait and the SUSPENDED status were committed together before the signal was raised;
            // one the runtime did not raise was thrown by the function itself
            if (signal != raised) {
                endFailed(Errors.unhandled(signal));
            }
        } catch (Cancelled signal) {
            if (abandoned()) {
                // this worker gave the run up: a shutdown out of patience, or a lease that is gone.
                // Nothing is written; another worker takes the run over once its lease expires.
            } else if (signal != raised && !isCancelled()) {
                endFailed(Errors.unhandled(signal));
            } else {
                endCancelled();
            }
        } catch (ContinueAsNew signal) {
            continueAsNew(signal);
        } catch (LeaseLostException e) {
            // another worker owns the run now; it replays and reaches the same point
        } catch (CancellationException e) {
            // interrupted while waiting for the store. A cancel explains it, and the run then ends
            // cancelled; anything else ends the fragment without writing, until the lease expires.
            if (isCancelled() && !abandoned()) {
                endCancelled();
            }
        } catch (StepException e) {
            endFailed(Errors.of(e));
        } catch (RuntimeException e) {
            endFailed(Errors.unhandled(e));
        } catch (OutOfMemoryError e) {
            // recording the failure would need memory as well: let it propagate
            throw e;
        } catch (Error e) {
            endFailed(Errors.ofError(e));
            throw e;
        } finally {
            closed = true;
            fragmentThread = null;
            onDone.run();
        }
    }

    /**
     * Reads the projection once. Returns {@code false} when there is nothing to execute: the run
     * ended, or changed hands, between the claim and this read.
     */
    private boolean load() {
        Projection projection = read(() -> context.store().loadJournal(runId));
        Run current = projection.run();
        if (current.status() != RunStatus.RUNNING || !ownerId.equals(current.ownerId())
                || current.ownerEpoch() != epoch) {
            return false;
        }
        steps.putAll(projection.steps());
        maxRecorded = steps.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);
        if (current.cancelRequested()) {
            // the run was woken to be cancelled: every step call raises Cancelled from here on
            stop.compareAndSet(LIVE, CANCELLING);
        }
        return true;
    }

    // ---- how a fragment ends ------------------------------------------------------------------------------

    /** The function returned: the run completes, unless a rule of the protocol fails it first. */
    private void finish(String output) {
        terminate(tx -> {
            if (waitsCreated.get()) {
                // the function returned normally although this fragment created a wait: it
                // swallowed the control signal, which is a programming error
                failRun(tx, Errors.nondeterministic(ErrorCodes.SUSPEND_SWALLOWED,
                        "the agent function returned normally after creating a wait"));
            } else if (calls.get() < maxRecorded) {
                failRun(tx, Errors.nondeterministic(ErrorCodes.STEP_COUNT, "the agent function made "
                        + calls.get() + " step calls but " + maxRecorded + " are recorded"));
            } else {
                String result = output == null ? "null" : output;
                RecordedError invalid = invalidOutput(result, "run output");
                if (invalid != null) {
                    failRun(tx, invalid);
                    return;
                }
                RawJson checked = RawJson.of(result);
                tx.append(EventType.RUN_COMPLETED, 0, Json.encode(new Payloads.Completed(checked)));
                tx.complete(checked.text());
            }
        });
    }

    private void endFailed(RecordedError error) {
        terminate(tx -> failRun(tx, error));
    }

    private void endCancelled() {
        terminate(Execution::cancelRun);
    }

    /** Ends the run as {@code CONTINUED} and creates its successor, both in one transaction. */
    private void continueAsNew(ContinueAsNew signal) {
        String input = signal.newInput() == null ? "null" : signal.newInput();
        RecordedError invalid = run.parentRunId() != null
                ? Errors.validation(ErrorCodes.CONTINUE_AS_NEW_IN_CHILD, "only a top-level run may continue as new")
                : invalidOutput(input, "the input of the successor");
        if (invalid != null) {
            endFailed(invalid);
            return;
        }
        terminate(tx -> {
            Instant now = tx.now();
            // the successor starts over with the whole timeout of the run it continues
            Duration timeout = run.deadlineAt() == null || run.createdAt() == null ? null
                    : Duration.between(run.createdAt(), run.deadlineAt());
            Run successor = Run.successorOf(run, UuidV7.next(), input,
                    timeout == null ? null : now.plus(timeout));
            tx.append(EventType.RUN_CONTINUED, 0, Json.encode(new Payloads.Continued(successor.id())));
            tx.continueAsNew(successor);
        });
    }

    /**
     * The fragment's last write. A cancel request seen under the lock beats every ending: the
     * output is dropped, no successor is created, and the run ends {@code CANCELLED}. A write that
     * cannot be made leaves the run {@code RUNNING}; whoever takes it over reaches the same ending.
     */
    private void terminate(TxAction action) {
        // a function that swallowed its suspend left the run SUSPENDED, not RUNNING: this fragment,
        // which suspended it, may still end it
        boolean suspended = waitsCreated.get();
        try {
            inStore(() -> {
                TxAction end = tx -> {
                    if (tx.run().cancelRequested()) {
                        cancelRun(tx);
                    } else if (budgetFailure != null) {
                        failRun(tx, budgetFailure);
                    } else {
                        action.apply(tx);
                    }
                };
                if (suspended) {
                    context.store().withSuspendedRun(runId, ownerId, epoch, end);
                } else {
                    context.store().withRun(runId, ownerId, epoch, end);
                }
            });
        } catch (LeaseLostException e) {
            // the run ended, or changed hands: that owner writes the only ending
        } catch (RuntimeException e) {
            LOG.error("could not end run {}: it stays RUNNING until its lease expires", runId, e);
        }
    }

    private static void failRun(Tx tx, RecordedError error) {
        tx.append(EventType.RUN_FAILED, 0, Json.encode(new Payloads.RunFailed(error)));
        tx.fail(error);
    }

    private static void cancelRun(Tx tx) {
        tx.append(EventType.RUN_CANCELLED, 0, Json.encode(new Payloads.Cancelled(CANCELLED)));
        tx.cancel();
    }

    /** {@code null} when the text is one JSON value within the payload limit, else the failure. */
    public RecordedError invalidOutput(String json, String what) {
        int bytes = Codec.utf8Length(json);
        if (bytes > maxPayloadBytes()) {
            return Errors.validation(ErrorCodes.PAYLOAD_TOO_LARGE,
                    what + " is " + bytes + " bytes, over the limit of " + maxPayloadBytes());
        }
        try {
            RawJson.of(json);
        } catch (RuntimeException e) {
            return Errors.validation(ErrorCodes.INVALID_ARGUMENT, what + " is not valid JSON");
        }
        return null;
    }

    // ---- the fence ---------------------------------------------------------------------------------------

    /**
     * Runs one fenced transaction for a step write. A cancel request seen under the lock beats the
     * write: nothing of the action is committed and {@link Cancelled} is raised instead.
     */
    public void fenced(TxAction action) {
        fencedValue(tx -> {
            action.apply(tx);
            return null;
        });
    }

    /** {@link #fenced}, returning what the action computed inside the transaction. */
    public <T> T fencedValue(Function<Tx, T> action) {
        boolean[] beaten = new boolean[1];
        AtomicReference<T> value = new AtomicReference<>();
        inStore(() -> context.store().withRun(runId, ownerId, epoch, tx -> {
            if (tx.run().cancelRequested()) {
                beaten[0] = true;
                return;
            }
            value.set(action.apply(tx));
        }));
        if (beaten[0]) {
            stop.compareAndSet(LIVE, CANCELLING);
            throw raise(new Cancelled(runId));
        }
        return value.get();
    }

    /**
     * Waits for the store. A cancel may have left this thread interrupted; the wait must not fail
     * because of it, so the status is set aside for the wait and restored afterwards.
     */
    private void inStore(Runnable storeCall) {
        boolean interrupted = Thread.interrupted();
        try {
            context.db().run(storeCall);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private <T> T read(Callable<T> storeCall) {
        boolean interrupted = Thread.interrupted();
        try {
            return context.db().call(storeCall);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ---- cancellation and abandonment --------------------------------------------------------------------

    /**
     * Asks the fragment to stop because the run was cancelled. The flag is set first, so that
     * correctness never depends on the thread answering the interrupt; the interrupt only speeds
     * things up. It happens once: a second one would cut short the grace period a running handler
     * has been given. The run ends {@code CANCELLED}.
     */
    public void cancel() {
        if (stop.compareAndSet(LIVE, CANCELLING)) {
            interruptFragment();
        }
    }

    /**
     * Asks the fragment to stop because this worker can no longer carry the run: it is shutting
     * down, or the lease is gone. Same two steps as a cancel, but nothing is written for the run:
     * it stays as it is until another worker takes it over.
     */
    public void abandon() {
        if (stop.compareAndSet(LIVE, ABANDONED)) {
            interruptFragment();
        }
    }

    /** Whether the run was cancelled, or the fragment was told to stop for either reason. */
    public boolean isCancelled() {
        return stop.get() != LIVE;
    }

    private boolean abandoned() {
        return stop.get() == ABANDONED;
    }

    private void interruptFragment() {
        Thread thread = fragmentThread;
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
        }
    }

    // ---- what steps see ----------------------------------------------------------------------------------

    public ExecutorContext context() {
        return context;
    }

    /** The run as claimed, with the lease this fragment holds. */
    public Run run() {
        return run;
    }

    public String runId() {
        return runId;
    }

    /** Step calls made so far in this fragment. */
    public int calls() {
        return calls.get();
    }

    /**
     * Takes the next step number. Throws before anything is written when the run's step budget is
     * exhausted.
     */
    public int nextStep() {
        int step = calls.incrementAndGet();
        if (step > stepBudget()) {
            throw budgetExceeded();
        }
        return step;
    }

    /** Takes {@code count} consecutive step numbers and returns the first of them. */
    public int reserveSteps(int count) {
        int first = calls.getAndAdd(count) + 1;
        if (first + count - 1 > stepBudget()) {
            throw budgetExceeded();
        }
        return first;
    }

    /** Whether the next step call still falls inside what earlier fragments already recorded. */
    public boolean isReplaying() {
        return calls.get() < maxRecorded;
    }

    /** The projection row of one step as this fragment knows it, or {@code null}. */
    public StepResult step(int stepSeq) {
        return steps.get(stepSeq);
    }

    /** Replaces the in-memory copy of a projection row after it was written. */
    public void remember(StepResult result, int stepSeq) {
        steps.put(stepSeq, result);
        maxRecorded = Math.max(maxRecorded, stepSeq);
    }

    /** The retry policy of the run's agent: the level between a step's own and the runtime's. */
    public RetryPolicy defaultRetry() {
        return definition == null ? null : definition.options().defaultRetry();
    }

    /** The drift policy that governs replayed steps of this run. */
    public DriftPolicy driftPolicy() {
        DriftPolicy policy = definition == null ? null : definition.options().defaultDriftPolicy();
        return policy == null ? context.options().defaultDriftPolicy() : policy;
    }

    public int maxPayloadBytes() {
        return context.options().maxPayloadBytes();
    }

    /** A handler outlived its fragment: it ignored the interrupt, and nothing more is written for it. */
    public void handlerAbandoned(int stepSeq) {
        LOG.warn("a handler of run {} step {} did not return within the grace period;"
                + " the fragment moved on and the thread is no longer tracked", runId, stepSeq);
    }

    /**
     * Entry check of every step call. Throws {@link IllegalStateException} once a control signal is
     * propagating or from a thread the runtime did not start, and raises {@link Cancelled} once a
     * cancel was requested.
     */
    public void enter() {
        if (closed) {
            throw new IllegalStateException("the step API is closed: a control signal is already propagating");
        }
        if (Thread.currentThread() != fragmentThread) {
            throw new IllegalStateException("the step API was called from a thread the runtime did not start;"
                    + " use parallel() to run steps concurrently");
        }
        if (isCancelled()) {
            throw raise(new Cancelled(runId));
        }
    }

    /** Marks the step API closed and returns the signal for the caller to throw. */
    public ControlSignal raise(ControlSignal signal) {
        closed = true;
        raised = signal;
        return signal;
    }

    /** Raises the suspend of a wait that was committed to the database before this call. */
    public Suspended suspend(int stepSeq) {
        waitsCreated.set(true);
        return (Suspended) raise(new Suspended(runId, stepSeq));
    }

    private StepException budgetExceeded() {
        ValidationException error = new ValidationException(ErrorCodes.BUDGET_EXCEEDED,
                "the run exceeded its budget of " + stepBudget() + " steps");
        budgetFailure = Errors.of(error);
        closed = true;
        endFailed(budgetFailure);
        return error;
    }

    private int stepBudget() {
        Integer budget = run.maxSteps();
        return budget == null ? Integer.MAX_VALUE : budget;
    }
}
