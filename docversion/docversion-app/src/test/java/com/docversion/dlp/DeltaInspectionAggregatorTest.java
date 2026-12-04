package com.docversion.dlp;

import com.docversion.ai.InspectionCoordinator;
import com.docversion.ai.api.AiCoverage;
import com.docversion.ai.api.AiModelInfo;
import com.docversion.dlp.api.Finding;
import com.docversion.dlp.api.ScanResult;
import com.docversion.dlp.api.ScanVerdict;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeltaInspectionAggregatorTest {
    private static final AiModelInfo MODEL = new AiModelInfo("example/model", "rev", "a".repeat(64), 0.7, "tok");

    private static Finding finding(int offset, int length) {
        return new Finding("PHONE", com.docversion.dlp.api.Severity.MEDIUM,
                30, offset, length, "***", false);
    }

    private static InspectionCoordinator.Outcome outcome(ScanVerdict verdict, int score, int threshold,
                                                          String windowText, List<Finding> findings,
                                                          List<Map<String, Object>> aiFindings,
                                                          List<Map<String, Object>> evidence) {
        ScanResult primary = new ScanResult(verdict, score, threshold, findings, "AI_PRIMARY", null);
        int points = windowText.codePointCount(0, windowText.length());
        Map<String, Object> ai = new LinkedHashMap<>();
        ai.put("status", "COMPLETED");
        ai.put("model", MODEL);
        ai.put("coverage", new AiCoverage(true, points, points, 1));
        ai.put("coordinateSystem", "UNICODE_CODE_POINT");
        ai.put("findings", aiFindings);
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("status", "COMPLETED");
        rule.put("verdict", verdict.name());
        rule.put("score", score);
        rule.put("threshold", threshold);
        rule.put("findings", findings);
        Map<String, Object> shadow = new LinkedHashMap<>();
        shadow.put("policyVersion", "DLP_5X_V16");
        shadow.put("verdict", verdict.name());
        shadow.put("coverage", "COMPLETE");
        shadow.put("evidenceTotal", evidence.size());
        shadow.put("evidenceTruncated", false);
        shadow.put("evidence", evidence);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("modules", Map.of("ai", true, "dlp", true));
        details.put("decisionSource", "AI_PRIMARY");
        details.put("decisionPolicy", "AI_ANY_ENTITY_V1");
        details.put("policyMode", "SHADOW");
        details.put("ai", ai);
        details.put("rule", rule);
        details.put("shadowPolicy", shadow);
        return new InspectionCoordinator.Outcome(primary, details);
    }

    private static Map<String, Object> aiFinding(int start, int end) {
        return Map.of("type", "PHONE", "start", start, "end", end,
                "confidence", 0.9, "masked", "***");
    }

    private static Map<String, Object> evidence(int start, int end) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("type", "PHONE");
        row.put("start", start);
        row.put("end", end);
        row.put("maskedValue", "***");
        row.put("subjectId", "subject-1");
        return row;
    }

    @SuppressWarnings("unchecked")
    @Test void independentWindowsMapFindingsToTheNewDocumentsCoordinates() {
        String text = "😀A\nxx\n😀B";
        DeltaWindows.Window first = new DeltaWindows.Window(1, 1, 0, 4, 0, 3, "😀A\n");
        DeltaWindows.Window last = new DeltaWindows.Window(3, 3, 7, 10, 6, 8, "😀B");
        var safe = outcome(ScanVerdict.NOT_SENSITIVE, 0, 100, first.text(),
                List.of(), List.of(), List.of());
        var sensitive = outcome(ScanVerdict.SENSITIVE, 30, 100, last.text(),
                List.of(finding(2, 1)), List.of(aiFinding(1, 2)), List.of(evidence(1, 2)));

        var combined = DeltaInspectionAggregator.combine(text, 3, 2,
                List.of(new DeltaInspectionAggregator.Item(first, safe),
                        new DeltaInspectionAggregator.Item(last, sensitive)), null);

        assertThat(combined.result().verdict()).isEqualTo(ScanVerdict.SENSITIVE);
        assertThat(combined.result().findings()).singleElement().satisfies(f ->
                assertThat(f.offset()).isEqualTo(9)); // UTF-16: emoji occupies two code units
        assertThat(combined.details()).containsEntry("deltaInputPolicy", "OVERLAP_V1")
                .containsEntry("deltaContextLines", 3)
                .containsEntry("deltaExpectedWindows", 2)
                .containsEntry("deltaInspectedWindows", 2)
                .containsEntry("deltaComplete", true);
        Map<String, Object> ai = (Map<String, Object>) combined.details().get("ai");
        assertThat((List<Map<String, Object>>) ai.get("findings")).singleElement().satisfies(f -> {
            assertThat(f).containsEntry("start", 7).containsEntry("end", 8);
        });
        Map<String, Object> rule = (Map<String, Object>) combined.details().get("rule");
        assertThat((List<Finding>) rule.get("findings")).singleElement().satisfies(f ->
                assertThat(f.offset()).isEqualTo(9));
        Map<String, Object> shadow = (Map<String, Object>) combined.details().get("shadowPolicy");
        assertThat((List<Map<String, Object>>) shadow.get("evidence")).singleElement().satisfies(f -> {
            assertThat(f).containsEntry("start", 7).containsEntry("end", 8)
                    .containsEntry("subjectId", "window-2-subject-1");
        });
        assertThat(combined.details().toString()).doesNotContain("😀A", "😀B", "xx");
    }

    @Test void missingWindowFailsClosedUnlessAnotherWindowAlreadyProvesSensitivity() {
        String text = "one\ntwo\n";
        DeltaWindows.Window first = new DeltaWindows.Window(1, 1, 0, 4, 0, 4, "one\n");
        var review = outcome(ScanVerdict.REVIEW_REQUIRED, 40, 100, first.text(),
                List.of(), List.of(), List.of());
        var incomplete = DeltaInspectionAggregator.combine(text, 3, 2,
                List.of(new DeltaInspectionAggregator.Item(first, review)), "시간 한도를 넘었습니다");
        assertThat(incomplete.result().verdict()).isEqualTo(ScanVerdict.UNDETERMINED);
        assertThat(incomplete.details()).containsEntry("deltaComplete", false);

        var sensitive = outcome(ScanVerdict.SENSITIVE, 110, 100, first.text(),
                List.of(), List.of(), List.of());
        var proven = DeltaInspectionAggregator.combine(text, 3, 2,
                List.of(new DeltaInspectionAggregator.Item(first, sensitive)), "시간 한도를 넘었습니다");
        assertThat(proven.result().verdict()).isEqualTo(ScanVerdict.SENSITIVE);
        assertThat(proven.details()).containsEntry("deltaComplete", false);
    }

    @SuppressWarnings("unchecked")
    @Test void independentScoresUseTheMaximumInsteadOfAddingDistantEvidence() {
        String text = "aaa\nbbb\nccc\n";
        DeltaWindows.Window first = new DeltaWindows.Window(1, 1, 0, 4, 0, 4, "aaa\n");
        DeltaWindows.Window last = new DeltaWindows.Window(3, 3, 8, 12, 8, 12, "ccc\n");
        var left = outcome(ScanVerdict.NOT_SENSITIVE, 60, 100, first.text(),
                List.of(), List.of(), List.of());
        var right = outcome(ScanVerdict.NOT_SENSITIVE, 70, 100, last.text(),
                List.of(), List.of(), List.of());
        var combined = DeltaInspectionAggregator.combine(text, 3, 2,
                List.of(new DeltaInspectionAggregator.Item(first, left),
                        new DeltaInspectionAggregator.Item(last, right)), null);
        assertThat(combined.result().verdict()).isEqualTo(ScanVerdict.NOT_SENSITIVE);
        assertThat(combined.result().totalScore()).isEqualTo(70);
        assertThat((Map<String, Object>) combined.details().get("rule")).containsEntry("score", 70);
    }

    @Test void rejectsInvalidWindowOffsetsBeforePublishingDocumentCoordinates() {
        String text = "😀A\n";
        DeltaWindows.Window wrongCodePointStart = new DeltaWindows.Window(1, 1, 0, 4, 1, 3, text);
        var safe = outcome(ScanVerdict.NOT_SENSITIVE, 0, 100, wrongCodePointStart.text(),
                List.of(), List.of(), List.of());
        assertThatThrownBy(() -> DeltaInspectionAggregator.combine(text, 3, 1,
                List.of(new DeltaInspectionAggregator.Item(wrongCodePointStart, safe)), null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @SuppressWarnings("unchecked")
    @Test void changingModelBetweenWindowsCannotProduceANonSensitiveVerdict() {
        String text = "one\ntwo\n";
        DeltaWindows.Window first = new DeltaWindows.Window(1, 1, 0, 4, 0, 4, "one\n");
        DeltaWindows.Window second = new DeltaWindows.Window(2, 2, 4, 8, 4, 8, "two\n");
        var firstOutcome = outcome(ScanVerdict.NOT_SENSITIVE, 0, 100, first.text(),
                List.of(), List.of(), List.of());
        var secondOutcome = outcome(ScanVerdict.NOT_SENSITIVE, 0, 100, second.text(),
                List.of(), List.of(), List.of());
        Map<String, Object> changedDetails = new LinkedHashMap<>(secondOutcome.details());
        Map<String, Object> changedAi = new LinkedHashMap<>((Map<String, Object>) changedDetails.get("ai"));
        changedAi.put("model", new AiModelInfo("other/model", "rev", "b".repeat(64), 0.7, "tok"));
        changedDetails.put("ai", changedAi);
        var combined = DeltaInspectionAggregator.combine(text, 3, 2,
                List.of(new DeltaInspectionAggregator.Item(first, firstOutcome),
                        new DeltaInspectionAggregator.Item(second,
                                new InspectionCoordinator.Outcome(secondOutcome.primary(), changedDetails))), null);
        assertThat(combined.result().verdict()).isEqualTo(ScanVerdict.UNDETERMINED);
        assertThat(combined.details()).containsEntry("deltaComplete", false);
        assertThat(combined.details().get("deltaIncompleteReason").toString()).contains("모델 식별값");
    }

    @Test void emptyDetailsForAWindowRemainIncompleteEvenWithASensitiveFindingElsewhere() {
        String text = "one\ntwo\n";
        DeltaWindows.Window first = new DeltaWindows.Window(1, 1, 0, 4, 0, 4, "one\n");
        DeltaWindows.Window second = new DeltaWindows.Window(2, 2, 4, 8, 4, 8, "two\n");
        var sensitive = outcome(ScanVerdict.SENSITIVE, 110, 100, first.text(),
                List.of(), List.of(), List.of());
        var failed = new InspectionCoordinator.Outcome(
                ScanResult.undetermined("DELTA_OVERLAP_V1", "구간 검사 오류"), Map.of());
        var combined = DeltaInspectionAggregator.combine(text, 3, 2,
                List.of(new DeltaInspectionAggregator.Item(first, sensitive),
                        new DeltaInspectionAggregator.Item(second, failed)), null);
        assertThat(combined.result().verdict()).isEqualTo(ScanVerdict.SENSITIVE);
        assertThat(combined.details()).containsEntry("deltaComplete", false);
    }

    @SuppressWarnings("unchecked")
    @Test void publishesOnlyChangedLineCoordinatesSeparatelyFromTheOverlapWindow() {
        String text = "A\nX\nB\nY\nC\n";
        String diff = String.join("\n", "@@ -1,5 +1,5 @@", " A", "-old1", "+X",
                " B", "-old2", "+Y", " C", "");
        DeltaWindows.Window window = DeltaWindows.fromUnifiedDiff(diff, text, 1).get(0);
        var safe = outcome(ScanVerdict.NOT_SENSITIVE, 0, 100, window.text(),
                List.of(), List.of(), List.of());

        var combined = DeltaInspectionAggregator.combine(text, 1, 1,
                List.of(new DeltaInspectionAggregator.Item(window, safe)), null);

        assertThat(window.startLine()).isEqualTo(1);
        assertThat(window.endLine()).isEqualTo(5);
        List<Map<String, Object>> changed =
                (List<Map<String, Object>>) combined.details().get("deltaChangedRanges");
        assertThat(changed).hasSize(2);
        assertThat(changed.get(0)).containsEntry("startLine", 2).containsEntry("endLine", 2)
                .containsEntry("startUtf16", text.indexOf("X"))
                .containsEntry("endUtf16", text.indexOf("B"));
        assertThat(changed.get(1)).containsEntry("startLine", 4).containsEntry("endLine", 4)
                .containsEntry("startCodePoint", text.codePointCount(0, text.indexOf("Y")))
                .containsEntry("endCodePoint", text.codePointCount(0, text.indexOf("C")));
        assertThat(changed.toString()).doesNotContain("X", "Y", "old1", "old2");
    }

    @Test void rejectsChangedRangeCoordinatesOutsideTheNewDocument() {
        String text = "A\nX\nB\n";
        DeltaWindows.ChangedRange wrong = new DeltaWindows.ChangedRange(2, 2, 2, 4, 3, 5);
        DeltaWindows.Window window = new DeltaWindows.Window(1, 3, 0, text.length(),
                0, text.length(), text, List.of(wrong));
        var safe = outcome(ScanVerdict.NOT_SENSITIVE, 0, 100, window.text(),
                List.of(), List.of(), List.of());

        assertThatThrownBy(() -> DeltaInspectionAggregator.combine(text, 1, 1,
                List.of(new DeltaInspectionAggregator.Item(window, safe)), null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
