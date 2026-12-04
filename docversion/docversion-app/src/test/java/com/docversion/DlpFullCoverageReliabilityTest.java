package com.docversion;

import com.docversion.dlp.DlpScanReconciler;
import com.docversion.dlp.DlpScanWorker;
import com.docversion.domain.FileContent;
import com.docversion.domain.VersionInfo;
import com.docversion.mapper.DocumentMapper;
import com.docversion.mapper.DlpScanMapper;
import com.docversion.service.DocumentVersionService;
import com.docversion.service.VersionOperationException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/** RD-SRS-5.1: a committed version must never be left without its FULL scan job. */
@SpringBootTest(properties = {
        "docversion.dlp.worker.initial-delay-ms=3600000",
        "docversion.diff.worker.initial-delay-ms=3600000",
        "docversion.modules.ai=false"
})
@Testcontainers
class DlpFullCoverageReliabilityTest {

    @Container
    static MariaDBContainer<?> mariadb = new MariaDBContainer<>("mariadb:10.11")
            .withDatabaseName("nextcloud")
            .withUsername("nextcloud")
            .withPassword("nextcloud");

    private static final Path STORAGE_DIR = createTempStorage();

    private static Path createTempStorage() {
        try {
            return Files.createTempDirectory("dlp-full-coverage-test-");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", mariadb::getJdbcUrl);
        registry.add("spring.datasource.username", mariadb::getUsername);
        registry.add("spring.datasource.password", mariadb::getPassword);
        registry.add("docversion.storage.base-path", () -> STORAGE_DIR.toString());
    }

    @Autowired DocumentVersionService documents;
    @Autowired DocumentMapper documentMapper;
    @Autowired DlpScanWorker worker;
    @Autowired DlpScanReconciler reconciler;
    @Autowired JdbcTemplate jdbc;
    @SpyBean DlpScanMapper scans;

    @Test
    void initialAndModifiedVersionsCommitWithTheirOwnFullPendingJobs() {
        VersionInfo first = create("normal");
        Map<String, Object> firstScan = scans.findByVersionAndScope(first.getVersionId(), "FULL");
        assertThat(firstScan).isNotNull();
        assertThat(firstScan.get("status")).isEqualTo("PENDING");
        assertThat(firstScan.get("fileId")).isEqualTo(first.getFileId());
        assertThat(((Number) firstScan.get("attempts")).intValue()).isZero();

        VersionInfo second = documents.onDocumentModified("alice", first.getFileId(),
                FileContent.ofText("synthetic revision two\n", "text/plain"));
        Map<String, Object> secondScan = scans.findByVersionAndScope(second.getVersionId(), "FULL");
        assertThat(secondScan).isNotNull();
        assertThat(secondScan.get("status")).isEqualTo("PENDING");
        assertThat(secondScan.get("fileId")).isEqualTo(first.getFileId());
        assertThat(((Number) secondScan.get("attempts")).intValue()).isZero();
        assertThat(secondScan.get("id")).isNotEqualTo(firstScan.get("id"));

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM files_versions WHERE file_id=?",
                Integer.class, first.getFileId())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM dlp_scans WHERE file_id=? AND scope='FULL'",
                Integer.class, first.getFileId())).isEqualTo(2);
    }

    @Test
    void requiredFullInsertFailureRollsBackInitialVersionAndDeletesStoredObject() {
        int documentsBefore = count("documents");
        int versionsBefore = count("files_versions");
        long filesBefore = storedFileCount(STORAGE_DIR);
        String path = "initial-failure-" + UUID.randomUUID() + ".txt";

        doThrow(new IllegalStateException("injected required FULL insert failure"))
                .when(scans).insertRequired(anyString(), anyString(), eq("FULL"), anyLong());

        assertThatThrownBy(() -> documents.createInitialVersion("alice", path,
                FileContent.ofText("synthetic only\n", "text/plain")))
                .isInstanceOf(VersionOperationException.class)
                .hasRootCauseMessage("injected required FULL insert failure");

        assertThat(count("documents")).isEqualTo(documentsBefore);
        assertThat(count("files_versions")).isEqualTo(versionsBefore);
        assertThat(documentMapper.findFileIdByOwnerAndPath("alice", "/alice/files/" + path)).isNull();
        assertThat(storedFileCount(STORAGE_DIR)).isEqualTo(filesBefore);
    }

    @Test
    void requiredFullInsertFailureRollsBackRevisionAndDeletesOnlyNewStoredObject() {
        VersionInfo first = create("revision-failure");
        long filesBefore = storedFileCount(STORAGE_DIR.resolve("objects").resolve(first.getFileId()));
        int scansBefore = jdbc.queryForObject("SELECT COUNT(*) FROM dlp_scans WHERE file_id=?",
                Integer.class, first.getFileId());

        doThrow(new IllegalStateException("injected required FULL insert failure"))
                .when(scans).insertRequired(anyString(), anyString(), eq("FULL"), anyLong());

        assertThatThrownBy(() -> documents.onDocumentModified("alice", first.getFileId(),
                FileContent.ofText("synthetic rejected revision\n", "text/plain")))
                .isInstanceOf(VersionOperationException.class)
                .hasRootCauseMessage("injected required FULL insert failure");

        assertThat(documentMapper.findCurrentVersionId(first.getFileId())).isEqualTo(first.getVersionId());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM files_versions WHERE file_id=?",
                Integer.class, first.getFileId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM dlp_scans WHERE file_id=?",
                Integer.class, first.getFileId())).isEqualTo(scansBefore);
        assertThat(storedFileCount(STORAGE_DIR.resolve("objects").resolve(first.getFileId())))
                .isEqualTo(filesBefore);
        assertThat(scans.findByVersionAndScope(first.getVersionId(), "FULL")).isNotNull();
    }

    @Test
    void reconciliationRestoresOnlyMissingFullAndLeavesExistingResultsAndDeltaUntouched() {
        VersionInfo completed = create("completed");
        VersionInfo failed = create("failed");
        VersionInfo missing = create("missing");
        long now = Instant.now().getEpochSecond();
        long completedId = scanId(completed.getVersionId(), "FULL");
        long failedId = scanId(failed.getVersionId(), "FULL");

        assertThat(scans.markCompleted(completedId, "SENSITIVE", 100, 70, "HIGH", 1,
                "RULE", "synthetic finding", now)).isEqualTo(1);
        assertThat(scans.markFailed(failedId, "synthetic extraction failure", now)).isEqualTo(1);
        assertThat(scans.insertPending(failed.getFileId(), failed.getVersionId(), "DELTA", now))
                .isEqualTo(1);
        long deltaId = scanId(failed.getVersionId(), "DELTA");
        assertThat(jdbc.update("DELETE FROM dlp_scans WHERE version_id=? AND scope='FULL'",
                missing.getVersionId())).isEqualTo(1);

        assertThat(reconciler.countMissingFull()).isEqualTo(1L);
        assertThat(reconciler.reconcileOnce(2)).isEqualTo(1);
        assertThat(reconciler.countMissingFull()).isZero();
        Map<String, Object> restored = scans.findByVersionAndScope(missing.getVersionId(), "FULL");
        assertThat(restored).isNotNull();
        assertThat(restored.get("status")).isEqualTo("PENDING");

        assertThat(reconciler.reconcileOnce(2)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM dlp_scans WHERE version_id=? AND scope='FULL'",
                Integer.class, missing.getVersionId())).isEqualTo(1);

        Map<String, Object> completedAfter = scans.findByVersionAndScope(completed.getVersionId(), "FULL");
        assertThat(((Number) completedAfter.get("id")).longValue()).isEqualTo(completedId);
        assertThat(completedAfter.get("status")).isEqualTo("COMPLETED");
        assertThat(completedAfter.get("verdict")).isEqualTo("SENSITIVE");
        assertThat(scans.findByVersionAndScope(failed.getVersionId(), "FULL").get("status"))
                .isEqualTo("FAILED");
        assertThat(scanId(failed.getVersionId(), "FULL")).isEqualTo(failedId);
        assertThat(scanId(failed.getVersionId(), "DELTA")).isEqualTo(deltaId);

        // A repaired job must be executable, not merely present in the queue.
        worker.runOnce(100);
        Map<String, Object> processed = scans.findByVersionAndScope(missing.getVersionId(), "FULL");
        assertThat(processed.get("status")).isEqualTo("COMPLETED");
        assertThat(processed.get("verdict"))
                .isIn("SENSITIVE", "NOT_SENSITIVE", "UNDETERMINED");
    }

    @Test
    void staleProcessingStopsAfterBoundedAttemptsWithoutRequeueLoop() {
        VersionInfo version = create("stale");
        long id = scanId(version.getVersionId(), "FULL");
        long now = Instant.now().getEpochSecond();

        for (int attempt = 1; attempt <= 3; attempt++) {
            assertThat(scans.claim(id, now)).isEqualTo(1);
            long claimedGeneration = ((Number) scans.findByVersionAndScope(
                    version.getVersionId(), "FULL").get("runGeneration")).longValue();
            jdbc.update("UPDATE dlp_scans SET updated_at=? WHERE id=?", now - 1000, id);
            assertThat(scans.requeueStale(now - 300, now, 3)).isEqualTo(1);

            // A timed-out worker holding the old generation cannot requeue the recovered job.
            assertThat(scans.requeueOwned(id, claimedGeneration, "late worker", now)).isZero();

            Map<String, Object> row = scans.findByVersionAndScope(version.getVersionId(), "FULL");
            assertThat(((Number) row.get("attempts")).intValue()).isEqualTo(attempt);
            assertThat(row.get("status")).isEqualTo(attempt < 3 ? "PENDING" : "FAILED");
        }

        assertThat(scans.requeueStale(now - 300, now, 3)).isZero();
        assertThat(scans.findByVersionAndScope(version.getVersionId(), "FULL").get("status"))
                .isEqualTo("FAILED");
    }

    private long scanId(String versionId, String scope) {
        return ((Number) scans.findByVersionAndScope(versionId, scope).get("id")).longValue();
    }

    private VersionInfo create(String name) {
        return documents.createInitialVersion("alice", name + "-" + UUID.randomUUID() + ".txt",
                FileContent.ofText("synthetic revision one\n", "text/plain"));
    }

    private int count(String table) {
        // Only fixed test-owned table names are passed to this helper.
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private long storedFileCount(Path path) {
        if (!Files.exists(path)) return 0;
        try (Stream<Path> files = Files.walk(path)) {
            return files.filter(Files::isRegularFile).count();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
