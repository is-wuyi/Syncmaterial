package net.syncmaterial.syncmaterial.server.runtime;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class DiscoveryFailureReporterTest {
    private final AtomicLong clock = new AtomicLong();
    private final List<String> messages = new ArrayList<>();
    private final List<Throwable> errors = new ArrayList<>();
    private final DiscoveryFailureReporter reporter = new DiscoveryFailureReporter(
            clock::get, Duration.ofSeconds(30), (message, error) -> {
                messages.add(message);
                errors.add(error);
            });

    @Test
    void persistentFailuresAreLimitedIndependentlyWithAMonotonicClock() {
        Throwable ingestFailure = new IllegalStateException("ingest");
        Throwable documentFailure = new java.io.IOException("document");

        reporter.ingestFailed(ingestFailure);
        reporter.ingestFailed(new IllegalStateException("same retry"));
        assertEquals(1, messages.size());

        reporter.documentFailed(documentFailure);
        reporter.documentFailed(new java.io.IOException("same retry"));
        assertEquals(2, messages.size(), "one channel must not suppress the other");
        assertSame(ingestFailure, errors.get(0));
        assertSame(documentFailure, errors.get(1));

        clock.addAndGet(TimeUnit.SECONDS.toNanos(29));
        reporter.ingestFailed(ingestFailure);
        reporter.documentFailed(documentFailure);
        assertEquals(2, messages.size());

        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        reporter.ingestFailed(ingestFailure);
        reporter.documentFailed(documentFailure);
        assertEquals(4, messages.size(), "ongoing faults remain observable at the bounded interval");
    }

    @Test
    void recoveryRearmsOnlyTheRecoveredChannel() {
        reporter.ingestFailed(new IllegalStateException("first"));
        reporter.documentFailed(new java.io.IOException("first"));
        reporter.ingestRecovered();

        reporter.ingestFailed(new IllegalStateException("new episode"));
        reporter.documentFailed(new java.io.IOException("still active"));
        assertEquals(3, messages.size(), "a new ingest episode logs without re-arming document failures");

        reporter.documentRecovered();
        reporter.documentFailed(new java.io.IOException("new episode"));
        assertEquals(4, messages.size());
    }
}
