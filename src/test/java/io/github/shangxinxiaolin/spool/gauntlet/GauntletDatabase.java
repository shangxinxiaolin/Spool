package io.github.shangxinxiaolin.spool.gauntlet;

import io.github.shangxinxiaolin.spool.api.config.Options;
import io.github.shangxinxiaolin.spool.runtime.RuntimeFixture;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.postgres.PostgresTestDatabase;

import java.io.File;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * How a gauntlet test reaches a database, and starts a worker process on it, on whichever backend
 * the test run selected: SQLite by default, PostgreSQL under {@code -Dspool.test.store=postgres}.
 */
final class GauntletDatabase {

    private static final String BACKEND = System.getProperty("spool.test.store");

    private GauntletDatabase() {
    }

    /** Whether this test run is on PostgreSQL; it is on SQLite otherwise. */
    static boolean postgres() {
        return "postgres".equals(BACKEND);
    }

    /** A migrated store standing for {@code name}: the PostgreSQL schema of that name, or the SQLite file at that path. */
    static Store open(String name) {
        return RuntimeFixture.migrated(name);
    }

    /** Polling fast enough for a test, and a lease short enough that a killed worker is replaced in seconds. */
    static Options options(Store store) {
        return RuntimeFixture.fastOptions(store)
                .leaseTtl(Duration.ofSeconds(2))
                .heartbeatInterval(Duration.ofMillis(500))
                .build();
    }

    /**
     * The command of a worker process on the same backend as this test run: the JVM running this
     * test, the class path of this test run, and {@code main}. The PostgreSQL coordinates travel in
     * the environment. On SQLite they are removed, so that a worker never picks up a database its
     * test did not choose.
     */
    static ProcessBuilder worker(Class<?> main, Path log, String... args) {
        List<String> command = new ArrayList<>(List.of(javaExecutable(),
                "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-Duser.language=en",
                "-cp", classPath(), main.getName()));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        builder.redirectOutput(log.toFile());
        Map<String, String> environment = builder.environment();
        environment.remove("AGENT_RUNTIME_PROBE_DIR");
        environment.remove("SPOOL_TEST_POSTGRES_URL");
        environment.remove("SPOOL_TEST_POSTGRES_USER");
        environment.remove("SPOOL_TEST_POSTGRES_PASSWORD");
        if (postgres()) {
            PostgresTestDatabase database = PostgresTestDatabase.require();
            environment.put("SPOOL_TEST_POSTGRES_URL", database.jdbcUrl());
            environment.put("SPOOL_TEST_POSTGRES_USER", database.user());
            environment.put("SPOOL_TEST_POSTGRES_PASSWORD", database.password());
        }
        return builder;
    }

    /**
     * The class path the tests of this run are loaded from. Under Surefire's in-process runner
     * that is the class loader of this class, which holds the test classes, the main classes and
     * every dependency; a forked run states it in a system property instead.
     */
    private static String classPath() {
        ClassLoader loader = GauntletDatabase.class.getClassLoader();
        if (loader instanceof URLClassLoader urls) {
            String path = Arrays.stream(urls.getURLs())
                    .map(GauntletDatabase::file)
                    .collect(Collectors.joining(File.pathSeparator));
            if (!path.isBlank()) {
                return path;
            }
        }
        String forked = System.getProperty("surefire.test.class.path");
        return forked != null ? forked : System.getProperty("java.class.path");
    }

    private static String file(URL url) {
        try {
            return Path.of(url.toURI()).toString();
        } catch (URISyntaxException e) {
            throw new IllegalStateException("a class path entry that is not a file: " + url, e);
        }
    }

    private static String javaExecutable() {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        return File.separatorChar == '\\' ? java + ".exe" : java.toString();
    }
}
