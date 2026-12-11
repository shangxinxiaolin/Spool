package io.github.shangxinxiaolin.spool.store.sqlite;

import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.probe.BehaviorProbe;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.conformance.StoreConformance;

import java.io.IOException;
import java.util.List;

/** The SQLite backend against the {@code Store} contract, and where the claim behaviour is observed. */
class SqliteStoreTest extends StoreConformance {

    @Override
    protected Store migrated() {
        Store store = empty();
        store.migrate();
        return store;
    }

    @Override
    protected Store empty() {
        return SqliteStore.open(":memory:");
    }

    @Override
    protected void observedMixedClaim(List<EventType> freshEvents, List<EventType> recoveredEvents)
            throws IOException {
        BehaviorProbe.record("03-claim", "新任务与租约过期的任务被同批领取", getClass(),
                "mixedBatchRecordsEachRunsOwnClaimHistory",
                "新任务事件：`%s`；旧任务事件：`%s`。".formatted(freshEvents, recoveredEvents));
    }
}
