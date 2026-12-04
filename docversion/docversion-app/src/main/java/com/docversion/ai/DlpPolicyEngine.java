package com.docversion.ai;

import com.docversion.ai.api.AiAnalysisResult;
import com.docversion.ai.api.AiFinding;
import com.docversion.ai.text.TextCoordinates;
import com.docversion.dlp.api.Finding;
import com.docversion.dlp.api.ScanRequest;
import com.docversion.dlp.api.ScanResult;
import com.docversion.dlp.api.ScanVerdict;
import com.docversion.dlp.scan.PolicyRuleScanner;
import com.docversion.dlp.scan.ScanCoverage;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Versioned 5.x decision policy. The existing 6.x model supplies candidates; it is not retrained here. */
public final class DlpPolicyEngine {
    public static final String VERSION = "DLP_5X_V18";
    private static final int MAX_RECORDED_EVIDENCE = 2_000;
    private static final Set<String> STRONG = Set.of(
            "SSN", "CREDIT_CARD", "BANK_ACCOUNT", "FOREIGN_REGISTRATION_NUMBER");
    private static final Set<String> WEAK = Set.of("PHONE", "EMAIL", "PERSON_NAME", "ADDRESS");
    private final PolicyRuleScanner rules = new PolicyRuleScanner();

    public record Assessment(ScanResult result, Map<String, Object> details) { }

    public Assessment assess(ScanRequest request, boolean extractionComplete,
                             boolean ruleRequired, boolean aiRequired,
                             AiAnalysisResult aiResult, boolean aiComplete) {
        return assess(request, extractionComplete, ruleRequired, aiRequired, aiResult, aiComplete, null);
    }

    /** Reuse the policy rule scan when the coordinator also needs confirmed card/account findings. */
    public Assessment assess(ScanRequest request, boolean extractionComplete,
                             boolean ruleRequired, boolean aiRequired,
                             AiAnalysisResult aiResult, boolean aiComplete,
                             PolicyRuleScanner.PolicyScan existingRuleScan) {
        String text = request.text();
        PolicyRuleScanner.PreparedDocument prepared = PolicyRuleScanner.prepare(text);
        List<Finding> candidates = new ArrayList<>();
        ScanCoverage ruleCoverage = ScanCoverage.UNAVAILABLE;
        if (ruleRequired && !text.isBlank()) {
            PolicyRuleScanner.PolicyScan ruleScan = existingRuleScan != null
                    ? existingRuleScan : rules.scanPolicy(request, prepared);
            ruleCoverage = ruleScan.coverage();
            candidates.addAll(ruleScan.result().findings());
        }

        boolean validAiSpans = true;
        if (aiRequired && aiResult != null && aiResult.findings() != null) {
            int[] boundaries = TextCoordinates.codePointToUtf16Offsets(text);
            for (AiFinding finding : aiResult.findings()) {
                if (finding == null || finding.start() < 0 || finding.end() <= finding.start()
                        || finding.end() >= boundaries.length) {
                    validAiSpans = false;
                    continue;
                }
                String policyType = switch (finding.type()) {
                    case "NAME" -> "PERSON_NAME";
                    case "RRN" -> "SSN";
                    default -> finding.type();
                };
                Finding enriched = prepared.classifyCandidate(policyType,
                        boundaries[finding.start()], boundaries[finding.end()], "ML");
                // A completed model scan can contain a candidate rejected by type validation.
                // Rejection is not an unscanned portion of the input text.
                if (enriched != null) {
                    candidates.add(enriched);
                }
            }
        }
        aiComplete = aiComplete && aiResult != null && validAiSpans;

        Map<String, Candidate> merged = new LinkedHashMap<>();
        for (Finding finding : candidates) {
            if (!STRONG.contains(finding.patternName()) && !WEAK.contains(finding.patternName())) continue;
            int from = TextCoordinates.utf16ToCodePoint(text, finding.offset());
            int to = TextCoordinates.utf16ToCodePoint(text, finding.offset() + finding.length());
            String key = finding.patternName() + ':' + from + ':' + to;
            Candidate previous = merged.get(key);
            if (previous == null || ("ML".equals(previous.finding.source()) && "RULE".equals(finding.source()))) {
                merged.put(key, new Candidate(finding, from, to, previous != null));
            } else if (previous != null) {
                merged.put(key, new Candidate(previous.finding, previous.start, previous.end, true));
            }
        }
        List<Candidate> ordered = new ArrayList<>(merged.values());
        ordered.sort(Comparator.comparingInt(Candidate::start).thenComparing(Candidate::end)
                .thenComparing(candidate -> candidate.finding.patternName()));

        boolean anyConfirmedStrong = false;
        boolean needsReview = false;
        Map<String, Set<String>> privateTypesBySubject = new LinkedHashMap<>();
        for (Candidate candidate : ordered) {
            Finding finding = candidate.finding;
            if ("IGNORE".equals(finding.disposition().name())) continue;
            if ("REVIEW".equals(finding.disposition().name())) {
                needsReview = true;
                continue;
            }
            if (STRONG.contains(finding.patternName())) {
                if (confirmedStrong(finding)) anyConfirmedStrong = true;
                else needsReview = true;
            } else if (acceptedWeak(finding)) {
                if ("PRIVATE".equals(finding.context()) || "EMERGENCY".equals(finding.context())) {
                    if (finding.subjectKey() == null || finding.subjectKey().isBlank()) needsReview = true;
                    else privateTypesBySubject.computeIfAbsent(finding.subjectKey(), key -> new LinkedHashSet<>())
                            .add(finding.patternName());
                } else if (!"BUSINESS".equals(finding.context()) && !"PUBLIC".equals(finding.context())) {
                    needsReview = true;
                }
            } else if (!"BUSINESS".equals(finding.context()) && !"PUBLIC".equals(finding.context())) {
                needsReview = true;
            }
        }
        boolean linkedWeak = privateTypesBySubject.values().stream().anyMatch(types -> types.size() >= 2);
        if (!privateTypesBySubject.isEmpty() && !linkedWeak) needsReview = true;

        boolean complete = extractionComplete && ruleRequired && ruleCoverage == ScanCoverage.COMPLETE
                && aiRequired && aiComplete;
        String coverage = text.isBlank() ? "UNAVAILABLE" : complete ? "COMPLETE" : "PARTIAL";
        ScanVerdict verdict;
        String reason;
        if (anyConfirmedStrong) {
            verdict = ScanVerdict.SENSITIVE;
            reason = complete ? "CONFIRMED_STRONG_IDENTIFIER" : "CONFIRMED_STRONG_IDENTIFIER_PARTIAL_COVERAGE";
        } else if (!complete) {
            verdict = ScanVerdict.UNDETERMINED;
            reason = "INCOMPLETE_REQUIRED_SCAN";
        } else if (linkedWeak) {
            verdict = ScanVerdict.SENSITIVE;
            reason = "LINKED_PRIVATE_WEAK_TYPES";
        } else if (needsReview) {
            verdict = ScanVerdict.REVIEW_REQUIRED;
            reason = "AMBIGUOUS_OR_SINGLE_PRIVATE_EVIDENCE";
        } else {
            verdict = ScanVerdict.NOT_SENSITIVE;
            reason = "COMPLETE_WITHOUT_SENSITIVE_EVIDENCE";
        }

        Map<String, String> subjectIds = new LinkedHashMap<>();
        List<Map<String, Object>> evidence = new ArrayList<>();
        List<Candidate> recorded = ordered.stream()
                .sorted(Comparator.comparingInt(DlpPolicyEngine::recordPriority)
                        .thenComparingInt(Candidate::start))
                .limit(MAX_RECORDED_EVIDENCE)
                .sorted(Comparator.comparingInt(Candidate::start).thenComparing(Candidate::end))
                .toList();
        for (Candidate candidate : recorded) {
            Finding finding = candidate.finding;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("type", finding.patternName());
            row.put("start", candidate.start);
            row.put("end", candidate.end);
            row.put("maskedValue", finding.maskedValue());
            row.put("source", finding.source());
            row.put("corroborated", candidate.corroborated);
            row.put("form", finding.form().name());
            row.put("validation", finding.validationStatus().name());
            row.put("disposition", finding.disposition().name());
            row.put("context", finding.context());
            row.put("subjectId", finding.subjectKey() == null ? null :
                    subjectIds.computeIfAbsent(finding.subjectKey(), key -> "subject-" + (subjectIds.size() + 1)));
            row.put("reason", finding.reason() == null ? "CANDIDATE" : finding.reason());
            evidence.add(row);
        }

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("policyVersion", VERSION);
        details.put("verdict", verdict.name());
        details.put("coverage", coverage);
        details.put("ruleCoverage", ruleCoverage.name());
        details.put("aiCoverage", aiRequired ? aiComplete ? "COMPLETE" : "PARTIAL" : "UNAVAILABLE");
        details.put("evidenceCoordinateSystem", "UNICODE_CODE_POINT");
        details.put("evidence", evidence);
        details.put("evidenceTotal", ordered.size());
        details.put("evidenceTruncated", ordered.size() > recorded.size());
        details.put("reason", reason);
        ScanResult result = new ScanResult(verdict, 0, 0,
                recorded.stream().map(Candidate::finding)
                        .filter(f -> !"IGNORE".equals(f.disposition().name())).toList(),
                "DLP_POLICY_V18", reason);
        return new Assessment(result, details);
    }

    private static boolean confirmedStrong(Finding finding) {
        if (!"FULL".equals(finding.form().name())) return false;
        if ("BANK_ACCOUNT".equals(finding.patternName())) {
            // The scanner only confirms bank accounts when account or remittance context is present.
            return "NOT_APPLICABLE".equals(finding.validationStatus().name());
        }
        return "PASS".equals(finding.validationStatus().name());
    }

    private static boolean acceptedWeak(Finding finding) {
        return "FULL".equals(finding.form().name())
                && !"FAIL".equals(finding.validationStatus().name())
                && !"UNKNOWN".equals(finding.validationStatus().name());
    }

    private static int recordPriority(Candidate candidate) {
        Finding finding = candidate.finding;
        if ("CONFIRM".equals(finding.disposition().name()) && STRONG.contains(finding.patternName())) return 0;
        if ("CONFIRM".equals(finding.disposition().name())) return 1;
        if ("REVIEW".equals(finding.disposition().name())) return 2;
        return 3;
    }

    private record Candidate(Finding finding, int start, int end, boolean corroborated) { }
}
