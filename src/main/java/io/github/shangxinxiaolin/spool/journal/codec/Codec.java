package io.github.shangxinxiaolin.spool.journal.codec;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * JSON payload limits and canonical digests. Canonical form sorts object keys by code unit and drops
 * insignificant whitespace; its string escaping and key ordering follow RFC 8785, so the same
 * contract hashes the same bytes in every language.
 */
public final class Codec {

    /** Payload ceiling applied when none is configured. */
    public static final int DEFAULT_MAX_PAYLOAD_BYTES = 1 << 20;

    private static final HexFormat HEX = HexFormat.of();

    private Codec() {
    }

    public static boolean isDigest(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    /** SHA-256 of the raw UTF-8 bytes, lowercase hex. Used for fixed contract strings. */
    public static String sha256Hex(String utf8) {
        return sha256Hex(utf8.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the platform", e);
        }
    }

    /**
     * SHA-256 of the canonical form of one JSON value: keys sorted by UTF-16 code unit, no
     * insignificant whitespace, integers kept exactly whatever their size, and every other number
     * as a plain decimal without trailing zeros. The same input therefore hashes the same in every
     * language, whatever its formatting.
     */
    public static String digestJson(String json) {
        JsonValue value = JsonValue.parse(json);
        return sha256Hex(value.canonical());
    }

    /** Size of a payload in UTF-8 bytes; what {@code maxPayloadBytes} is compared against. */
    public static int utf8Length(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }
}
