package com.docversion.dlp;

import com.docversion.ai.InspectionCoordinator;
import com.docversion.ai.api.AiCoverage;
import com.docversion.ai.text.TextCoordinates;
import com.docversion.dlp.api.Finding;
import com.docversion.dlp.api.ScanResult;
import com.docversion.dlp.api.ScanVerdict;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Combines independently inspected DELTA windows without ever presenting two
 * distant source ranges to a scanner as adjacent text. All published offsets
 * refer to the new version's complete extracted text.
 */
public final class DeltaInspectionAggregator {
    public static final String INPUT_POLICY = "OVERLAP_V1";

    private DeltaInspectionAggregator() { }

    public record Item(DeltaWindows.Window window, InspectionCoordinator.Outcome outcome) {
        public Item {
            Objects.requireNonNull(window, "window");
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(outcome.primary(), "primary result");
        }
    }

    public record Combined(ScanResult result, Map<String, Object> details) { }

    /**
     * @param expectedWindows number of non-overlapping windows identified by the diff
     * @param inspected windows completed before a resource or execution limit
     * @param incompleteReason safe, text-free reason for windows not inspected; null if all ran
     */
    public static Combined combine(String fullText, int contextLines, int expectedWindows,
                                   List<Item> inspected, String incompleteReason) {
        Objects.requireNonNull(fullText, "fullText");
        TextCoordinates.requireWellFormedUnicode(fullText);
        Objects.requireNonNull(inspected, "inspected");
        if (contextLines < 1 || expectedWindows < 0 || inspected.size() > expectedWindows) {
            throw new IllegalArgumentException("Invalid DELTA window count or context size");
        }

        List<Item> items = List.copyOf(inspected);
        int previousEnd = -1;
        for (Item item : items) {
            DeltaWindows.Window w = item.window();
            if (w.startUtf16() < 0 || w.endUtf16() > fullText.length()
                    || w.startUtf16() >= w.endUtf16() || w.startUtf16() < previousEnd
                    || !fullText.substring(w.startUtf16(), w.endUtf16()).equals(w.text())
                    || fullText.codePointCount(0, w.startUtf16()) != w.startCodePoint()
                    || fullText.codePointCount(0, w.endUtf16()) != w.endCodePoint()) {
                throw new IllegalArgumentException("DELTA window does not map to the new version");
            }
            previousEnd = w.endUtf16();
        }

        String failure = incompleteReason;
        if (expectedWindows == 0 || items.size() != expectedWindows) {
            failure = failure == null ? "일부 변경 구간을 검사하지 못했습니다" : failure;
        }

        ScanVerdict verdict = failure == null ? ScanVerdict.NOT_SENSITIVE : ScanVerdict.UNDETERMINED;
        ScanVerdict ruleVerdict = ScanVerdict.NOT_SENSITIVE;
        ScanVerdict shadowVerdict = ScanVerdict.NOT_SENSITIVE;
        int maxScore = 0;
        int threshold = 0;
        int ruleMaxScore = 0;
        int ruleThreshold = 0;
        int evidenceTotal = 0;
        boolean evidenceTruncated = false;
        boolean allShadowCoverageComplete = failure == null;
        boolean hasShadow = false;
        boolean hasAi = false;
        Boolean aiUsed = null;
        Boolean ruleUsed = null;
        int shadowCount = 0;
        boolean allAiComplete = failure == null;
        boolean allRuleComplete = failure == null;
        int aiProcessed = 0;
        int aiTotal = 0;
        int aiWindows = 0;
        Object model = null;
        String decisionSource = null;
        String decisionPolicy = null;
        String policyMode = null;
        String shadowVersion = null;
        String primaryMethod = null;
        List<Finding> findings = new ArrayList<>();
        List<Finding> ruleFindings = new ArrayList<>();
        List<Map<String, Object>> aiFindings = new ArrayList<>();
        List<Map<String, Object>> evidence = new ArrayList<>();
        List<Map<String, Object>> windowInfo = new ArrayList<>();
        List<Map<String, Object>> changedRangeInfo = new ArrayList<>();
        Map<String, Object> firstDetails = items.isEmpty() ? Map.of() : safeMap(items.get(0).outcome().details());
        boolean enforcedPolicy = "ENFORCE".equals(firstDetails.get("policyMode"))
                && firstDetails.containsKey("policyVersion") && !firstDetails.containsKey("shadowPolicy");

        for (int index = 0; index < items.size(); index++) {
            Item item = items.get(index);
            DeltaWindows.Window w = item.window();
            ScanResult primary = item.outcome().primary();
            Map<String, Object> details = safeMap(item.outcome().details());
            verdict = stronger(verdict, primary.verdict());
            if (primary.verdict() == ScanVerdict.UNDETERMINED || details.isEmpty()) {
                failure = "일부 변경 구간의 판정을 완료하지 못했습니다";
            }
            maxScore = Math.max(maxScore, primary.totalScore());
            if (index == 0) {
                threshold = primary.threshold();
                primaryMethod = primary.method();
                decisionSource = asString(details.get("decisionSource"));
                decisionPolicy = asString(details.get("decisionPolicy"));
                policyMode = asString(details.get("policyMode"));
            } else if (threshold != primary.threshold()
                    || !Objects.equals(primaryMethod, primary.method())
                    || !Objects.equals(decisionSource, asString(details.get("decisionSource")))
                    || !Objects.equals(decisionPolicy, asString(details.get("decisionPolicy")))
                    || !Objects.equals(policyMode, asString(details.get("policyMode")))) {
                failure = "변경 구간 사이에 검사 정책 또는 임계값이 달라졌습니다";
            }
            for (Finding finding : primary.findings()) findings.add(shift(finding, w, index));

            Map<String, Object> rule = safeMap(details.get("rule"));
            boolean usesRule = !"NOT_USED".equals(rule.get("status"));
            if (ruleUsed != null && ruleUsed != usesRule) failure = "변경 구간 사이에 규칙 검사 구성이 달라졌습니다";
            ruleUsed = usesRule;
            if (usesRule) {
                if (!"COMPLETED".equals(rule.get("status"))) allRuleComplete = false;
                ruleVerdict = stronger(ruleVerdict, parseVerdict(rule.get("verdict")));
                ruleMaxScore = Math.max(ruleMaxScore, number(rule.get("score"), 0));
                if (index == 0) ruleThreshold = number(rule.get("threshold"), 0);
                for (Finding finding : typedFindings(rule.get("findings"))) ruleFindings.add(shift(finding, w, index));
            }

            Map<String, Object> ai = safeMap(details.get("ai"));
            boolean usesAi = !"NOT_USED".equals(ai.get("status"));
            if (aiUsed != null && aiUsed != usesAi) failure = "변경 구간 사이에 AI 검사 구성이 달라졌습니다";
            aiUsed = usesAi;
            if (usesAi) {
                hasAi = true;
                if (!"COMPLETED".equals(ai.get("status"))) allAiComplete = false;
                Object currentModel = ai.get("model");
                if (currentModel == null && "COMPLETED".equals(ai.get("status"))) {
                    failure = "AI 모델 식별값을 확인하지 못했습니다";
                } else if (currentModel != null) {
                    if (model == null) model = currentModel;
                    else if (!model.equals(currentModel)) failure = "변경 구간 사이에 AI 모델 식별값이 달라졌습니다";
                }
                AiCounts counts = aiCounts(ai.get("coverage"), w);
                aiProcessed += counts.processed;
                aiTotal += counts.total;
                aiWindows += counts.windows;
                if (!counts.complete) allAiComplete = false;
                for (Map<String, Object> finding : typedMaps(ai.get("findings"))) {
                    aiFindings.add(shiftSpan(finding, w.startCodePoint(), w.endCodePoint() - w.startCodePoint()));
                }
            }

            Map<String, Object> shadow = safeMap(details.get("shadowPolicy"));
            if (shadow.isEmpty() && details.containsKey("policyVersion")) shadow = details;
            if (!shadow.isEmpty()) {
                hasShadow = true;
                shadowCount++;
                if (shadowVersion == null) shadowVersion = asString(shadow.get("policyVersion"));
                else if (!Objects.equals(shadowVersion, asString(shadow.get("policyVersion")))) {
                    allShadowCoverageComplete = false;
                }
                shadowVerdict = stronger(shadowVerdict, parseVerdict(shadow.get("verdict")));
                allShadowCoverageComplete &= "COMPLETE".equals(shadow.get("coverage"));
                evidenceTotal += number(shadow.get("evidenceTotal"), 0);
                evidenceTruncated |= Boolean.TRUE.equals(shadow.get("evidenceTruncated"));
                for (Map<String, Object> row : typedMaps(shadow.get("evidence"))) {
                    Map<String, Object> shifted = shiftSpan(row, w.startCodePoint(),
                            w.endCodePoint() - w.startCodePoint());
                    Object subjectId = shifted.get("subjectId");
                    if (subjectId != null) shifted.put("subjectId", "window-" + (index + 1) + "-" + subjectId);
                    evidence.add(shifted);
                }
            }

            Map<String, Object> info = new LinkedHashMap<>();
            info.put("startLine", w.startLine());
            info.put("endLine", w.endLine());
            info.put("startUtf16", w.startUtf16());
            info.put("endUtf16", w.endUtf16());
            info.put("startCodePoint", w.startCodePoint());
            info.put("endCodePoint", w.endCodePoint());
            info.put("textSha256", TextCoordinates.sha256(w.text()));
            info.put("verdict", primary.verdict().name());
            info.put("findingCount", primary.findings().size());
            windowInfo.add(info);
            changedRangeInfo.addAll(changedRangeInfo(fullText, w));
        }

        if (failure != null) {
            verdict = stronger(verdict, ScanVerdict.UNDETERMINED);
            allAiComplete = false;
            allRuleComplete = false;
            allShadowCoverageComplete = false;
        }
        if (hasShadow && shadowCount != items.size()) allShadowCoverageComplete = false;
        if (!allRuleComplete) ruleVerdict = stronger(ruleVerdict, ScanVerdict.UNDETERMINED);
        if (hasShadow && (!allShadowCoverageComplete || shadowCount != expectedWindows)) {
            shadowVerdict = stronger(shadowVerdict, ScanVerdict.UNDETERMINED);
        }
        findings.sort(Comparator.comparingInt(Finding::offset));
        ruleFindings.sort(Comparator.comparingInt(Finding::offset));
        aiFindings.sort(Comparator.comparingInt(f -> number(f.get("start"), 0)));
        evidence.sort(Comparator.comparingInt(f -> number(f.get("start"), 0)));

        String note = "변경 지점 앞뒤 " + contextLines + "줄의 독립 구간 " + items.size()
                + "/" + expectedWindows + "개 검사. 주변 기존 항목도 포함하며 새 유입만을 뜻하지 않습니다";
        if (failure != null) note += "; " + failure;
        if (note.length() > 500) note = note.substring(0, 500);
        ScanResult result = new ScanResult(verdict, maxScore, threshold, findings,
                primaryMethod == null ? "DELTA_OVERLAP_V1" : primaryMethod, note);

        String textHash = TextCoordinates.sha256(fullText);
        Map<String, Object> out = new LinkedHashMap<>();
        if (firstDetails.containsKey("modules")) out.put("modules", firstDetails.get("modules"));
        out.put("decisionSource", decisionSource == null ? "DELTA_OVERLAP" : decisionSource);
        out.put("decisionPolicy", decisionPolicy == null ? "DELTA_OVERLAP_V1" : decisionPolicy);
        out.put("scope", "DELTA");
        out.put("coordinateSystem", "UTF16_CODE_UNIT");
        out.put("textSha256", textHash);
        out.put("contentId", "text:sha256:" + textHash);
        out.put("deltaInputPolicy", INPUT_POLICY);
        out.put("deltaContextLines", contextLines);
        out.put("deltaExpectedWindows", expectedWindows);
        out.put("deltaInspectedWindows", items.size());
        out.put("deltaComplete", failure == null);
        out.put("deltaWindows", windowInfo);
        out.put("deltaChangedRanges", changedRangeInfo);
        if (failure != null) out.put("deltaIncompleteReason", failure);
        if (policyMode != null) out.put("policyMode", policyMode);

        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("status", items.isEmpty() || !allRuleComplete ? "FAILED" :
                Boolean.FALSE.equals(ruleUsed) ? "NOT_USED" : "COMPLETED");
        rule.put("verdict", Boolean.FALSE.equals(ruleUsed) ? ScanVerdict.UNDETERMINED.name() : ruleVerdict.name());
        rule.put("score", ruleMaxScore);
        rule.put("threshold", ruleThreshold);
        rule.put("findings", ruleFindings);
        rule.put("coordinateSystem", "UTF16_CODE_UNIT");
        rule.put("note", "구간별 독립 규칙 검사; 점수는 구간별 최댓값");
        out.put("rule", rule);

        Map<String, Object> ai = new LinkedHashMap<>();
        ai.put("status", hasAi ? allAiComplete ? "COMPLETED" : "FAILED" : "NOT_USED");
        ai.put("findings", aiFindings);
        if (hasAi) {
            ai.put("coordinateSystem", "UNICODE_CODE_POINT");
            ai.put("coverage", new AiCoverage(allAiComplete, aiProcessed, aiTotal, aiWindows));
            if (model != null) ai.put("model", model);
            if (!allAiComplete) ai.put("error", Map.of("code", "DELTA_WINDOW_INCOMPLETE",
                    "message", "일부 변경 구간의 AI 검사가 완료되지 않았습니다"));
        }
        out.put("ai", ai);

        if (hasShadow) {
            Map<String, Object> shadow = new LinkedHashMap<>();
            shadow.put("policyVersion", shadowVersion);
            shadow.put("verdict", shadowVerdict.name());
            shadow.put("coverage", allShadowCoverageComplete && items.size() == expectedWindows ? "COMPLETE" : "PARTIAL");
            shadow.put("ruleCoverage", Boolean.FALSE.equals(ruleUsed) ? "UNAVAILABLE" :
                    allRuleComplete ? "COMPLETE" : "PARTIAL");
            shadow.put("aiCoverage", hasAi ? allAiComplete ? "COMPLETE" : "PARTIAL" : "UNAVAILABLE");
            shadow.put("evidenceCoordinateSystem", "UNICODE_CODE_POINT");
            shadow.put("evidence", evidence);
            shadow.put("evidenceTotal", evidenceTotal);
            shadow.put("evidenceTruncated", evidenceTruncated);
            shadow.put("reason", "DELTA_WINDOW_AGGREGATION");
            if (enforcedPolicy) out.putAll(shadow);
            else out.put("shadowPolicy", shadow);
        }
        return new Combined(result, out);
    }

    /** Changed lines are recorded separately from the larger inspected windows. */
    private static List<Map<String, Object>> changedRangeInfo(String fullText, DeltaWindows.Window window) {
        List<Map<String, Object>> ranges = new ArrayList<>();
        int previousUtf16 = window.startUtf16();
        int previousCodePoint = window.startCodePoint();
        int previousEndLine = -1;
        for (DeltaWindows.ChangedRange change : window.changedRanges()) {
            if (change.startLine() < window.startLine() || change.endLine() > window.endLine()
                    || change.startLine() > change.endLine()
                    || (previousEndLine >= 0 && change.startLine() <= previousEndLine + 1)
                    || change.startUtf16() < previousUtf16
                    || change.endUtf16() <= change.startUtf16()
                    || change.endUtf16() > window.endUtf16()
                    || change.startCodePoint() < previousCodePoint
                    || change.endCodePoint() > window.endCodePoint()) {
                throw new IllegalArgumentException("Changed lines do not map to their DELTA window");
            }
            int gapCodePoints = fullText.codePointCount(previousUtf16, change.startUtf16());
            int changedCodePoints = fullText.codePointCount(change.startUtf16(), change.endUtf16());
            if (previousCodePoint + gapCodePoints != change.startCodePoint()
                    || change.startCodePoint() + changedCodePoints != change.endCodePoint()) {
                throw new IllegalArgumentException("Changed line code point offsets do not match the new version");
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("startLine", change.startLine());
            row.put("endLine", change.endLine());
            row.put("startUtf16", change.startUtf16());
            row.put("endUtf16", change.endUtf16());
            row.put("startCodePoint", change.startCodePoint());
            row.put("endCodePoint", change.endCodePoint());
            ranges.add(row);
            previousUtf16 = change.endUtf16();
            previousCodePoint = change.endCodePoint();
            previousEndLine = change.endLine();
        }
        return ranges;
    }

    private static ScanVerdict stronger(ScanVerdict left, ScanVerdict right) {
        return rank(right) > rank(left) ? right : left;
    }

    private static int rank(ScanVerdict value) {
        return switch (value) {
            case SENSITIVE -> 3;
            case UNDETERMINED -> 2;
            case REVIEW_REQUIRED -> 1;
            case NOT_SENSITIVE -> 0;
        };
    }

    private static ScanVerdict parseVerdict(Object value) {
        try { return ScanVerdict.valueOf(String.valueOf(value)); }
        catch (RuntimeException ignored) { return ScanVerdict.UNDETERMINED; }
    }

    private static Finding shift(Finding finding, DeltaWindows.Window window, int index) {
        Objects.requireNonNull(finding, "finding");
        if (finding.offset() < 0 || (long) finding.offset() + finding.length() > window.text().length()) {
            throw new IllegalArgumentException("Finding exceeds its DELTA window");
        }
        return new Finding(finding.patternName(), finding.severity(), finding.score(),
                window.startUtf16() + finding.offset(), finding.length(), finding.maskedValue(),
                finding.verified(), finding.form(), finding.validationStatus(), finding.source(),
                finding.context(), finding.subjectKey() == null ? null :
                "window-" + (index + 1) + "-" + finding.subjectKey(),
                finding.disposition(), finding.reason());
    }

    private static Map<String, Object> shiftSpan(Map<String, Object> value, int base, int length) {
        Map<String, Object> shifted = new LinkedHashMap<>(value);
        int start = number(shifted.get("start"), -1);
        int end = number(shifted.get("end"), -1);
        if (start < 0 || end <= start || end > length) {
            throw new IllegalArgumentException("Finding span exceeds its DELTA window");
        }
        shifted.put("start", base + start);
        shifted.put("end", base + end);
        return shifted;
    }

    private static int number(Object value, int fallback) {
        return value instanceof Number n ? n.intValue() : fallback;
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Map<String, Object> safeMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) return Map.of();
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, val) -> result.put(String.valueOf(key), val));
        return result;
    }

    private static List<Map<String, Object>> typedMaps(Object value) {
        if (value == null) return List.of();
        if (!(value instanceof List<?> list)) throw new IllegalArgumentException("Invalid finding list");
        List<Map<String, Object>> maps = new ArrayList<>();
        for (Object entry : list) {
            if (!(entry instanceof Map<?, ?>)) throw new IllegalArgumentException("Invalid finding item");
            maps.add(safeMap(entry));
        }
        return maps;
    }

    private static List<Finding> typedFindings(Object value) {
        if (value == null) return List.of();
        if (!(value instanceof List<?> list)) throw new IllegalArgumentException("Invalid rule finding list");
        List<Finding> findings = new ArrayList<>();
        for (Object entry : list) {
            if (!(entry instanceof Finding finding)) throw new IllegalArgumentException("Invalid rule finding item");
            findings.add(finding);
        }
        return findings;
    }

    private record AiCounts(boolean complete, int processed, int total, int windows) { }

    private static AiCounts aiCounts(Object value, DeltaWindows.Window window) {
        int expected = window.text().codePointCount(0, window.text().length());
        if (value instanceof AiCoverage coverage) {
            return new AiCounts(coverage.complete() && coverage.processedCharacters() == expected
                    && coverage.totalCharacters() == expected, coverage.processedCharacters(),
                    coverage.totalCharacters(), coverage.windows());
        }
        Map<String, Object> map = safeMap(value);
        int total = number(map.get("totalCharacters"), expected);
        int processed = number(map.get("processedCharacters"), 0);
        return new AiCounts(Boolean.TRUE.equals(map.get("complete")) && processed == expected && total == expected,
                processed, total, number(map.get("windows"), 0));
    }
}
