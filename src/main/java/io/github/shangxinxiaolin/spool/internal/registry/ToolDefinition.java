package io.github.shangxinxiaolin.spool.internal.registry;

import io.github.shangxinxiaolin.spool.api.config.ToolOptions;
import io.github.shangxinxiaolin.spool.api.step.ToolHandler;

/** One registered tool and the options it was registered with. */
public record ToolDefinition(String name, ToolHandler handler, ToolOptions options) {
}
