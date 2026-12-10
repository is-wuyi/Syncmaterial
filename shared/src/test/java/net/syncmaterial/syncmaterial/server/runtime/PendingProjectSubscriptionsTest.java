package net.syncmaterial.syncmaterial.server.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PendingProjectSubscriptionsTest {
    private final PendingProjectSubscriptions<String> pending = new PendingProjectSubscriptions<>();

    @Test
    void duplicateRefreshDoesNotConsumeSlotsAndNinthDistinctProjectIsRejected() {
        for (int index = 0; index < PendingProjectSubscriptions.MAX_WAITING_PER_CONNECTION; index++) {
            assertEquals(PendingProjectSubscriptions.Admission.NEW,
                    pending.await("player", "project-" + index, 0));
        }
        assertEquals(PendingProjectSubscriptions.Admission.REFRESHED,
                pending.await("player", "project-0", 1_000_000_000L));
        assertEquals(PendingProjectSubscriptions.Admission.LIMIT_REACHED,
                pending.await("player", "project-overflow", 1_000_000_000L));
        assertEquals(8, pending.pendingCount("player"));

        assertEquals(PendingProjectSubscriptions.Admission.NEW,
                pending.await("other", "other-project", 0));
        assertEquals(1, pending.pendingCount("other"));
    }

    @Test
    void refreshExtendsOnlyThatProjectAndExpiryReturnsExactlyTimedOutWaits() {
        pending.await("player", "first", 0);
        pending.await("player", "second", 0);
        assertEquals(PendingProjectSubscriptions.Admission.REFRESHED,
                pending.await("player", "second", 20_000_000_000L));

        assertTrue(pending.expire(29_999_999_999L).isEmpty());
        assertEquals(java.util.List.of(new PendingProjectSubscriptions.Expiry<>("player", "first")),
                pending.expire(30_000_000_000L));
        assertEquals(1, pending.pendingCount("player"));
        assertTrue(pending.expire(49_999_999_999L).isEmpty());
        assertEquals(java.util.List.of(new PendingProjectSubscriptions.Expiry<>("player", "second")),
                pending.expire(50_000_000_000L));
        assertEquals(0, pending.pendingCount());
    }

    @Test
    void expiredEntriesDoNotBlockANewQueryAndReadyCloseDisconnectAndDeleteAreIndependent() {
        for (int index = 0; index < 7; index++) {
            pending.await("player", "project-" + index, 0);
        }
        pending.await("player", "keep", 20_000_000_000L);
        assertEquals(PendingProjectSubscriptions.Admission.NEW,
                pending.await("player", "replacement", 31_000_000_000L));

        pending.ready("player", "replacement");
        assertEquals(1, pending.pendingCount("player"));
        pending.await("player", "close", 40_000_000_000L);
        pending.await("player", "disconnect", 40_000_000_000L);
        pending.await("other", "delete", 40_000_000_000L);
        pending.close("player", "close");
        assertEquals(2, pending.pendingCount("player"));
        pending.removeProject("delete");
        assertEquals(0, pending.pendingCount("other"));
        pending.disconnect("player");
        assertEquals(0, pending.pendingCount());
    }
}
