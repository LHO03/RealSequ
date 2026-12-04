package com.docversion.ai;

import com.docversion.dlp.api.*;
import com.docversion.mapper.DlpScanMapper;
import com.docversion.mapper.InspectionRunMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Storage call/ownership tests; real transaction rollback is covered by database integration tests. */
class DlpResultStoreTest {
    private final DlpScanMapper scans = mock(DlpScanMapper.class);
    private final InspectionRunMapper runs = mock(InspectionRunMapper.class);
    private final ObjectMapper json = new ObjectMapper();
    private final DlpResultStore store = new DlpResultStore(scans, runs, json);

    private ScanResult result(List<Finding> findings) {
        return new ScanResult(findings.isEmpty() ? ScanVerdict.UNDETERMINED : ScanVerdict.SENSITIVE,
                0, 0, findings, "AI_PRIMARY", "AI decision");
    }

    @Test void staleGenerationOrNonprocessingStateCannotOverwriteNewerResult() {
        for (Map<String, Object> state : List.of(Map.<String, Object>of("status", "PROCESSING", "runGeneration", 8L),
                Map.<String, Object>of("status", "PENDING", "runGeneration", 7L),
                Map.<String, Object>of("status", "COMPLETED", "runGeneration", 7L))) {
            reset(scans, runs);
            when(scans.lockState(5L)).thenReturn(state);
            assertFalse(store.save(5L, 7L, result(List.of()), Map.of()));
            verify(scans).lockState(5L);
            verifyNoMoreInteractions(scans);
            verifyNoInteractions(runs);
        }
        reset(scans, runs);
        assertFalse(store.save(5L, 7L, result(List.of()), Map.of()));
        verify(scans).lockState(5L);
        verifyNoMoreInteractions(scans);
        verifyNoInteractions(runs);
    }

    @Test void acceptedGenerationPreservesConfidenceInDetailsAndZeroLegacyScore() throws Exception {
        when(scans.lockState(5L)).thenReturn(Map.of("status", "PROCESSING", "runGeneration", 7L));
        Finding finding = new Finding("PHONE", Severity.MEDIUM, 0, 4, 13, "*************", false);
        Map<String, Object> details = Map.of("contentId", "text:sha256:h", "textSha256", "h", "scope", "FULL",
                "decisionSource", "AI", "ai", Map.of("findings", List.of(Map.of("confidence", .91))));
        assertTrue(store.save(5L, 7L, result(List.of(finding)), details));
        @SuppressWarnings("unchecked") ArgumentCaptor<List<Map<String, Object>>> stored = ArgumentCaptor.forClass(List.class);
        verify(scans).insertFindings(eq(5L), stored.capture());
        assertEquals(0, stored.getValue().getFirst().get("score"));
        assertEquals(0, stored.getValue().getFirst().get("verified"));
        assertEquals(0, stored.getValue().getFirst().get("scored"));
        assertEquals("*************", stored.getValue().getFirst().get("maskedValue"));
        ArgumentCaptor<String> runId = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> savedJson = ArgumentCaptor.forClass(String.class);
        verify(runs).insert(runId.capture(), eq(5L), eq("text:sha256:h"), isNull(), eq("h"), eq("FULL"),
                eq("AI"), savedJson.capture(), anyLong());
        Map<String, Object> saved = json.readValue(savedJson.getValue(), new TypeReference<>() { });
        assertEquals("SENSITIVE", saved.get("verdict"));
        assertEquals(runId.getValue(), saved.get("runId"));
        assertEquals(details.get("ai"), saved.get("ai"));
        verify(scans).setEngineRun(5L, runId.getValue());
        verify(scans).markCompleted(eq(5L), eq("SENSITIVE"), eq(0), eq(0), eq("MEDIUM"), eq(1), eq("AI_PRIMARY"), eq("AI decision"), anyLong());
        InOrder order = inOrder(scans, runs);
        order.verify(scans).lockState(5L);
        order.verify(scans).deleteFindings(5L);
        order.verify(scans).insertFindings(eq(5L), anyList());
        order.verify(runs).insert(anyString(), eq(5L), anyString(), isNull(), anyString(), anyString(), anyString(), anyString(), anyLong());
        order.verify(scans).setEngineRun(eq(5L), anyString());
        order.verify(scans).markCompleted(eq(5L), anyString(), anyInt(), anyInt(), anyString(), anyInt(), anyString(), anyString(), anyLong());
        assertFalse(details.containsKey("runId"), "Saving must not mutate the caller's details");
    }

    @Test void findingInsertFailureDoesNotPublishACompletedResultOrRun() {
        when(scans.lockState(5L)).thenReturn(Map.of("status", "PROCESSING", "runGeneration", 7L));
        when(scans.insertFindings(anyLong(), anyList())).thenThrow(new IllegalStateException("database failure"));
        assertThrows(IllegalStateException.class, () -> store.save(5L, 7L,
                result(List.of(new Finding("PHONE", Severity.MEDIUM, 0, 0, 1, "*", false))), Map.of()));
        verify(scans, never()).markCompleted(anyLong(), anyString(), anyInt(), anyInt(), any(), anyInt(), anyString(), any(), anyLong());
        verify(scans, never()).setEngineRun(anyLong(), anyString());
        verifyNoInteractions(runs);
    }

    @Test void largeFindingListsAreInsertedInBoundedChunksBeforeCompletion() {
        when(scans.lockState(5L)).thenReturn(Map.of("status", "PROCESSING", "runGeneration", 7L));
        List<Finding> findings = new ArrayList<>();
        for (int i = 0; i < 2001; i++) findings.add(new Finding("EMAIL", Severity.MEDIUM, 0, i * 2, 1, "*", false));
        assertTrue(store.save(5L, 7L, result(findings), null));
        @SuppressWarnings("unchecked") ArgumentCaptor<List<Map<String, Object>>> chunks = ArgumentCaptor.forClass(List.class);
        verify(scans, times(3)).insertFindings(eq(5L), chunks.capture());
        assertEquals(List.of(1000, 1000, 1), chunks.getAllValues().stream().map(List::size).toList());
        assertEquals(2001, chunks.getAllValues().stream().mapToInt(List::size).sum());
        verify(scans).markCompleted(eq(5L), eq("SENSITIVE"), eq(0), eq(0), eq("MEDIUM"), eq(2001), eq("AI_PRIMARY"), eq("AI decision"), anyLong());
        verifyNoInteractions(runs);
    }
}
