package io.github.shangxinxiaolin.spool.store.postgres;

import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.conformance.StoreConformance;
import org.junit.jupiter.api.BeforeAll;

/** The PostgreSQL backend against the {@code Store} contract. */
class PostgresStoreTest extends StoreConformance {

    @BeforeAll
    static void database() {
        PostgresTestDatabase.require();
    }

    @Override
    protected Store migrated() {
        return PostgresTestDatabase.require().migrated();
    }

    @Override
    protected Store empty() {
        return PostgresTestDatabase.require().open(4);
    }
}
