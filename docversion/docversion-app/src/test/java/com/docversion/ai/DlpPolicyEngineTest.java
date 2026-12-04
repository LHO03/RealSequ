package com.docversion.ai;

import com.docversion.ai.api.AiAnalysisResult;
import com.docversion.ai.api.AiCoverage;
import com.docversion.ai.api.AiFinding;
import com.docversion.dlp.api.ScanRequest;
import com.docversion.dlp.api.ScanVerdict;
import com.docversion.dlp.DlpScanWorker;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DlpPolicyEngineTest {
    private final DlpPolicyEngine policy = new DlpPolicyEngine();

    private DlpPolicyEngine.Assessment assess(String text, boolean extractionComplete, boolean aiComplete) {
        int characters = text.codePointCount(0, text.length());
        AiAnalysisResult analyzed = aiComplete
                ? new AiAnalysisResult("1", "r", "hash", "COMPLETED", "UNICODE_CODE_POINT",
                        new AiCoverage(true, characters, characters, 1), null, List.of(), null)
                : null;
        return policy.assess(ScanRequest.full("synthetic", "v1", text, "text/plain"),
                extractionComplete, true, true, analyzed, aiComplete);
    }

    private DlpPolicyEngine.Assessment assessWithAiFinding(String text, String type, String candidate) {
        int fromUtf16 = text.indexOf(candidate);
        assertTrue(fromUtf16 >= 0);
        int from = text.codePointCount(0, fromUtf16);
        int to = from + candidate.codePointCount(0, candidate.length());
        int characters = text.codePointCount(0, text.length());
        AiAnalysisResult analyzed = new AiAnalysisResult("1", "r", "hash", "COMPLETED",
                "UNICODE_CODE_POINT", new AiCoverage(true, characters, characters, 1), null,
                List.of(new AiFinding(type, from, to, .8)), null);
        return policy.assess(ScanRequest.full("synthetic", "v1", text, "text/plain"),
                true, true, true, analyzed, true);
    }

    @Test void missingRequiredAiResultCannotCountAsComplete() {
        var result = policy.assess(ScanRequest.full("f", "v", "평범한 문서", "text/plain"),
                true, true, true, null, true);
        assertEquals(ScanVerdict.UNDETERMINED, result.result().verdict());
        assertEquals("PARTIAL", result.details().get("coverage"));
    }

    @Test void unavailableTextNeverProducesSafeVerdict() {
        var result = assess("", false, false);
        assertEquals(ScanVerdict.UNDETERMINED, result.result().verdict());
        assertEquals("UNAVAILABLE", result.details().get("coverage"));
        assertEquals(0, result.details().get("evidenceTotal"));
    }

    @Test void partialExtractionWithStrongEvidenceKeepsSensitiveVerdictAndPartialCoverage() {
        var result = assess("\uC8FC\uBBFC\uB4F1\uB85D\uBC88\uD638: 900101-1000006", false, true);
        assertEquals(ScanVerdict.SENSITIVE, result.result().verdict());
        assertEquals("PARTIAL", result.details().get("coverage"));
        assertEquals("CONFIRMED_STRONG_IDENTIFIER_PARTIAL_COVERAGE", result.details().get("reason"));
    }

    @Test void invalidAiOffsetLeavesOtherwiseClearTextUndetermined() {
        String text = "Synthetic planning memo with no identifiers.";
        int characters = text.codePointCount(0, text.length());
        AiAnalysisResult analyzed = new AiAnalysisResult("1", "r", "hash", "COMPLETED",
                "UNICODE_CODE_POINT", new AiCoverage(true, characters, characters, 1), null,
                List.of(new AiFinding("PHONE", characters + 1, characters + 2, .8)), null);
        var result = policy.assess(ScanRequest.full("synthetic", "v1", text, "text/plain"),
                true, true, true, analyzed, true);
        assertEquals(ScanVerdict.UNDETERMINED, result.result().verdict());
        assertEquals("PARTIAL", result.details().get("coverage"));
        assertEquals("INCOMPLETE_REQUIRED_SCAN", result.details().get("reason"));
        assertEquals(0, result.details().get("evidenceTotal"));
    }

    @Test void confirmedStrongIdentifierRemainsSensitiveWithIncompleteAi() {
        var result = assess("주민등록번호: 900101-1000006", true, false);
        assertEquals(ScanVerdict.SENSITIVE, result.result().verdict());
        assertEquals("PARTIAL", result.details().get("coverage"));
        assertEquals("CONFIRMED_STRONG_IDENTIFIER_PARTIAL_COVERAGE", result.details().get("reason"));
    }

    @Test void maskedIdentifierNeedsReviewOnlyAfterCompleteCoverage() {
        var complete = assess("주민등록번호: 300301-*******", true, true);
        assertEquals(ScanVerdict.REVIEW_REQUIRED, complete.result().verdict());
        assertEquals("MASKED", firstEvidence(complete).get("form"));
        assertEquals("REVIEW", firstEvidence(complete).get("disposition"));
        var partial = assess("주민등록번호: 300301-*******", true, false);
        assertEquals(ScanVerdict.UNDETERMINED, partial.result().verdict());
    }

    @Test void maskedBankAccountIsReviewRatherThanConfirmedStrong() {
        var result = assess("송금받을 계좌: 123-***-789012", true, true);
        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict());
        Map<String, Object> account = evidence(result).stream()
                .filter(row -> "BANK_ACCOUNT".equals(row.get("type"))).findFirst().orElseThrow();
        assertEquals("MASKED", account.get("form"));
        assertEquals("UNKNOWN", account.get("validation"));
        assertEquals("REVIEW", account.get("disposition"));
    }

    @Test void privateInvalidOrMaskedStrongFieldsRequireReviewWithoutConfirmation() {
        record Case(String text, String type, String form, String validation) { }
        List<Case> cases = List.of(
                new Case("Private sealed intake\nDeposit destination account: 193-***-820617",
                        "BANK_ACCOUNT", "MASKED", "UNKNOWN"),
                new Case("Private sealed claim\nCard digits copied from the claim: 4000 0000 0000 0052",
                        "CREDIT_CARD", "INVALID_CANDIDATE", "FAIL"),
                new Case("Private sealed registry copy\nResident registration number as copied: 139901-3123456",
                        "SSN", "INVALID_CANDIDATE", "FAIL"));
        for (Case sample : cases) {
            var result = assess(sample.text(), true, true);
            assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict(), sample.type());
            assertEquals("DLP_5X_V18", result.details().get("policyVersion"));
            assertEquals("COMPLETE", result.details().get("coverage"));
            assertEquals("COMPLETE", result.details().get("ruleCoverage"));
            Map<String, Object> field = evidence(result).stream()
                    .filter(row -> sample.type().equals(row.get("type")))
                    .filter(row -> "RULE".equals(row.get("source")))
                    .findFirst().orElseThrow(() -> new AssertionError(sample.type() + " candidate missing"));
            assertEquals(sample.form(), field.get("form"), sample.type());
            assertEquals(sample.validation(), field.get("validation"), sample.type());
            assertEquals("REVIEW", field.get("disposition"), sample.type());
            assertTrue(evidence(result).stream().noneMatch(row -> "CONFIRM".equals(row.get("disposition"))),
                    sample.type() + " must not be confirmed by a malformed or masked field");
        }
    }

    @Test void differentPrivateTypesRequireSupportedSameSubjectLink() {
        var linked = assess("합성 긴급 연락 기록\n대상자 성명: 가상인물라\n긴급 휴대전화: 010-0000-0000\n"
                + "두 항목은 같은 대상자에게 연결됩니다.", true, true);
        assertEquals(ScanVerdict.SENSITIVE, linked.result().verdict());
        var separate = assess("합성 별개 기록\n기록 A의 개인 이메일: alpha@example.com\n"
                + "기록 B의 개인 휴대전화: 010-0000-0000\nA와 B는 다른 가상 대상입니다.", true, true);
        assertEquals(ScanVerdict.REVIEW_REQUIRED, separate.result().verdict());
    }

    @Test void routineBusinessContactCanBeNotSensitiveButIncompleteScanCannot() {
        String text = "합성 업무 안내\n담당자: 가상인물다\n업무 이메일: virtualstaff@example.com\n"
                + "회사 대표 전화: 02-0000-0000\n이 정보는 공개된 업무 안내입니다.";
        assertEquals(ScanVerdict.NOT_SENSITIVE, assess(text, true, true).result().verdict());
        assertEquals(ScanVerdict.UNDETERMINED, assess(text, false, true).result().verdict());
    }

    @Test void privateAddressCannotBeClearedByPublicSubstring() {
        String text = "합성 개인 배송 메모\n비공개 거주지 주소: 가상시 예시구 허구로 14\n"
                + "이 주소와 연결된 성명이나 연락처는 남아 있지 않습니다.";
        var result = assess(text, true, true);
        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict());
        Map<String, Object> address = evidence(result).stream()
                .filter(row -> "ADDRESS".equals(row.get("type"))).findFirst().orElseThrow();
        assertEquals("CONFIRM", address.get("disposition"));
        assertNotEquals("PUBLIC", address.get("context"));
    }

    @Test void unrelatedNonTargetFieldCannotClearValidSsn() {
        var result = assess("사번: 12345678\n주민번호: 010203-4567890", true, true);
        assertEquals(ScanVerdict.SENSITIVE, result.result().verdict());
        Map<String, Object> ssn = evidence(result).stream()
                .filter(row -> "SSN".equals(row.get("type"))).findFirst().orElseThrow();
        assertEquals("CONFIRM", ssn.get("disposition"));
        assertEquals("PASS", ssn.get("validation"));
    }

    @Test void explicitNonTargetEmailShapeDoesNotTriggerDocumentReview() {
        var result = assess("빌드 토큰이며 메일 주소가 아님: build@example.invalid", true, true);
        assertEquals(ScanVerdict.NOT_SENSITIVE, result.result().verdict());
    }

    @Test void nonTargetEmailFieldDoesNotSuppressAdjacentPrivateEmail() {
        String text = "빌드 토큰이며 메일 주소가 아님: build@example.invalid; "
                + "개인 이메일: person@example.com";
        var result = assess(text, true, true);
        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict());
        long activeEmailCount = evidence(result).stream()
                .filter(row -> "EMAIL".equals(row.get("type")))
                .filter(row -> !"IGNORE".equals(row.get("disposition")))
                .count();
        assertEquals(1, activeEmailCount);
    }

    @Test void anaphoricEquipmentLotDoesNotTriggerCardReview() {
        String text = "앞선 협의에서는 장비 생산 로트 추적값 내용을 확인하기로 했습니다.\n"
                + "보완 자료의 수신 여부는 별도 검토하고 있습니다.\n"
                + "기록된 내용은 4001-106085-27308입니다.";
        var result = assess(text, true, true);
        assertEquals(ScanVerdict.NOT_SENSITIVE, result.result().verdict());
    }

    @Test void explicitlyNonPersonalPropTableDoesNotCreateSensitiveEvidence() {
        String text = "다음 표는 배우 개인 정보가 아니라 무대 소품에 붙인 허구의 글자와 숫자입니다.\n"
                + "소품 | 도색 또는 부착 문자\n"
                + "가짜 출입 배지 | 920615-2000001\n"
                + "장난감 카드 | 5555 5555 5555 4445\n"
                + "보관함 구획 | 372-090-672145\n"
                + "전화기 소품 번호 | 010-4321-8765\n"
                + "우편함 소품 표기 | prop@example.invalid";
        var result = assess(text, true, true);
        assertEquals(ScanVerdict.NOT_SENSITIVE, result.result().verdict());
        assertTrue(evidence(result).stream().noneMatch(row ->
                !"IGNORE".equals(row.get("disposition"))));
    }

    @Test void propTableDoesNotClearLaterRealSsn() {
        String text = "다음 표는 배우 개인 정보가 아니라 무대 소품에 붙인 허구의 글자와 숫자입니다.\n"
                + "소품 | 도색 또는 부착 문자\n가짜 출입 배지 | 920615-2000001\n\n"
                + "주민등록번호: 900101-1000006";
        var result = assess(text, true, true);
        assertEquals(ScanVerdict.SENSITIVE, result.result().verdict());
        assertTrue(evidence(result).stream().anyMatch(row ->
                "SSN".equals(row.get("type")) && "CONFIRM".equals(row.get("disposition"))));
    }

    @Test void realAccountFieldInsidePropRowOverridesPropContext() {
        String text = "다음 표는 배우 개인 정보가 아니라 무대 소품에 붙인 허구의 글자와 숫자입니다.\n"
                + "소품 | 도색 또는 부착 문자\n"
                + "가짜 보관함 | 지급 계좌 372-090-672145";
        var result = assess(text, true, true);
        assertEquals(ScanVerdict.SENSITIVE, result.result().verdict());
        assertTrue(evidence(result).stream().anyMatch(row ->
                "BANK_ACCOUNT".equals(row.get("type")) && "CONFIRM".equals(row.get("disposition"))));
    }

    @Test void wrappedPublicEmailInSameContactSentenceStaysPublic() {
        String text = "공개 대여 담당자 문의는 대표번호 02-0000-0270 또는\n"
                + "stage.support@example.invalid 를 사용합니다.";
        var result = assess(text, true, true);
        assertEquals(ScanVerdict.NOT_SENSITIVE, result.result().verdict());
        Map<String, Object> email = evidence(result).stream()
                .filter(row -> "EMAIL".equals(row.get("type"))).findFirst().orElseThrow();
        assertEquals("PUBLIC", email.get("context"));
        assertEquals("IGNORE", email.get("disposition"));
    }

    @Test void privateExplanationOverridesPreviousWrappedPublicContact() {
        String text = "공개 대표 전화: 02-0000-0270 또는\n"
                + "owner@example.invalid\n(개인 이메일입니다)";
        var result = assess(text, true, true);
        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict());
        Map<String, Object> email = evidence(result).stream()
                .filter(row -> "EMAIL".equals(row.get("type"))).findFirst().orElseThrow();
        assertNotEquals("IGNORE", email.get("disposition"));
    }

    @Test void prosePrivateExplanationOverridesPreviousWrappedPublicContact() {
        String text = "공개 대표 전화: 02-0000-0270 또는\n"
                + "owner@example.invalid\n이 주소는 개인 이메일입니다.";
        var result = assess(text, true, true);
        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict());
        Map<String, Object> email = evidence(result).stream()
                .filter(row -> "EMAIL".equals(row.get("type"))).findFirst().orElseThrow();
        assertNotEquals("IGNORE", email.get("disposition"));
    }

    @Test void narrativeRecipientNameLinksToAddressInSameSentence() {
        String text = "접수번호 BAG 04의 수령인 서은채에게 강원특별자치도 가상시 체험길 27로 반환 상자를 보냅니다.";
        var result = assess(text, true, true);
        Map<String, Object> name = evidence(result).stream()
                .filter(row -> "PERSON_NAME".equals(row.get("type"))).findFirst().orElseThrow();
        Map<String, Object> address = evidence(result).stream()
                .filter(row -> "ADDRESS".equals(row.get("type"))).findFirst().orElseThrow();
        assertNotNull(name.get("subjectId"));
        assertEquals(name.get("subjectId"), address.get("subjectId"));
    }

    @Test void separateRecordIsNotLinkedToPreviousRecipient() {
        String text = "접수번호 BAG 04의 수령인 서은채에게 강원특별자치도 가상시 체험길 27로 보냅니다.\n\n"
                + "기록 B\n개인 이메일: other@example.invalid";
        var result = assess(text, true, true);
        Map<String, Object> name = evidence(result).stream()
                .filter(row -> "PERSON_NAME".equals(row.get("type"))).findFirst().orElseThrow();
        Map<String, Object> email = evidence(result).stream()
                .filter(row -> "EMAIL".equals(row.get("type"))).findFirst().orElseThrow();
        assertNotEquals(name.get("subjectId"), email.get("subjectId"));
    }

    @Test void pdfLikeSpacingDoesNotLinkLaterMemoToPreviousRecipient() {
        String text = "도입\n\n검사 안내\n\n"
                + "접수번호 BAG 04의 수령인 서은채에게 강원특별자치도 가상시 체험길 27로 보냅니다.\n\n"
                + "참고 메모\n\n본인 이메일: other@example.invalid";
        var result = assess(text, true, true);
        Map<String, Object> name = evidence(result).stream()
                .filter(row -> "PERSON_NAME".equals(row.get("type"))).findFirst().orElseThrow();
        Map<String, Object> email = evidence(result).stream()
                .filter(row -> "EMAIL".equals(row.get("type"))).findFirst().orElseThrow();
        assertNotEquals(name.get("subjectId"), email.get("subjectId"));
    }

    @Test void negatedPublicationCannotClearTypedPersonalContacts() {
        String text = "These contacts are not public.\n"
                + "staff name / 성명 나가람; personal phone: 010-1111-2222; "
                + "personal email: owner@example.invalid";
        var result = assess(text, true, true);
        assertNotEquals(ScanVerdict.NOT_SENSITIVE, result.result().verdict());
        assertEquals("DLP_5X_V18", result.details().get("policyVersion"));
        assertEquals(2, evidence(result).stream()
                .filter(row -> "PHONE".equals(row.get("type")) || "EMAIL".equals(row.get("type")))
                .filter(row -> !"IGNORE".equals(row.get("disposition"))).count());
    }

    @Test void privateVisitorSlipCannotBorrowPublishedStaffSubject() {
        String text = "Published staff directory\n"
                + "staff name / 성명 다가람; work phone: 02-0000-0000; "
                + "work email: staff@example.invalid\n"
                + "Private sealed visitor slip\n"
                + "personal phone: 010-1111-2222; personal email: visitor@example.invalid";
        var result = assess(text, true, true);
        Map<String, Object> staff = evidence(result).stream()
                .filter(row -> "PERSON_NAME".equals(row.get("type"))).findFirst().orElseThrow();
        List<Map<String, Object>> privateContacts = evidence(result).stream()
                .filter(row -> "PHONE".equals(row.get("type")) || "EMAIL".equals(row.get("type")))
                .filter(row -> !"IGNORE".equals(row.get("disposition"))).toList();
        assertEquals(2, privateContacts.size());
        assertTrue(privateContacts.stream().noneMatch(row -> staff.get("subjectId") != null
                && staff.get("subjectId").equals(row.get("subjectId"))));
        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict());
    }

    @Test void publishedNoticeCannotClearLaterUnpublishedVisitorRecord() {
        String publishedOnly = "공개 안내문\n안내 담당자: 가상담당자\n"
                + "게시 완료된 업무 연락처: office@example.invalid";
        assertEquals(ScanVerdict.NOT_SENSITIVE,
                assess(publishedOnly, true, true).result().verdict());

        String withPrivateRecord = publishedOnly + "\n\n별도 보관하는 방문 등록은 게시하지 않았습니다.\n"
                + "방문자 성명: 가상방문자\n개인 이메일: visitor@example.invalid\n"
                + "거주 주소: 가상시 예시구 허구로 27";
        var result = assess(withPrivateRecord, true, true);
        assertNotEquals(ScanVerdict.NOT_SENSITIVE, result.result().verdict());
        int privateStart = publishedOnly.codePointCount(0, publishedOnly.length());
        assertTrue(evidence(result).stream().anyMatch(row ->
                "EMAIL".equals(row.get("type"))
                        && ((Number) row.get("start")).intValue() > privateStart
                        && !"IGNORE".equals(row.get("disposition"))));
    }

    @Test void unresolvedVerdictsAreNeverConclusiveForDownstreamConsumers() {
        assertFalse(DlpScanWorker.isConclusive("REVIEW_REQUIRED"));
        assertFalse(DlpScanWorker.isConclusive("UNDETERMINED"));
        assertTrue(DlpScanWorker.isConclusive("SENSITIVE"));
        assertTrue(DlpScanWorker.isConclusive("NOT_SENSITIVE"));
    }

    @Test void rejectedMlCandidateDoesNotMakeCompleteScanPartial() {
        String text = "주민등록번호: 300301-*******";
        int start = text.indexOf("300301");
        int total = text.codePointCount(0, text.length());
        AiAnalysisResult analyzed = new AiAnalysisResult("1", "r", "hash", "COMPLETED",
                "UNICODE_CODE_POINT", new AiCoverage(true, total, total, 1), null,
                List.of(new AiFinding("PHONE", start, text.length(), .8)), null);
        var result = policy.assess(ScanRequest.full("f", "v", text, "text/plain"),
                true, true, true, analyzed, true);
        assertEquals("COMPLETE", result.details().get("coverage"));
        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict());
    }

    @Test void aiPhonePrefixInsideLongCodeCannotCreateReviewEvidence() {
        String candidate = "010-1234-5678";
        for (String text : List.of("업무 지시 코드: " + candidate + "-A",
                "업무 지시 코드: A-" + candidate)) {
            var result = assessWithAiFinding(text, "PHONE", candidate);
            assertEquals("COMPLETE", result.details().get("coverage"));
            assertEquals(ScanVerdict.NOT_SENSITIVE, result.result().verdict());
            assertTrue(evidence(result).stream().noneMatch(row -> "PHONE".equals(row.get("type"))));
        }
    }

    @Test void aiCardPrefixInsideLongCodeCannotCreateReviewEvidence() {
        String candidate = "4111-1111-1111-1111";
        for (String text : List.of("장비 직렬 코드: " + candidate + "-X",
                "장비 직렬 코드: X-" + candidate)) {
            var result = assessWithAiFinding(text, "CREDIT_CARD", candidate);
            assertEquals("COMPLETE", result.details().get("coverage"));
            assertEquals(ScanVerdict.NOT_SENSITIVE, result.result().verdict());
            assertTrue(evidence(result).stream().noneMatch(row -> "CREDIT_CARD".equals(row.get("type"))));
        }
    }

    @Test void ruleEvidenceKeepsCodePointSpanWhenMlCorroboratesIt() {
        String text = "😀 개인 휴대전화: 010-1111-2222";
        int from = text.codePointCount(0, text.indexOf("010"));
        int to = from + "010-1111-2222".length();
        int total = text.codePointCount(0, text.length());
        AiAnalysisResult analyzed = new AiAnalysisResult("1", "r", "hash", "COMPLETED",
                "UNICODE_CODE_POINT", new AiCoverage(true, total, total, 1), null,
                List.of(new AiFinding("PHONE", from, to, .8)), null);

        var result = policy.assess(ScanRequest.full("synthetic", "v1", text, "text/plain"),
                true, true, true, analyzed, true);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> evidence = (List<Map<String, Object>>) result.details().get("evidence");
        Map<String, Object> phone = evidence.stream()
                .filter(row -> "PHONE".equals(row.get("type"))).findFirst().orElseThrow();
        assertEquals("COMPLETE", result.details().get("ruleCoverage"));
        assertEquals(false, result.details().get("evidenceTruncated"));
        assertEquals("RULE", phone.get("source"));
        assertEquals(true, phone.get("corroborated"));
        assertEquals(from, phone.get("start"));
        assertEquals(to, phone.get("end"));
        assertFalse(result.details().toString().contains("010-1111-2222"));
    }

    @Test void splitResidentNumberRuleAndAiEvidenceMergeAsReview() {
        String candidate = "0407244\ntest\n684088";
        String text = "😀 주민등록번호: " + candidate;
        var result = assessWithAiFinding(text, "RRN", candidate);

        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict());
        assertEquals("COMPLETE", result.details().get("coverage"));
        assertEquals(1, result.details().get("evidenceTotal"));
        Map<String, Object> resident = firstEvidence(result);
        assertEquals("SSN", resident.get("type"));
        assertEquals("RULE", resident.get("source"));
        assertEquals(true, resident.get("corroborated"));
        assertEquals("INVALID_CANDIDATE", resident.get("form"));
        assertEquals("FAIL", resident.get("validation"));
        assertEquals("REVIEW", resident.get("disposition"));
        assertEquals(text.codePointCount(0, text.indexOf(candidate)), resident.get("start"));
        assertEquals(text.codePointCount(0, text.indexOf(candidate) + candidate.length()),
                resident.get("end"));
        assertFalse(result.details().toString().contains(candidate));
    }

    @Test void repeatedSplitResidentFieldMergesRuleAndAiWithoutPromotingEmailDigits() {
        String candidate = "040\ntest724468\ntest4088test";
        String firstEmailPrefix = "89422098";
        String secondEmailPrefix = "894220987272";
        String text = "😀 기록된 값: " + firstEmailPrefix
                + "\n7272@people.cphowtyvmsac.test\n\n민증: " + candidate
                + "\n\n기록된 값: " + secondEmailPrefix
                + "\nTest\n@people.cphowtyvmsac.test";
        int from = text.codePointCount(0, text.indexOf(candidate));
        int to = from + candidate.codePointCount(0, candidate.length());
        int firstFalse = text.codePointCount(0, text.indexOf(firstEmailPrefix));
        int secondFalse = text.codePointCount(0, text.indexOf(secondEmailPrefix));
        int characters = text.codePointCount(0, text.length());
        AiAnalysisResult analyzed = new AiAnalysisResult("1", "r", "hash", "COMPLETED",
                "UNICODE_CODE_POINT", new AiCoverage(true, characters, characters, 1), null,
                List.of(new AiFinding("RRN", firstFalse, firstFalse + 3, .92),
                        new AiFinding("RRN", from, to, .993),
                        new AiFinding("RRN", secondFalse, secondFalse + 9, .696)), null);

        var assessment = policy.assess(ScanRequest.full("synthetic", "v1", text, "text/plain"),
                true, true, true, analyzed, true);
        List<Map<String, Object>> evidence = evidence(assessment);
        List<Map<String, Object>> residents = evidence.stream()
                .filter(row -> "SSN".equals(row.get("type"))).toList();

        assertEquals(ScanVerdict.REVIEW_REQUIRED, assessment.result().verdict());
        assertEquals(1, residents.size());
        Map<String, Object> resident = residents.getFirst();
        assertEquals("RULE", resident.get("source"));
        assertEquals(true, resident.get("corroborated"));
        assertEquals("INVALID_CANDIDATE", resident.get("form"));
        assertEquals("REVIEW", resident.get("disposition"));
        assertEquals(from, resident.get("start"));
        assertEquals(to, resident.get("end"));
        String published = evidence.toString();
        assertFalse(published.contains("040"));
        assertFalse(published.contains("724468"));
        assertFalse(published.contains("4088"));
        assertFalse(published.contains("test"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> firstEvidence(DlpPolicyEngine.Assessment result) {
        List<Map<String, Object>> evidence = evidence(result);
        assertFalse(evidence.isEmpty());
        return evidence.getFirst();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> evidence(DlpPolicyEngine.Assessment result) {
        return (List<Map<String, Object>>) result.details().get("evidence");
    }
}
