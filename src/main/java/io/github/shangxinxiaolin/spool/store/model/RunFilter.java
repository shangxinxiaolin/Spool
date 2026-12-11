package io.github.shangxinxiaolin.spool.store.model;

/**
 * Filter for {@code Store.listRuns}. A null or blank string field means "do not filter on it".
 */
public record RunFilter(
        String namespace,
        String agentType,
        String queue,
        String sessionId,
        RunStatus status,
        int limit,
        int offset) {

    public RunFilter {
        if (limit < 0 || offset < 0) {
            throw new IllegalArgumentException("limit and offset must be non-negative");
        }
    }
}
