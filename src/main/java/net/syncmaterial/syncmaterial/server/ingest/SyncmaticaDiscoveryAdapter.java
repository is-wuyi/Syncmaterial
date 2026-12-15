package net.syncmaterial.syncmaterial.server.ingest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import net.fabricmc.loader.api.FabricLoader;
import net.syncmaterial.syncmaterial.SyncMaterial;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.LifecycleHook;
//? if >=26.2 {
import net.minecraft.resources.Identifier;
//?} else {
/*import net.minecraft.resources.ResourceLocation;
*///?}

public final class SyncmaticaDiscoveryAdapter implements LifecycleHook {
    private static final Duration REGISTRATION_LOG_INTERVAL = Duration.ofSeconds(30);
    private static final int MAX_METADATA_NAME_LENGTH = 256;

    @FunctionalInterface
    interface ContextSource {
        Object get() throws ReflectiveOperationException;
    }

    private ServerRuntime runtime;
    private Path expectedConfig;
    private Object context;
    private Object manager;
    private Path root;
    private Consumer<Object> consumer;
    private final ContextSource contextSource;
    private final RegistrationFailureReporter registrationFailures;
    private Object registrationCandidate;

    public SyncmaticaDiscoveryAdapter() {
        this(SyncmaticaDiscoveryAdapter::serverContext);
    }

    SyncmaticaDiscoveryAdapter(ContextSource contextSource) {
        this(contextSource, System::nanoTime, REGISTRATION_LOG_INTERVAL,
                (message, error) -> SyncMaterial.LOGGER.warn(message, error),
                (message, error) -> SyncMaterial.LOGGER.debug(message, error));
    }

    SyncmaticaDiscoveryAdapter(ContextSource contextSource, LongSupplier clock, Duration logInterval,
                               BiConsumer<String, Throwable> warningOutput,
                               BiConsumer<String, Throwable> debugOutput) {
        this.contextSource = Objects.requireNonNull(contextSource);
        this.registrationFailures = new RegistrationFailureReporter(
                clock, logInterval, warningOutput, debugOutput);
    }

    @Override
    public synchronized void attach(ServerRuntime runtime) {
        if (this.runtime != null) throw new IllegalStateException("Discovery hook is already attached");
        this.runtime = java.util.Objects.requireNonNull(runtime);
        this.expectedConfig = runtime.worldRoot().resolve("syncmatica").toAbsolutePath().normalize();
    }

    @Override
    public void tick() {
        register();
    }

    public synchronized void register() {
        if (runtime == null || !runtime.isOpen()) return;
        try {
            Object candidate = contextSource.get();
            if (candidate == context) return;
            if (candidate != registrationCandidate) {
                registrationCandidate = candidate;
                registrationFailures.reset();
            }
            detach();
            if (!isValidServerContext(candidate)) return;
            Class<?> contextType = candidate.getClass();
            Object target = contextType.getMethod("getSyncmaticManager").invoke(candidate);
            if (target == null) return;
            Path targetRoot = ((Path) contextType.getMethod("getLitematicFolder").invoke(candidate))
                    .toAbsolutePath().normalize();
            Consumer<Object> callback = placement -> accept(candidate, target, targetRoot, placement);
            target.getClass().getMethod("addServerPlacementConsumer", Consumer.class).invoke(target, callback);
            context = candidate;
            manager = target;
            root = targetRoot;
            consumer = callback;
            registrationFailures.reset();
            SyncMaterial.LOGGER.info("实验后端已接入所属世界的 Syncmatica 服务端发现事件");
        } catch (ReflectiveOperationException error) {
            detach();
            registrationFailures.debug("Syncmatica 服务端上下文尚未就绪，文件发现继续工作", error);
        } catch (RuntimeException error) {
            detach();
            registrationFailures.warn("接入 Syncmatica 服务端发现事件失败", error);
        }
    }

    private boolean isValidServerContext(Object candidate) throws ReflectiveOperationException {
        if (candidate == null) return false;
        Class<?> contextType = candidate.getClass();
        if (!Boolean.TRUE.equals(contextType.getMethod("isServer").invoke(candidate))) return false;
        Object config = contextType.getMethod("getConfigFolder").invoke(candidate);
        return config instanceof Path path
                && path.toAbsolutePath().normalize().equals(expectedConfig);
    }

    private synchronized void detach() {
        Object previousManager = manager;
        Consumer<Object> previousConsumer = consumer;
        context = null;
        manager = null;
        root = null;
        consumer = null;
        if (previousManager == null || previousConsumer == null) return;
        try {
            previousManager.getClass().getMethod("removeServerPlacementConsumer", Consumer.class)
                    .invoke(previousManager, previousConsumer);
        } catch (ReflectiveOperationException error) {
            SyncMaterial.LOGGER.warn("注销 Syncmatica 服务端发现监听失败", error);
        }
    }

    @Override
    public synchronized void close() {
        detach();
        runtime = null;
        expectedConfig = null;
        registrationCandidate = null;
        registrationFailures.reset();
    }

    private void accept(Object origin, Object originManager, Path originRoot, Object placement) {
        if (placement == null) return;
        // The old world's manager may still dispatch to an unregistered consumer.
        // Reject as early as possible so a replaced world never does file IO here.
        if (!matchesLiveSource(origin)) return;
        UUID id;
        try {
            id = placementId(placement);
        } catch (ReflectiveOperationException | RuntimeException error) {
            SyncMaterial.LOGGER.warn("读取 Syncmatica 原理图标识失败", error);
            return;
        }
        try {
            Object active = originManager.getClass().getMethod("getPlacement", UUID.class)
                    .invoke(originManager, id);
            if (active == null) {
                enqueueRemoval(origin, originManager, originRoot, id);
                return;
            }
            SchematicMetadata metadata = readMetadata(active, id, originRoot);
            if (metadata != null) enqueueIngest(origin, originManager, originRoot, metadata);
        } catch (ReflectiveOperationException | IOException | RuntimeException error) {
            SyncMaterial.LOGGER.warn("读取 Syncmatica 原理图元数据失败", error);
        }
    }

    private static UUID placementId(Object placement) throws ReflectiveOperationException {
        Object value = placement.getClass().getMethod("getId").invoke(placement);
        return value instanceof UUID id ? id : UUID.fromString(value.toString());
    }

    /**
     * Builds metadata from the manager's current placement, never from the
     * potentially stale event object. A late event must not overwrite a newer
     * hash, name or owner that is already active in the manager.
     */
    private SchematicMetadata readMetadata(Object active, UUID expectedId, Path originRoot)
            throws ReflectiveOperationException, IOException {
        Class<?> type = active.getClass();
        Object activeId = type.getMethod("getId").invoke(active);
        UUID id = activeId instanceof UUID value ? value : UUID.fromString(activeId.toString());
        if (!id.equals(expectedId)) {
            throw new IllegalArgumentException("Syncmatica placement id changed during dispatch");
        }
        Object hashValue = type.getMethod("getHash").invoke(active);
        if (hashValue == null) throw new IllegalArgumentException("Syncmatica placement has no hash");
        String hash = hashValue.toString();
        UUID.fromString(hash);
        Path path = originRoot.resolve(hash + ".litematic");
        if (!Files.isRegularFile(path)) return null;
        Path realFile = path.toRealPath();
        if (!realFile.startsWith(originRoot.toRealPath())) {
            throw new IllegalArgumentException("Schematic file is outside its root");
        }
        String name = hash + ".litematic";
        try {
            Object value = type.getMethod("getName").invoke(active);
            if (value != null) name = value.toString();
        } catch (ReflectiveOperationException ignored) {
            // Older Syncmatica versions display the uploaded file name.
        }
        Object owner = type.getMethod("getOwner").invoke(active);
        String ownerName = "unknown";
        if (owner != null) {
            Object value = owner.getClass().getMethod("getName").invoke(owner);
            if (value != null) ownerName = value.toString();
        }
        if (name.length() > MAX_METADATA_NAME_LENGTH || ownerName.length() > MAX_METADATA_NAME_LENGTH) {
            throw new IllegalArgumentException("Syncmatica placement name or owner exceeds 256 characters");
        }
        return new SchematicMetadata(id.toString(), name, realFile, hash, new PlayerIdentity(null, ownerName));
    }

    private void enqueueIngest(Object origin, Object originManager, Path originRoot,
                               SchematicMetadata metadata) {
        // Final gate and enqueue are one operation: close() cannot interleave
        // between the ownership check and the runtime accepting the intent.
        synchronized (this) {
            if (!owns(origin, originManager, originRoot) || !matchesLiveSource(origin)) return;
            ServerRuntime current = runtime;
            current.ingest(metadata).whenComplete((ignored, error) -> {
                if (error != null) {
                    SyncMaterial.LOGGER.warn("Syncmatica 发现的原理图导入失败: {}", metadata.id(), error);
                }
            });
        }
    }

    private void enqueueRemoval(Object origin, Object originManager, Path originRoot, UUID id) {
        synchronized (this) {
            if (!owns(origin, originManager, originRoot) || !matchesLiveSource(origin)) return;
            runtime.removeProject(id.toString());
        }
    }

    private boolean owns(Object origin, Object originManager, Path originRoot) {
        return runtime != null && runtime.isOpen()
                && context == origin && manager == originManager && root == originRoot;
    }

    private boolean matchesLiveSource(Object origin) {
        try {
            return contextSource.get() == origin;
        } catch (ReflectiveOperationException error) {
            SyncMaterial.LOGGER.debug("无法确认 Syncmatica 回调所属世界，忽略该事件", error);
            return false;
        }
    }

    private static Object serverContext() throws ReflectiveOperationException {
        if (!FabricLoader.getInstance().isModLoaded("syncmatica")) return null;
        Class<?> entrypoint = Class.forName("ch.endte.syncmatica.Syncmatica");
        Object key = entrypoint.getField("SERVER_CONTEXT").get(null);
        //? if >=26.2 {
        return entrypoint.getMethod("getContext", Identifier.class).invoke(null, key);
        //?} else {
        /*return entrypoint.getMethod("getContext", ResourceLocation.class).invoke(null, key);
        *///?}
    }

    /** Fixed-memory registration log gate with the discovery reporter's 30-second semantics. */
    private static final class RegistrationFailureReporter {
        private final LongSupplier clock;
        private final long intervalNanos;
        private final BiConsumer<String, Throwable> warningOutput;
        private final BiConsumer<String, Throwable> debugOutput;
        private boolean logged;
        private long lastLogNanos;

        private RegistrationFailureReporter(LongSupplier clock, Duration interval,
                                            BiConsumer<String, Throwable> warningOutput,
                                            BiConsumer<String, Throwable> debugOutput) {
            this.clock = Objects.requireNonNull(clock);
            Objects.requireNonNull(interval);
            if (interval.isNegative() || interval.isZero()) {
                throw new IllegalArgumentException("Registration log interval must be positive");
            }
            this.intervalNanos = interval.toNanos();
            this.warningOutput = Objects.requireNonNull(warningOutput);
            this.debugOutput = Objects.requireNonNull(debugOutput);
        }

        private synchronized void reset() {
            logged = false;
        }

        private void warn(String message, Throwable error) {
            if (shouldLog()) warningOutput.accept(message, error);
        }

        private void debug(String message, Throwable error) {
            if (shouldLog()) debugOutput.accept(message, error);
        }

        private synchronized boolean shouldLog() {
            long now = clock.getAsLong();
            long elapsed = now - lastLogNanos;
            if (logged && elapsed >= 0 && elapsed < intervalNanos) return false;
            logged = true;
            lastLogNanos = now;
            return true;
        }
    }
}
