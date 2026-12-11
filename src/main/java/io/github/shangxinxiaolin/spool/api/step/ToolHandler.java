package io.github.shangxinxiaolin.spool.api.step;

/**
 * A tool handler. Input and output are JSON text. The handler must be cheap to re-enter only when it
 * is registered as idempotent; otherwise the runtime never calls it twice for the same step after a
 * crash. Thrown exceptions become step failures; control signals must propagate untouched.
 */
@FunctionalInterface
public interface ToolHandler {

    String handle(StepContext ctx, String input) throws Exception;
}
