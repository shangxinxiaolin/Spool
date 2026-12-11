package io.github.shangxinxiaolin.spool.store.model;

import io.github.shangxinxiaolin.spool.journal.projection.StepResult;

import java.util.Map;

/**
 * The snapshot an executor reads once at the start of an execution. {@code steps} is keyed by
 * {@code step_seq} and must match {@code Journal.fold} over the same run's events.
 */
public record Projection(Run run, Map<Integer, StepResult> steps) {
}
