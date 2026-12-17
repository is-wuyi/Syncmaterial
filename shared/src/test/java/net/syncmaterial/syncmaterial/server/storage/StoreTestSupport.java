package net.syncmaterial.syncmaterial.server.storage;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;

import static org.junit.jupiter.api.Assertions.assertThrows;

/** Shared real-store test helpers. Contains no tests and no production behavior. */
final class StoreTestSupport {
    private StoreTestSupport() {}

    static SchematicMetadata metadata(String id, String hash, PlayerIdentity owner) {
        return new SchematicMetadata(id, "Project " + id,
                Path.of("/schematics", id + ".litematic"), hash, owner);
    }

    static SchematicMetadata metadata(String id, String hash) {
        return metadata(id, hash, new PlayerIdentity(null, "Owner"));
    }

    static <T> T await(CompletableFuture<T> future) throws Exception {
        return await(future, 10, TimeUnit.SECONDS);
    }

    static <T> T await(CompletableFuture<T> future, long timeout, TimeUnit unit) throws Exception {
        return future.get(timeout, unit);
    }

    static Throwable failureOf(CompletableFuture<?> future) {
        return failureOf(future, 10, TimeUnit.SECONDS);
    }

    static Throwable failureOf(CompletableFuture<?> future, long timeout, TimeUnit unit) {
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> future.get(timeout, unit));
        return failure.getCause();
    }
}
