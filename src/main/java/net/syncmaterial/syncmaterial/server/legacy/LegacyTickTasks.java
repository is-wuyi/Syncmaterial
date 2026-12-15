package net.syncmaterial.syncmaterial.server.legacy;

import java.time.Duration;
import java.util.Objects;
import java.util.function.LongSupplier;

public final class LegacyTickTasks implements AutoCloseable {
    private static final long STARTUP_DELAY = Duration.ofSeconds(5).toNanos();
    private final LongSupplier clock;
    private final Runnable startup;
    private final Runnable dirty;
    private long startedAt;
    private boolean started;
    private boolean pending;
    private boolean closed;
    private int dirtyTicks;

    LegacyTickTasks(LongSupplier clock, Runnable startup, Runnable dirty) {
        this.clock = clock;
        this.startup = startup;
        this.dirty = dirty;
    }

    void start() {
        if (started || closed) return;
        started = true;
        pending = true;
        startedAt = clock.getAsLong();
    }

    void tick() {
        if (closed) return;
        if (++dirtyTicks == 4) {
            dirtyTicks = 0;
            dirty.run();
        }
        if (pending && clock.getAsLong() - startedAt >= STARTUP_DELAY) {
            pending = false;
            startup.run();
        }
    }

    @Override
    public void close() {
        closed = true;
        pending = false;
    }

    /**
     * 后台目录监控使用的单调时钟重试闸门。一次外部扫描开启一个新的有界窗口，
     * 失败只安排下一次低频尝试；窗口耗尽后必须由新文件事件重新武装。
     */
    public static final class RetryGate {
        private final LongSupplier clock;
        private final long intervalNanos;
        private final int maxAttempts;
        private long retryAt;
        private int attempts;
        private boolean scheduled;

        public RetryGate(LongSupplier clock, long intervalNanos, int maxAttempts) {
            this.clock = Objects.requireNonNull(clock, "clock");
            if (intervalNanos <= 0) throw new IllegalArgumentException("intervalNanos must be positive");
            if (maxAttempts < 0) throw new IllegalArgumentException("maxAttempts must be >= 0");
            this.intervalNanos = intervalNanos;
            this.maxAttempts = maxAttempts;
        }

        public synchronized void reset() {
            attempts = 0;
            scheduled = false;
        }

        public synchronized void cancel() {
            scheduled = false;
        }

        public synchronized boolean schedule() {
            if (scheduled || attempts >= maxAttempts) return false;
            scheduled = true;
            retryAt = clock.getAsLong() + intervalNanos;
            return true;
        }

        public synchronized long delayNanos() {
            if (!scheduled) return Long.MAX_VALUE;
            return Math.max(0, retryAt - clock.getAsLong());
        }

        public synchronized boolean tryAcquire() {
            if (!scheduled || attempts >= maxAttempts
                    || clock.getAsLong() - retryAt < 0) return false;
            scheduled = false;
            attempts++;
            return true;
        }
    }
}
