package io.github.shangxinxiaolin.spool.api.step;

/**
 * An in-process side effect declared inline at the call site. Unlike a tool it is not registered by
 * name; the handler closure is the step's body.
 */
@FunctionalInterface
public interface EffectHandler {

    String handle(StepContext ctx, String input) throws Exception;
}
