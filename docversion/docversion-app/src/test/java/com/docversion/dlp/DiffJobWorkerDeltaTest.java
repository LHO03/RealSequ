package com.docversion.dlp;

import com.docversion.ai.ModuleSettings;
import com.docversion.diff.DiffJobWorker;
import com.docversion.diff.DiffService;
import com.docversion.diff.NoopDocumentTextExtractor;
import com.docversion.domain.FileContent;
import com.docversion.mapper.DlpScanMapper;
import com.docversion.mapper.FilesVersionMapper;
import com.docversion.mapper.VersionDiffMapper;
import com.docversion.storage.StorageService;
import com.docversion.text.VersionTextService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DiffJobWorkerDeltaTest {
    @Test
    void deletionOnlyVersionChangeAlsoEnqueuesDelta() {
        VersionDiffMapper diffs = mock(VersionDiffMapper.class);
        FilesVersionMapper versions = mock(FilesVersionMapper.class);
        StorageService storage = mock(StorageService.class);
        VersionTextService versionText = mock(VersionTextService.class);
        DlpScanMapper scans = mock(DlpScanMapper.class);
        DiffService service = new DiffService(new NoopDocumentTextExtractor(), 200_000, 7_000);
        DiffJobWorker worker = new DiffJobWorker(diffs, versions, storage, service, versionText, scans);
        ReflectionTestUtils.setField(worker, "modules", new ModuleSettings(true, false, true));

        String before = "공개 전화번호\n010-1234-5678\n";
        String after = "010-1234-5678\n";
        when(diffs.selectPending(10)).thenReturn(List.of(Map.of(
                "id", 4L, "fileId", "file", "fromVersionId", "old",
                "toVersionId", "new", "attempts", 0)));
        when(diffs.claim(eq(4L), anyLong())).thenReturn(1);
        when(versions.selectStorageKey("old")).thenReturn("old-key");
        when(versions.selectStorageKey("new")).thenReturn("new-key");
        when(versions.selectMimetype("old")).thenReturn("text/plain");
        when(versions.selectMimetype("new")).thenReturn("text/plain");
        when(storage.readFile("old-key")).thenReturn(FileContent.ofText(before, "text/plain"));
        when(storage.readFile("new-key")).thenReturn(FileContent.ofText(after, "text/plain"));
        when(versionText.getOrExtract(eq("old"), any(FileContent.class))).thenReturn(before);
        when(versionText.getOrExtract(eq("new"), any(FileContent.class))).thenReturn(after);

        assertThat(worker.runOnce(10)).isEqualTo(1);
        verify(scans).insertPending(eq("file"), eq("new"), eq("DELTA"), anyLong());
    }
}
