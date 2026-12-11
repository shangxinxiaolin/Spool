package io.github.shangxinxiaolin.spool.api.error;

/** A serialized payload exceeds {@code maxPayloadBytes}. Nothing was written. Never retried. */
public final class PayloadTooLargeException extends ValidationException {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    private final int size;
    private final int limit;

    public PayloadTooLargeException(int size, int limit) {
        super(ErrorCodes.PAYLOAD_TOO_LARGE, "payload exceeds byte limit: " + size + " > " + limit);
        this.size = size;
        this.limit = limit;
    }

    public int size() {
        return size;
    }

    public int limit() {
        return limit;
    }
}
