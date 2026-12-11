package io.github.shangxinxiaolin.spool.probe;

import io.github.shangxinxiaolin.spool.api.RunContext;
import io.github.shangxinxiaolin.spool.api.step.parallel.ParallelOptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertTrue;

class PublicApiProbeTest {
    @Test
    void publicApiAndParallelDefaults() throws IOException {
        String names = Arrays.stream(RunContext.class.getMethods()).map(Method::getName)
                .distinct().sorted().collect(Collectors.joining("`、`", "`", "`"));
        ParallelOptions defaults = ParallelOptions.DEFAULTS;
        assertTrue(defaults.failFast());
        BehaviorProbe.record("00-api", "公开接口与并行默认值", getClass(), "publicApiAndParallelDefaults",
                "`RunContext` 的公开方法名（重载合并）：" + names + "。\n\n"
                        + "`ParallelOptions.DEFAULTS`：`failFast=%s`，`concurrency=%d`。"
                                .formatted(defaults.failFast(), defaults.concurrency()));
    }
}
