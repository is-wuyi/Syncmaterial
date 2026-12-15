package net.syncmaterial.syncmaterial.server;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import net.syncmaterial.syncmaterial.server.legacy.LegacySchematicIngest;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext;
import net.syncmaterial.syncmaterial.engine.LitematicaParser;

/**
 * 文件监听职责测试：只验证 owner 作用域、扫描意图与生命周期；数据库语义由
 * LegacySchematicIngestTest 用真实 JDBC 覆盖。不依赖静态缓存，不 sleep。
 */
public class SchematicFolderWatcherTest {

    @TempDir
    Path tempDir;

    private Path syncmaticaFolder;
    private Path syncmaticsFolder;
    private LegacyServerContext owner;
    private LegacySchematicIngest ingest;
    private AtomicBoolean current;
    private AtomicLong clock;
    private Map<String, String> names;
    private RecordingExecutor watchExecutor;
    private SchematicFolderWatcher watcher;

    @BeforeEach
    void setUp() throws Exception {
        Path worldRoot = Files.createDirectories(tempDir.resolve("world"));
        syncmaticaFolder = Files.createDirectories(worldRoot.resolve("syncmatica"));
        syncmaticsFolder = Files.createDirectories(tempDir.resolve("game").resolve("syncmatics"));
        current = new AtomicBoolean(true);
        clock = new AtomicLong();
        names = new ConcurrentHashMap<>();
        owner = mock(LegacyServerContext.class);
        when(owner.isCurrent()).thenAnswer(invocation -> current.get());
        when(owner.worldRoot()).thenReturn(worldRoot);
        when(owner.schematicsRoot()).thenReturn(syncmaticsFolder);
        when(owner.placementNames()).thenAnswer(invocation -> Map.copyOf(names));
        doAnswer(invocation -> {
            names.put(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(owner).setPlacementName(anyString(), anyString());
        doAnswer(invocation -> {
            names.remove(invocation.getArgument(0));
            return null;
        }).when(owner).forgetPlacementName(anyString());
        ingest = mock(LegacySchematicIngest.class);
        when(ingest.remove(anyString())).thenReturn(CompletableFuture.completedFuture(true));
        watchExecutor = new RecordingExecutor();
        watcher = new SchematicFolderWatcher(owner, watchExecutor, ingest, clock::get);
    }

    @AfterEach
    void tearDown() {
        if (watcher != null) watcher.stop();
    }

    // ========== 扫描与元数据 ==========

    @Test
    void scanOnce_submitsOwnerScopedMetadataAndFirstSeenFlag() throws Exception {
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");

        assertTrue(watcher.scanOnce());

        ArgumentCaptor<LegacySchematicIngest.Metadata> captor =
                ArgumentCaptor.forClass(LegacySchematicIngest.Metadata.class);
        verify(ingest, times(1)).submit(captor.capture(), any());
        LegacySchematicIngest.Metadata first = captor.getValue();
        assertEquals("s1", first.id());
        assertEquals("主城堡", first.name());
        assertEquals("hash1", first.hash());
        assertEquals("Player1", first.uploader());
        assertEquals(LegacySchematicIngest.Source.WATCHER, first.source());
        assertTrue(first.announceUnchanged(), "首次发现应带启动补扫信号");
        assertEquals(syncmaticsFolder.resolve("hash1.litematic").toAbsolutePath(), first.file());
        verify(owner, times(1)).setPlacementName("s1", "主城堡");
        assertEquals("主城堡", names.get("s1"));

        // 同一实例再次扫描：仍在途/已入库的相同意图复用，但不再要求启动补扫通知
        ArgumentCaptor<LegacySchematicIngest.Metadata> secondCaptor =
                ArgumentCaptor.forClass(LegacySchematicIngest.Metadata.class);
        assertTrue(watcher.scanOnce());
        verify(ingest, times(2)).submit(secondCaptor.capture(), any());
        assertFalse(secondCaptor.getAllValues().get(1).announceUnchanged());
        verify(owner, times(2)).setPlacementName("s1", "主城堡");
    }

    @Test
    void changedHash_sameProjectSubmitsNewIntent() throws Exception {
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "旧名字");
        watcher.scanOnce();

        writeLitematic("hash2");
        writePlacements("s1", "hash2", "新名字");
        watcher.scanOnce();

        ArgumentCaptor<LegacySchematicIngest.Metadata> captor =
                ArgumentCaptor.forClass(LegacySchematicIngest.Metadata.class);
        verify(ingest, times(2)).submit(captor.capture(), any());
        assertEquals("hash1", captor.getAllValues().get(0).hash());
        assertEquals("hash2", captor.getAllValues().get(1).hash());
        verify(owner).setPlacementName("s1", "新名字");
    }

    @Test
    void changedHashWithoutFile_invalidatesOldIntent() throws Exception {
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "旧名字");
        watcher.scanOnce();

        // 新 hash 已出现在 placements，但 litematic 文件尚未落盘：旧解析必须立即失效。
        writePlacements("s1", "hash2", "新名字");
        assertTrue(watcher.scanOnce());

        verify(ingest).invalidateStale("s1", "hash2");
        ArgumentCaptor<LegacySchematicIngest.Metadata> captor =
                ArgumentCaptor.forClass(LegacySchematicIngest.Metadata.class);
        verify(ingest, times(1)).submit(captor.capture(), any());
        assertEquals("hash1", captor.getValue().hash(), "文件缺失时不得提交新 hash 任务");
    }

    @Test
    void sameHashMissingFile_keepsOldIntentValid() throws Exception {
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");
        watcher.scanOnce();
        Files.delete(syncmaticsFolder.resolve("hash1.litematic"));

        assertTrue(watcher.scanOnce());
        verify(ingest, never()).invalidateStale(anyString(), anyString());
        verify(ingest, times(1)).submit(any(), any());
    }

    @Test
    void missingLitematic_doesNotSubmit() throws Exception {
        writePlacements("s1", "missing", "无文件");

        assertTrue(watcher.scanOnce());
        verify(ingest, never()).submit(any(), any());
    }

    @Test
    void missingLitematic_blocksDeletionAndRetriesWithoutFileEvent() throws Exception {
        LegacySchematicIngest.Job imported = mock(LegacySchematicIngest.Job.class);
        when(imported.completion()).thenReturn(CompletableFuture.completedFuture(null));
        when(ingest.submit(any(), any())).thenReturn(imported);
        writeLitematic("hash1");
        writeLitematic("hash2");
        writePlacementsDocument(placementEntry("s1", "hash1", "缺文件"),
                placementEntry("s2", "hash2", "另一个项目"));
        watcher.scanOnce();
        clearInvocations(ingest);
        Files.delete(syncmaticsFolder.resolve("hash1.litematic"));
        writePlacements("s1", "hash1", "缺文件");

        assertTrue(watcher.scanOnce());
        verify(ingest, never()).remove("s2");
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertTrue(watcher.retryFailedOperations());
        verify(ingest, never()).submit(any(), any());
        verify(ingest, never()).remove("s2");
    }

    @Test
    void unavailableSchematicsDirectory_blocksDeletionAndRetries() throws Exception {
        LegacySchematicIngest.Job imported = mock(LegacySchematicIngest.Job.class);
        when(imported.completion()).thenReturn(CompletableFuture.completedFuture(null));
        when(ingest.submit(any(), any())).thenReturn(imported);
        writeLitematic("hash1");
        writeLitematic("hash2");
        writePlacementsDocument(placementEntry("s1", "hash1", "目录失败"),
                placementEntry("s2", "hash2", "另一个项目"));
        watcher.scanOnce();
        clearInvocations(ingest);
        Files.delete(syncmaticsFolder.resolve("hash1.litematic"));
        Files.delete(syncmaticsFolder.resolve("hash2.litematic"));
        Files.delete(syncmaticsFolder);
        Files.writeString(syncmaticsFolder, "not a directory");
        writePlacements("s1", "hash1", "目录失败");

        assertTrue(watcher.scanOnce());
        verify(ingest, never()).remove("s2");
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertTrue(watcher.retryFailedOperations());
        verify(ingest, never()).remove("s2");
    }

    @Test
    void reappearingMissingPlacement_invalidatesPendingRemovalBeforeFileLookup() throws Exception {
        LegacySchematicIngest.Job imported = mock(LegacySchematicIngest.Job.class);
        when(imported.completion()).thenReturn(CompletableFuture.completedFuture(null));
        when(ingest.submit(any(), any())).thenReturn(imported);
        CompletableFuture<Boolean> removal = new CompletableFuture<>();
        when(ingest.remove("s1")).thenReturn(removal);
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");
        watcher.scanOnce();
        Files.writeString(syncmaticaFolder.resolve("placements.json"), "{\"placements\":[]}");
        watcher.scanOnce();
        Files.delete(syncmaticsFolder.resolve("hash1.litematic"));

        writePlacements("s1", "hash1", "主城堡");
        assertTrue(watcher.scanOnce());

        verify(ingest).invalidateStale("s1", "hash1");
        verify(ingest, times(1)).submit(any(), any());
    }

    @Test
    void reappearingAmbiguousPlacement_invalidatesPendingRemovalBeforeFileLookup() throws Exception {
        LegacySchematicIngest.Job imported = mock(LegacySchematicIngest.Job.class);
        when(imported.completion()).thenReturn(CompletableFuture.completedFuture(null));
        when(ingest.submit(any(), any())).thenReturn(imported);
        CompletableFuture<Boolean> removal = new CompletableFuture<>();
        when(ingest.remove("s1")).thenReturn(removal);
        writeLitematic("hash-one");
        writePlacements("s1", "hash", "主城堡");
        watcher.scanOnce();
        Files.writeString(syncmaticaFolder.resolve("placements.json"), "{\"placements\":[]}");
        watcher.scanOnce();
        writeLitematic("hash-two");

        writePlacements("s1", "hash", "主城堡");
        assertTrue(watcher.scanOnce());

        verify(ingest).invalidateStale("s1", "hash");
        verify(ingest, times(1)).submit(any(), any());
    }

    @Test
    void invalidJson_doesNotChangeKnownOrSubmit() throws Exception {
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");
        watcher.scanOnce();

        Files.writeString(syncmaticaFolder.resolve("placements.json"), "not valid json");
        assertFalse(watcher.scanOnce());
        verify(ingest, never()).remove(anyString());
    }

    @Test
    void oversizedPlacementsDocument_isUntrustedAndCannotDelete() throws Exception {
        stubSuccessfulImports();
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");
        watcher.scanOnce();
        clearInvocations(ingest);
        String padding = "x".repeat(8 * 1024 * 1024);
        Files.writeString(syncmaticaFolder.resolve("placements.json"),
                "{\"placements\":[],\"padding\":\"" + padding + "\"}");

        assertFalse(watcher.scanOnce());
        verify(ingest, never()).remove(anyString());
        verify(ingest, never()).submit(any(), any());
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertTrue(watcher.retryFailedOperations());
        writePlacements("s1", "hash1", "主城堡");
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertTrue(watcher.retryFailedOperations());
        verify(ingest).submit(any(), any());
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertFalse(watcher.retryFailedOperations());
    }

    @Test
    void excessivePlacementCount_isUntrustedAndCannotDelete() throws Exception {
        stubSuccessfulImports();
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");
        watcher.scanOnce();
        clearInvocations(ingest);
        String entry = placementEntry("s1", "hash1", "主城堡");
        StringBuilder json = new StringBuilder("{\"placements\":[");
        for (int index = 0; index <= 4096; index++) {
            if (index > 0) json.append(',');
            json.append(entry);
        }
        Files.writeString(syncmaticaFolder.resolve("placements.json"), json.append("]}"));

        assertFalse(watcher.scanOnce());
        verify(ingest, never()).remove(anyString());
        verify(ingest, never()).submit(any(), any());
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertTrue(watcher.retryFailedOperations());
        writePlacements("s1", "hash1", "主城堡");
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertTrue(watcher.retryFailedOperations());
        verify(ingest).submit(any(), any());
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertFalse(watcher.retryFailedOperations());
    }

    @Test
    void badJson_retriesAndOnlyCompleteDocumentClearsFailure() throws Exception {
        stubSuccessfulImports();
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");
        watcher.scanOnce();
        Files.writeString(syncmaticaFolder.resolve("placements.json"), "not valid json");
        assertFalse(watcher.scanOnce());

        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertTrue(watcher.retryFailedOperations());
        verify(ingest, times(1)).submit(any(), any());
        writePlacements("s1", "hash1", "主城堡");
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertTrue(watcher.retryFailedOperations());
        verify(ingest, times(2)).submit(any(), any());
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertFalse(watcher.retryFailedOperations());
    }

    @Test
    void exactlyEightMiBDocument_isAcceptedAsBoundedSnapshot() throws Exception {
        String prefix = "{\"placements\":[],\"padding\":\"";
        String suffix = "\"}";
        int limit = 8 * 1024 * 1024;
        String padding = "x".repeat(limit - prefix.length() - suffix.length());
        Files.writeString(syncmaticaFolder.resolve("placements.json"), prefix + padding + suffix);
        assertEquals(limit, Files.size(syncmaticaFolder.resolve("placements.json")));

        assertTrue(watcher.scanOnce());
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertFalse(watcher.retryFailedOperations());
    }

    @Test
    void excessiveOrUnsafeFields_areUntrustedAndCannotDelete() throws Exception {
        LegacySchematicIngest.Job imported = mock(LegacySchematicIngest.Job.class);
        when(imported.completion()).thenReturn(CompletableFuture.completedFuture(null));
        when(ingest.submit(any(), any())).thenReturn(imported);
        writeLitematic("hash1");
        writeLitematic("hash2");
        writePlacementsDocument(placementEntry("s1", "hash1", "主城堡"),
                placementEntry("s2", "hash2", "另一个项目"));
        watcher.scanOnce();
        List<String> invalidEntries = List.of(
                placementEntry("x".repeat(101), "hash1", "长 ID"),
                placementEntry("s1", "x".repeat(101), "长 hash"),
                placementEntry("s1", "../hash1", "路径穿越"),
                placementEntry("s1", "hash1", "x".repeat(257)),
                placementEntry("s1", "hash1", "长 owner").replace("Player1", "x".repeat(257)));

        for (String invalid : invalidEntries) {
            clearInvocations(ingest);
            writePlacementsDocument(invalid);
            assertTrue(watcher.scanOnce());
            verify(ingest, never()).submit(any(), any());
            verify(ingest, never()).remove(anyString());
        }
    }

    @Test
    void duplicateId_doesNotSelectWinnerOrDeleteAnotherKnownProject() throws Exception {
        stubSuccessfulImports();
        writeLitematic("hash1");
        writeLitematic("hash2");
        writePlacementsDocument(
                placementEntry("s1", "hash1", "主城堡"),
                placementEntry("s2", "hash2", "另一个项目"));
        assertTrue(watcher.scanOnce());
        clearInvocations(ingest);

        writeLitematic("hash3");
        writePlacementsDocument(
                placementEntry("s1", "hash3", "重复 ID 的第一个赢家"),
                placementEntry("s1", "hash3", "重复 ID 的第二个赢家"));
        assertTrue(watcher.scanOnce());

        verify(ingest, never()).submit(any(), any());
        verify(ingest, never()).remove("s2");
        assertEquals("主城堡", names.get("s1"));
        assertEquals("另一个项目", names.get("s2"));
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertTrue(watcher.retryFailedOperations());
        verify(ingest, never()).submit(any(), any());
        verify(ingest, never()).remove("s2");

        writePlacementsDocument(placementEntry("s1", "hash1", "主城堡"));
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertTrue(watcher.retryFailedOperations());
        verify(ingest).submit(any(), any());
        verify(ingest).remove("s2");
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertFalse(watcher.retryFailedOperations());
    }

    @Test
    void ambiguousPrefix_doesNotChooseWinnerOrDeleteAnotherKnownProject_exactHashWins() throws Exception {
        LegacySchematicIngest.Job imported = mock(LegacySchematicIngest.Job.class);
        when(imported.completion()).thenReturn(CompletableFuture.completedFuture(null));
        when(ingest.submit(any(), any())).thenReturn(imported);
        writeLitematic("hash-one");
        writeLitematic("gone");
        writePlacementsDocument(
                placementEntry("s1", "hash", "歧义项目"),
                placementEntry("s2", "gone", "另一个项目"));
        assertTrue(watcher.scanOnce());
        clearInvocations(ingest);

        writeLitematic("hash-two");
        writePlacementsDocument(placementEntry("s1", "hash", "歧义项目"));
        assertTrue(watcher.scanOnce());

        verify(ingest, never()).submit(any(), any());
        verify(ingest, never()).remove("s2");
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertTrue(watcher.retryFailedOperations());
        verify(ingest, never()).submit(any(), any());
        verify(ingest, never()).remove("s2");

        writeLitematic("hash");
        assertTrue(watcher.scanOnce());
        ArgumentCaptor<LegacySchematicIngest.Metadata> captor =
                ArgumentCaptor.forClass(LegacySchematicIngest.Metadata.class);
        verify(ingest).submit(captor.capture(), any());
        assertEquals(syncmaticsFolder.resolve("hash.litematic"), captor.getValue().file());
        verify(ingest).remove("s2");
    }

    @Test
    void ambiguousPrefix_preservesAnotherPersistedDatabaseProject() throws Exception {
        watcher.stop();
        SchematicDatabase database = new SchematicDatabase();
        LegacySchematicIngest realIngest = null;
        try {
            database.initialize(tempDir.resolve("watcher-ingest.db").toString());
            LitematicaParser parser = mock(LitematicaParser.class);
            when(parser.parseAsync(anyString())).thenReturn(CompletableFuture.completedFuture(List.of()));
            when(owner.database()).thenReturn(database);
            when(owner.parser()).thenReturn(parser);
            when(owner.epoch()).thenReturn(UUID.randomUUID());
            realIngest = new LegacySchematicIngest(owner);
            watcher = new SchematicFolderWatcher(owner, new RecordingExecutor(), realIngest, clock::get);

            writeLitematic("hash-one");
            writeLitematic("gone");
            writePlacementsDocument(
                    placementEntry("s1", "hash", "歧义项目"),
                    placementEntry("s2", "gone", "数据库中的另一个项目"));
            assertTrue(watcher.scanOnce());
            awaitPersisted(database, "s1", "s2");

            writeLitematic("hash-two");
            writePlacementsDocument(placementEntry("s1", "hash", "歧义项目"));
            assertTrue(watcher.scanOnce());

            assertTrue(realIngest.remove("read-fence").get(5, TimeUnit.SECONDS),
                    "串行删除读屏障必须完成，以排除迟到的错误删除");
            assertTrue(persisted(database, "s2"),
                    "歧义文档之外的持久项目不得被删除");
        } finally {
            watcher.stop();
            if (realIngest != null) {
                realIngest.close();
                assertTrue(realIngest.awaitTermination(5, TimeUnit.SECONDS));
            }
            database.close();
        }
    }

    // ========== 删除 ==========

    @Test
    void removedPlacement_requestsRemovalAndForgetsName() throws Exception {
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");
        watcher.scanOnce();

        Files.writeString(syncmaticaFolder.resolve("placements.json"), "{\"placements\": []}");
        assertTrue(watcher.scanOnce());

        verify(ingest).remove("s1");
        verify(owner).forgetPlacementName("s1");
        assertNull(names.get("s1"));
    }

    @Test
    void failedRemoval_isRetriedOnNextScan() throws Exception {
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");
        watcher.scanOnce();

        when(ingest.remove("s1"))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("db busy")))
                .thenReturn(CompletableFuture.completedFuture(true));
        Files.writeString(syncmaticaFolder.resolve("placements.json"), "{\"placements\": []}");

        // 第一次删除失败：保留重试意图，不认为已删除。
        assertTrue(watcher.scanOnce());
        verify(ingest, times(1)).remove("s1");

        // 下一次扫描重试成功后才从待删集合移除。
        assertTrue(watcher.scanOnce());
        verify(ingest, times(2)).remove("s1");
    }

    @Test
    void nonCommittedRemoval_keepsRetryIntent() throws Exception {
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");
        watcher.scanOnce();

        when(ingest.remove("s1"))
                .thenReturn(CompletableFuture.completedFuture(false))
                .thenReturn(CompletableFuture.completedFuture(true));
        Files.writeString(syncmaticaFolder.resolve("placements.json"), "{\"placements\": []}");

        assertTrue(watcher.scanOnce());
        verify(ingest, times(1)).remove("s1");

        // false 表示删除未获确认，必须保留下次扫描重试。
        assertTrue(watcher.scanOnce());
        verify(ingest, times(2)).remove("s1");
    }

    @Test
    void failedRemoval_retriesOnClockWithoutFileEventsAndStopsAtBound() throws Exception {
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");
        watcher.scanOnce();
        when(ingest.remove("s1"))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("db busy")));
        Files.writeString(syncmaticaFolder.resolve("placements.json"), "{\"placements\": []}");
        assertTrue(watcher.scanOnce());
        verify(ingest, times(1)).remove("s1");

        assertFalse(watcher.retryFailedOperations());
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS - 1);
        assertFalse(watcher.retryFailedOperations());
        verify(ingest, times(1)).remove("s1");

        for (int attempt = 1; attempt <= SchematicFolderWatcher.MAX_AUTOMATIC_RETRIES; attempt++) {
            clock.incrementAndGet();
            assertTrue(watcher.retryFailedOperations());
            verify(ingest, times(attempt + 1)).remove("s1");
            clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS - 1);
        }
        clock.incrementAndGet();
        assertFalse(watcher.retryFailedOperations(), "稳定文件达到重试上限后不得盲循环");
        verify(ingest, times(SchematicFolderWatcher.MAX_AUTOMATIC_RETRIES + 1)).remove("s1");
    }

    @Test
    void failedParse_retriesOnClockWithoutFileEventsAndRecovers() throws Exception {
        LegacySchematicIngest.Job failed = mock(LegacySchematicIngest.Job.class);
        when(failed.completion()).thenReturn(CompletableFuture.failedFuture(new RuntimeException("broken")));
        LegacySchematicIngest.Job recovered = mock(LegacySchematicIngest.Job.class);
        when(recovered.completion()).thenReturn(CompletableFuture.completedFuture(null));
        when(ingest.submit(any(), any())).thenReturn(failed, recovered);
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");
        assertTrue(watcher.scanOnce());
        verify(ingest, times(1)).submit(any(), any());

        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS - 1);
        assertFalse(watcher.retryFailedOperations());
        clock.incrementAndGet();
        assertTrue(watcher.retryFailedOperations());
        verify(ingest, times(2)).submit(any(), any());

        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertFalse(watcher.retryFailedOperations(), "成功恢复后不得继续重试");
        verify(ingest, times(2)).submit(any(), any());
    }

    @Test
    void supersededRemoval_completionCannotConsumeLatestRetryIntent() throws Exception {
        LegacySchematicIngest.Job imported = mock(LegacySchematicIngest.Job.class);
        when(imported.completion()).thenReturn(CompletableFuture.completedFuture(null));
        when(ingest.submit(any(), any())).thenReturn(imported);
        CompletableFuture<Boolean> firstRemoval = new CompletableFuture<>();
        CompletableFuture<Boolean> secondRemoval = new CompletableFuture<>();
        when(ingest.remove("s1"))
                .thenReturn(firstRemoval)
                .thenReturn(secondRemoval)
                .thenReturn(CompletableFuture.completedFuture(true));
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");
        watcher.scanOnce();

        Files.writeString(syncmaticaFolder.resolve("placements.json"), "{\"placements\": []}");
        watcher.scanOnce();
        writePlacements("s1", "hash1", "主城堡");
        watcher.scanOnce();
        Files.writeString(syncmaticaFolder.resolve("placements.json"), "{\"placements\": []}");
        watcher.scanOnce();
        verify(ingest, times(2)).remove("s1");

        firstRemoval.completeExceptionally(new RuntimeException("stale failure"));
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertFalse(watcher.retryFailedOperations(),
                "旧删除的迟到失败不得在新删除仍在途时安排重试");
        verify(ingest, times(2)).remove("s1");

        secondRemoval.completeExceptionally(new RuntimeException("latest failure"));
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertTrue(watcher.retryFailedOperations());
        verify(ingest, times(3)).remove("s1");
    }

    @Test
    void supersededParse_failureCannotRearmRetryAfterReplacement() throws Exception {
        LegacySchematicIngest.Job oldJob = mock(LegacySchematicIngest.Job.class);
        CompletableFuture<Void> oldCompletion = new CompletableFuture<>();
        when(oldJob.completion()).thenReturn(oldCompletion);
        LegacySchematicIngest.Job newJob = mock(LegacySchematicIngest.Job.class);
        when(newJob.completion()).thenReturn(CompletableFuture.completedFuture(null));
        when(ingest.submit(any(), any())).thenReturn(oldJob, newJob);
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "旧文件");
        watcher.scanOnce();

        writeLitematic("hash2");
        writePlacements("s1", "hash2", "新文件");
        watcher.scanOnce();
        oldCompletion.completeExceptionally(new RuntimeException("stale parse failure"));

        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertFalse(watcher.retryFailedOperations());
        verify(ingest, times(2)).submit(any(), any());
    }

    @Test
    void missingPlacementsFile_doesNotRemoveKnownProjects() throws Exception {
        stubSuccessfulImports();
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");
        watcher.scanOnce();
        Files.delete(syncmaticaFolder.resolve("placements.json"));

        assertFalse(watcher.scanOnce());
        verify(ingest, never()).remove(anyString());
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertTrue(watcher.retryFailedOperations());
        verify(ingest, times(1)).submit(any(), any());
        writePlacements("s1", "hash1", "主城堡");
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertTrue(watcher.retryFailedOperations());
        verify(ingest, times(2)).submit(any(), any());
        clock.addAndGet(SchematicFolderWatcher.RETRY_INTERVAL_NANOS);
        assertFalse(watcher.retryFailedOperations());
    }

    // ========== WatchKey 消费 ==========

    @Test
    @SuppressWarnings("unchecked")
    void consumeEvents_drainsEventsResetsAndRetainsOverflow() {
        WatchKey key = mock(WatchKey.class);
        WatchEvent<?> overflow = mock(WatchEvent.class);
        WatchEvent<?> modify = mock(WatchEvent.class);
        doReturn(StandardWatchEventKinds.OVERFLOW).when(overflow).kind();
        doReturn(StandardWatchEventKinds.ENTRY_MODIFY).when(modify).kind();
        doReturn(Path.of("placements.json")).when(modify).context();
        when(key.pollEvents()).thenReturn(List.of(overflow, modify));
        when(key.reset()).thenReturn(true);

        SchematicFolderWatcher.EventResult result = SchematicFolderWatcher.consumeEvents(key);
        assertTrue(result.valid());
        assertTrue(result.needsScan());
        verify(key).reset();
    }

    @Test
    void consumeEvents_invalidKeyReturnsNull() {
        WatchKey key = mock(WatchKey.class);
        when(key.pollEvents()).thenReturn(List.of());
        when(key.reset()).thenReturn(false);

        assertFalse(SchematicFolderWatcher.consumeEvents(key).valid());
    }

    // ========== 生命周期 ==========

    @Test
    void stop_releasesTrackedJobsAndIsIdempotent() throws Exception {
        LegacySchematicIngest.Job job = mock(LegacySchematicIngest.Job.class);
        when(job.completion()).thenReturn(new CompletableFuture<>());
        when(ingest.submit(any(), any())).thenReturn(job);
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");
        watcher.scanOnce();

        watcher.stop();
        watcher.stop();

        verify(job, times(1)).release(watcher);
        verify(job, never()).cancel();
        assertTrue(watcher.isClosed());
        assertTrue(watchExecutor.shutdown);
    }

    @Test
    void start_isIdempotentAndStopDoesNotWait() throws Exception {
        writePlacements("s1", "missing", "无文件");

        watcher.start();
        watcher.start();

        assertEquals(1, watchExecutor.tasks.size(), "重复 start 不应重复提交 watch 循环");

        watcher.stop();
        assertTrue(watcher.initialScanCompleted().isDone(), "关闭必须释放初始扫描等待者");
        assertTrue(watcher.awaitTermination(1, TimeUnit.SECONDS));
        watcher.start();
        assertTrue(watcher.isClosed());
        assertEquals(1, watchExecutor.tasks.size(), "stop 后不得再次启动");
    }

    @Test
    void start_defersInitialScanToBackgroundExecutor() throws Exception {
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");

        watcher.start();

        verify(ingest, never()).submit(any(), any());
        verify(owner, never()).setPlacementName(anyString(), anyString());
        assertFalse(watcher.initialScanCompleted().isDone(), "初始扫描尚未在后台执行");
    }

    @Test
    void backgroundStartPerformsActualInitialScanAndStopTerminates() throws Exception {
        watcher.stop();
        ExecutorService realExecutor = Executors.newSingleThreadExecutor();
        watcher = new SchematicFolderWatcher(owner, realExecutor, ingest);
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");

        watcher.start();
        watcher.initialScanCompleted().get(5, TimeUnit.SECONDS);

        verify(ingest).submit(any(LegacySchematicIngest.Metadata.class), eq(watcher));
        watcher.stop();
        assertTrue(watcher.awaitTermination(5, TimeUnit.SECONDS), "关闭应在有界时间内终止后台 watch 线程");
    }

    @Test
    void closedWatcher_doesNotScanOrSubmit() throws Exception {
        watcher.stop();
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");

        assertFalse(watcher.scanOnce());
        verify(ingest, never()).submit(any(), any());
    }

    @Test
    void oldContext_scanRejected() throws Exception {
        current.set(false);
        writeLitematic("hash1");
        writePlacements("s1", "hash1", "主城堡");

        assertFalse(watcher.scanOnce());
        verify(ingest, never()).submit(any(), any());
        verify(owner, never()).setPlacementName(anyString(), anyString());
    }

    // ========== 辅助 ==========

    private void writeLitematic(String hash) throws Exception {
        Files.writeString(syncmaticsFolder.resolve(hash + ".litematic"), "dummy");
    }

    private void writePlacements(String id, String hash, String displayName) throws Exception {
        writePlacementsDocument(placementEntry(id, hash, displayName));
    }

    private void writePlacementsDocument(String... entries) throws Exception {
        Files.writeString(syncmaticaFolder.resolve("placements.json"),
                "{\"placements\":[" + String.join(",", entries) + "]}");
    }

    private static String placementEntry(String id, String hash, String displayName) {
        return "{\"id\":\"" + id + "\",\"hash\":\"" + hash
                + "\",\"display_name\":\"" + displayName + "\",\"file_name\":\"" + hash
                + ".litematic\",\"owner\":{\"name\":\"Player1\"}}";
    }

    private void stubSuccessfulImports() {
        LegacySchematicIngest.Job imported = mock(LegacySchematicIngest.Job.class);
        when(imported.completion()).thenReturn(CompletableFuture.completedFuture(null));
        when(ingest.submit(any(), any())).thenReturn(imported);
    }

    private static void awaitPersisted(SchematicDatabase database, String... ids) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            boolean allPresent = true;
            for (String id : ids) allPresent &= persisted(database, id);
            if (allPresent) return;
            Thread.onSpinWait();
        }
        fail("真实 SQLite 项目未在有界时间内入库: " + String.join(",", ids));
    }

    private static boolean persisted(SchematicDatabase database, String id) throws Exception {
        try (var rows = database.executeQuery("SELECT 1 FROM schematics WHERE id = ?", id)) {
            return rows.next();
        }
    }

    /** 不实际运行 watch 循环的测试执行器，避免测试依赖真实文件事件。 */
    private static final class RecordingExecutor extends AbstractExecutorService {
        private final List<Runnable> tasks = new ArrayList<>();
        private volatile boolean shutdown;

        @Override
        public void execute(Runnable command) {
            if (shutdown) throw new java.util.concurrent.RejectedExecutionException();
            tasks.add(command);
        }

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return new ArrayList<>(tasks);
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return shutdown;
        }
    }
}
