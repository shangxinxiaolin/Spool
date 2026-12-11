package io.github.shangxinxiaolin.spool.internal.runtime;

import io.github.shangxinxiaolin.spool.api.RunHandle;
import io.github.shangxinxiaolin.spool.api.control.Client;
import io.github.shangxinxiaolin.spool.store.model.Run;

/** The handle of a started run: its id, and the run as it is now. */
public record DefaultRunHandle(Client client, String id) implements RunHandle {

    @Override
    public Run get() {
        return client.get(id);
    }
}
