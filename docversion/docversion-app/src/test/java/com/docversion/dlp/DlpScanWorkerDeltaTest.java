package com.docversion.dlp;

import com.docversion.ai.DlpResultStore;
import com.docversion.ai.InspectionCoordinator;
import com.docversion.ai.ModuleSettings;
import com.docversion.diff.DiffService;
import com.docversion.diff.NoopDocumentTextExtractor;
import com.docversion.dlp.api.Finding;
import com.docversion.dlp.api.ScanRequest;
import com.docversion.dlp.api.ScanResult;
import com.docversion.dlp.api.ScanScope;
import com.docversion.dlp.api.ScanVerdict;
import com.docversion.dlp.api.SensitiveDataScanner;
import com.docversion.dlp.api.Severity;
import com.docversion.domain.FileContent;
import com.docversion.mapper.DlpScanMapper;
import com.docversion.mapper.FilesVersionMapper;
import com.docversion.mapper.VersionDiffMapper;
import com.docversion.storage.StorageService;
import com.docversion.text.VersionTextService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DlpScanWorkerDeltaTest {
    private static final String FILE = "file";
    private static final String VERSION = "version";

    private final DlpScanMapper scans = mock(DlpScanMapper.class);
    private final FilesVersionMapper versions = mock(FilesVersionMapper.class);
    private final StorageService storage = mock(StorageService.class);
    private final VersionTextService versionText = mock(VersionTextService.class);
    private final SensitiveDataScanner scanner = mock(SensitiveDataScanner.class);
    private final VersionDiffMapper diffs = mock(VersionDiffMapper.class);
    private final InspectionCoordinator coordinator = mock(InspectionCoordinator.class);
    private final DlpResultStore resultStore = mock(DlpResultStore.class);
    private final ModuleSettings modules = new ModuleSettings(true, false, true);
    private final DlpScanWorker worker = new DlpScanWorker(scans, versions, storage, versionText,
            scanner, diffs, coordinator, modules, resultStore);

    private void pendingDelta() {
        when(scans.selectPending(10)).thenReturn(List.of(Map.of(
                "id", 7L, "runGeneration", 0L, "attempts", 0,
                "fileId", FILE, "versionId", VERSION, "scope", "DELTA")));
        when(scans.claimGeneration(eq(7L), eq(0L), anyLong())).thenReturn(1);
    }

    @Test
    void hashOnlyChangeIsRecordedAsUndeterminedInsteadOfSafe() {
        pendingDelta();
        when(diffs.findCompletedByToVersion(VERSION)).thenReturn(Map.of(
                "diffMethod", "sha256", "hunksJson", "", "sourceTextComplete", 1));

        assertThat(worker.runOnce(10)).isEqualTo(1);

        ArgumentCaptor<ScanResult> result = ArgumentCaptor.forClass(ScanResult.class);
        ArgumentCaptor<Map> details = ArgumentCaptor.forClass(Map.class);
        verify(resultStore).save(eq(7L), eq(1L), result.capture(), details.capture());
        assertThat(result.getValue().verdict()).isEqualTo(ScanVerdict.UNDETERMINED);
        assertThat(details.getValue()).containsEntry("deltaInputPolicy", "OVERLAP_V1")
                .containsEntry("deltaInputComplete", false);
        verify(coordinator, never()).inspect(any(ScanRequest.class), anyBoolean());
    }

    @Test
    void deletionOnlyChangeScansNearbyOldValueAtDocumentCoordinates() {
        pendingDelta();
        String before = "머리1\n머리2\n머리3\n머리4\n머리5\n공개 연락처\n전화 010-1234-5678\n끝1\n끝2\n";
        String after = before.replace("공개 연락처\n", "");
        String diffText = new DiffService(new NoopDocumentTextExtractor(), 200_000, 7_000)
                .computeDiff(FileContent.ofText(before, "text/plain"),
                        FileContent.ofText(after, "text/plain")).unifiedDiff;
        when(diffs.findCompletedByToVersion(VERSION)).thenReturn(Map.of(
                "diffMethod", "myers", "hunksJson", diffText, "sourceTextComplete", 1));
        when(versions.selectStorageKey(VERSION)).thenReturn("stored");
        when(versions.selectMimetype(VERSION)).thenReturn("text/plain");
        when(storage.readFile("stored")).thenReturn(FileContent.ofText(after, "text/plain"));
        when(versionText.getOrExtract(eq(VERSION), any(FileContent.class))).thenReturn(after);
        when(versions.selectTextComplete(VERSION)).thenReturn(true);
        when(coordinator.inspect(any(ScanRequest.class), eq(true))).thenAnswer(call -> {
            ScanRequest request = call.getArgument(0);
            assertThat(request.scope()).isEqualTo(ScanScope.DELTA);
            int localOffset = request.text().indexOf("010-1234-5678");
            assertThat(localOffset).isGreaterThanOrEqualTo(0);
            Finding finding = new Finding("PHONE", Severity.MEDIUM, 100,
                    localOffset, "010-1234-5678".length(), "***", false);
            ScanResult primary = ScanResult.of(List.of(finding), 100, "RULE");
            Map<String, Object> rule = Map.of("status", "COMPLETED", "verdict", "SENSITIVE",
                    "score", 100, "threshold", 100, "findings", List.of(finding));
            return new InspectionCoordinator.Outcome(primary, Map.of(
                    "scope", "DELTA", "decisionSource", "RULE", "decisionPolicy", "RULE_SCORE_V18",
                    "rule", rule, "ai", Map.of("status", "NOT_USED", "findings", List.of())));
        });

        assertThat(worker.runOnce(10)).isEqualTo(1);

        ArgumentCaptor<ScanResult> result = ArgumentCaptor.forClass(ScanResult.class);
        ArgumentCaptor<Map> details = ArgumentCaptor.forClass(Map.class);
        verify(resultStore).save(eq(7L), eq(1L), result.capture(), details.capture());
        assertThat(result.getValue().verdict()).isEqualTo(ScanVerdict.SENSITIVE);
        assertThat(result.getValue().findings()).hasSize(1);
        assertThat(result.getValue().findings().get(0).offset()).isEqualTo(after.indexOf("010-1234-5678"));
        assertThat(details.getValue()).containsEntry("deltaInputPolicy", "OVERLAP_V1")
                .containsEntry("deltaContextLines", 3);
    }

    @Test
    void distantChangesAreNeverSubmittedAsOneArtificialText() {
        pendingDelta();
        StringBuilder oldText = new StringBuilder();
        StringBuilder newText = new StringBuilder();
        for (int line = 1; line <= 24; line++) {
            oldText.append("line-").append(line).append('\n');
            newText.append(line == 3 ? "piece-123" : line == 21 ? "piece-456" : "line-" + line)
                    .append('\n');
        }
        String after = newText.toString();
        String diffText = new DiffService(new NoopDocumentTextExtractor(), 200_000, 7_000)
                .computeDiff(FileContent.ofText(oldText.toString(), "text/plain"),
                        FileContent.ofText(after, "text/plain")).unifiedDiff;
        when(diffs.findCompletedByToVersion(VERSION)).thenReturn(Map.of(
                "diffMethod", "myers", "hunksJson", diffText, "sourceTextComplete", 1));
        when(versions.selectStorageKey(VERSION)).thenReturn("stored");
        when(versions.selectMimetype(VERSION)).thenReturn("text/plain");
        when(storage.readFile("stored")).thenReturn(FileContent.ofText(after, "text/plain"));
        when(versionText.getOrExtract(eq(VERSION), any(FileContent.class))).thenReturn(after);
        when(versions.selectTextComplete(VERSION)).thenReturn(true);
        when(coordinator.inspect(any(ScanRequest.class), eq(true))).thenAnswer(call -> {
            ScanResult primary = ScanResult.of(List.of(), 50, "RULE");
            return new InspectionCoordinator.Outcome(primary, Map.of(
                    "scope", "DELTA", "decisionSource", "RULE", "decisionPolicy", "RULE_SCORE_V18",
                    "rule", Map.of("status", "COMPLETED", "verdict", "NOT_SENSITIVE",
                            "score", 0, "threshold", 50, "findings", List.of()),
                    "ai", Map.of("status", "NOT_USED", "findings", List.of())));
        });

        assertThat(worker.runOnce(10)).isEqualTo(1);

        ArgumentCaptor<ScanRequest> requests = ArgumentCaptor.forClass(ScanRequest.class);
        verify(coordinator, org.mockito.Mockito.times(2)).inspect(requests.capture(), eq(true));
        assertThat(requests.getAllValues()).hasSize(2);
        assertThat(requests.getAllValues().get(0).text()).contains("piece-123").doesNotContain("piece-456");
        assertThat(requests.getAllValues().get(1).text()).contains("piece-456").doesNotContain("piece-123");
        ArgumentCaptor<ScanResult> result = ArgumentCaptor.forClass(ScanResult.class);
        verify(resultStore).save(eq(7L), eq(1L), result.capture(), any(Map.class));
        assertThat(result.getValue().verdict()).isEqualTo(ScanVerdict.NOT_SENSITIVE);
    }
}
