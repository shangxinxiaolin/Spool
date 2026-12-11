package io.github.shangxinxiaolin.spool.store.model;

import java.time.Duration;
import java.util.List;

/**
 * One claim against a single queue. The lease deadline is computed from the database clock plus
 * {@code leaseTtl}, never from the worker's clock. {@code versions} is the {@code (agent_type,
 * agent_version)} pairs this worker has registered, so a run stays pinned to the code that started
 * it. See the design, section 8.1.
 */
public record ClaimQuery(
        String queue,
        String ownerId,
        Duration leaseTtl,
        int limit,
        boolean oldestFirst,
        List<Version> versions) {

    public ClaimQuery {
        if (queue == null || queue.isBlank()) {
            throw new IllegalArgumentException("queue is required");
        }
        if (ownerId == null || ownerId.isBlank()) {
            throw new IllegalArgumentException("owner id is required");
        }
        if (leaseTtl == null || leaseTtl.isZero() || leaseTtl.isNegative()) {
            throw new IllegalArgumentException("lease ttl must be positive");
        }
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be positive");
        }
        versions = versions == null ? List.of() : List.copyOf(versions);
    }

    /** One agent type pinned to one version. */
    public record Version(String agentType, String agentVersion) {

        public Version {
            if (agentType == null || agentType.isBlank() || agentVersion == null || agentVersion.isBlank()) {
                throw new IllegalArgumentException("agent type and version are required");
            }
        }
    }
}
