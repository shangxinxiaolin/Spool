package io.github.shangxinxiaolin.spool.probe;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Writes observations from passing test scenarios during a documentation build. */
public final class BehaviorProbe {
    private BehaviorProbe() {
    }

    /**
     * Writes the section {@code id} of the observed-behaviour page. It is written once per build:
     * a second pass of the same scenarios over another backend ({@code -Dspool.test.store})
     * verifies what the page says and records nothing.
     */
    public static void record(String id, String title, Class<?> source, String method, String observations)
            throws IOException {
        String directory = System.getenv("AGENT_RUNTIME_PROBE_DIR");
        if (directory == null || System.getProperty("spool.test.store") != null) {
            return;
        }
        String link = "../src/test/java/" + source.getName().replace('.', '/') + ".java";
        String section = "## " + title + "\n\n" + observations + "\n\n场景源码：["
                + source.getSimpleName() + "." + method + "](" + link + ")\n";
        Files.writeString(Path.of(directory, id + ".md"), section, StandardOpenOption.CREATE_NEW);
    }
}
