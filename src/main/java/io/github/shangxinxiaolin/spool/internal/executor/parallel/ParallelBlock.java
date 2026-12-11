package io.github.shangxinxiaolin.spool.internal.executor.parallel;

import io.github.shangxinxiaolin.spool.api.error.ErrorCodes;
import io.github.shangxinxiaolin.spool.api.error.OutcomeUnknownException;
import io.github.shangxinxiaolin.spool.api.error.control.Cancelled;
import io.github.shangxinxiaolin.spool.api.step.EffectOptions;
import io.github.shangxinxiaolin.spool.api.step.LlmCall;
import io.github.shangxinxiaolin.spool.api.step.parallel.Branch;
import io.github.shangxinxiaolin.spool.api.step.parallel.ParallelOptions;
import io.github.shangxinxiaolin.spool.internal.executor.Execution;
import io.github.shangxinxiaolin.spool.internal.executor.handler.HandlerTask;
import io.github.shangxinxiaolin.spool.internal.executor.step.ExecutableStep;
import io.github.shangxinxiaolin.spool.internal.executor.step.LlmSteps;
import io.github.shangxinxiaolin.spool.internal.executor.step.StepCall;
import io.github.shangxinxiaolin.spool.internal.executor.step.WaitStep;
import io.github.shangxinxiaolin.spool.internal.executor.support.Fingerprints;
import io.github.shangxinxiaolin.spool.internal.registry.ToolDefinition;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.StepKind;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedTransferQueue;

/**
 * The {@code parallel} block. It is not a step itself: each branch declares exactly one executable
 * step whose input is known when the block is entered, and the branches take their step numbers in
 * declaration order. Every intent is written in one transaction; each branch then runs its handler
 * on its own virtual thread, and the fragment settles each branch as it ends. Results come back in
 * declaration order whatever the completion order, so the same journal gives the same result at
 * any concurrency.
 *
 * <p>With {@code failFast} on, the first failed receipt decides the block: the remaining branches
 * are interrupted and, if they have no receipt yet, stay {@code scheduled}. With it off, every
 * branch runs until it has a receipt. A branch whose failure is retried waits out its back-off
 * like any step; the run suspends once, after the whole block has a receipt for every branch.
 */
public final class ParallelBlock {

    private ParallelBlock() {
    }

    /** Runs the branches, at most {@code concurrency} at a time, and returns their outputs in order. */
    public static List<String> run(Execution exec, ParallelOptions options, Branch... branches) {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(branches, "branches");
        exec.enter();
        if (branches.length == 0) {
            return List.of();
        }
        // one budget check for the whole block: the branches take their numbers in declaration order
        int first = exec.reserveSteps(branches.length);
        List<Lane> lanes = new ArrayList<>(branches.length);
        for (int i = 0; i < branches.length; i++) {
            ExecutableStep.Spec spec = spec(exec, branches[i]);
            StepCall call = StepCall.at(exec, first + i, spec.descriptor(), spec.input());
            ExecutableStep.Plan plan = ExecutableStep.plan(call.current(), spec);
            lanes.add(new Lane(i, call, spec, plan));
        }
        // with failFast, a failure an earlier fragment recorded has already decided the block
        if (options.failFast()) {
            Lane decided = lowestFailure(lanes);
            if (decided != null) {
                throw ExecutableStep.exception(decided.call, decided.spec, decided.error());
            }
        }
        while (true) {
            List<Lane> waiting = new ArrayList<>();
            for (Lane lane : lanes) {
                if (lane.settled != null) {
                    if (lane.settled.backoff()) {
                        waiting.add(lane);
                    }
                } else if (lane.plan.waits()) {
                    waiting.add(lane);
                } else if (lane.plan.unknown()) {
                    throw new OutcomeUnknownException(lane.call.seq(), lane.spec.name());
                }
            }
            if (!waiting.isEmpty()) {
                // back-off is a durable timer: the run suspends, once, for every branch still in one
                List<StepCall> calls = new ArrayList<>(waiting.size());
                for (Lane lane : waiting) {
                    calls.add(lane.call);
                }
                int[] next = {0};
                WaitStep.resumeOrSuspend(exec, calls, row -> {
                    Lane lane = waiting.get(next[0]++);
                    lane.plan = ExecutableStep.plan(row, lane.spec);
                    lane.settled = null;
                });
            }
            List<Lane> toRun = new ArrayList<>();
            for (Lane lane : lanes) {
                if (lane.settled == null && lane.plan.executes()) {
                    toRun.add(lane);
                }
            }
            if (toRun.isEmpty()) {
                break;
            }
            writeIntents(exec, toRun);
            if (runLanes(exec, options, toRun)) {
                break;
            }
        }
        // the failure with the lowest step number is the one raised, whatever order they failed in
        Lane worst = lowestFailure(lanes);
        if (worst != null) {
            throw ExecutableStep.exception(worst.call, worst.spec, worst.error());
        }
        List<String> outputs = new ArrayList<>(lanes.size());
        for (Lane lane : lanes) {
            outputs.add(lane.settled != null ? lane.settled.output() : lane.plan.output());
        }
        return List.copyOf(outputs);
    }

    /** Records the intent of every branch that needs one, in one transaction. */
    private static void writeIntents(Execution exec, List<Lane> lanes) {
        List<Lane> fresh = new ArrayList<>();
        for (Lane lane : lanes) {
            if (lane.plan.needsIntent()) {
                fresh.add(lane);
            }
        }
        if (fresh.isEmpty()) {
            return;
        }
        // a crash leaves either every intent or none of them
        List<StepResult> rows = exec.fencedValue(tx -> {
            List<StepResult> written = new ArrayList<>(fresh.size());
            for (Lane lane : fresh) {
                written.add(lane.call.intentIn(tx, lane.plan.attempt()));
            }
            return written;
        });
        for (int i = 0; i < fresh.size(); i++) {
            fresh.get(i).call.remember(rows.get(i));
        }
    }

    /**
     * Runs the lanes, at most the concurrency limit at a time, and settles each as it ends.
     * Returns whether a failed receipt decided the block.
     */
    private static boolean runLanes(Execution exec, ParallelOptions options, List<Lane> lanes) {
        Deque<Lane> pending = new ArrayDeque<>(lanes);
        BlockingQueue<HandlerTask.Running> ended = new LinkedTransferQueue<>();
        List<Lane> live = new ArrayList<>();
        int limit = options.concurrency() > 0 ? options.concurrency() : exec.context().stepConcurrency();
        boolean aborting = false;
        boolean decided = false;
        while (!pending.isEmpty() || !live.isEmpty()) {
            aborting |= exec.isCancelled();
            if (aborting || decided) {
                // nothing more starts; lanes not started yet stay scheduled
                pending.clear();
                if (live.isEmpty()) {
                    break;
                }
                stop(exec, live);
            } else {
                while (live.size() < limit && !pending.isEmpty()) {
                    Lane lane = pending.poll();
                    live.add(lane);
                    lane.running = start(exec, lane, ended);
                }
            }
            HandlerTask.Running handler;
            try {
                handler = ended.take();
            } catch (InterruptedException e) {
                // a cancel, or a lost lease, interrupted the fragment
                aborting = true;
                stop(exec, live);
                continue;
            }
            Lane lane = release(live, handler);
            HandlerTask.disarm(handler);
            if (aborting || decided) {
                continue;
            }
            HandlerTask.Outcome outcome = HandlerTask.classify(exec, handler, ErrorCodes.STEP_TIMEOUT,
                    "the step timed out after " + lane.spec.timeout());
            if (outcome.control() != null) {
                // the run is cancelled: nothing more is written for this block
                stop(exec, live);
                throw outcome.control();
            }
            lane.settled = ExecutableStep.settle(exec, lane.call, lane.spec, lane.plan.attempt(), outcome, true);
            if (lane.settled.failed() && options.failFast()) {
                decided = true;
                stop(exec, live);
            }
        }
        if (aborting) {
            throw exec.raise(new Cancelled(exec.runId()));
        }
        return decided;
    }

    private static HandlerTask.Running start(Execution exec, Lane lane,
            BlockingQueue<HandlerTask.Running> ended) {
        int attempt = lane.plan.attempt();
        HandlerTask.Running handler = HandlerTask.start(exec, "ar-branch-" + shortId(exec) + "-" + lane.index,
                () -> lane.spec.body().invoke(lane.call.context(attempt)), ended::add);
        HandlerTask.armTimeout(exec, handler, lane.spec.timeout());
        return handler;
    }

    /** Interrupts the live branches and fixes the moment each is given up on. */
    private static void stop(Execution exec, List<Lane> live) {
        for (Lane lane : live) {
            lane.running.interrupt();
            HandlerTask.armGiveUp(exec, lane.running);
        }
    }

    private static Lane release(List<Lane> live, HandlerTask.Running handler) {
        for (Lane lane : live) {
            if (lane.running == handler) {
                live.remove(lane);
                return lane;
            }
        }
        throw new IllegalStateException("a branch ended that was not started");
    }

    /** The failed lane with the lowest step number, or {@code null} when none failed. */
    private static Lane lowestFailure(List<Lane> lanes) {
        Lane worst = null;
        for (Lane lane : lanes) {
            if (lane.failed() && (worst == null || lane.call.seq() < worst.call.seq())) {
                worst = lane;
            }
        }
        return worst;
    }

    private static ExecutableStep.Spec spec(Execution exec, Branch branch) {
        return switch (branch.kind()) {
            case TOOL -> {
                ToolDefinition tool = exec.context().registry().tool(branch.name());
                if (tool == null) {
                    throw new IllegalArgumentException("tool '" + branch.name() + "' is not registered");
                }
                if (tool.options().requireApproval()) {
                    // a branch cannot wait: an approval inside a block could never be granted
                    throw new IllegalArgumentException("tool '" + branch.name()
                            + "' requires an approval and cannot run inside parallel");
                }
                Descriptor descriptor = new Descriptor(StepKind.TOOL, branch.name(),
                        Fingerprints.tool(branch.name(), tool.options().version()));
                yield new ExecutableStep.Spec(descriptor, branch.input(), tool.options().idempotent(),
                        tool.options().timeout(), tool.options().retry(),
                        ctx -> tool.handler().handle(ctx, branch.input()));
            }
            case EFFECT -> {
                EffectOptions effect = branch.effectOptions();
                Descriptor descriptor = new Descriptor(StepKind.EFFECT, branch.name(),
                        Fingerprints.effect(branch.name(), effect.version()));
                yield new ExecutableStep.Spec(descriptor, branch.input(), effect.idempotent(),
                        effect.timeout(), effect.retry(), ctx -> branch.effect().handle(ctx, branch.input()));
            }
            case LLM -> LlmSteps.spec(exec, branch.llmCall());
            default -> throw new IllegalArgumentException("a parallel branch cannot be a " + branch.kind());
        };
    }

    private static String shortId(Execution exec) {
        String id = exec.runId();
        return id.length() <= 8 ? id : id.substring(0, 8);
    }

    /** One branch: its step call, its contract, what to do with it, and what this fragment wrote for it. */
    private static final class Lane {

        private final int index;
        private final StepCall call;
        private final ExecutableStep.Spec spec;
        private ExecutableStep.Plan plan;
        private ExecutableStep.Settled settled;
        private HandlerTask.Running running;

        private Lane(int index, StepCall call, ExecutableStep.Spec spec, ExecutableStep.Plan plan) {
            this.index = index;
            this.call = call;
            this.spec = spec;
            this.plan = plan;
        }

        private boolean failed() {
            return settled != null ? settled.failed() : plan.failed();
        }

        private RecordedError error() {
            return settled != null ? settled.error() : plan.error();
        }
    }
}
