package io.github.shangxinxiaolin.spool.journal.projection;

import io.github.shangxinxiaolin.spool.journal.codec.Codec;

/**
 * The {@code {kind, name, fingerprint}} triple recorded with a step intent and compared on every
 * memoized hit. A kind or name mismatch is nondeterminism; only a fingerprint mismatch is drift.
 * See the design, section 5.5.
 */
public record Descriptor(StepKind kind, String name, String fingerprint) {

    public Descriptor {
        if (kind == null) {
            throw new IllegalArgumentException("descriptor kind is required");
        }
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("descriptor name is required");
        }
        if (!Codec.isDigest(fingerprint)) {
            throw new IllegalArgumentException("fingerprint must be 64 lowercase hex characters");
        }
    }

    /**
     * Fixed contract of a {@code runtime.Patch} row. The fingerprint is the SHA-256 of the
     * canonical JSON string {@code "sys.patch"} and does not depend on the patch id.
     */
    public static Descriptor patch() {
        return new Descriptor(StepKind.EFFECT, "sys.patch", Codec.sha256Hex("\"sys.patch\""));
    }
}
