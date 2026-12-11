package io.github.shangxinxiaolin.spool.store;

/**
 * The work done inside {@link Store#withRun}. Throwing from {@link #apply} rolls the whole
 * transaction back.
 */
@FunctionalInterface
public interface TxAction {

    void apply(Tx tx);
}
