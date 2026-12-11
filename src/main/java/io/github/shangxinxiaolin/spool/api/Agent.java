package io.github.shangxinxiaolin.spool.api;

/**
 * An agent function. It is ordinary synchronous code: every execution starts from the top, and the
 * step API returns recorded results for steps that already completed. Input and output are JSON
 * text. See the design, section 6.1.
 */
@FunctionalInterface
public interface Agent {

    String run(RunContext ctx, String input);
}
