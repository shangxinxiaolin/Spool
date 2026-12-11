package io.github.shangxinxiaolin.spool.internal.registry;

import io.github.shangxinxiaolin.spool.api.Agent;
import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.config.ToolOptions;
import io.github.shangxinxiaolin.spool.api.step.ToolHandler;
import io.github.shangxinxiaolin.spool.llm.Provider;
import io.github.shangxinxiaolin.spool.store.model.ClaimQuery;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The agents, tools and model providers a runtime knows. Registration happens before the first
 * worker starts and is frozen from then on, so that every worker of the runtime sees the same code
 * and a worker's claim set cannot change under it.
 */
public final class Registry {

    private final Map<String, AgentDefinition> agents = new ConcurrentHashMap<>();
    private final Map<String, ToolDefinition> tools = new ConcurrentHashMap<>();
    private final Map<String, Provider> providers = new ConcurrentHashMap<>();
    private volatile boolean frozen;

    /** Makes every later registration fail. */
    public void freeze() {
        frozen = true;
    }

    public void registerAgent(String type, Agent agent, RegisterOptions options) {
        AgentDefinition definition = new AgentDefinition(type, agent, options);
        checkMutable();
        putUnique(agents, type, definition, "agent");
    }

    public void registerTool(String name, ToolHandler handler, ToolOptions options) {
        ToolDefinition definition = new ToolDefinition(name, handler, options);
        checkMutable();
        putUnique(tools, name, definition, "tool");
    }

    public void registerProvider(Provider provider) {
        checkMutable();
        putUnique(providers, provider.name(), provider, "provider");
    }

    /** The registered agent, or {@code null}. */
    public AgentDefinition agent(String type) {
        return agents.get(type);
    }

    /** The registered tool, or {@code null}. */
    public ToolDefinition tool(String name) {
        return tools.get(name);
    }

    /** The registered provider, or {@code null}. */
    public Provider provider(String name) {
        return providers.get(name);
    }

    /** Every {@code (agent_type, agent_version)} a worker of this runtime may claim. */
    public List<ClaimQuery.Version> versions() {
        List<ClaimQuery.Version> versions = new ArrayList<>();
        for (AgentDefinition definition : agents.values()) {
            RegisterOptions options = definition.options();
            versions.add(new ClaimQuery.Version(definition.type(), options.version()));
            for (String accepted : options.acceptsVersions()) {
                versions.add(new ClaimQuery.Version(definition.type(), accepted));
            }
        }
        return versions;
    }

    private void checkMutable() {
        if (frozen) {
            throw new IllegalStateException("registration is closed once a worker has been created");
        }
    }

    private static <T> void putUnique(Map<String, T> map, String key, T value, String kind) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException(kind + " name is required");
        }
        if (map.putIfAbsent(key, value) != null) {
            throw new IllegalStateException(kind + " '" + key + "' is already registered");
        }
    }
}
