package io.github.shangxinxiaolin.spool.internal.executor;

import io.github.shangxinxiaolin.spool.store.model.Run;

/**
 * Starts execution fragments. One fragment per claimed run, each on its own virtual thread that
 * ends when the run suspends or terminates. The executor keeps nothing between fragments.
 */
public final class Executor {

    private final ExecutorContext context;
    private final String ownerId;

    public Executor(ExecutorContext context, String ownerId) {
        this.context = context;
        this.ownerId = ownerId;
    }

    /**
     * Starts a fragment for a claimed run and returns it, so that the worker can cancel it. When
     * the fragment ends, {@code onDone} runs on the fragment's thread.
     */
    public Execution start(Run run, Runnable onDone) {
        Execution execution = new Execution(context, run, ownerId, onDone);
        String id = run.id();
        Thread.ofVirtual().name("ar-run-" + (id.length() <= 8 ? id : id.substring(0, 8)))
                .start(execution::execute);
        return execution;
    }
}
