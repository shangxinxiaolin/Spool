package io.github.shangxinxiaolin.spool.internal.id;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

/**
 * UUIDv7 ids generated on the Java side; the database generates nothing. The high 48 bits are Unix
 * milliseconds, so new rows append at the right edge of an index. Within one millisecond the 12-bit
 * counter increases, which keeps ids monotonic for a single process. Needs Java 21; the JDK's own
 * {@code UUID.ofEpochMillis} only arrived in 26.
 */
public final class UuidV7 {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Object LOCK = new Object();
    private static long lastMillis = Long.MIN_VALUE;
    private static int counter;
    private static long randomBits;

    private UuidV7() {
    }

    /** A new UUIDv7 as the canonical lowercase {@code 8-4-4-4-12} string. */
    public static String next() {
        return nextUuid().toString();
    }

    /** A new UUIDv7. */
    public static UUID nextUuid() {
        synchronized (LOCK) {
            long millis = System.currentTimeMillis();
            if (millis != lastMillis) {
                lastMillis = millis;
                counter = RANDOM.nextInt(1 << 12);
                randomBits = RANDOM.nextLong();
            } else {
                counter = (counter + 1) & 0xFFF;
                if (counter == 0) {
                    // the millisecond is exhausted: wait for the next one instead of repeating ids
                    lastMillis = Long.MIN_VALUE;
                    return nextUuid();
                }
            }
            long msb = (millis << 16) | 0x7000L | counter;
            long lsb = 0x8000000000000000L | (randomBits & 0x3FFFFFFFFFFFFFFFL);
            return new UUID(msb, lsb);
        }
    }

    /** The creation millisecond encoded in a UUIDv7. */
    public static Instant instantOf(UUID id) {
        return Instant.ofEpochMilli(id.getMostSignificantBits() >>> 16);
    }
}
