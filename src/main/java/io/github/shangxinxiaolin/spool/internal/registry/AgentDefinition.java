package io.github.shangxinxiaolin.spool.internal.registry;

import io.github.shangxinxiaolin.spool.api.Agent;
import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;

/** One registered agent function and the options it was registered with. */
public record AgentDefinition(String type, Agent agent, RegisterOptions options) {
}
