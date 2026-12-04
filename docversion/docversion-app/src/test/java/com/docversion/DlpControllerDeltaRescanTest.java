package com.docversion;

import com.docversion.ai.ModuleSettings;
import com.docversion.dlp.DbRuleProvider;
import com.docversion.mapper.DlpScanMapper;
import com.docversion.mapper.FilesVersionMapper;
import com.docversion.mapper.InspectionRunMapper;
import com.docversion.mapper.VersionDiffMapper;
import com.docversion.service.DocumentAccessPolicy;
import com.docversion.web.DlpController;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.Principal;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/** Explicit DELTA rescan must refresh only diffs whose extraction coverage is incomplete. */
class DlpControllerDeltaRescanTest {
    private static final Principal OWNER = () -> "alice";
    private static final String FILE = "file-1";
    private static final String FROM = "version-1";
    private static final String TO = "version-2";

    private final DlpScanMapper scans = mock(DlpScanMapper.class);
    private final DocumentAccessPolicy access = mock(DocumentAccessPolicy.class);
    private final FilesVersionMapper versions = mock(FilesVersionMapper.class);
    private final VersionDiffMapper diffs = mock(VersionDiffMapper.class);
    private final DlpController controller = new DlpController(scans, access,
            mock(DbRuleProvider.class), versions, diffs, mock(InspectionRunMapper.class),
            new ObjectMapper(), new ModuleSettings(true, false, true));

    @BeforeEach
    void ownerAndVersion() {
        when(access.requireRead(FILE, "alice")).thenReturn("alice");
        when(versions.findVersionForContent(TO)).thenReturn(Map.of("fileId", FILE));
        when(scans.resetToPending(eq(TO), eq("DELTA"), anyLong())).thenReturn(1);
    }

    @Test
    void legacyNullCoverageRequeuesDiffAndInvalidatesBothUnknownCaches() {
        when(diffs.findCompletedByToVersion(TO)).thenReturn(diff(null));
        when(diffs.resetIncompleteCompletedToPending(eq(FILE), eq(FROM), eq(TO), anyLong()))
                .thenReturn(1);
        when(versions.invalidateIncompleteTextCoverageForRescan(FROM)).thenReturn(1);
        when(versions.invalidateIncompleteTextCoverageForRescan(TO)).thenReturn(1);

        Map<String, Object> response = controller.rescan(OWNER, FILE, TO, "DELTA");

        assertTrue((Boolean) response.get("textReset"));
        verify(diffs).resetIncompleteCompletedToPending(eq(FILE), eq(FROM), eq(TO), anyLong());
        verify(versions).invalidateIncompleteTextCoverageForRescan(FROM);
        verify(versions).invalidateIncompleteTextCoverageForRescan(TO);
        verify(scans).resetToPending(eq(TO), eq("DELTA"), anyLong());
    }

    @Test
    void knownPartialCoverageCanBeRetriedAfterExtractorRepair() {
        when(diffs.findCompletedByToVersion(TO)).thenReturn(diff(0));
        when(diffs.resetIncompleteCompletedToPending(eq(FILE), eq(FROM), eq(TO), anyLong()))
                .thenReturn(1);

        controller.rescan(OWNER, FILE, TO, "DELTA");

        verify(diffs).resetIncompleteCompletedToPending(eq(FILE), eq(FROM), eq(TO), anyLong());
        verify(versions).invalidateIncompleteTextCoverageForRescan(FROM);
        verify(versions).invalidateIncompleteTextCoverageForRescan(TO);
    }

    @Test
    void completeDiffIsLeftUntouched() {
        when(diffs.findCompletedByToVersion(TO)).thenReturn(diff(1));

        Map<String, Object> response = controller.rescan(OWNER, FILE, TO, "DELTA");

        assertEquals(false, response.get("textReset"));
        verify(diffs, never()).resetIncompleteCompletedToPending(anyString(), anyString(),
                anyString(), anyLong());
        verify(versions, never()).invalidateIncompleteTextCoverageForRescan(anyString());
        verify(scans).resetToPending(eq(TO), eq("DELTA"), anyLong());
    }

    private static Map<String, Object> diff(Integer coverage) {
        Map<String, Object> row = new HashMap<>();
        row.put("fileId", FILE);
        row.put("fromVersionId", FROM);
        row.put("toVersionId", TO);
        row.put("sourceTextComplete", coverage);
        return row;
    }
}
