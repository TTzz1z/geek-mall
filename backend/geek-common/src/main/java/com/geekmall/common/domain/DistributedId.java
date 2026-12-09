package com.geekmall.common.domain;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 53-bit JavaScript-safe distributed Snowflake-style ID generator.
 *
 * <p>Bit layout (53 unsigned bits, always {@code <= Number.MAX_SAFE_INTEGER}):
 * <ul>
 *   <li>39 bits: milliseconds since {@link #EPOCH_MILLIS} (~17.4 years, safe until 2041)</li>
 *   <li>6 bits: worker/instance ID ({@code 0..63}), configured via {@code -Dgeek.worker-id} or
 *       {@code GEEK_WORKER_ID}, with a deterministic node-fingerprint fallback</li>
 *   <li>8 bits: per-millisecond sequence ({@code 0..255}, up to 256,000 IDs/sec per worker)</li>
 * </ul>
 *
 * <p>Never advances ahead of wall-clock time on sequence exhaustion and advances past its
 * initialization millisecond before emitting the first ID, preventing collisions across
 * multi-instance deployments and immediate process restarts.
 */
public final class DistributedId {
    public static final long EPOCH_MILLIS = 1_700_000_000_000L;
    public static final int WORKER_ID_BITS = 6;
    public static final int SEQUENCE_BITS = 8;
    public static final long MAX_WORKER_ID = (1L << WORKER_ID_BITS) - 1;
    public static final long MAX_SEQUENCE = (1L << SEQUENCE_BITS) - 1;
    public static final int WORKER_ID_SHIFT = SEQUENCE_BITS;
    public static final int TIMESTAMP_SHIFT = WORKER_ID_BITS + SEQUENCE_BITS;
    public static final long MAX_SAFE_JS_INTEGER = (1L << 53) - 1;
    public static final String WORKER_ID_PROPERTY = "geek.worker-id";
    public static final String WORKER_ID_ENV = "GEEK_WORKER_ID";

    private static final long MAX_CLOCK_BACKWARD_MILLIS = 5_000L;
    private static final Generator DEFAULT_GENERATOR = create(resolveWorkerId());

    private DistributedId() {}

    public static long next() {
        return DEFAULT_GENERATOR.nextId();
    }

    public static long workerId() {
        return DEFAULT_GENERATOR.workerId();
    }

    public static long extractWorkerId(long id) {
        return (id >>> WORKER_ID_SHIFT) & MAX_WORKER_ID;
    }

    public static long extractTimestampMillis(long id) {
        return (id >>> TIMESTAMP_SHIFT) + EPOCH_MILLIS;
    }

    public static Generator create(long workerId) {
        return new Generator(workerId, System::currentTimeMillis);
    }

    static Generator create(long workerId, LongSupplier clockMillis) {
        return new Generator(workerId, clockMillis);
    }

    static long resolveWorkerId() {
        return resolveWorkerId(System::getProperty, System::getenv, DistributedId::defaultNodeFingerprint);
    }

    static long resolveWorkerId(
            Function<String, String> systemPropertyLookup,
            Function<String, String> envLookup,
            Supplier<String> nodeFingerprintSupplier) {
        String configured = trimToNull(systemPropertyLookup.apply(WORKER_ID_PROPERTY));
        String source = WORKER_ID_PROPERTY;
        if (configured == null) {
            configured = trimToNull(envLookup.apply(WORKER_ID_ENV));
            source = WORKER_ID_ENV;
        }
        if (configured != null) {
            return parseConfiguredWorkerId(configured, source);
        }
        String fingerprint = trimToNull(nodeFingerprintSupplier.get());
        if (fingerprint == null) {
            fingerprint = "geek-mall-default-node";
        }
        return hashToWorkerId(fingerprint);
    }

    static long hashToWorkerId(String nodeFingerprint) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(nodeFingerprint.getBytes(StandardCharsets.UTF_8));
            int raw = ((digest[0] & 0xFF) << 24)
                    | ((digest[1] & 0xFF) << 16)
                    | ((digest[2] & 0xFF) << 8)
                    | (digest[3] & 0xFF);
            return Integer.toUnsignedLong(raw) & MAX_WORKER_ID;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to derive deterministic worker ID", e);
        }
    }

    private static long parseConfiguredWorkerId(String raw, String source) {
        final long parsed;
        try {
            parsed = Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Invalid worker ID in " + source + "='" + raw + "': expected integer in [0, " + MAX_WORKER_ID + "]", e);
        }
        if (parsed < 0 || parsed > MAX_WORKER_ID) {
            throw new IllegalArgumentException(
                    "Worker ID out of range in " + source + "=" + parsed + ": expected [0, " + MAX_WORKER_ID + "]");
        }
        return parsed;
    }

    private static String defaultNodeFingerprint() {
        StringBuilder sb = new StringBuilder();
        appendIfPresent(sb, "host=", System.getenv("HOSTNAME"));
        try {
            InetAddress localHost = InetAddress.getLocalHost();
            appendIfPresent(sb, "localHost=", localHost.getHostName());
            appendIfPresent(sb, "localIp=", localHost.getHostAddress());
        } catch (Exception ignored) {
            // Fall back to other deterministic node signals.
        }
        try {
            TreeSet<String> macs = new TreeSet<>(Comparator.naturalOrder());
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nic = interfaces.nextElement();
                if (nic.isLoopback() || nic.isVirtual()) {
                    continue;
                }
                byte[] hw = nic.getHardwareAddress();
                if (hw != null && hw.length > 0) {
                    macs.add(nic.getName() + ":" + HexFormat.of().formatHex(hw));
                }
            }
            if (!macs.isEmpty()) {
                appendIfPresent(sb, "macs=", String.join(",", macs));
            }
        } catch (Exception ignored) {
            // Fall back to remaining node signals.
        }
        appendIfPresent(sb, "app=", firstNonBlank(
                System.getProperty("spring.application.name"),
                System.getenv("SPRING_APPLICATION_NAME")));
        appendIfPresent(sb, "port=", firstNonBlank(
                System.getProperty("server.port"),
                System.getenv("SERVER_PORT")));
        return sb.toString();
    }

    private static void appendIfPresent(StringBuilder sb, String prefix, String value) {
        String trimmed = trimToNull(value);
        if (trimmed != null) {
            if (!sb.isEmpty()) {
                sb.append('|');
            }
            sb.append(prefix).append(trimmed);
        }
    }

    private static String firstNonBlank(String first, String second) {
        String v = trimToNull(first);
        return v != null ? v : trimToNull(second);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public static final class Generator {
        private final long workerId;
        private final LongSupplier clockMillis;
        private long lastMillis;
        private long sequence;

        private Generator(long workerId, LongSupplier clockMillis) {
            if (workerId < 0 || workerId > MAX_WORKER_ID) {
                throw new IllegalArgumentException(
                        "workerId must be in [0, " + MAX_WORKER_ID + "], got " + workerId);
            }
            this.workerId = workerId;
            this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
            // Seed at the initialization millisecond with sequence exhausted so the first
            // generated ID is guaranteed to start strictly after the startup millisecond,
            // preventing collisions across immediate same-worker process restarts.
            this.lastMillis = relativeMillis(clockMillis.getAsLong());
            this.sequence = MAX_SEQUENCE;
        }

        public long workerId() {
            return workerId;
        }

        public synchronized long nextId() {
            long now = currentRelativeMillis();
            if (now < lastMillis) {
                long rollback = lastMillis - now;
                if (rollback > MAX_CLOCK_BACKWARD_MILLIS) {
                    throw new IllegalStateException(
                            "System clock moved backwards by " + rollback + "ms; refusing to generate duplicate IDs");
                }
                now = waitUntilMillis(lastMillis);
            }

            if (now == lastMillis) {
                sequence = (sequence + 1) & MAX_SEQUENCE;
                if (sequence == 0) {
                    now = waitUntilMillis(lastMillis + 1);
                }
            } else {
                sequence = 0;
            }

            lastMillis = now;
            long id = (now << TIMESTAMP_SHIFT) | (workerId << WORKER_ID_SHIFT) | sequence;
            if (id < 0 || id > MAX_SAFE_JS_INTEGER) {
                throw new IllegalStateException("Generated ID exceeds JavaScript safe integer range: " + id);
            }
            return id;
        }

        private long currentRelativeMillis() {
            return relativeMillis(clockMillis.getAsLong());
        }

        private static long relativeMillis(long epochMillis) {
            long relative = epochMillis - EPOCH_MILLIS;
            if (relative < 0) {
                throw new IllegalStateException("Clock timestamp is before DistributedId epoch: " + epochMillis);
            }
            return relative;
        }

        private long waitUntilMillis(long targetMillis) {
            long now = currentRelativeMillis();
            while (now < targetMillis) {
                long diff = targetMillis - now;
                if (diff > 1) {
                    LockSupport.parkNanos(Math.min(diff - 1, 5) * 500_000L);
                } else {
                    Thread.onSpinWait();
                }
                now = currentRelativeMillis();
            }
            return now;
        }
    }
}
