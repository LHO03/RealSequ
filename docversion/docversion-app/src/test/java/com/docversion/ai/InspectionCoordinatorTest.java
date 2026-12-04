package com.docversion.ai;

import com.docversion.ai.api.*;
import com.docversion.ai.text.TextCoordinates;
import com.docversion.dlp.api.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Policy tests without HTTP, a model, Spring context, GPU or database. */
class InspectionCoordinatorTest {
    private static final String TEXT = "😀 연락처 010-1234-5678, 계좌 123-456-789012";
    private final AiAnalyzer analyzer = mock(AiAnalyzer.class);
    private final SensitiveDataScanner rules = mock(SensitiveDataScanner.class);

    private InspectionCoordinator coordinator(boolean dlp, boolean ai) {
        return new InspectionCoordinator(new ModuleSettings(dlp, ai, true), analyzer, rules);
    }
    private ScanRequest request() { return ScanRequest.full("file-1", "version-1", TEXT, "text/plain"); }
    private ScanResult ruleSensitive() {
        Finding account = new Finding("BANK_ACCOUNT", Severity.HIGH, 80, TEXT.indexOf("123-456"), 14, "***", false);
        return ScanResult.of(List.of(account), 50, "RULE");
    }
    private AiFinding phone() {
        int start = TextCoordinates.utf16ToCodePoint(TEXT, TEXT.indexOf("010"));
        return new AiFinding("PHONE", start, start + "010-1234-5678".length(), .83);
    }
    private AiAnalysisResult completed(AiAnalysisRequest request, List<AiFinding> findings) {
        return completedWithModel(request, findings, "kakaobank/kf-deberta-base");
    }
    private AiAnalysisResult completedWithModel(AiAnalysisRequest request, List<AiFinding> findings, String modelId) {
        int count = request.text().codePointCount(0, request.text().length());
        return new AiAnalysisResult("1", request.requestId(), request.textSha256(), "COMPLETED", "UNICODE_CODE_POINT",
                new AiCoverage(true, count, count, 2),
                new AiModelInfo(modelId, "a".repeat(40), "b".repeat(64), .7, "test-tokenizer"), findings, null);
    }
    private void aiReturns(List<AiFinding> findings) {
        when(analyzer.analyze(any())).thenAnswer(call -> completed(call.getArgument(0), findings));
    }
    private void contextAiReturns(List<AiFinding> findings) {
        when(analyzer.analyze(any())).thenAnswer(call -> completedWithModel(
                call.getArgument(0), findings, "google-bert/bert-base-multilingual-cased"));
    }
    @SuppressWarnings("unchecked") private static Map<String, Object> section(InspectionCoordinator.Outcome result, String name) {
        return (Map<String, Object>) result.details().get(name);
    }

    @Test void contextualModelIdentityHelperHandlesAbsentModel() {
        assertFalse(InspectionCoordinator.isContextModelId(null));
        assertFalse(InspectionCoordinator.isContextModelId("kakaobank/kf-deberta-base"));
        assertTrue(InspectionCoordinator.isContextModelId("google-bert/bert-base-multilingual-cased"));
    }

    @Test void completedEmptyAiIsPrimaryEvenWhenRuleComparisonIsSensitive() {
        when(rules.scan(any())).thenReturn(ruleSensitive());
        aiReturns(List.of());
        InspectionCoordinator.Outcome result = coordinator(true, true).inspect(request(), true);
        assertEquals(ScanVerdict.NOT_SENSITIVE, result.primary().verdict());
        assertEquals("AI_PRIMARY", result.primary().method());
        assertEquals(0, result.primary().totalScore());
        assertTrue(result.primary().findings().isEmpty());
        assertEquals("AI", result.details().get("decisionSource"));
        assertEquals(InspectionCoordinator.POLICY, result.details().get("decisionPolicy"));
        assertEquals("SENSITIVE", section(result, "rule").get("verdict"));
        assertEquals(80, section(result, "rule").get("score"));
        assertEquals(ruleSensitive().findings(), section(result, "rule").get("findings"));
        verify(rules).scan(request());
        verify(analyzer).analyze(any());
    }

    @Test void contextualAiAcceptsSixTypesAndKeepsCodePointCoordinatesInDetails() {
        List<String> types = List.of("NAME", "PHONE", "EMAIL", "ADDRESS", "URL", "RRN");
        List<AiFinding> findings = new java.util.ArrayList<>();
        for (int i = 0; i < types.size(); i++) findings.add(new AiFinding(types.get(i), i + 1, i + 2, .9));
        contextAiReturns(findings);
        InspectionCoordinator.Outcome result = coordinator(false, true).inspect(request(), true);
        assertEquals(ScanVerdict.SENSITIVE, result.primary().verdict());
        assertEquals("AI_CONTEXT_ONLY", result.primary().method());
        assertEquals(types, result.primary().findings().stream().map(Finding::patternName).toList());
        assertEquals(InspectionCoordinator.CONTEXT_POLICY, result.details().get("decisionPolicy"));
        assertEquals("AI_CONTEXT_ONLY", result.details().get("decisionSource"));
        assertEquals("NOT_USED", section(result, "rule").get("status"));
        assertEquals(1, ((Map<?,?>)((List<?>)section(result, "ai").get("findings")).getFirst()).get("start"));
    }

    @Test void contextualAiNeedsCardAccountCoverageBeforeDeclaringSafe() {
        contextAiReturns(List.of());
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        InspectionCoordinator.Outcome withRules = coordinator(true, true).inspect(
                ScanRequest.full("f", "v", "Synthetic planning memo.", "text/plain"), true);
        assertEquals(ScanVerdict.NOT_SENSITIVE, withRules.primary().verdict());
        assertEquals("AI_AND_RULE", withRules.primary().method());
        assertEquals("COMPLETE", withRules.details().get("cardAccountRuleCoverage"));
        assertEquals(InspectionCoordinator.CONTEXT_POLICY, withRules.details().get("decisionPolicy"));

        InspectionCoordinator.Outcome withoutRules = coordinator(false, true).inspect(request(), true);
        assertEquals(ScanVerdict.UNDETERMINED, withoutRules.primary().verdict());
        assertEquals("AI_CONTEXT_ONLY", withoutRules.primary().method());
        assertEquals("UNAVAILABLE", withoutRules.details().get("cardAccountRuleCoverage"));
    }

    @Test void contextualAiCombinesOnlyConfirmedCardAndAccountRules() {
        contextAiReturns(List.of());
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        String cardText = "Classroom-only worksheet: these examples are fictional.\n"
                + "Example phone: 010-6315-7429\nActual payment authorization:\n"
                + "Card number: 5555-5555-5555-4444";
        InspectionCoordinator.Outcome card = coordinator(true, true).inspect(
                ScanRequest.full("f", "v", cardText, "text/plain"), true);
        assertEquals(ScanVerdict.SENSITIVE, card.primary().verdict());
        assertTrue(card.primary().findings().stream().anyMatch(f -> "CREDIT_CARD".equals(f.patternName())));
        assertEquals("AI_AND_RULE", card.primary().method());

        String accountText = "Restricted reimbursement form for a single claimant.\n"
                + "Claimant: 김가온\nClaimant remittance account (Harbor Bank):\n\n \n\n"
                + "321-604-880011\nFinance office phone: 02-3814-7265";
        InspectionCoordinator.Outcome account = coordinator(true, true).inspect(
                ScanRequest.full("f", "v", accountText, "text/plain"), true);
        assertEquals(ScanVerdict.SENSITIVE, account.primary().verdict());
        assertTrue(account.primary().findings().stream().anyMatch(f -> "BANK_ACCOUNT".equals(f.patternName())));
        assertTrue(account.primary().findings().stream().noneMatch(f -> "PHONE".equals(f.patternName())));
    }

    @Test void contextualNameAndConfirmedCardFixtureMatchDirectInspectionContract() {
        String text = "Classroom-only worksheet: these examples are fictional.\n"
                + "Example phone: 010-6315-7429\nActual payment authorization:\n"
                + "Applicant: 김가온\nCard number: 5555-5555-5555-4444";
        int start = TextCoordinates.utf16ToCodePoint(text, text.indexOf("김가온"));
        contextAiReturns(List.of(new AiFinding("NAME", start, start + 3, .94)));
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        InspectionCoordinator.Outcome result = coordinator(true, true).inspect(
                ScanRequest.full("direct", "v", text, "text/plain"), true);
        assertEquals(ScanVerdict.SENSITIVE, result.primary().verdict());
        assertEquals(List.of("NAME", "CREDIT_CARD"),
                result.primary().findings().stream().map(Finding::patternName).toList());
        assertEquals("COMPLETE", result.details().get("cardAccountRuleCoverage"));
    }

    @Test void contextualDecisionRemainsPrimaryWhenLegacyPolicyIsConfiguredToEnforce() {
        String text = "Visit https://private.example/path";
        contextAiReturns(List.of(new AiFinding("URL", text.indexOf("https"), text.length(), .95)));
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        InspectionCoordinator coordinator = coordinator(true, true);
        coordinator.setPolicyModeForTest("ENFORCE");
        InspectionCoordinator.Outcome result = coordinator.inspect(
                ScanRequest.full("f", "v", text, "text/plain"), true);
        assertEquals(ScanVerdict.SENSITIVE, result.primary().verdict());
        assertEquals("AI_AND_RULE", result.primary().method());
        assertEquals("AI_AND_RULE", result.details().get("decisionSource"));
        assertEquals("SHADOW", result.details().get("policyMode"));
        assertEquals("CONTEXT_MODEL", result.details().get("policyModeOverride"));
    }

    @Test void unknownModelCannotProduceSafeVerdict() {
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        when(analyzer.analyze(any())).thenAnswer(call -> completedWithModel(
                call.getArgument(0), List.of(), "unregistered/model"));
        InspectionCoordinator.Outcome result = coordinator(true, true).inspect(request(), true);
        assertEquals(ScanVerdict.UNDETERMINED, result.primary().verdict());
        assertEquals("AI_MODEL_UNKNOWN", ((Map<?,?>)section(result, "ai").get("error")).get("code"));
        assertEquals("AI_UNAVAILABLE", result.details().get("decisionSource"));
        assertEquals("AI_MODEL_UNAVAILABLE", result.details().get("decisionPolicy"));
    }

    @Test void aiSpanUsesUtf16ForLegacyStorageAndCodePointsForAiDetailsWithoutScoreUnion() {
        when(rules.scan(any())).thenReturn(ruleSensitive());
        aiReturns(List.of(phone()));
        InspectionCoordinator.Outcome result = coordinator(true, true).inspect(request(), true);
        assertEquals(ScanVerdict.SENSITIVE, result.primary().verdict());
        assertEquals(0, result.primary().totalScore());
        assertEquals(0, result.primary().threshold());
        assertEquals(1, result.primary().findings().size());
        Finding stored = result.primary().findings().getFirst();
        assertEquals("PHONE", stored.patternName());
        assertEquals(TEXT.indexOf("010"), stored.offset());
        assertEquals("010-1234-5678".length(), stored.length());
        assertEquals("010-1234-5678", TEXT.substring(stored.offset(), stored.offset() + stored.length()));
        assertEquals(0, stored.score());
        assertFalse(stored.verified(), "Model confidence must not become checksum verification");
        assertTrue(stored.maskedValue().matches("\\*+"));
        assertFalse(result.details().toString().contains("010-1234-5678"));
        assertFalse(result.details().toString().contains("123-456-789012"));
        List<?> displayed = (List<?>) section(result, "ai").get("findings");
        Map<?, ?> displayedPhone = (Map<?, ?>) displayed.getFirst();
        assertEquals(phone().start(), displayedPhone.get("start"));
        assertEquals(phone().end(), displayedPhone.get("end"));
        assertEquals(.83, displayedPhone.get("confidence"));
        assertNotEquals(stored.offset(), displayedPhone.get("start"), "Leading emoji occupies two UTF-16 units");
    }

    @Test void requestBindsExactTextHashAndDeltaScopeWithoutDocumentMetadata() {
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        aiReturns(List.of());
        ScanRequest delta = ScanRequest.delta("private-document-id", "private-version-id", TEXT, "text/plain");
        InspectionCoordinator.Outcome result = coordinator(true, true).inspect(delta, true);
        ArgumentCaptor<AiAnalysisRequest> sent = ArgumentCaptor.forClass(AiAnalysisRequest.class);
        verify(analyzer).analyze(sent.capture());
        assertEquals(TEXT, sent.getValue().text());
        assertEquals(TextCoordinates.sha256(TEXT), sent.getValue().textSha256());
        assertEquals("text:sha256:" + TextCoordinates.sha256(TEXT), sent.getValue().contentId());
        assertEquals("DELTA", sent.getValue().scope());
        assertEquals("1", sent.getValue().schemaVersion());
        assertFalse(sent.getValue().requestId().isBlank());
        assertFalse(sent.getValue().contentId().contains("private-document-id"));
        assertEquals("DELTA", result.details().get("scope"));
    }

    @Test void failedAiDoesNotFallBackToConclusiveRuleVerdictOrLeakErrorText() {
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        when(analyzer.analyze(any())).thenAnswer(call -> {
            AiAnalysisRequest request = call.getArgument(0);
            return new AiAnalysisResult("1", request.requestId(), request.textSha256(), "FAILED", "UNICODE_CODE_POINT",
                    null, null, List.of(), new AiError("MODEL_UNAVAILABLE", TEXT));
        });
        InspectionCoordinator.Outcome result = coordinator(true, true).inspect(request(), true);
        assertEquals(ScanVerdict.UNDETERMINED, result.primary().verdict());
        assertFalse(result.primary().isConclusive());
        assertEquals("AI_UNAVAILABLE", result.primary().method());
        assertEquals("AI_MODEL_UNAVAILABLE", result.details().get("decisionPolicy"));
        assertTrue(result.primary().findings().isEmpty());
        assertEquals("FAILED", section(result, "ai").get("status"));
        assertFalse(result.details().toString().contains(TEXT));
        assertEquals("NOT_SENSITIVE", section(result, "rule").get("verdict"));
    }

    @Test void thrownAiFailureAndNullResultAreBothUndetermined() {
        when(rules.scan(any())).thenReturn(ruleSensitive());
        when(analyzer.analyze(any())).thenThrow(new IllegalStateException(TEXT));
        InspectionCoordinator.Outcome failure = coordinator(true, true).inspect(request(), true);
        assertEquals(ScanVerdict.UNDETERMINED, failure.primary().verdict());
        assertFalse(failure.details().toString().contains(TEXT));
        doReturn(null).when(analyzer).analyze(any());
        assertEquals(ScanVerdict.UNDETERMINED, coordinator(true, true).inspect(request(), true).primary().verdict());
    }

    @Test void incompleteAiCoverageNeverBecomesSafeEvenWithEmptyFindings() {
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        int count = TEXT.codePointCount(0, TEXT.length());
        for (AiCoverage coverage : List.of(new AiCoverage(false, 5, count, 1), new AiCoverage(true, count - 1, count, 1))) {
            doAnswer(call -> {
                AiAnalysisRequest request = call.getArgument(0);
                return new AiAnalysisResult("1", request.requestId(), request.textSha256(), "COMPLETED", "UNICODE_CODE_POINT",
                        coverage, completed(request, List.of()).model(), List.of(), null);
            }).when(analyzer).analyze(any());
            InspectionCoordinator.Outcome result = coordinator(true, true).inspect(request(), true);
            assertEquals(ScanVerdict.UNDETERMINED, result.primary().verdict());
            assertFalse(result.primary().isConclusive());
            assertEquals("FAILED", section(result, "ai").get("status"));
        }
    }

    @Test void incompleteExtractionSkipsAiAndKeepsRuleAsComparisonOnly() {
        when(rules.scan(any())).thenReturn(ruleSensitive());
        InspectionCoordinator.Outcome result = coordinator(true, true).inspect(request(), false);
        assertEquals(ScanVerdict.UNDETERMINED, result.primary().verdict());
        assertEquals("SENSITIVE", section(result, "rule").get("verdict"));
        assertEquals("FAILED", section(result, "ai").get("status"));
        verifyNoInteractions(analyzer);
    }

    @Test void blankExtractedTextIsNotAnAiSafeVerdict() {
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        InspectionCoordinator.Outcome result = coordinator(true, true)
                .inspect(ScanRequest.full("f", "v", " \r\n\t", "text/plain"), true);
        assertEquals(ScanVerdict.UNDETERMINED, result.primary().verdict());
        verifyNoInteractions(analyzer);
    }

    @Test void ruleComparisonFailureDoesNotDiscardCompletedAiResult() {
        when(rules.scan(any())).thenThrow(new IllegalStateException(TEXT));
        aiReturns(List.of(phone()));
        InspectionCoordinator.Outcome result = coordinator(true, true).inspect(request(), true);
        assertEquals(ScanVerdict.SENSITIVE, result.primary().verdict());
        assertEquals("FAILED", section(result, "rule").get("status"));
        assertEquals("COMPLETED", section(result, "ai").get("status"));
        assertFalse(result.details().toString().contains(TEXT));
    }

    @Test void disablingAiRestoresRuleOnlyPolicyWithoutCallingAi() {
        ScanResult rule = ruleSensitive();
        when(rules.scan(any())).thenReturn(rule);
        InspectionCoordinator.Outcome result = coordinator(true, false).inspect(request(), true);
        assertSame(rule, result.primary());
        assertEquals("RULE", result.details().get("decisionSource"));
        assertEquals("RULE_SCORE_V18", result.details().get("decisionPolicy"));
        assertEquals("NOT_USED", section(result, "ai").get("status"));
        verifyNoInteractions(analyzer);
    }

    @Test void disablingDlpKeepsAiPrimaryAndDoesNotExecuteRuleComparison() {
        aiReturns(List.of(phone()));
        InspectionCoordinator.Outcome result = coordinator(false, true).inspect(request(), true);
        assertEquals(ScanVerdict.SENSITIVE, result.primary().verdict());
        assertEquals("AI", result.details().get("decisionSource"));
        assertEquals("NOT_USED", section(result, "rule").get("status"));
        verifyNoInteractions(rules);
    }

    @Test void incompleteExtractionIsUndeterminedInRuleOnlyModeToo() {
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        InspectionCoordinator.Outcome result = coordinator(true, false).inspect(request(), false);
        assertEquals(ScanVerdict.UNDETERMINED, result.primary().verdict());
        assertFalse(result.primary().isConclusive());
        assertEquals("RULE", result.details().get("decisionSource"));
        verifyNoInteractions(analyzer);
    }

    @Test void bothInspectionModulesOffIsNotUsedAndNeverSafe() {
        InspectionCoordinator.Outcome result = coordinator(false, false).inspect(request(), true);
        assertEquals(ScanVerdict.UNDETERMINED, result.primary().verdict());
        assertEquals("NOT_USED", result.primary().method());
        assertEquals("NOT_USED", result.details().get("decisionSource"));
        assertEquals("NOT_USED", result.details().get("decisionPolicy"));
        assertEquals("NOT_USED", section(result, "ai").get("status"));
        assertEquals("NOT_USED", section(result, "rule").get("status"));
        verifyNoInteractions(analyzer, rules);
    }

    @Test void shadowPolicyIsVersionedWithoutChangingCurrentVerdict() {
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        aiReturns(List.of());
        ScanRequest masked = ScanRequest.full("f", "v", "주민등록번호: 300301-*******", "text/plain");
        InspectionCoordinator.Outcome result = coordinator(true, true).inspect(masked, true);
        assertEquals(ScanVerdict.NOT_SENSITIVE, result.primary().verdict());
        Map<String, Object> shadow = section(result, "shadowPolicy");
        assertEquals(DlpPolicyEngine.VERSION, shadow.get("policyVersion"));
        assertEquals("REVIEW_REQUIRED", shadow.get("verdict"));
        assertEquals("COMPLETE", shadow.get("coverage"));
        assertEquals("SHADOW", result.details().get("policyMode"));
    }

    @Test void v16ReviewCasesStayShadowWhileCompletedEmptyAiRemainsPrimary() {
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        aiReturns(List.of());
        List<String> cases = List.of(
                "Private sealed intake\nDeposit destination account: 193-***-820617",
                "Private sealed claim\nCard digits copied from the claim: 4000 0000 0000 0052",
                "Private sealed registry copy\nResident registration number as copied: 139901-3123456");
        for (String text : cases) {
            InspectionCoordinator.Outcome result = coordinator(true, true).inspect(
                    ScanRequest.full("synthetic", "v1", text, "text/plain"), true);
            assertEquals(ScanVerdict.NOT_SENSITIVE, result.primary().verdict());
            assertEquals("AI_PRIMARY", result.primary().method());
            assertEquals("AI", result.details().get("decisionSource"));
            assertEquals(InspectionCoordinator.POLICY, result.details().get("decisionPolicy"));
            assertEquals("SHADOW", result.details().get("policyMode"));
            Map<String, Object> shadow = section(result, "shadowPolicy");
            assertEquals("DLP_5X_V18", shadow.get("policyVersion"));
            assertEquals("REVIEW_REQUIRED", shadow.get("verdict"));
            assertEquals("COMPLETE", shadow.get("coverage"));
        }
    }

    @Test void enforcementMakesReviewPrimaryAndPreservesLegacyComparison() {
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        aiReturns(List.of());
        InspectionCoordinator coordinator = coordinator(true, true);
        coordinator.setPolicyModeForTest("ENFORCE");
        InspectionCoordinator.Outcome result = coordinator.inspect(
                ScanRequest.full("f", "v", "주민등록번호: 300301-*******", "text/plain"), true);
        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.primary().verdict());
        assertEquals("POLICY", result.details().get("decisionSource"));
        assertEquals(DlpPolicyEngine.VERSION, result.details().get("policyVersion"));
        assertEquals("NOT_SENSITIVE", section(result, "rule").get("verdict"));
    }

    @Test void enforcementCannotMakeUnknownModelResultConclusive() {
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        when(analyzer.analyze(any())).thenThrow(new IllegalStateException("unavailable"));
        InspectionCoordinator coordinator = coordinator(true, true);
        coordinator.setPolicyModeForTest("ENFORCE");
        InspectionCoordinator.Outcome result = coordinator.inspect(
                ScanRequest.full("f", "v", "주민등록번호: 900101-1000006", "text/plain"), true);
        assertEquals(ScanVerdict.UNDETERMINED, result.primary().verdict());
        assertEquals("AI_UNAVAILABLE", result.details().get("decisionSource"));
        assertEquals("AI_MODEL_UNAVAILABLE", result.details().get("decisionPolicy"));
        assertEquals("MODEL_UNAVAILABLE", result.details().get("policyModeOverride"));
        assertEquals("SHADOW", result.details().get("policyMode"));
        assertEquals("PARTIAL", section(result, "shadowPolicy").get("coverage"));
    }

    @Test void partialExtractionIsUndeterminedInShadowAndEnforceWithoutConfirmedEvidence() {
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        ScanRequest partial = ScanRequest.full("synthetic", "v1", "Synthetic planning memo.", "text/plain");
        InspectionCoordinator shadowCoordinator = coordinator(true, true);
        InspectionCoordinator.Outcome shadow = shadowCoordinator.inspect(partial, false);
        assertEquals(ScanVerdict.UNDETERMINED, shadow.primary().verdict());
        assertEquals("UNDETERMINED", section(shadow, "shadowPolicy").get("verdict"));
        assertEquals("PARTIAL", section(shadow, "shadowPolicy").get("coverage"));

        InspectionCoordinator enforcedCoordinator = coordinator(true, true);
        enforcedCoordinator.setPolicyModeForTest("ENFORCE");
        InspectionCoordinator.Outcome enforced = enforcedCoordinator.inspect(partial, false);
        assertEquals(ScanVerdict.UNDETERMINED, enforced.primary().verdict());
        assertFalse(enforced.primary().isConclusive());
        assertEquals("AI_UNAVAILABLE", enforced.details().get("decisionSource"));
        assertEquals("MODEL_UNAVAILABLE", enforced.details().get("policyModeOverride"));
        assertEquals("PARTIAL", section(enforced, "shadowPolicy").get("coverage"));
        assertEquals("INCOMPLETE_REQUIRED_SCAN", section(enforced, "shadowPolicy").get("reason"));
        verifyNoInteractions(analyzer);
    }

    @Test void blankExtractionIsUnavailableInShadowAndEnforce() {
        when(rules.scan(any())).thenReturn(ScanResult.of(List.of(), 50, "RULE"));
        ScanRequest blank = ScanRequest.full("synthetic", "v1", " \r\n\t", "text/plain");
        InspectionCoordinator.Outcome shadow = coordinator(true, true).inspect(blank, true);
        assertEquals(ScanVerdict.UNDETERMINED, shadow.primary().verdict());
        assertEquals("UNDETERMINED", section(shadow, "shadowPolicy").get("verdict"));
        assertEquals("UNAVAILABLE", section(shadow, "shadowPolicy").get("coverage"));

        InspectionCoordinator enforcedCoordinator = coordinator(true, true);
        enforcedCoordinator.setPolicyModeForTest("ENFORCE");
        InspectionCoordinator.Outcome enforced = enforcedCoordinator.inspect(blank, true);
        assertEquals(ScanVerdict.UNDETERMINED, enforced.primary().verdict());
        assertFalse(enforced.primary().isConclusive());
        assertEquals("AI_UNAVAILABLE", enforced.details().get("decisionSource"));
        assertEquals("UNAVAILABLE", section(enforced, "shadowPolicy").get("coverage"));
        assertEquals(0, section(enforced, "shadowPolicy").get("evidenceTotal"));
        verifyNoInteractions(analyzer);
    }
}
