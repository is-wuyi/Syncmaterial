package net.syncmaterial.syncmaterial.server.runtime;

import java.time.Duration;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Fixed-memory, per-runtime rate limiting for the two independent discovery failure paths. */
final class DiscoveryFailureReporter {
    private static final Logger LOGGER = LoggerFactory.getLogger(DiscoveryFailureReporter.class);
    private static final Duration LOG_INTERVAL = Duration.ofSeconds(30);

    private final LongSupplier clock;
    private final long intervalNanos;
    private final BiConsumer<String, Throwable> output;
    private final Slot ingest = new Slot();
    private final Slot document = new Slot();

    DiscoveryFailureReporter() {
        this(System::nanoTime, LOG_INTERVAL, (message, error) -> LOGGER.warn(message, error));
    }

    DiscoveryFailureReporter(LongSupplier clock, Duration interval, BiConsumer<String, Throwable> output) {
        if (clock == null || interval == null || interval.isNegative() || interval.isZero()) {
            throw new IllegalArgumentException("A clock and positive log interval are required");
        }
        this.clock = clock;
        this.intervalNanos = interval.toNanos();
        this.output = Objects.requireNonNull(output, "output");
    }

    void ingestFailed(Throwable error) {
        report(ingest, "新后端原理图导入失败，下次扫描将重试", error);
    }

    void ingestRecovered() {
        synchronized (this) {
            ingest.logged = false;
        }
    }

    void documentFailed(Throwable error) {
        report(document, "新后端 placements 发现失败，不修改已提交项目", error);
    }

    void documentRecovered() {
        synchronized (this) {
            document.logged = false;
        }
    }

    private void report(Slot slot, String message, Throwable error) {
        synchronized (this) {
            long now = clock.getAsLong();
            long elapsed = now - slot.lastLogNanos;
            if (slot.logged && elapsed >= 0 && elapsed < intervalNanos) return;
            slot.logged = true;
            slot.lastLogNanos = now;
        }
        output.accept(message, error);
    }

    private static final class Slot {
        private boolean logged;
        private long lastLogNanos;
    }
}
