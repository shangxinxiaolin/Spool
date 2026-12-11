package io.github.shangxinxiaolin.spool.internal.executor.handler;

import io.github.shangxinxiaolin.spool.api.error.StepException;
import io.github.shangxinxiaolin.spool.api.error.control.Cancelled;
import io.github.shangxinxiaolin.spool.api.error.control.ControlSignal;
import io.github.shangxinxiaolin.spool.internal.executor.Execution;
import io.github.shangxinxiaolin.spool.internal.executor.support.Errors;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;

import java.io.InterruptedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Runs one handler on a virtual thread of its own and turns how it ended into an {@link Outcome}.
 * The fragment keeps its own thread: it waits for the handler without polling, and when the
 * handler has to stop it is the one thread that may be interrupted, abandoned and forgotten.
 *
 * <p>A timeout, a cancel or a lost lease only interrupts the handler: none of them can stop an
 * external call the handler has already made. If the handler ignores the interrupt, the fragment
 * gives up on it after {@code interruptGrace} and moves on; that thread is then no longer
 * tracked, and whether its attempt may be retried is decided by the step.
 */
public final class HandlerTask {

    private HandlerTask() {
    }

    /** The handler body. Input and output are JSON text. */
    @FunctionalInterface
    public interface Body {

        String call() throws Exception;
    }

    /** How the handler ended. Exactly one of the three fields is set. */
    public record Outcome(String output, RecordedError error, ControlSignal control) {

        static Outcome output(String output) {
            return new Outcome(output == null ? "null" : output, null, null);
        }

        static Outcome error(RecordedError error) {
            return new Outcome(null, error, null);
        }

        static Outcome control(ControlSignal control) {
            return new Outcome(null, null, control);
        }

        public boolean succeeded() {
            return control == null && error == null;
        }
    }

    /** Runs the body on its own thread and waits for it, a cancel, or the timeout. */
    public static Outcome run(Execution exec, Duration timeout, String timeoutCode, int stepSeq, Body body) {
        Running handler = start(exec, "ar-handler-" + shortId(exec) + "-" + stepSeq, body, null);
        armTimeout(exec, handler, timeout);
        try {
            await(exec, handler, stepSeq);
        } finally {
            disarm(handler);
        }
        return classify(exec, handler, timeoutCode, "the step timed out after " + timeout);
    }

    /** Starts the body on a new virtual thread. {@code onReleased} is told once when the wait for it is over. */
    public static Running start(Execution exec, String name, Body body, Consumer<Running> onReleased) {
        Running handler = new Running(onReleased);
        handler.thread = Thread.ofVirtual().name(name).unstarted(() -> {
            try {
                handler.result.set(body.call());
            } catch (Throwable t) {
                handler.result.set(t);
            } finally {
                handler.returned.set(true);
                handler.release();
            }
        });
        handler.thread.start();
        return handler;
    }

    /** Arms the timeout: at {@code timeout} the handler is interrupted, at {@code timeout + grace} it is given up on. */
    public static void armTimeout(Execution exec, Running handler, Duration timeout) {
        if (timeout == null) {
            return;
        }
        handler.alarm = schedule(exec, timeout, () -> {
            handler.timedOut.set(true);
            handler.interrupt();
        });
        handler.giveUp = schedule(exec, timeout.plus(exec.context().options().interruptGrace()), handler::giveUp);
    }

    /** Arms the moment a handler that was interrupted now is given up on: one grace period later. */
    public static void armGiveUp(Execution exec, Running handler) {
        if (handler.giveUp != null) {
            handler.giveUp.cancel(false);
        }
        handler.giveUp = schedule(exec, exec.context().options().interruptGrace(), handler::giveUp);
    }

    /** Stops the alarms of a handler the caller no longer waits for. */
    public static void disarm(Running handler) {
        if (handler.alarm != null) {
            handler.alarm.cancel(false);
        }
        if (handler.giveUp != null) {
            handler.giveUp.cancel(false);
        }
    }

    /**
     * Waits for the handler. Once the fragment is interrupted, which is what a cancel or a lost
     * lease does, the handler is interrupted too and gets the grace period to return; a timed-out
     * handler gets the same from the moment it timed out. A handler still running after that has
     * abandoned its fragment.
     */
    private static void await(Execution exec, Running handler, int stepSeq) {
        try {
            handler.done.await();
        } catch (InterruptedException e) {
            handler.interrupt();
            waitOut(handler, exec.context().options().interruptGrace());
        }
        if (!handler.returned()) {
            exec.handlerAbandoned(stepSeq);
        }
    }

    /** Waits up to {@code grace} whatever interrupts arrive: the grace period is a promise. */
    public static void waitOut(Running handler, Duration grace) {
        long until = System.nanoTime() + grace.toNanos();
        while (!handler.isOver()) {
            long left = until - System.nanoTime();
            if (left <= 0) {
                return;
            }
            try {
                handler.done.await(left, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                // nothing may shorten the grace period
            }
        }
    }

    /** Reads how the handler ended, in the order the protocol ranks the causes. */
    public static Outcome classify(Execution exec, Running handler, String timeoutCode, String timeoutMessage) {
        if (exec.isCancelled()) {
            // the output of a handler that returned after a cancel is dropped
            return Outcome.control(new Cancelled(exec.runId()));
        }
        if (handler.timedOut()) {
            return Outcome.error(Errors.timeout(timeoutCode, timeoutMessage));
        }
        if (!handler.returned()) {
            return Outcome.error(Errors.interrupted("the handler did not return after it was interrupted"));
        }
        Object result = handler.result.get();
        if (result instanceof Throwable failure) {
            return failureOf(failure);
        }
        return Outcome.output((String) result);
    }

    private static Outcome failureOf(Throwable failure) {
        if (failure instanceof ControlSignal signal) {
            return Outcome.control(signal);
        }
        if (failure instanceof OutOfMemoryError outOfMemory) {
            // classifying it would allocate as well: let it propagate
            throw outOfMemory;
        }
        if (failure instanceof StepException step) {
            return Outcome.error(Errors.of(step));
        }
        if (isInterrupt(failure)) {
            return Outcome.error(Errors.interrupted("the handler was interrupted"));
        }
        if (failure instanceof Error) {
            return Outcome.error(Errors.ofError(failure));
        }
        return Outcome.error(Errors.unhandled(failure));
    }

    private static boolean isInterrupt(Throwable failure) {
        return failure instanceof InterruptedException
                || failure instanceof ClosedByInterruptException
                || failure instanceof InterruptedIOException;
    }

    private static ScheduledFuture<?> schedule(Execution exec, Duration delay, Runnable task) {
        return exec.context().timeouts().schedule(task, millis(delay), TimeUnit.MILLISECONDS);
    }

    private static long millis(Duration delay) {
        Duration longest = Duration.ofMillis(Long.MAX_VALUE);
        return delay.compareTo(longest) >= 0 ? Long.MAX_VALUE : Math.max(0, delay.toMillis());
    }

    private static String shortId(Execution exec) {
        String id = exec.runId();
        return id.length() <= 8 ? id : id.substring(0, 8);
    }

    /**
     * One handler on its own thread, and what it ended with. The wait for it is over exactly once:
     * either because it returned, or because the fragment gave up on it.
     */
    public static final class Running {

        private final AtomicReference<Object> result = new AtomicReference<>();
        private final AtomicBoolean returned = new AtomicBoolean();
        private final AtomicBoolean timedOut = new AtomicBoolean();
        private final AtomicBoolean over = new AtomicBoolean();
        private final CountDownLatch done = new CountDownLatch(1);
        private final Consumer<Running> onReleased;

        private volatile Thread thread;
        private ScheduledFuture<?> alarm;
        private ScheduledFuture<?> giveUp;

        private Running(Consumer<Running> onReleased) {
            this.onReleased = onReleased;
        }

        /** Asks the handler to stop. Only an interrupt: the step decides what its end means. */
        public void interrupt() {
            thread.interrupt();
        }

        /** Ends the wait for this handler, now that the grace period given to it is over. */
        public void giveUp() {
            release();
        }

        /** Whether the handler timed out, whatever it returned afterwards. */
        public boolean timedOut() {
            return timedOut.get();
        }

        /** Whether the handler's body returned; false means it outlived the fragment's wait. */
        public boolean returned() {
            return returned.get();
        }

        /** Whether the wait for this handler is over. */
        public boolean isOver() {
            return over.get();
        }

        private void release() {
            if (over.compareAndSet(false, true)) {
                done.countDown();
                if (onReleased != null) {
                    onReleased.accept(this);
                }
            }
        }
    }
}
