package io.github.shangxinxiaolin.spool.api;

import io.github.shangxinxiaolin.spool.store.model.Run;

/** The handle returned by {@code Runtime.start}. It identifies the run and can reload it. */
public interface RunHandle {

    String id();

    Run get();
}
