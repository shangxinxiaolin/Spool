package io.github.shangxinxiaolin.spool.store.postgres;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.pool.HikariPool.PoolInitializationException;
import io.github.shangxinxiaolin.spool.store.error.StoreException;
import io.github.shangxinxiaolin.spool.store.jdbc.JdbcStore;

/**
 * PostgreSQL backend for any number of workers that share one database. Each unit of work takes a
 * connection from a HikariCP pool, so several threads may call the store at once, and workers in
 * several JVMs may claim from the same queues: a claim locks the rows it takes and skips the rows
 * another claimer holds. Timestamps are UTC epoch milliseconds.
 *
 * <p>The database must use the {@code UTF8} encoding: a JSON text is stored and read back as the
 * same characters.
 *
 * <p>Every method runs on the calling thread and completes before returning. Callers must not run
 * it on a virtual thread: the driver holds the carrier thread for the whole call.
 */
public final class PostgresStore extends JdbcStore {

    private PostgresStore(PostgresSession session, int connections) {
        super(session, PostgresMigrations.MIGRATIONS, connections);
    }

    /**
     * A store over a fixed pool of {@code connections} connections to the database at
     * {@code jdbcUrl}, a URL that starts with {@code jdbc:postgresql:}. The pool size is also the
     * number of threads the runtime dedicates to the store; the scheduling loops of the workers
     * borrow from the same pool, holding a connection for a few milliseconds at a time.
     *
     * <p>The caller still has to {@link #migrate()}.
     */
    public static PostgresStore open(String jdbcUrl, String user, String password, int connections) {
        if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("a PostgreSQL JDBC URL starts with jdbc:postgresql:");
        }
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(connections(connections));
        config.setPoolName("spool-postgres");
        return open(config);
    }

    /**
     * A store over a pool built from {@code config}, for everything the URL alone cannot say, such
     * as a TLS setting or the lifetime of a connection. The store owns the pool it builds and
     * closes it with itself.
     */
    public static PostgresStore open(HikariConfig config) {
        try {
            return open(new HikariDataSource(config));
        } catch (PoolInitializationException e) {
            // the URL may carry a password, so it stays out of the message
            throw new StoreException("open postgres: the pool could not connect to the database", e);
        }
    }

    /**
     * A store over a pool the caller built. The pool's size is the number of threads the runtime
     * dedicates to the store. Closing the store closes the pool.
     */
    public static PostgresStore open(HikariDataSource pool) {
        return new PostgresStore(new PostgresSession(pool), pool.getMaximumPoolSize());
    }

    private static int connections(int connections) {
        if (connections < 1) {
            throw new IllegalArgumentException("the pool needs at least one connection");
        }
        return connections;
    }
}
