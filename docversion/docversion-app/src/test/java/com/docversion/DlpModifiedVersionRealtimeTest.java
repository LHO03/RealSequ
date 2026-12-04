package com.docversion;

import com.docversion.dlp.DlpScanWorker;
import com.docversion.domain.FileContent;
import com.docversion.domain.VersionInfo;
import com.docversion.mapper.DlpScanMapper;
import com.docversion.mapper.VersionDiffMapper;
import com.docversion.service.DocumentVersionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** RD-SRS-5.2: a changed version's FULL verdict must not wait for a completed diff. */
@SpringBootTest(properties = {
        "docversion.scheduling.enabled=false",
        "docversion.modules.ai=false",
        "docversion.modules.dlp=true"
})
@Testcontainers
class DlpModifiedVersionRealtimeTest {

    @Container
    static MariaDBContainer<?> mariadb = new MariaDBContainer<>("mariadb:10.11")
            .withDatabaseName("nextcloud")
            .withUsername("nextcloud")
            .withPassword("nextcloud");

    private static final Path STORAGE_DIR = createTempStorage();

    private static Path createTempStorage() {
        try {
            return Files.createTempDirectory("dlp-modified-version-test-");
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
    @Autowired DlpScanWorker worker;
    @Autowired DlpScanMapper scans;
    @Autowired VersionDiffMapper diffs;

    @Test
    void targetedFullTracksChangedContentWithoutWaitingForOlderJobsOrDiff() {
        VersionInfo first = documents.createInitialVersion("alice", "synthetic-" + UUID.randomUUID() + ".txt",
                FileContent.ofText("합성 일반 업무 메모\n", "text/plain"));
        assertThat(scan(first).get("status")).isEqualTo("PENDING");

        VersionInfo added = documents.onDocumentModified("alice", first.getFileId(),
                FileContent.ofText("합성 검사 번호\n주민등록번호: 900101-1000006\n", "text/plain"));
        assertThat(diffStatus(first, added)).isEqualTo("PENDING");
        assertThat(scan(added).get("status")).isEqualTo("PENDING");

        // An expedited revision scan must not consume the older pending FULL job or wait for diff.
        assertThat(worker.runPendingFullVersion(added.getVersionId())).isTrue();
        assertFullVerdict(added, "SENSITIVE");
        assertThat(scan(first).get("status")).isEqualTo("PENDING");
        assertThat(worker.runPendingFullVersion(added.getVersionId())).isFalse();
        assertThat(diffStatus(first, added)).isEqualTo("PENDING");

        // The ordinary poll remains able to recover an older pending job.
        assertThat(worker.runOnce(20)).isEqualTo(1);
        assertFullVerdict(first, "NOT_SENSITIVE");

        VersionInfo removed = documents.onDocumentModified("alice", first.getFileId(),
                FileContent.ofText("합성 일반 업무 메모로 수정\n", "text/plain"));
        assertThat(diffStatus(added, removed)).isEqualTo("PENDING");
        assertThat(worker.runPendingFullVersion(removed.getVersionId())).isTrue();
        assertFullVerdict(removed, "NOT_SENSITIVE");
        assertFullVerdict(added, "SENSITIVE");
        assertThat(worker.runPendingFullVersion(removed.getVersionId())).isFalse();
        assertThat(diffStatus(added, removed)).isEqualTo("PENDING");
    }

    private Map<String, Object> scan(VersionInfo version) {
        return scans.findByVersionAndScope(version.getVersionId(), "FULL");
    }

    private String diffStatus(VersionInfo from, VersionInfo to) {
        return String.valueOf(diffs.findByPair(from.getFileId(), from.getVersionId(),
                to.getVersionId()).get("status"));
    }

    private void assertFullVerdict(VersionInfo version, String verdict) {
        assertThat(scan(version)).containsEntry("status", "COMPLETED")
                .containsEntry("verdict", verdict);
    }
}
