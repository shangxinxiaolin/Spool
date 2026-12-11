package io.github.shangxinxiaolin.spool.internal.executor;

import io.github.shangxinxiaolin.spool.api.config.Options;
import io.github.shangxinxiaolin.spool.internal.db.StoreExecutor;
import io.github.shangxinxiaolin.spool.internal.registry.Registry;
import io.github.shangxinxiaolin.spool.store.Store;

import java.util.concurrent.ScheduledExecutorService;

/**
 * What every execution of a worker shares: configuration, the registered code, the store, the
 * scheduler that fires step timeouts, and the step concurrency of the worker. Immutable and
 * thread safe.
 */
public record ExecutorContext(
        Options options,
        Registry registry,
        Store store,
        StoreExecutor db,
        ScheduledExecutorService timeouts,
        int stepConcurrency) {
}
