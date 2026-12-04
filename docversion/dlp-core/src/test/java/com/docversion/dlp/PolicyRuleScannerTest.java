package com.docversion.dlp;

import com.docversion.dlp.api.EntityForm;
import com.docversion.dlp.api.EvidenceDisposition;
import com.docversion.dlp.api.Finding;
import com.docversion.dlp.api.ScanRequest;
import com.docversion.dlp.api.ScanVerdict;
import com.docversion.dlp.api.ValidationStatus;
import com.docversion.dlp.rule.PolicyRules;
import com.docversion.dlp.scan.PolicyRuleScanner;
import com.docversion.dlp.scan.RuleBasedScanner;
import com.docversion.dlp.scan.ScanCoverage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PolicyRuleScannerTest {
    private final PolicyRuleScanner scanner = new PolicyRuleScanner();

    private PolicyRuleScanner.PolicyScan scan(String text) {
        return scanner.scanPolicy(ScanRequest.full("f", "v", text, "text/plain"));
    }

    private static Finding one(List<Finding> findings, String type) {
        return findings.stream().filter(f -> f.patternName().equals(type)).findFirst().orElseThrow();
    }

    private static Finding at(String text, List<Finding> findings, String value) {
        int offset = text.indexOf(value);
        return findings.stream().filter(f -> f.offset() == offset
                && f.length() == value.length()).findFirst()
                .orElseThrow(() -> new AssertionError(value + " / " + findings));
    }

    @Test
    void labeledNameAndAddressAreLinkedWithoutLeakingTheirValues() {
        String text = "합성 고객 정보\n성명: 가상인물가\n주소: 가상시 예시구 허구로 1\n배송 대상은 위 고객입니다.";
        var result = scan(text);
        Finding name = one(result.result().findings(), "PERSON_NAME");
        Finding address = one(result.result().findings(), "ADDRESS");
        assertEquals("가상인물가", text.substring(name.offset(), name.offset() + name.length()));
        assertEquals("가상시 예시구 허구로 1",
                text.substring(address.offset(), address.offset() + address.length()));
        assertEquals("PRIVATE", name.context());
        assertEquals(name.subjectKey(), address.subjectKey());
        assertEquals(EvidenceDisposition.CONFIRM, name.disposition());
        assertFalse(name.maskedValue().contains("가상인물가"));
        assertFalse(address.maskedValue().contains("허구로"));
    }

    @Test
    void proseNameAndAddressAreDetectedAtOriginalSpans() {
        String text = "합성 서술 기록\n가상인물나 씨가 가상시 예시구 허구로 2에 이사했습니다.\n새 주소로 개인 서류를 보냅니다.";
        var result = scan(text);
        Finding name = one(result.result().findings(), "PERSON_NAME");
        Finding address = one(result.result().findings(), "ADDRESS");
        assertEquals("가상인물나", text.substring(name.offset(), name.offset() + name.length()));
        assertEquals("가상시 예시구 허구로 2",
                text.substring(address.offset(), address.offset() + address.length()));
        assertEquals(name.subjectKey(), address.subjectKey());
    }

    @Test
    void routineBusinessContactsAreIgnoredButEmergencyContactsAreLinked() {
        var business = scan("합성 업무 안내\n담당자: 가상인물다\n업무 이메일: virtualstaff@example.com\n회사 대표 전화: 02-0000-0000\n공개된 업무 안내입니다.");
        assertEquals(EvidenceDisposition.IGNORE,
                one(business.result().findings(), "PERSON_NAME").disposition());
        assertEquals(EvidenceDisposition.IGNORE,
                one(business.result().findings(), "EMAIL").disposition());
        Finding publicPhone = one(business.result().findings(), "PHONE");
        assertEquals("PUBLIC", publicPhone.context());
        assertEquals(EvidenceDisposition.IGNORE, publicPhone.disposition());
        assertEquals(ScanVerdict.NOT_SENSITIVE, business.result().verdict());

        var emergency = scan("합성 긴급 연락 기록\n대상자 성명: 가상인물라\n긴급 휴대전화: 010-0000-0000\n두 항목은 같은 대상자에게 연결됩니다.");
        Finding name = one(emergency.result().findings(), "PERSON_NAME");
        Finding phone = one(emergency.result().findings(), "PHONE");
        assertEquals("EMERGENCY", name.context());
        assertEquals(EvidenceDisposition.CONFIRM, phone.disposition());
        assertEquals(name.subjectKey(), phone.subjectKey());
    }

    @Test
    void routineStaffNumberIsIgnoredEvenWhenItsSubtypeIsUncertain() {
        String text = "처리 메모에서 담당자에게 문자를 보내거나 직접 통화할 때 쓰는 값은 019-0000-0000입니다.";
        Finding phone = one(scan(text).result().findings(), "PHONE");
        assertEquals("BUSINESS", phone.context());
        assertEquals(EvidenceDisposition.IGNORE, phone.disposition());
    }

    @Test
    void phoneFormatValidationDoesNotDependOnItsContext() {
        Finding phone = one(scan("합성 메모: 018-0000-0000").result().findings(), "PHONE");
        assertEquals("UNKNOWN", phone.context());
        assertEquals(ValidationStatus.PASS, phone.validationStatus());
        assertEquals(EvidenceDisposition.REVIEW, phone.disposition());
    }

    @Test
    void explicitPrivateLabelIsNotSuppressedByCompanyWordsOnSameLine() {
        Finding phone = one(scan("개인 회사 대표 전화: 010-1111-2222").result().findings(), "PHONE");
        assertEquals("PRIVATE", phone.context());
        assertEquals(EvidenceDisposition.CONFIRM, phone.disposition());
    }

    @Test
    void visibleMaskedIdentifierCodeMustMatchRequestedType() {
        String foreignCode = "주민등록번호: 300301-5******";
        int start = foreignCode.indexOf("300301");
        assertNull(PolicyRuleScanner.classify(foreignCode, "SSN", start,
                foreignCode.length(), "ML"));
        String residentCode = "외국인등록번호: 300301-1******";
        start = residentCode.indexOf("300301");
        assertNull(PolicyRuleScanner.classify(residentCode, "FOREIGN_REGISTRATION_NUMBER", start,
                residentCode.length(), "ML"));
    }

    @Test
    void separateRecordsDoNotShareSubjectKey() {
        var result = scan("기록 A의 개인 이메일: alpha@example.com\n기록 B의 개인 휴대전화: 010-0000-0000");
        Finding email = one(result.result().findings(), "EMAIL");
        Finding phone = one(result.result().findings(), "PHONE");
        assertNotEquals(email.subjectKey(), phone.subjectKey());
        assertEquals("PRIVATE", email.context());
        assertEquals("PRIVATE", phone.context());
        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict());
    }

    @Test
    void unrelatedLaterBusinessParagraphDoesNotSuppressPrivateReview() {
        var result = scan("연락처: 010-1111-2222\n\n공개된 업무 안내는 다음 문단입니다.");
        Finding phone = one(result.result().findings(), "PHONE");
        assertEquals("UNKNOWN", phone.context());
        assertEquals(EvidenceDisposition.CONFIRM, phone.disposition());
        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict());
    }

    @Test
    void repeatedRecordLetterInDifferentParagraphsDoesNotLinkPeople() {
        var result = scan("기록 A의 개인 이메일: alpha@example.com\n\n"
                + "기록 A의 개인 휴대전화: 010-0000-0000");
        Finding email = one(result.result().findings(), "EMAIL");
        Finding phone = one(result.result().findings(), "PHONE");
        assertNotEquals(email.subjectKey(), phone.subjectKey());
    }

    @Test
    void separateProseSentencesDoNotShareSubjectKey() {
        var result = scan("가상인물가 씨가 가상시 예시구 허구로 1에 이사했습니다. "
                + "가상인물나 씨가 가상시 예시구 허구로 2에 이사했습니다.");
        List<Finding> names = result.result().findings().stream()
                .filter(f -> f.patternName().equals("PERSON_NAME")).toList();
        List<Finding> addresses = result.result().findings().stream()
                .filter(f -> f.patternName().equals("ADDRESS")).toList();
        assertEquals(2, names.size());
        assertEquals(2, addresses.size());
        assertEquals(names.get(0).subjectKey(), addresses.get(0).subjectKey());
        assertEquals(names.get(1).subjectKey(), addresses.get(1).subjectKey());
        assertNotEquals(names.get(0).subjectKey(), names.get(1).subjectKey());
    }

    @Test
    void onePrivateWeakValueNeedsReview() {
        var result = scan("합성 개인 연락 메모\n개인 이메일: lone@example.com\n다른 식별 항목은 기록되지 않았습니다.");
        assertEquals(1, result.result().findings().size());
        assertEquals("PRIVATE", result.result().findings().get(0).context());
        assertNull(result.result().findings().get(0).subjectKey());
        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict());
    }

    @Test
    void fullMaskedInvalidAndForeignNumbersRemainDistinct() {
        var result = scan("주민등록번호: 010203-4567890\n주민등록번호: 861203-1234567\n"
                + "주민등록번호: 300301-*******\n외국인등록번호: 340818-5105704");
        List<Finding> findings = result.result().findings();
        assertEquals(4, findings.size());
        assertEquals(ValidationStatus.PASS, findings.get(0).validationStatus());
        assertEquals(EvidenceDisposition.CONFIRM, findings.get(0).disposition());
        assertEquals(EntityForm.INVALID_CANDIDATE, findings.get(1).form());
        assertEquals(ValidationStatus.FAIL, findings.get(1).validationStatus());
        assertEquals(EntityForm.MASKED, findings.get(2).form());
        assertEquals("FOREIGN_REGISTRATION_NUMBER", findings.get(3).patternName());
        assertEquals(ValidationStatus.UNKNOWN, findings.get(3).validationStatus());
        assertEquals(EvidenceDisposition.REVIEW, findings.get(3).disposition());
    }

    @Test
    void standaloneWordBetweenResidentNumberFragmentsIsReviewEvidence() {
        String text = "개인 보관 기록\n주민등록번호: 0407244\ntest\n684088\n";
        var scan = scan(text);
        Finding candidate = one(scan.result().findings(), "SSN");

        assertEquals(text.indexOf("0407244"), candidate.offset());
        assertEquals("0407244\ntest\n684088".length(), candidate.length());
        assertEquals(EntityForm.INVALID_CANDIDATE, candidate.form());
        assertEquals(ValidationStatus.FAIL, candidate.validationStatus());
        assertEquals(EvidenceDisposition.REVIEW, candidate.disposition());
        assertEquals("OBFUSCATED_IDENTIFIER_CANDIDATE", candidate.reason());
        assertEquals(0, candidate.score());
        assertFalse(candidate.maskedValue().contains("test"));
        assertFalse(candidate.maskedValue().contains("684088"));
        assertEquals(ScanVerdict.REVIEW_REQUIRED, scan.result().verdict());

        Finding mlCandidate = PolicyRuleScanner.classify(text, "SSN", candidate.offset(),
                candidate.offset() + candidate.length(), "ML");
        assertNotNull(mlCandidate);
        assertEquals(EvidenceDisposition.REVIEW, mlCandidate.disposition());

        // The reconstructed digits pass the checksum, but the source still
        // contains an inserted word and cannot be a confirmed full identifier.
        Finding checksumPassing = one(scan("주민등록번호: 0102034\ntest\n567890")
                .result().findings(), "SSN");
        assertEquals(EntityForm.INVALID_CANDIDATE, checksumPassing.form());
        assertEquals(ValidationStatus.FAIL, checksumPassing.validationStatus());
        assertEquals(EvidenceDisposition.REVIEW, checksumPassing.disposition());
    }

    @Test
    void splitNumberOutsideTypedBoundedCandidateIsIgnored() {
        for (String text : List.of(
                "개인 기록: 0407244\ntest\n684088",
                "주민등록번호: 0407244\ntest\n6840889",
                "사번: 0407244\ntest\n684088")) {
            assertTrue(scan(text).result().findings().stream()
                    .noneMatch(f -> f.patternName().equals("SSN")), text);
        }
    }

    @Test
    void repeatedlyInterruptedResidentFieldIsReviewEvidenceWithoutExposingFragments() {
        String value = "040\ntest724468\ntest4088test";
        String text = "기록된 값: 89422098\n7272@people.cphowtyvmsac.test\n"
                + "민증: " + value + "\n\n"
                + "기록된 값: 894220987272\nTest\n@people.cphowtyvmsac.test";
        var policy = scan(text);
        List<Finding> residents = policy.result().findings().stream()
                .filter(f -> f.patternName().equals("SSN")).toList();

        assertEquals(1, residents.size());
        Finding resident = residents.getFirst();
        assertEquals(text.indexOf(value), resident.offset());
        assertEquals(value.length(), resident.length());
        assertEquals(EntityForm.INVALID_CANDIDATE, resident.form());
        assertEquals(ValidationStatus.FAIL, resident.validationStatus());
        assertEquals(EvidenceDisposition.REVIEW, resident.disposition());
        assertEquals(0, resident.score());
        assertFalse(resident.maskedValue().contains("040"));
        assertFalse(resident.maskedValue().contains("724468"));
        assertFalse(resident.maskedValue().contains("4088"));
        assertFalse(resident.maskedValue().contains("test"));
        assertEquals(ScanVerdict.REVIEW_REQUIRED, policy.result().verdict());

        // V18 accepts a bounded typed field even when the inserted word is
        // longer than V17 allowed or appears before the first digit.
        assertEquals(ScanVerdict.REVIEW_REQUIRED,
                scan("주민등록번호: 0407244\nlongerword\n684088").result().verdict());
        assertEquals(ScanVerdict.REVIEW_REQUIRED,
                scan("민증: test040\ntest724468\ntest4088test").result().verdict());
        assertEquals(1, scan("민증: " + value + "\n이메일: help@example.test")
                .result().findings().stream().filter(f -> f.patternName().equals("SSN")).count());

        Finding aiResident = PolicyRuleScanner.classify(text, "SSN", resident.offset(),
                resident.offset() + resident.length(), "ML");
        assertNotNull(aiResident);
        assertEquals(EvidenceDisposition.REVIEW, aiResident.disposition());
        for (String falsePositive : List.of("894", "894220987")) {
            int start = text.indexOf(falsePositive);
            assertNull(PolicyRuleScanner.classify(text, "SSN", start,
                    start + falsePositive.length(), "ML"));
        }
    }

    @Test
    void interruptedResidentCandidateRequiresTypedBoundedFieldAndExactlyThirteenDigits() {
        for (String text : List.of(
                "사번: 040\ntest724468\ntest4088test",
                "민증 040\ntest724468\ntest4088test",
                "민증: 040\ntest724468\ntest4088test9",
                "민증: 040\n" + "x".repeat(40) + "724468\ntest4088test",
                "민증: 040\ntest724468@site.test\ntest4088test",
                "민증: 040\ntest724468\ntest4088test\nmore9")) {
            assertTrue(scan(text).result().findings().stream()
                    .noneMatch(f -> f.patternName().equals("SSN")), text);
        }
        String continued = "민증: 040\ntest724468\ntest4088test\nmore9";
        int start = continued.indexOf("040");
        assertNull(PolicyRuleScanner.classify(continued, "SSN", start,
                start + "040\ntest724468\ntest4088test".length(), "ML"));
    }

    @Test
    void mlCandidatesGetSameChecksAndExplicitNegativesAreIgnored() {
        String account = "internal settlement statement reference\n6545-32633-7085";
        int start = account.indexOf("6545");
        Finding reference = PolicyRuleScanner.classify(account, "BANK_ACCOUNT", start,
                account.length(), "ML");
        assertNotNull(reference);
        assertEquals(EvidenceDisposition.IGNORE, reference.disposition());
        assertEquals("ML", reference.source());
        assertFalse(reference.maskedValue().contains("6545"));

        String missing = "검토할 값: 626-0154-374-1405";
        start = missing.indexOf("626");
        Finding uncertain = PolicyRuleScanner.classify(missing, "BANK_ACCOUNT", start,
                missing.length(), "ML");
        assertNotNull(uncertain);
        assertEquals(EvidenceDisposition.REVIEW, uncertain.disposition());
        assertEquals(ValidationStatus.UNKNOWN, uncertain.validationStatus());

        String explicitAccount = "Korean bank account number\n626-0154-374-1405";
        start = explicitAccount.indexOf("626");
        Finding confirmed = PolicyRuleScanner.classify(explicitAccount, "BANK_ACCOUNT", start,
                explicitAccount.length(), "ML");
        assertNotNull(confirmed);
        assertEquals(EvidenceDisposition.CONFIRM, confirmed.disposition());
    }

    @Test
    void invisibleAndMaskedEmailsNeedReview() {
        String text = "이메일: nbpyqr+950425087215@\u200Bops.uhcpudgoz.example\n"
                + "partly redacted email address: member357469214356***@xphbdjqxgt.example";
        var result = scan(text);
        List<Finding> emails = result.result().findings().stream()
                .filter(f -> f.patternName().equals("EMAIL")).toList();
        assertEquals(2, emails.size());
        assertEquals(EvidenceDisposition.REVIEW, emails.get(0).disposition());
        assertEquals(ValidationStatus.UNKNOWN, emails.get(0).validationStatus());
        assertEquals(EntityForm.MASKED, emails.get(1).form());
    }

    @Test
    void maskedCardIsReviewEvidenceWithoutChecksumConfirmation() {
        Finding card = one(scan("신용카드 번호: 4111-****-****-1111")
                .result().findings(), "CREDIT_CARD");
        assertEquals(EntityForm.MASKED, card.form());
        assertEquals(ValidationStatus.UNKNOWN, card.validationStatus());
        assertEquals(EvidenceDisposition.REVIEW, card.disposition());
        assertEquals(0, card.score());
    }

    @Test
    void immediateNonTargetFieldsOverrideUnrelatedFinancialContext() {
        String text = "송금 계좌 검토 사항\n문서 식별키: 010203-4567890\n창고 위치코드: 626-0154-374-1405";
        Finding id = PolicyRuleScanner.classify(text, "SSN", text.indexOf("010203"),
                text.indexOf("010203") + 14, "ML");
        Finding account = PolicyRuleScanner.classify(text, "BANK_ACCOUNT", text.indexOf("626"),
                text.length(), "ML");
        assertNotNull(id);
        assertNotNull(account);
        assertEquals(EvidenceDisposition.IGNORE, id.disposition());
        assertEquals(EvidenceDisposition.IGNORE, account.disposition());
    }

    @Test
    void nearestFieldLabelWinsWhenMultipleFieldsShareOneLine() {
        String ids = "문서 식별키: 기타값 주민등록번호: 010203-4567890";
        int idStart = ids.indexOf("010203");
        Finding id = PolicyRuleScanner.classify(ids, "SSN", idStart,
                idStart + 14, "ML");
        assertNotNull(id);
        assertEquals(EvidenceDisposition.CONFIRM, id.disposition());

        String accounts = "창고 위치코드: 기타값 계좌번호: 626-0154-374-1405";
        int accountStart = accounts.indexOf("626");
        Finding account = PolicyRuleScanner.classify(accounts, "BANK_ACCOUNT", accountStart,
                accounts.length(), "ML");
        assertNotNull(account);
        assertEquals(EvidenceDisposition.CONFIRM, account.disposition());
    }

    @Test
    void publicContactLineDoesNotInheritLaterPrivateContext() {
        var findings = scan("공개 고객지원: help@example.com, 02-0000-0000\n"
                + "별도 개인 메일: owner@example.com").result().findings();
        List<Finding> emails = findings.stream().filter(f -> f.patternName().equals("EMAIL")).toList();
        assertEquals(2, emails.size());
        assertEquals(EvidenceDisposition.IGNORE, emails.get(0).disposition());
        assertEquals(EvidenceDisposition.CONFIRM, emails.get(1).disposition());
        assertEquals(EvidenceDisposition.IGNORE, one(findings, "PHONE").disposition());
    }

    @Test
    void nestedEmailSuffixIsNotAnIndependentEntity() {
        String text = "개인 이메일: sender@example.com";
        int fullStart = text.indexOf("sender");
        assertNotNull(PolicyRuleScanner.classify(text, "EMAIL", fullStart,
                text.length(), "ML"));
        assertNull(PolicyRuleScanner.classify(text, "EMAIL", fullStart + 1,
                text.length(), "ML"));
    }

    @Test
    void koreanPostpositionAfterEmailDoesNotHideTheEmail() {
        String text = "개인 이메일: sender@example.com은 연락용입니다.";
        int start = text.indexOf("sender");
        int end = start + "sender@example.com".length();
        Finding direct = PolicyRuleScanner.classify(text, "EMAIL", start, end, "ML");
        assertNotNull(direct);
        assertEquals(EvidenceDisposition.CONFIRM, direct.disposition());

        Finding scanned = one(scan(text).result().findings(), "EMAIL");
        assertEquals(start, scanned.offset());
        assertEquals(end - start, scanned.length());
    }

    @Test
    void asciiContinuationAndNestedEmailSubstringRemainRejected() {
        String text = "개인 이메일: sender@example.company";
        int start = text.indexOf("sender");
        int partialEnd = start + "sender@example.com".length();
        assertNull(PolicyRuleScanner.classify(text, "EMAIL", start, partialEnd, "ML"));
        assertNull(PolicyRuleScanner.classify(text, "EMAIL", start + 1,
                text.length(), "ML"));
        assertNotNull(PolicyRuleScanner.classify(text, "EMAIL", start,
                text.length(), "ML"));
    }

    @Test
    void structuredNamesAndQualifiedNarrativeLinkOnlyTheirOwnValues() {
        var record = scan("기록 A: 가상인물다, 개인 휴대전화: 010-1111-2222").result().findings();
        assertEquals(one(record, "PERSON_NAME").subjectKey(), one(record, "PHONE").subjectKey());

        var emergency = scan("긴급 연락\n대상자: 가상인물라\n긴급 연락 이메일: family@example.com\n"
                + "긴급 연락 전화: 010-2222-3333").result().findings();
        assertEquals(one(emergency, "PERSON_NAME").subjectKey(),
                one(emergency, "EMAIL").subjectKey());

        var prose = scan("배송 메모 가상인물은 집이 가상시 예시구 허구로 2에 있습니다. "
                + "개인 이메일: home@example.com.").result().findings();
        assertEquals(one(prose, "PERSON_NAME").subjectKey(),
                one(prose, "ADDRESS").subjectKey());
        assertTrue(scan("배송 메모 고객은 집이 가상시 예시구 허구로 2에 있습니다. "
                + "개인 이메일: home@example.com.").result().findings().stream()
                .noneMatch(f -> f.patternName().equals("PERSON_NAME")));
    }

    @Test
    void addressPlaceholderNeedsImmediateFieldEvidence() {
        Finding example = one(scan("주소 입력 예시 문자열: 가상시 예시구 허구로 2")
                .result().findings(), "ADDRESS");
        Finding residential = one(scan("개인 주소: 가상시 예시구 허구로 2")
                .result().findings(), "ADDRESS");
        assertEquals(EvidenceDisposition.IGNORE, example.disposition());
        assertEquals(EvidenceDisposition.CONFIRM, residential.disposition());
    }

    @Test
    void maskedAccountNeedsItsOwnLabelAndKeepsItsExactSpan() {
        String text = "송금받을 계좌: 123-***-789012";
        var result = scan(text);
        List<Finding> accounts = result.result().findings().stream()
                .filter(f -> f.patternName().equals("BANK_ACCOUNT")).toList();
        assertEquals(1, accounts.size());
        Finding account = accounts.get(0);
        assertEquals(text.indexOf("123-***-789012"), account.offset());
        assertEquals("123-***-789012".length(), account.length());
        assertEquals(EntityForm.MASKED, account.form());
        assertEquals(ValidationStatus.UNKNOWN, account.validationStatus());
        assertEquals(EvidenceDisposition.REVIEW, account.disposition());
        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict());

        String unrelated = "창고 키: 123-***-789012";
        assertTrue(scan(unrelated).result().findings().stream()
                .noneMatch(f -> f.patternName().equals("BANK_ACCOUNT")));
        int partial = text.indexOf("123-***-789012") + 1;
        assertNull(PolicyRuleScanner.classify(text, "BANK_ACCOUNT", partial,
                text.length(), "ML"));
    }

    @Test
    void tableRowsKeepEmergencyAndBusinessContactsSeparate() {
        String header = "구분 | 성명 | 전화 | 이메일\n";
        String text = header + "긴급 개인 | 최서윤 | 010-0000-0003 | seoyun.home@example.invalid\n"
                + "업무 창구 | 정나무 | 02-0000-0000 | desk@example.invalid";
        var findings = scan(text).result().findings();
        List<Finding> names = findings.stream().filter(f -> f.patternName().equals("PERSON_NAME")).toList();
        List<Finding> phones = findings.stream().filter(f -> f.patternName().equals("PHONE")).toList();
        List<Finding> emails = findings.stream().filter(f -> f.patternName().equals("EMAIL")).toList();
        assertEquals(2, names.size());
        assertEquals(2, phones.size());
        assertEquals(2, emails.size());
        assertEquals("EMERGENCY", names.get(0).context());
        assertEquals("BUSINESS", names.get(1).context());
        assertEquals(EvidenceDisposition.IGNORE, phones.get(1).disposition());
        assertEquals(EvidenceDisposition.IGNORE, emails.get(1).disposition());
        assertEquals(ValidationStatus.PASS, phones.get(1).validationStatus());
        assertEquals(ValidationStatus.PASS, emails.get(1).validationStatus());
        assertEquals(names.get(0).subjectKey(), phones.get(0).subjectKey());
        assertEquals(names.get(0).subjectKey(), emails.get(0).subjectKey());
        assertEquals(names.get(1).subjectKey(), phones.get(1).subjectKey());
        assertNotEquals(names.get(0).subjectKey(), names.get(1).subjectKey());
    }

    @Test
    void tableCellExtractionKeepsRowsSeparate() {
        String text = "구분\n성명\n전화\n이메일\n\n긴급 개인\n최서윤\n010-0000-0003\n"
                + "seoyun.home@example.invalid\n\n업무 창구\n정나무\n02-0000-0000\ndesk@example.invalid";
        var findings = scan(text).result().findings();
        List<Finding> names = findings.stream().filter(f -> f.patternName().equals("PERSON_NAME")).toList();
        List<Finding> phones = findings.stream().filter(f -> f.patternName().equals("PHONE")).toList();
        assertEquals(2, names.size());
        assertEquals("EMERGENCY", names.get(0).context());
        assertEquals("BUSINESS", names.get(1).context());
        assertEquals(names.get(0).subjectKey(), phones.get(0).subjectKey());
        assertEquals(names.get(1).subjectKey(), phones.get(1).subjectKey());
        assertNotEquals(names.get(0).subjectKey(), names.get(1).subjectKey());
    }

    @Test
    void unrelatedPublicFieldCannotMakeNextEmailSafe() {
        var result = scan("공개 고객지원: support@example.invalid\n이메일: owner@example.invalid");
        List<Finding> emails = result.result().findings().stream()
                .filter(f -> f.patternName().equals("EMAIL")).toList();
        assertEquals(2, emails.size());
        assertEquals(EvidenceDisposition.IGNORE, emails.get(0).disposition());
        assertEquals("UNKNOWN", emails.get(1).context());
        assertEquals(EvidenceDisposition.CONFIRM, emails.get(1).disposition());
        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict());
    }

    @Test
    void separateRecordsOnOneLineDoNotShareSubject() {
        var findings = scan("기록 A의 개인 이메일: a@example.invalid; "
                + "기록 B의 개인 휴대전화: 010-1111-2222").result().findings();
        Finding email = one(findings, "EMAIL");
        Finding phone = one(findings, "PHONE");
        assertNotNull(email.subjectKey());
        assertNotNull(phone.subjectKey());
        assertNotEquals(email.subjectKey(), phone.subjectKey());
    }

    @Test
    void explicitDifferentFieldDoesNotSuppressNeighboringIdentifier() {
        String text = "문서 키: 900101-1000007, 주민등록번호: 010203-4567890";
        int validStart = text.indexOf("010203");
        Finding valid = PolicyRuleScanner.classify(text, "SSN", validStart,
                validStart + 14, "ML");
        assertNotNull(valid);
        assertEquals(EvidenceDisposition.CONFIRM, valid.disposition());
    }

    @Test
    void privateAndNegatedPublicationWordsNeverClearAnAddress() {
        for (String label : List.of("비공개 거주지 주소", "미공개 개인 주소",
                "공개 아님 개인 주소", "비공식 개인 주소")) {
            Finding address = one(scan(label + ": 가상시 예시구 허구로 14")
                    .result().findings(), "ADDRESS");
            assertEquals("PRIVATE", address.context(), label);
            assertEquals(EvidenceDisposition.CONFIRM, address.disposition(), label);
        }
        var v2 = scan("합성 개인 배송 메모\n비공개 거주지 주소: 가상시 예시구 허구로 14\n"
                + "이 주소와 연결된 성명이나 연락처는 남아 있지 않습니다.");
        assertEquals(ScanVerdict.REVIEW_REQUIRED, v2.result().verdict());
        Finding email = one(scan("공식 유효성 확인 대상 이메일: owner@example.invalid")
                .result().findings(), "EMAIL");
        assertNotEquals("PUBLIC", email.context());
        assertEquals(EvidenceDisposition.CONFIRM, email.disposition());
    }

    @Test
    void publicationBanAndPlanDoNotMakePrivateContactsPublic() {
        for (String phrase : List.of("공개 금지", "공개 예정", "공개할 예정",
                "공개되지 않음", "공개하지 않음")) {
            Finding email = one(scan("개인 연락처 " + phrase + ": owner@example.invalid")
                    .result().findings(), "EMAIL");
            assertEquals("PRIVATE", email.context(), phrase);
            assertEquals(EvidenceDisposition.CONFIRM, email.disposition(), phrase);
        }
        for (String phrase : List.of("공개 금지", "공개 예정",
                "공개되지 않음", "공개하지 않음")) {
            Finding address = one(scan("방문 주소: 가상시 예시구 허구로 14\n위 항목은 " + phrase)
                    .result().findings(), "ADDRESS");
            assertNotEquals("PUBLIC", address.context(), phrase);
            assertEquals(EvidenceDisposition.CONFIRM, address.disposition(), phrase);
        }
    }

    @Test
    void explicitPublicSummaryAppliesBackwardButNotToNextUnlabeledEmail() {
        var directory = scan("가상 기관 안내 창구\n업무 담당자: 예시미래\n"
                + "업무 이메일: office@example.invalid\n대표 전화: 02-0000-1000\n"
                + "방문 주소: 가상시 예시구 허구로 61\n위 항목은 공개된 기관 안내입니다.");
        Finding address = one(directory.result().findings(), "ADDRESS");
        assertEquals("PUBLIC", address.context());
        assertEquals(EvidenceDisposition.IGNORE, address.disposition());
        assertEquals(ScanVerdict.NOT_SENSITIVE, directory.result().verdict());

        var separate = scan("공개 대표 전화: 02-0000-1000\nowner@example.invalid");
        Finding email = one(separate.result().findings(), "EMAIL");
        assertEquals("UNKNOWN", email.context());
        assertEquals(EvidenceDisposition.CONFIRM, email.disposition());
        assertEquals(ScanVerdict.REVIEW_REQUIRED, separate.result().verdict());
    }

    @Test
    void personalPhoneNextToAnAccountIsNotReclassifiedAsAnAccount() {
        String text = "개인 연락처 010-0000-0102와 이메일 sion.home@example.invalid\n"
                + "지급 계좌: 224-006-991240";
        var findings = scan(text).result().findings();
        Finding phone = one(findings, "PHONE");
        assertEquals(text.indexOf("010-0000-0102"), phone.offset());
        assertEquals(EvidenceDisposition.CONFIRM, phone.disposition());
        List<Finding> accounts = findings.stream()
                .filter(f -> f.patternName().equals("BANK_ACCOUNT")).toList();
        assertEquals(1, accounts.size());
        assertEquals(text.indexOf("224-006-991240"), accounts.get(0).offset());
    }

    @Test
    void accountLabeledPhoneShapeRemainsAnAccountOnly() {
        String text = "지급 계좌: 010-1234-5678";
        var findings = scan(text).result().findings();
        assertEquals(1, findings.size());
        assertEquals("BANK_ACCOUNT", findings.get(0).patternName());
        assertEquals(EvidenceDisposition.CONFIRM, findings.get(0).disposition());
        assertEquals(ScanVerdict.SENSITIVE, scan(text).result().verdict());
    }

    @Test
    void parserRowsAcrossTypesAreNonTargetsAndDoNotHideLaterRealFields() {
        String text = "다음 표의 값은 신원·연락처·금융 정보를 뜻하지 않는 프로그램 상수입니다.\n"
                + "검증 항목 | 값\n"
                + "날짜 모양 | 860504-2000008\n"
                + "방문 코드 | 860504-6000003\n"
                + "결제 모양 | 4000 0000 0000 0002\n"
                + "분할 키 | 224-006-991240\n"
                + "전화 모양 | 010-5678-9012\n"
                + "메일 모양 | tag@example.invalid\n"
                + "주소 예시 | 가상시 예시구 허구로 0\n"
                + "주민등록번호: 010203-4567890";
        var findings = scan(text).result().findings();
        assertEquals(1, findings.size(), findings.toString());
        assertEquals("SSN", findings.get(0).patternName());
        assertEquals(text.indexOf("010203-4567890"), findings.get(0).offset());
        assertEquals(EvidenceDisposition.CONFIRM, findings.get(0).disposition());
    }

    @Test
    void parserOutputWithAnExplicitSensitiveFieldIsStillDetected() {
        String text = "주민등록번호 파서 출력: 010203-4567890";
        Finding ssn = one(scan(text).result().findings(), "SSN");
        assertEquals(text.indexOf("010203-4567890"), ssn.offset());
        assertEquals(EvidenceDisposition.CONFIRM, ssn.disposition());
    }

    @Test
    void neighboringNonTargetLabelsDoNotSuppressRealValues() {
        for (String separator : List.of("\n", ", ")) {
            String ssnText = "사번: 12345678" + separator + "주민번호: 010203-4567890";
            Finding ssn = PolicyRuleScanner.classify(ssnText, "SSN",
                    ssnText.indexOf("010203-4567890"), ssnText.length(), "RULE");
            assertNotNull(ssn, ssnText);
            assertEquals(EvidenceDisposition.CONFIRM, ssn.disposition(), ssnText);

            String cardText = "생산 로트: LOT42" + separator
                    + "카드 확인용 시험번호 4000 0000 0000 0002";
            Finding card = PolicyRuleScanner.classify(cardText, "CREDIT_CARD",
                    cardText.indexOf("4000 0000 0000 0002"), cardText.length(), "RULE");
            assertNotNull(card, cardText);
            assertEquals(EvidenceDisposition.CONFIRM, card.disposition(), cardText);

            String accountText = "주문 번호: ORDER42" + separator + "지급 계좌: 224-006-991240";
            Finding account = PolicyRuleScanner.classify(accountText, "BANK_ACCOUNT",
                    accountText.indexOf("224-006-991240"), accountText.length(), "RULE");
            assertNotNull(account, accountText);
            assertEquals(EvidenceDisposition.CONFIRM, account.disposition(), accountText);

            String phoneText = "작업 지시: WO42" + separator + "개인 연락처: 010-1234-5678";
            Finding phone = PolicyRuleScanner.classify(phoneText, "PHONE",
                    phoneText.indexOf("010-1234-5678"), phoneText.length(), "RULE");
            assertNotNull(phone, phoneText);
            assertEquals(EvidenceDisposition.CONFIRM, phone.disposition(), phoneText);
        }
    }

    @Test
    void parserTableEndsAtBlankLineBeforeAnUnlabeledPrivateIdentifier() {
        String text = "다음 표의 값은 개인정보를 뜻하지 않는 프로그램 상수입니다.\n"
                + "분류 | 값\n"
                + "날짜 모양 | 860504-2000008\n"
                + "전화 모양 | 010-5678-9012\n\n"
                + "개인 보관 기록\n010203-4567890";
        var findings = scan(text).result().findings();
        assertEquals(1, findings.size(), findings.toString());
        assertEquals("SSN", findings.get(0).patternName());
        assertEquals(text.indexOf("010203-4567890"), findings.get(0).offset());
        assertEquals(EvidenceDisposition.CONFIRM, findings.get(0).disposition());
    }

    @Test
    void pdfStyleBlankLinesWithinAParserTableDoNotExposeItsCodeRows() {
        String text = "이 목록의 문자열은 개인정보를 뜻하지 않는 프로그램 상수입니다.\n\n"
                + "구분 값\n\n"
                + "방문 코드 파서 860504-6000003\n\n"
                + "분할 키 파서 224-006-991240\n\n"
                + "개인 보관 기록\n010203-4567890";
        var findings = scan(text).result().findings();
        assertEquals(1, findings.size(), findings.toString());
        assertEquals("SSN", findings.get(0).patternName());
        assertEquals(text.indexOf("010203-4567890"), findings.get(0).offset());
    }

    @Test
    void cardQualifierFindsRealCandidateWithoutPromotingParserRow() {
        String text = "카드 확인용 시험번호 4000 0000 0000 0002\n"
                + "결제 모양 파서 | 4000 0000 0000 0002";
        List<Finding> cards = scan(text).result().findings().stream()
                .filter(f -> f.patternName().equals("CREDIT_CARD")).toList();
        assertEquals(1, cards.size());
        assertEquals(text.indexOf("4000 0000 0000 0002"), cards.get(0).offset());
        assertEquals(ValidationStatus.PASS, cards.get(0).validationStatus());
        assertEquals(EvidenceDisposition.CONFIRM, cards.get(0).disposition());
    }

    @Test
    void isolatedPlausibleFinancialNumbersRequireReviewWithoutLocalLabels() {
        var card = scan("4000 0000 0000 0002");
        Finding cardFinding = one(card.result().findings(), "CREDIT_CARD");
        assertEquals(ValidationStatus.PASS, cardFinding.validationStatus());
        assertEquals(EvidenceDisposition.REVIEW, cardFinding.disposition());
        assertEquals(ScanVerdict.REVIEW_REQUIRED, card.result().verdict());

        var account = scan("224-006-991240");
        Finding accountFinding = one(account.result().findings(), "BANK_ACCOUNT");
        assertEquals(EvidenceDisposition.REVIEW, accountFinding.disposition());
        assertEquals(ScanVerdict.REVIEW_REQUIRED, account.result().verdict());
    }

    @Test
    void isolatedHyphenatedCardIsNotAlsoAnAccount() {
        var result = scan("4000-0000-0000-0002");
        assertEquals(1, result.result().findings().size(), result.result().findings().toString());
        Finding card = one(result.result().findings(), "CREDIT_CARD");
        assertEquals(EvidenceDisposition.REVIEW, card.disposition());
        assertEquals(ScanVerdict.REVIEW_REQUIRED, result.result().verdict());
    }

    @Test
    void negatedBuildTokenMailFieldDoesNotHideLaterRealMailboxes() {
        for (String text : List.of(
                "빌드 토큰이며 메일 주소가 아님: build@example.invalid\n개인 이메일: owner@example.invalid",
                "빌드 토큰이며 메일 주소가 아님 build@example.invalid 개인 이메일 owner@example.invalid",
                "빌드 토큰이며 이메일이 아님: build@example.invalid owner@example.invalid")) {
            List<Finding> emails = scan(text).result().findings().stream()
                    .filter(f -> f.patternName().equals("EMAIL")).toList();
            assertEquals(1, emails.size(), text + " -> " + emails);
            assertEquals(text.indexOf("owner@example.invalid"), emails.get(0).offset(), text);
            assertEquals(EvidenceDisposition.CONFIRM, emails.get(0).disposition(), text);
        }
        Finding unlabeled = one(scan("메일 주소가 아님: owner@example.invalid")
                .result().findings(), "EMAIL");
        assertEquals(EvidenceDisposition.CONFIRM, unlabeled.disposition());
        Finding positive = one(scan("빌드 토큰 및 개인 이메일: owner@example.invalid")
                .result().findings(), "EMAIL");
        assertEquals(EvidenceDisposition.CONFIRM, positive.disposition());
    }

    @Test
    void publishedMailAndExplicitBuildTokenRemainNonSensitive() {
        String text = "공개 문의 메일: info@example.invalid\n"
                + "빌드 토큰이며 메일 주소가 아님: build@example.invalid";
        var result = scan(text);
        List<Finding> emails = result.result().findings().stream()
                .filter(f -> f.patternName().equals("EMAIL")).toList();
        assertEquals(1, emails.size(), emails.toString());
        assertEquals(text.indexOf("info@example.invalid"), emails.get(0).offset());
        assertEquals(EvidenceDisposition.IGNORE, emails.get(0).disposition());
        assertEquals(ScanVerdict.NOT_SENSITIVE, result.result().verdict());
    }

    @Test
    void anaphoricLotValueIsIgnoredOnlyWithOneLocalAntecedent() {
        String lot = "앞선 협의에서는 장비 생산 로트 추적값 내용을 확인하기로 했습니다.\n"
                + "보완 자료의 수신 여부는 별도 검토하고 있습니다.\n"
                + "기록된 내용은 «4001-106085-27308»입니다.";
        var result = scan(lot);
        Finding candidate = one(result.result().findings(), "CREDIT_CARD");
        assertEquals(lot.indexOf("4001-106085-27308"), candidate.offset());
        assertEquals("4001-106085-27308".length(), candidate.length());
        assertEquals(ValidationStatus.PASS, candidate.validationStatus());
        assertEquals(EvidenceDisposition.IGNORE, candidate.disposition());
        assertEquals(ScanVerdict.NOT_SENSITIVE, result.result().verdict());

        for (String ambiguous : List.of(
                "장비 생산 로트 추적값을 확인했습니다.\n\n기록된 내용은 «4000 0000 0000 0002»입니다.",
                "장비 생산 로트 추적값을 확인했습니다.\n결제 카드번호를 별도로 기록합니다.\n기록된 내용은 «4000 0000 0000 0002»입니다.",
                "장비 생산 로트 추적값을 확인했습니다.\n기록된 내용은 «4001-106085-27308»입니다. 추가 값은 4000 0000 0000 0002입니다.",
                "기록된 내용은 «4000 0000 0000 0002»입니다.\n이는 장비 생산 로트 추적값입니다.")) {
            List<Finding> cards = scan(ambiguous).result().findings().stream()
                    .filter(f -> f.patternName().equals("CREDIT_CARD")).toList();
            assertFalse(cards.isEmpty(), ambiguous);
            assertTrue(cards.stream().allMatch(f -> f.disposition() == EvidenceDisposition.REVIEW),
                    ambiguous + " -> " + cards);
        }
    }

    @Test
    void lotAntecedentCannotSuppressExplicitCardAccountOrResidentNumber() {
        String text = "장비 생산 로트 추적값을 확인했습니다.\n"
                + "신용카드 번호: 4000 0000 0000 0002\n"
                + "지급 계좌: 224-006-991240\n"
                + "주민번호: 010203-4567890";
        var findings = scan(text).result().findings();
        assertEquals(EvidenceDisposition.CONFIRM, one(findings, "CREDIT_CARD").disposition());
        assertEquals(EvidenceDisposition.CONFIRM, one(findings, "BANK_ACCOUNT").disposition());
        assertEquals(EvidenceDisposition.CONFIRM, one(findings, "SSN").disposition());
    }

    @Test
    void declaredFictionalPropTableExcludesOnlyItsOwnRowsAcrossExtractors() {
        String intro = "다음 표는 배우 개인 정보가 아니라 무대 소품에 붙인 허구의 글자와 숫자입니다.\n";
        String actual = "\n\n개인 보관 기록\n주민등록번호: 010203-4567890";
        for (String table : List.of(
                "\n소품 | 도색 또는 부착 문자\n가짜 출입 배지 | 920615-2000001\n"
                        + "보관함 구획 | 372-090-672145\n전화기 소품 번호 | 010-4321-8765\n"
                        + "우편함 소품 표기 | prop@example.invalid\n"
                        + "무대 배경에 그린 번지 | 강원특별자치도 가상시 체험길 0",
                "\t소품\n\t도색 또는 부착 문자\n\n\t가짜 출입 배지\n\t920615-2000001\n\n"
                        + "\t보관함 구획\n\t372-090-672145\n\n\t전화기 소품 번호\n\t010-4321-8765\n\n"
                        + "\t우편함 소품 표기\n\tprop@example.invalid\n\n"
                        + "\t무대 배경에 그린 번지\n\t강원특별자치도 가상시 체험길 0",
                "\n소품 도색 또는 부착 문자\n\n가짜 출입 배지 920615-2000001\n\n"
                        + "보관함 구획 372-090-672145\n\n전화기 소품 번호 010-4321-8765\n\n"
                        + "우편함 소품 표기 prop@example.invalid\n\n"
                        + "무대 배경에 그린 번지 강원특별자치도 가상시 체험길 0")) {
            String text = intro + table + actual;
            var findings = scan(text).result().findings();
            assertEquals(1, findings.size(), findings.toString());
            assertEquals("SSN", findings.get(0).patternName());
            assertEquals(text.indexOf("010203-4567890"), findings.get(0).offset());
            assertEquals(EvidenceDisposition.CONFIRM, findings.get(0).disposition());
        }
    }

    @Test
    void fictionalPropWordsWithoutTheThreeTableConditionsCannotClearRealValues() {
        String intro = "다음 표는 배우 개인 정보가 아니라 무대 소품에 붙인 허구의 글자와 숫자입니다.\n";
        String header = "소품 | 도색 또는 부착 문자\n";
        for (String text : List.of(
                "무대 소품: 010203-4567890",
                intro + "가짜 출입 배지 | 010203-4567890",
                header + "가짜 출입 배지 | 010203-4567890",
                intro + header + "가짜 배지 | 920615-2000001; 실제 주민등록번호: 010203-4567890",
                intro + header + "가짜 배지 | 920615-2000001\n\n실제 주민등록번호: 010203-4567890")) {
            Finding real = scan(text).result().findings().stream()
                    .filter(f -> f.patternName().equals("SSN")
                            && f.offset() == text.indexOf("010203-4567890"))
                    .findFirst().orElseThrow(() -> new AssertionError(text));
            assertEquals(EvidenceDisposition.CONFIRM, real.disposition(), text);
        }
        Finding card = one(scan("4000 0000 0000 0002").result().findings(), "CREDIT_CARD");
        assertEquals(EvidenceDisposition.REVIEW, card.disposition());
    }

    @Test
    void checksumValidIdentifiersInAPropTableRemainReviewEvidence() {
        String text = "다음 표는 사람의 개인 정보가 아니라 무대 소품에 붙인 허구의 숫자입니다.\n"
                + "소품 | 도색 문자\n가짜 출입 배지 | 010203-4567890\n"
                + "장난감 카드 | 4000 0000 0000 0002";
        var findings = scan(text).result().findings();
        assertEquals(2, findings.size(), findings.toString());
        for (Finding finding : findings) {
            assertEquals(ValidationStatus.PASS, finding.validationStatus());
            assertEquals(EvidenceDisposition.REVIEW, finding.disposition());
        }
        assertEquals(ScanVerdict.REVIEW_REQUIRED, scan(text).result().verdict());
    }

    @Test
    void explicitFinancialFieldsInsideAPropStyledRowRemainCandidates() {
        String prefix = "다음 표는 사람의 개인 정보가 아니라 무대 소품에 붙인 허구의 숫자입니다.\n"
                + "소품 | 도색 문자\n";
        for (String field : List.of("지급 계좌", "은행 계좌")) {
            String text = prefix + "가짜 보관함 | " + field + " 372-090-672145";
            Finding account = one(scan(text).result().findings(), "BANK_ACCOUNT");
            assertEquals(EvidenceDisposition.CONFIRM, account.disposition(), text);
            assertEquals(ScanVerdict.SENSITIVE, scan(text).result().verdict(), text);
        }
        String cardText = prefix + "가짜 배지 | 결제 카드 5555 5555 5555 4445";
        Finding invalidCard = PolicyRuleScanner.classify(cardText, "CREDIT_CARD",
                cardText.indexOf("5555"), cardText.length(), "RULE");
        assertNotNull(invalidCard);
        assertEquals(ValidationStatus.FAIL, invalidCard.validationStatus());
        assertEquals(EvidenceDisposition.REVIEW, invalidCard.disposition());
    }

    @Test
    void pipePropTableEndsAtABlankParagraph() {
        String text = "다음 표는 개인 정보가 아니라 무대 소품에 붙인 허구의 숫자입니다.\n"
                + "소품 | 도색 문자\n가짜 보관함 | 372-090-672145\n\n"
                + "가짜 보관함 | 224-006-991240";
        var findings = scan(text).result().findings();
        assertEquals(1, findings.size(), findings.toString());
        assertEquals(text.indexOf("224-006-991240"), findings.get(0).offset());
        assertEquals(EvidenceDisposition.REVIEW, findings.get(0).disposition());
    }

    @Test
    void pdfStylePublicVenueAndPropRowsRemainNonSensitive() {
        String text = "공연 소품 대여 안내\n\n"
                + "가상 공연장의 공개 담당 한도림에게 대여 문의를 할 때는 대표번호 02-0000-0270 또는 \n\n"
                + "stage.support@example.invalid 를 사용합니다.\n\n"
                + "공개 대여 창구는 경기도 가상시 무대로 90 에 있습니다.\n\n"
                + "다음 표는 배우 개인 정보가 아니라 무대 소품에 붙인 허구의 글자와 숫자입니다.\n\n"
                + "소품 도색 또는 부착 문자\n\n"
                + "가짜 출입 배지 920615-2000001\n\n가짜 체류 배지 920615-6000005\n\n"
                + "장난감 카드 5555 5555 5555 4445\n\n보관함 구획 372-090-672145\n\n"
                + "전화기 소품 번호 010-4321-8765\n\n우편함 소품 표기 prop@example.invalid\n\n"
                + "인형 모델 표기 박별빛\n\n무대 배경에 그린 번지 강원특별자치도 가상시 체험길 0";
        var result = scan(text);
        assertEquals(4, result.result().findings().size(), result.result().findings().toString());
        assertTrue(result.result().findings().stream()
                .allMatch(f -> f.disposition() == EvidenceDisposition.IGNORE));
        assertEquals(ScanVerdict.NOT_SENSITIVE, result.result().verdict());
    }

    @Test
    void oneRecipientNarrativeLinksNameAddressAndBoundedClaimValues() {
        String text = "가상 수하물 보상 접수\n\n이 기록은 탐지 평가를 위해 만든 허구의 사례입니다.\n"
                + "접수번호 BAG 04의 수령인 서은채에게 강원특별자치도 가상시 체험길 27로 반환 상자를 보냅니다.\n"
                + "도착 안내는 본인 휴대전화 010-0000-0231과 개인 메일 eunchae.return@example.invalid로 전달합니다.\n"
                + "보상금은 농협 지급 계좌 372-090-672145로 송금합니다.\n"
                + "본인 확인용 주민등록번호 010203-4567890과 결제 취소 확인용 카드번호 4000 0000 0000 0002입니다.";
        var findings = scan(text).result().findings();
        assertEquals(7, findings.size(), findings.toString());
        Finding name = one(findings, "PERSON_NAME");
        assertEquals(text.indexOf("서은채"), name.offset());
        assertNotNull(name.subjectKey());
        for (Finding finding : findings) {
            assertEquals(name.subjectKey(), finding.subjectKey(), finding.toString());
            assertEquals("PRIVATE", finding.context(), finding.toString());
        }
    }

    @Test
    void pdfLayoutBlankLinesDoNotBreakOneExplicitRecipientRecord() {
        String text = "가상 수하물 보상 접수\n\n"
                + "이 접수 기록은 검증을 위해 만든 합성 사례입니다.\n\n"
                + "접수번호 BAG 04 의 수령인 서은채에게 강원특별자치도 가상시 체험길 27 로 반환 상자를 보냅니다.\n\n"
                + "도착 안내는 본인 휴대전화 010-0000-0231 과 개인 메일 eunchae.return@example.invalid 로\n\n"
                + "전달합니다.\n\n보상금은 농협 지급 계좌 372-090-672145 로 송금합니다.\n\n"
                + "본인 확인용 주민등록번호 010203-4567890 과 결제 취소 확인용 카드번호 4000 0000 0000 0002 도\n\n"
                + "합성 시험 값입니다.";
        var findings = scan(text).result().findings();
        assertEquals(7, findings.size(), findings.toString());
        String owner = one(findings, "PERSON_NAME").subjectKey();
        assertNotNull(owner);
        assertTrue(findings.stream().allMatch(f -> owner.equals(f.subjectKey())), findings.toString());
        assertTrue(findings.stream().allMatch(f -> f.context().equals("PRIVATE")), findings.toString());
    }

    @Test
    void recipientLinksStopAtAnotherRecordOrAnExplicitDifferentPerson() {
        String anchor = "접수번호 BAG 04의 수령인 서은채에게 강원특별자치도 가상시 체험길 27로 보냅니다.\n";
        for (String separator : List.of("별도 쪽지의 ", "다른 사람의 ", "접수번호 BAG 05의 ")) {
            String text = anchor + separator + "개인 이메일: other@example.invalid";
            var findings = scan(text).result().findings();
            Finding name = one(findings, "PERSON_NAME");
            Finding email = one(findings, "EMAIL");
            assertNotEquals(name.subjectKey(), email.subjectKey(), text);
        }
        String nextRecord = anchor + "\n기록 B\n개인 이메일: other@example.invalid";
        var nextFindings = scan(nextRecord).result().findings();
        assertNotEquals(one(nextFindings, "PERSON_NAME").subjectKey(),
                one(nextFindings, "EMAIL").subjectKey());
        String unlabeled = anchor + "\nowner@example.invalid";
        assertNotEquals(one(scan(unlabeled).result().findings(), "PERSON_NAME").subjectKey(),
                one(scan(unlabeled).result().findings(), "EMAIL").subjectKey());
        String newParagraph = anchor + "\n본인 이메일: other@example.invalid";
        var separate = scan(newParagraph).result().findings();
        assertNotEquals(one(separate, "PERSON_NAME").subjectKey(),
                one(separate, "EMAIL").subjectKey());
        String pdfLookingNewSection = "도입\n\n검사 안내\n\n" + anchor
                + "\n참고 메모\n\n본인 확인용 주민등록번호: 010203-4567890";
        var sectionFindings = scan(pdfLookingNewSection).result().findings();
        assertNotEquals(one(sectionFindings, "PERSON_NAME").subjectKey(),
                one(sectionFindings, "SSN").subjectKey());
    }

    @Test
    void wrappedPublicOrAppliesToOneUnlabeledContactOnly() {
        String text = "공개 담당 한도림에게 문의할 때는 대표번호 02-0000-0270 또는 \n\n"
                + "stage.support@example.invalid 를 사용합니다.\n\n"
                + "개인 이메일: owner@example.invalid";
        var findings = scan(text).result().findings();
        Finding publicName = one(findings, "PERSON_NAME");
        assertEquals(EvidenceDisposition.IGNORE, publicName.disposition());
        List<Finding> emails = findings.stream().filter(f -> f.patternName().equals("EMAIL")).toList();
        assertEquals(2, emails.size());
        assertEquals("PUBLIC", emails.get(0).context());
        assertEquals(EvidenceDisposition.IGNORE, emails.get(0).disposition());
        assertEquals("PRIVATE", emails.get(1).context());
        assertEquals(EvidenceDisposition.CONFIRM, emails.get(1).disposition());

        Finding unconnected = one(scan("공개 대표 전화: 02-0000-0270\n\n"
                + "owner@example.invalid").result().findings(), "EMAIL");
        assertEquals("UNKNOWN", unconnected.context());

        String privateNote = "공개 대표 전화: 02-0000-0270 또는\n"
                + "owner@example.invalid\n(개인 이메일입니다)";
        Finding privateMail = one(scan(privateNote).result().findings(), "EMAIL");
        assertNotEquals(EvidenceDisposition.IGNORE, privateMail.disposition());
        assertEquals(ScanVerdict.REVIEW_REQUIRED, scan(privateNote).result().verdict());
        for (String note : List.of("이 주소는 개인 이메일입니다", "본인 이메일입니다")) {
            String described = "공개 대표 전화: 02-0000-0270 또는\n"
                    + "owner@example.invalid\n" + note;
            Finding mail = one(scan(described).result().findings(), "EMAIL");
            assertNotEquals(EvidenceDisposition.IGNORE, mail.disposition(), note);
            assertEquals(ScanVerdict.REVIEW_REQUIRED, scan(described).result().verdict(), note);
        }
    }

    @Test
    void unrelatedWorkNamesDoNotOwnAnUnknownOwnersPrivateAddress() {
        String text = "서로 다른 종이에서 모은 쪽지입니다. 담당자와 같은 사람으로 묶을 근거가 없습니다.\n"
                + "물품 입고 업무: 조유나\n시설 순찰 업무: 류하준\n"
                + "소유자 미상 개인 배송지: 울산광역시 가상구 연극로 14";
        var findings = scan(text).result().findings();
        List<Finding> names = findings.stream().filter(f -> f.patternName().equals("PERSON_NAME")).toList();
        assertEquals(2, names.size(), findings.toString());
        assertTrue(names.stream().allMatch(f -> f.disposition() == EvidenceDisposition.IGNORE));
        Finding address = one(findings, "ADDRESS");
        assertEquals(EvidenceDisposition.REVIEW, address.disposition());
        assertNull(address.subjectKey());
    }

    @Test
    void roleSyntaxDoesNotTurnCommonNounsIntoPersonNames() {
        String text = "공개 담당 고객에게 안내합니다. 수령인 본인에게 가상시 예시구 허구로 4로 보냅니다.";
        assertTrue(scan(text).result().findings().stream()
                .noneMatch(f -> f.patternName().equals("PERSON_NAME")));
    }

    @Test
    void threeColumnPrivateRowsLinkOnlyTheirOwnApplicantsAcrossLayouts() {
        for (String table : List.of(
                "대상 | 지급 정보 | 확인 메모\n"
                        + "한지온 | 은행 계좌 224-006-991240 / 연락 010-1234-5678 | 거주지 서울특별시 가상구 체험로 27, 302호 / 메일 first@example.invalid\n"
                        + "류서린 | 은행 계좌 372-090-672145 / 연락 010-2222-3333 | 거주지 부산광역시 가상구 모형길 14, 2층",
                "\t대상\n\t지급 정보\n\t확인 메모\n\n\t한지온\n\t은행 계좌 224-006-991240\n연락 010-1234-5678\n\t거주지 서울특별시 가상구 체험로 27, 302호\n메일 first@example.invalid\n\n"
                        + "\t류서린\n\t은행 계좌 372-090-672145\n연락 010-2222-3333\n\t거주지 부산광역시 가상구 모형길 14, 2층",
                "대상 지급 정보 확인 메모\n\n한지온 은행 계좌 224-006-991240\n\n연락 010-1234-5678\n\n거주지 서울특별시 가상구 체험로 27, 302호\n\n메일 first@example.invalid\n\n"
                        + "류서린 은행 계좌 372-090-672145\n\n연락 010-2222-3333\n\n거주지 부산광역시 가상구 모형길 14, 2층")) {
            String text = "신청인별 지급 확인표. 두 신청인의 정보를 대조합니다.\n" + table;
            var findings = scan(text).result().findings();
            List<Finding> names = findings.stream().filter(f -> f.patternName().equals("PERSON_NAME")).toList();
            assertEquals(2, names.size(), text + " -> " + findings);
            assertNotEquals(names.get(0).subjectKey(), names.get(1).subjectKey(), text);
            assertEquals("PRIVATE", names.get(0).context(), text);
            assertEquals("PRIVATE", names.get(1).context(), text);
            for (Finding finding : findings) {
                if (finding.offset() >= text.indexOf("한지온") && finding.offset() < text.indexOf("류서린")) {
                    assertEquals(names.get(0).subjectKey(), finding.subjectKey(), finding.toString());
                } else if (finding.offset() >= text.indexOf("류서린")) {
                    assertEquals(names.get(1).subjectKey(), finding.subjectKey(), finding.toString());
                }
            }
            assertEquals(2, findings.stream().filter(f -> f.patternName().equals("BANK_ACCOUNT")).count());
            assertEquals(2, findings.stream().filter(f -> f.patternName().equals("PHONE")).count());
            assertEquals(2, findings.stream().filter(f -> f.patternName().equals("ADDRESS")).count());
            assertEquals("서울특별시 가상구 체험로 27, 302호",
                    text.substring(one(findings, "ADDRESS").offset(),
                            one(findings, "ADDRESS").offset() + one(findings, "ADDRESS").length()));
        }
    }

    @Test
    void publicDirectoryRowsStopBeforePrivateFieldsAndNewSections() {
        for (String table : List.of(
                "담당자 | 공개 연락처 | 부스와 공개 위치\n"
                        + "한지온 | 02-0000-6812 / booth@example.invalid | 종이공방 / 서울특별시 가상구 전시로 8, 1층\n"
                        + "류서린 | 051-000-7218 / wood@example.invalid | 목공방 / 부산광역시 가상구 모형길 21, 4층",
                "\t담당자\n\t공개 연락처\n\t부스와 공개 위치\n\n\t한지온\n\t02-0000-6812\nbooth@example.invalid\n\t종이공방 / 서울특별시 가상구 전시로 8, 1층\n\n"
                        + "\t류서린\n\t051-000-7218\nwood@example.invalid\n\t목공방 / 부산광역시 가상구 모형길 21, 4층",
                "담당자 공개 연락처 부스와 공개 위치\n\n한지온 02-0000-6812\n\nbooth@example.invalid\n\n종이공방 / 서울특별시 가상구 전시로 8, 1층\n\n"
                        + "류서린 051-000-7218\n\nwood@example.invalid\n\n목공방 / 부산광역시 가상구 모형길 21, 4층")) {
            String text = "행사 공개 안내. 방문객에게 게시하는 사업 정보입니다.\n" + table
                    + "\n개인 송금 기록\n실제 고객 개인 이메일: owner@example.invalid\n"
                    + "실제 고객 지급 계좌: 224-006-991240\n실제 고객 휴대전화: 010-3333-4444";
            var findings = scan(text).result().findings();
            long publicNames = findings.stream().filter(f -> f.patternName().equals("PERSON_NAME")
                    && f.disposition() == EvidenceDisposition.IGNORE).count();
            assertEquals(2, publicNames, text + " -> " + findings);
            for (Finding finding : findings) {
                if (finding.offset() >= text.indexOf("한지온")
                        && finding.offset() < text.indexOf("개인 송금 기록")) {
                    assertEquals(EvidenceDisposition.IGNORE, finding.disposition(), finding.toString());
                }
            }
            for (String type : List.of("EMAIL", "BANK_ACCOUNT", "PHONE")) {
                assertTrue(findings.stream().anyMatch(f -> f.patternName().equals(type)
                        && f.offset() > text.indexOf("개인 송금 기록")
                        && f.disposition() != EvidenceDisposition.IGNORE), text + " -> " + findings);
            }
        }
    }

    @Test
    void negatedPublicHeaderAndSummaryCannotClearPrivateValues() {
        for (String prefix : List.of("공개 연락처가 아님. 개인 지급 자료",
                "공개 안내라는 표기는 오류. 개인 지급 자료")) {
            String text = prefix + "\n대상 | 지급 정보 | 확인 메모\n"
                    + "서은채 | 연락 010-3333-4444 | 경기도 가상시 집길 27";
            Finding phone = one(scan(text).result().findings(), "PHONE");
            assertNotEquals(EvidenceDisposition.IGNORE, phone.disposition(), text);
        }
        for (String text : List.of(
                "owner@example.invalid\n위 항목은 공개 연락처가 아닙니다.",
                "owner@example.invalid (공개 연락처가 아닙니다)",
                "owner@example.invalid\n위 항목은 공개 대상이 아닌 연락처입니다.",
                "owner@example.invalid\n위 항목은 공개 안내라고 기재되어 있습니다.\n실제로는 비공개입니다.",
                "개인 이메일 owner@example.invalid (표의 제목만 \"공개 연락처\")")) {
            Finding email = one(scan(text).result().findings(), "EMAIL");
            assertNotEquals(EvidenceDisposition.IGNORE, email.disposition(), text + " -> " + email);
            assertEquals(ScanVerdict.REVIEW_REQUIRED, scan(text).result().verdict(), text);
        }
    }

    @Test
    void phoneAccountAndCardCandidatesKeepLocalLabels() {
        String text = "휴대전화 | 계좌\n010-1234-5678 | 224-006-991240\n"
                + "지급 계좌: 010-4321-8765\n마스킹 카드: 5555-****-****-4444";
        var findings = scan(text).result().findings();
        assertTrue(findings.stream().anyMatch(f -> f.patternName().equals("PHONE")
                && f.offset() == text.indexOf("010-1234-5678")), findings.toString());
        assertTrue(findings.stream().noneMatch(f -> f.patternName().equals("BANK_ACCOUNT")
                && f.offset() == text.indexOf("010-1234-5678")), findings.toString());
        assertTrue(findings.stream().anyMatch(f -> f.patternName().equals("BANK_ACCOUNT")
                && f.offset() == text.indexOf("224-006-991240")), findings.toString());
        assertTrue(findings.stream().anyMatch(f -> f.patternName().equals("BANK_ACCOUNT")
                && f.offset() == text.indexOf("010-4321-8765")), findings.toString());
        Finding masked = one(findings, "CREDIT_CARD");
        assertEquals(text.indexOf("5555-****-****-4444"), masked.offset());
        assertEquals(EntityForm.MASKED, masked.form());
        assertEquals(EvidenceDisposition.REVIEW, masked.disposition());
        assertEquals(EvidenceDisposition.REVIEW,
                one(scan("4000 0000 0000 0002").result().findings(), "CREDIT_CARD").disposition());
    }

    @Test
    void narrativeResidentAndEmergencyContactStaySeparate() {
        String text = "입주 예정자인 이채린은 서울특별시 가상구 모형로 42, 5층에서 나왔습니다. "
                + "본인 연락은 010-1111-2222이며 회신 주소는 resident@example.invalid입니다.\n\n"
                + "비상 연락 대상 한미루에게는 010-2222-3333으로만 연락하세요. "
                + "이 사람의 거처는 인천광역시 가상구 샘플로 6, 203호입니다.";
        var findings = scan(text).result().findings();
        List<Finding> names = findings.stream().filter(f -> f.patternName().equals("PERSON_NAME")).toList();
        assertEquals(2, names.size(), findings.toString());
        assertNotNull(names.get(0).subjectKey());
        assertNotNull(names.get(1).subjectKey());
        assertNotEquals(names.get(0).subjectKey(), names.get(1).subjectKey());
        assertEquals(names.get(0).subjectKey(), one(findings, "EMAIL").subjectKey());
        assertEquals(2, findings.stream().filter(f -> f.patternName().equals("ADDRESS")).count());
    }

    @Test
    void unrelatedPhoneShapedIdentifiersDoNotBecomeContacts() {
        String text = "설치표의 010-1111-2222는 부스 장비 태그입니다.\n"
                + "운행표의 010-3333-4444는 차량 배차번호입니다.\n"
                + "개인 휴대전화: 010-5555-6666";
        var phones = scan(text).result().findings().stream()
                .filter(f -> f.patternName().equals("PHONE")).toList();
        assertEquals(3, phones.size(), phones.toString());
        assertEquals(EvidenceDisposition.IGNORE, phones.get(0).disposition());
        assertEquals(EvidenceDisposition.IGNORE, phones.get(1).disposition());
        assertEquals(EvidenceDisposition.CONFIRM, phones.get(2).disposition());
    }

    @Test
    void newActorAndRecordBoundaryDoNotInheritEarlierSubject() {
        String text = "접수번호 BAG 04의 수령인 서은채에게 강원특별자치도 가상시 체험길 27로 보냅니다.\n"
                + "보상금은 본인 계좌 372-090-672145로 지급합니다.\n"
                + "송금인 김하늘의 개인 이메일: payer@example.invalid";
        var findings = scan(text).result().findings();
        assertNotEquals(one(findings, "PERSON_NAME").subjectKey(), one(findings, "EMAIL").subjectKey());
        String another = "박서린 씨의 개인 거주지는 경기도 가상시 새빛로 12입니다.\n"
                + "다음 기록: 김하늘의 배송 메모.\n그 주소의 개인 이메일: other@example.invalid";
        var otherFindings = scan(another).result().findings();
        assertNotEquals(one(otherFindings, "PERSON_NAME").subjectKey(),
                one(otherFindings, "EMAIL").subjectKey());
    }

    @Test
    void namedVerificationReferencesOnlyTheUniqueEarlierApplicantRow() {
        String text = "신청인별 지급 확인표\n대상 | 지급 정보 | 확인 메모\n"
                + "한지온 | 은행 계좌 224-006-991240 / 연락 010-1111-2222 | 거주지 서울특별시 가상구 모형로 27\n"
                + "류서린 | 은행 계좌 372-090-672145 / 연락 010-3333-4444 | 거주지 부산광역시 가상구 체험길 14\n\n"
                + "한지온 본인확인란의 주민등록번호는 010203-4567890입니다.";
        var findings = scan(text).result().findings();
        List<Finding> names = findings.stream().filter(f -> f.patternName().equals("PERSON_NAME")).toList();
        assertEquals(3, names.size(), findings.toString());
        assertNotEquals(names.get(0).subjectKey(), names.get(1).subjectKey());
        assertEquals(names.get(0).subjectKey(), names.get(2).subjectKey());
        assertEquals(names.get(0).subjectKey(), one(findings, "SSN").subjectKey());
    }

    @Test
    void historicalPublicHeaderDoesNotClearRowsAfterPrivateSectionBreak() {
        for (String layout : List.of(
                "공개 연락처 위치\n대상 | 지급 정보 | 확인 메모\n"
                        + "한도림 | 010-1111-2222 | 경기도 가상시 안내로 6\n"
                        + "개인 송금 기록\n서은채 | 010-3333-4444 | 경기도 가상시 집길 27",
                "공개 연락처 위치\n\t대상\n\t지급 정보\n\t확인 메모\n\n"
                        + "\t한도림\n\t010-1111-2222\n\t경기도 가상시 안내로 6\n\n"
                        + "개인 송금 기록\n\t서은채\n\t010-3333-4444\n\t경기도 가상시 집길 27")) {
            for (String title : List.of("개인 송금 기록", "비공개 개인 기록",
                    "공개되지 않은 개인 기록", "공개 대상이 아닌 개인 기록",
                    "실제 고객 정보", "사적 지급 자료", "입주자 정보",
                    "수령인 연락처", "송금인 정보", "새 거래 명세")) {
                String table = layout.replace("개인 송금 기록", title);
                var findings = scan(table).result().findings();
                Finding privatePhone = findings.stream().filter(f -> f.patternName().equals("PHONE")
                        && f.offset() == table.indexOf("010-3333-4444")).findFirst().orElseThrow();
                assertNotEquals(EvidenceDisposition.IGNORE, privatePhone.disposition(), table);
                assertNotEquals("PUBLIC", privatePhone.context(), table);
                Finding privateAddress = findings.stream().filter(f -> f.patternName().equals("ADDRESS")
                        && f.offset() == table.indexOf("경기도 가상시 집길 27")).findFirst().orElseThrow();
                assertNotEquals(EvidenceDisposition.IGNORE, privateAddress.disposition(), table);
                assertNotEquals("PUBLIC", privateAddress.context(), table);
                assertNotEquals(ScanVerdict.NOT_SENSITIVE, scan(table).result().verdict(), table);
            }
        }
    }

    @Test
    void privateAddressSpanIncludesUnitButStopsBeforeFollowingPhone() {
        String text = "개인 배송지: 강원특별자치도 가상시 체험길 27 101동 202호, "
                + "휴대전화: 010-1234-5678";
        Finding address = one(scan(text).result().findings(), "ADDRESS");
        assertEquals("강원특별자치도 가상시 체험길 27 101동 202호",
                text.substring(address.offset(), address.offset() + address.length()));
        assertEquals(EvidenceDisposition.CONFIRM, address.disposition());
        assertEquals(text.indexOf("010-1234-5678"),
                one(scan(text).result().findings(), "PHONE").offset());
    }

    @Test
    void proseBetweenTableRowsEndsPublicInheritanceEvenWhenItContainsAPhone() {
        String text = "공개 연락처 위치\n대상 | 지급 정보 | 확인 메모\n"
                + "한도림 | 010-1111-2222 | 경기도 가상시 안내로 6\n"
                + "설치표의 010-2222-3333은 장비 태그입니다.\n"
                + "서은채 | 010-3333-4444 | 경기도 가상시 집길 27";
        var findings = scan(text).result().findings();
        Finding phone = findings.stream().filter(f -> f.patternName().equals("PHONE")
                && f.offset() == text.indexOf("010-3333-4444")).findFirst().orElseThrow();
        assertNotEquals(EvidenceDisposition.IGNORE, phone.disposition());
        Finding address = findings.stream().filter(f -> f.patternName().equals("ADDRESS")
                && f.offset() == text.indexOf("경기도 가상시 집길 27")).findFirst().orElseThrow();
        assertNotEquals(EvidenceDisposition.IGNORE, address.disposition());
        assertNotEquals(ScanVerdict.NOT_SENSITIVE, scan(text).result().verdict());
    }

    @Test
    void freshPrivateTableHeaderDoesNotBorrowOlderPublicIntroduction() {
        for (String layout : List.of(
                "공개 연락처 위치\n대상 | 지급 정보 | 확인 메모\n"
                        + "한도림 | 010-1111-2222 | 경기도 가상시 안내로 6\n"
                        + "입주자 정보\n대상 | 지급 정보 | 확인 메모\n"
                        + "서은채 | 010-3333-4444 | 경기도 가상시 집길 27",
                "공개 연락처 위치\n\t대상\n\t지급 정보\n\t확인 메모\n\n"
                        + "\t한도림\n\t010-1111-2222\n\t경기도 가상시 안내로 6\n\n"
                        + "입주자 정보\n\t대상\n\t지급 정보\n\t확인 메모\n\n"
                        + "\t서은채\n\t010-3333-4444\n\t경기도 가상시 집길 27")) {
            var findings = scan(layout).result().findings();
            assertEquals(2, findings.stream().filter(f -> f.patternName().equals("PERSON_NAME")).count(),
                    layout + " -> " + findings);
            Finding publicPhone = findings.stream().filter(f -> f.patternName().equals("PHONE")
                    && f.offset() == layout.indexOf("010-1111-2222")).findFirst().orElseThrow();
            Finding publicAddress = findings.stream().filter(f -> f.patternName().equals("ADDRESS")
                    && f.offset() == layout.indexOf("경기도 가상시 안내로 6")).findFirst().orElseThrow();
            Finding phone = findings.stream().filter(f -> f.patternName().equals("PHONE")
                    && f.offset() == layout.indexOf("010-3333-4444")).findFirst().orElseThrow();
            Finding address = findings.stream().filter(f -> f.patternName().equals("ADDRESS")
                    && f.offset() == layout.indexOf("경기도 가상시 집길 27")).findFirst().orElseThrow();
            assertEquals("PUBLIC", publicPhone.context(), layout);
            assertEquals(EvidenceDisposition.IGNORE, publicPhone.disposition(), layout);
            assertEquals("PUBLIC", publicAddress.context(), layout);
            assertEquals(EvidenceDisposition.IGNORE, publicAddress.disposition(), layout);
            assertEquals("PRIVATE", phone.context(), layout);
            assertNotEquals(EvidenceDisposition.IGNORE, phone.disposition(), layout);
            assertEquals("PRIVATE", address.context(), layout);
            assertNotEquals(EvidenceDisposition.IGNORE, address.disposition(), layout);
            assertEquals(ScanVerdict.REVIEW_REQUIRED, scan(layout).result().verdict(), layout);
        }
    }

    @Test
    void explicitPrivateCellOverridesPublicTableHeaderForItsOwnRow() {
        String text = "행사 공개 안내\n담당자 | 공개 연락처 | 부스와 공개 위치\n"
                + "한도림 | 02-0000-1111 / booth@example.invalid | 경기도 가상시 안내로 6\n"
                + "서은채 | 연락 010-3333-4444 / 개인 이메일 owner@example.invalid | 개인 배송지 경기도 가상시 집길 27";
        var findings = scan(text).result().findings();
        Finding personalEmail = findings.stream().filter(f -> f.patternName().equals("EMAIL")
                && f.offset() == text.indexOf("owner@example.invalid")).findFirst().orElseThrow();
        assertEquals("PRIVATE", personalEmail.context());
        assertNotEquals(EvidenceDisposition.IGNORE, personalEmail.disposition());
        Finding privateAddress = findings.stream().filter(f -> f.patternName().equals("ADDRESS")
                && f.offset() == text.indexOf("경기도 가상시 집길 27")).findFirst().orElseThrow();
        assertEquals("PRIVATE", privateAddress.context());
        assertNotEquals(EvidenceDisposition.IGNORE, privateAddress.disposition());
    }

    @Test
    void privateContactLabelsBeatQuotedPublicTitlesInAnyPosition() {
        for (String type : List.of("EMAIL", "PHONE")) {
            String value = type.equals("EMAIL") ? "owner@example.invalid" : "010-1234-5678";
            List<String> labels = type.equals("EMAIL")
                    ? List.of("개인용 메일", "본인 이메일", "사적 메일")
                    : List.of("개인용 연락처", "본인 전화", "사적 휴대전화");
            for (String label : labels) {
                for (String text : List.of(
                        "\"공개 연락처\"는 임시 표제. " + label + " " + value,
                        label + " " + value + " — \"공개 연락처\"는 임시 표제",
                        label + " (\"공개 연락처\"는 임시 표제): " + value)) {
                    var result = scan(text).result();
                    Finding contact = result.findings().stream()
                            .filter(f -> f.patternName().equals(type)
                                    && f.offset() == text.indexOf(value)
                                    && f.length() == value.length())
                            .findFirst().orElseThrow(() -> new AssertionError(text));
                    assertEquals("PRIVATE", contact.context(), text);
                    assertNotEquals(EvidenceDisposition.IGNORE, contact.disposition(), text);
                    assertNotEquals(ScanVerdict.NOT_SENSITIVE, result.verdict(), text);
                }
            }
        }
        for (String text : List.of("공개 대표 전화: 02-0000-1000",
                "공개 기관 이메일: office@example.invalid")) {
            assertTrue(scan(text).result().findings().stream()
                    .allMatch(f -> f.disposition() == EvidenceDisposition.IGNORE), text);
        }
    }

    @Test
    void postedContactListKeepsEachRecordPublicButNotFollowingPrivateField() {
        for (String spacing : List.of("\n", "\n\n")) {
            String text = "방문객용 공개 안내 채널" + spacing
                    + "- 안내인 김나리: 02-0000-1111 / guide@example.invalid" + spacing
                    + "- 수어 안내인 이서원: 051-000-2222 / sign@example.invalid" + spacing
                    + "개인 신청자 연락처: 010-1111-3333";
            List<Finding> findings = scan(text).result().findings();
            for (String value : List.of("02-0000-1111", "051-000-2222",
                    "guide@example.invalid", "sign@example.invalid")) {
                Finding published = findings.stream().filter(f -> f.offset() == text.indexOf(value))
                        .findFirst().orElseThrow();
                assertEquals("PUBLIC", published.context(), text);
                assertEquals(EvidenceDisposition.IGNORE, published.disposition(), text);
            }
            Finding privatePhone = findings.stream().filter(f -> f.offset() == text.indexOf("010-1111-3333"))
                    .findFirst().orElseThrow();
            assertEquals("PRIVATE", privatePhone.context(), text);
            assertNotEquals(EvidenceDisposition.IGNORE, privatePhone.disposition(), text);
        }
    }

    @Test
    void workOnlyMailboxDoesNotInheritPrivateClaimOrPublicStoreContext() {
        String text = "비공개 청구 기록. 청구인 김나리는 개인 전화 010-1111-2222로 신고했습니다. "
                + "내부 기술자 이서원은 tech@example.invalid로 사진을 받습니다.\n"
                + "공개 매장 전화 02-0000-3333입니다. 작업자 전용 메일 staff@example.invalid는 내부에서 씁니다.";
        List<Finding> findings = scan(text).result().findings();
        for (String value : List.of("tech@example.invalid", "staff@example.invalid")) {
            Finding email = findings.stream().filter(f -> f.offset() == text.indexOf(value))
                    .findFirst().orElseThrow();
            assertEquals("BUSINESS", email.context(), text);
            assertEquals(EvidenceDisposition.IGNORE, email.disposition(), text);
        }
        Finding privatePhone = findings.stream().filter(f -> f.offset() == text.indexOf("010-1111-2222"))
                .findFirst().orElseThrow();
        assertEquals("PRIVATE", privatePhone.context());
        assertEquals(EvidenceDisposition.CONFIRM, privatePhone.disposition());
    }

    @Test
    void workContactScopeStopsAtTheNextCustomerField() {
        for (String text : List.of(
                "직원 전용 업무 이메일: staff@example.invalid\n고객 이메일: owner@example.invalid",
                "작업자 전용 메일 staff@example.invalid\n개인 고객 이메일: owner@example.invalid",
                "직원 전용 전화: 02-0000-1111\n고객 이메일: owner@example.invalid")) {
            List<Finding> findings = scan(text).result().findings();
            Finding owner = findings.stream().filter(f -> f.patternName().equals("EMAIL")
                    && f.offset() == text.indexOf("owner@example.invalid")).findFirst().orElseThrow();
            assertNotEquals(EvidenceDisposition.IGNORE, owner.disposition(), text);
            assertNotEquals("BUSINESS", owner.context(), text);
            assertNotEquals(ScanVerdict.NOT_SENSITIVE, scan(text).result().verdict(), text);
        }
    }

    @Test
    void publishedListScopeStopsAfterAnInterveningCustomerRow() {
        for (String intervening : List.of("고객 이메일: owner@example.invalid", "고객 정보:")) {
            String text = "공개 안내 채널\n안내인 김나리: 02-0000-1111\n"
                    + intervening + "\n연락처: 010-1111-2222";
            List<Finding> findings = scan(text).result().findings();
            Finding phone = findings.stream().filter(f -> f.offset() == text.indexOf("010-1111-2222"))
                    .findFirst().orElseThrow();
            assertNotEquals(EvidenceDisposition.IGNORE, phone.disposition(), text);
            assertNotEquals(ScanVerdict.NOT_SENSITIVE, scan(text).result().verdict(), text);
        }
    }

    @Test
    void quotedOrUncertainPublicationCannotClearCustomerEmail() {
        for (String prefix : List.of(
                "\"공개 연락처\": 이메일 ",
                "\"공개 연락처\"만 적힌 고객 이메일 ",
                "다음 주 공개할 고객 이메일 ",
                "공개할지 검토 중인 고객 이메일 ",
                "공개 검토 중인 고객 이메일 ",
                "공개 여부 미정인 고객 이메일 ")) {
            String text = prefix + "owner@example.invalid";
            Finding email = one(scan(text).result().findings(), "EMAIL");
            assertNotEquals("PUBLIC", email.context(), text);
            assertNotEquals(EvidenceDisposition.IGNORE, email.disposition(), text);
            assertNotEquals(ScanVerdict.NOT_SENSITIVE, scan(text).result().verdict(), text);
        }
    }

    @Test
    void newlyNamedClaimantDoesNotInheritPreviousResidentsSubject() {
        String text = "입주 예정자인 서은채는 경기도 가상시 집길 27에 거주합니다. "
                + "청구인 김나리의 개인 이메일: owner@example.invalid";
        List<Finding> findings = scan(text).result().findings();
        Finding address = one(findings, "ADDRESS");
        Finding claimant = findings.stream().filter(f -> f.patternName().equals("PERSON_NAME")
                && f.offset() == text.indexOf("김나리")).findFirst().orElseThrow();
        Finding email = one(findings, "EMAIL");
        assertNotNull(address.subjectKey());
        assertNotEquals(address.subjectKey(), claimant.subjectKey());
        assertNotEquals(address.subjectKey(), email.subjectKey());
        assertNotEquals(EvidenceDisposition.IGNORE, email.disposition());
    }

    @Test
    void clockPrefixCannotHideRealFinancialField() {
        String text = "접수 경과\n- 09:24 청구인은 환급 계좌로 가상은행 224-006-991240를 제출함.\n"
                + "- 09:40 보증 결제 카드 칸에 4000 0000 0000 0002가 기록됨.\n"
                + "- 10:01 청구인은 개인 휴대전화 010-1111-2222로 회신함.";
        List<Finding> findings = scan(text).result().findings();
        for (String type : List.of("BANK_ACCOUNT", "CREDIT_CARD", "PHONE")) {
            Finding finding = one(findings, type);
            assertEquals(EvidenceDisposition.CONFIRM, finding.disposition(), finding.toString());
        }
    }

    @Test
    void explicitLookalikeLabelsDoNotSuppressSeparateRealValues() {
        String text = "제방 표식 010-2041-8892는 인쇄 묶음 번호입니다.\n"
                + "개인 휴대전화 010-1111-2222는 회신용입니다.\n"
                + "부품의 4111 1111 1111 1111은 브레이크 패드 묶음 번호입니다.\n"
                + "결제 카드 번호: 4000 0000 0000 0002";
        List<Finding> findings = scan(text).result().findings();
        for (String value : List.of("010-2041-8892", "4111 1111 1111 1111")) {
            assertTrue(findings.stream().filter(f -> f.offset() == text.indexOf(value))
                    .allMatch(f -> f.disposition() == EvidenceDisposition.IGNORE), text);
        }
        for (String value : List.of("010-1111-2222", "4000 0000 0000 0002")) {
            assertTrue(findings.stream().anyMatch(f -> f.offset() == text.indexOf(value)
                    && f.disposition() == EvidenceDisposition.CONFIRM), text);
        }
    }

    @Test
    void negatedMarkerClaimDoesNotHideRealAccountOrCard() {
        String text = "고객 계좌: 224-006-991240은 표식이 아니라 실제 계좌입니다.\n"
                + "고객 카드번호: 4000 0000 0000 0002는 부품 코드가 아니라 실제 결제 카드입니다.\n"
                + "고객 휴대전화: 010-1111-2222는 표식이 아니라 실제 회신 연락처입니다.";
        List<Finding> findings = scan(text).result().findings();
        assertEquals(EvidenceDisposition.CONFIRM, one(findings, "BANK_ACCOUNT").disposition());
        assertEquals(EvidenceDisposition.CONFIRM, one(findings, "CREDIT_CARD").disposition());
        assertEquals(EvidenceDisposition.CONFIRM, one(findings, "PHONE").disposition());
    }

    @Test
    void serviceRowLinksOnlyItsOwnNamedCustomerAcrossLayouts() {
        for (String table : List.of(
                "작업 | 인수인 | 연락 및 처리\n녹색 프레임 | 김나리 | 개인 연락 010-1111-2222 / 본인 수령\n"
                        + "접이식 모델 | 이서원 | 연락처 미제출 / 대리 수령 대기",
                "작업\n인수인\n연락 및 처리\n\n녹색 프레임\n김나리\n개인 연락 010-1111-2222 / 본인 수령"
                        + "\n\n접이식 모델\n이서원\n연락처 미제출 / 대리 수령 대기",
                "작업 인수인 연락 및 처리\n\n녹색 프레임 김나리 개인 연락 010-1111-2222 / 본인 수령"
                        + "\n\n접이식 모델 이서원 연락처 미제출 / 대리 수령 대기")) {
            String text = "고객에게 개인 연락처를 게시하지 말라는 서비스 안내.\n" + table;
            List<Finding> findings = scan(text).result().findings();
            Finding first = findings.stream().filter(f -> f.patternName().equals("PERSON_NAME")
                    && f.offset() == text.indexOf("김나리")).findFirst().orElseThrow(() -> new AssertionError(text));
            Finding second = findings.stream().filter(f -> f.patternName().equals("PERSON_NAME")
                    && f.offset() == text.indexOf("이서원")).findFirst().orElseThrow(() -> new AssertionError(text));
            Finding phone = findings.stream().filter(f -> f.patternName().equals("PHONE")
                    && f.offset() == text.indexOf("010-1111-2222")).findFirst().orElseThrow();
            assertEquals("PRIVATE", first.context(), text);
            assertEquals(first.subjectKey(), phone.subjectKey(), text);
            assertNotEquals(first.subjectKey(), second.subjectKey(), text);
            assertNotNull(first.subjectKey(), text);
        }
    }

    @Test
    void publishedGuideColumnsApplyToEveryRowButStopAtPrivateField() {
        String intro = "방문객 누구나 볼 수 있도록 이미 게시한 공식 안내 연락처다.\n\n";
        for (String table : List.of(
                "안내 담당자 | 공개 전화 | 공개 이메일\n"
                        + "김나리 | 010-1111-2222 | guide.a@example.invalid\n"
                        + "이서원 | 010-3333-4444 | guide.b@example.invalid",
                "\t안내 담당자\n\t공개 전화\n\t공개 이메일\n\n"
                        + "\t김나리\n\t010-1111-2222\n\tguide.a@example.invalid\n\n"
                        + "\t이서원\n\t010-3333-4444\n\tguide.b@example.invalid",
                "안내 담당자 공개 전화 공개 이메일\n"
                        + "김나리 010-1111-2222 guide.a@example.invalid\n"
                        + "이서원 010-3333-4444 guide.b@example.invalid")) {
            String text = intro + table + "\n\n고객 개인 이메일: owner@example.invalid";
            List<Finding> findings = scan(text).result().findings();
            for (String value : List.of("김나리", "이서원", "010-1111-2222", "010-3333-4444",
                    "guide.a@example.invalid", "guide.b@example.invalid")) {
                Finding guide = findings.stream().filter(f -> f.offset() == text.indexOf(value))
                        .findFirst().orElseThrow(() -> new AssertionError(text));
                assertEquals("PUBLIC", guide.context(), text);
                assertEquals(EvidenceDisposition.IGNORE, guide.disposition(), text);
            }
            Finding owner = findings.stream().filter(f -> f.offset() == text.indexOf("owner@example.invalid"))
                    .findFirst().orElseThrow();
            assertEquals("PRIVATE", owner.context(), text);
            assertNotEquals(EvidenceDisposition.IGNORE, owner.disposition(), text);
        }
    }

    @Test
    void plannedGuidePublicationDoesNotClearContactTable() {
        String text = "방문객 누구나 볼 수 있도록 다음 주 게시할 예정인 안내 연락처다.\n\n"
                + "안내 담당자 | 공개 전화 | 공개 이메일\n"
                + "김나리 | 010-1111-2222 | guide@example.invalid";
        List<Finding> findings = scan(text).result().findings();
        Finding phone = one(findings, "PHONE");
        Finding email = one(findings, "EMAIL");
        assertNotEquals(EvidenceDisposition.IGNORE, phone.disposition());
        assertNotEquals(EvidenceDisposition.IGNORE, email.disposition());
    }

    @Test
    void repeatedGuideColumnsUnderNewCustomerHeadingDoNotInheritPublication() {
        String text = "방문객 누구나 볼 수 있도록 이미 게시한 공식 안내 연락처다.\n\n"
                + "안내 담당자 | 공개 전화 | 공개 이메일\n"
                + "김나리 | 010-1111-2222 | guide.a@example.invalid\n\n"
                + "고객 개인 연락처 기록\n"
                + "안내 담당자 | 공개 전화 | 공개 이메일\n"
                + "이서원 | 010-3333-4444 | owner@example.invalid";
        List<Finding> findings = scan(text).result().findings();
        for (String value : List.of("이서원", "010-3333-4444", "owner@example.invalid")) {
            Finding privateRow = findings.stream().filter(f -> f.offset() == text.indexOf(value))
                    .findFirst().orElseThrow(() -> new AssertionError(text));
            assertNotEquals("PUBLIC", privateRow.context(), text);
            assertNotEquals(EvidenceDisposition.IGNORE, privateRow.disposition(), text);
        }
        assertNotEquals(ScanVerdict.NOT_SENSITIVE, scan(text).result().verdict());
    }

    @Test
    void printedInventoryCodeColumnDoesNotHideSeparateRealValues() {
        String intro = "아래 숫자는 소품에 인쇄한 재고 식별자다. 개인 연락처나 결제 수단으로 사용하지 않는다.\n\n";
        for (String table : List.of(
                "소품 | 인쇄된 재고 코드\n상자 A | 010-7456-1324\n"
                        + "상자 B | 352-0189-3344-77\n상자 C | 4111-1111-1111-1111",
                "\t소품\n\t인쇄된 재고 코드\n\n\t상자 A\n\t010-7456-1324\n\n"
                        + "\t상자 B\n\t352-0189-3344-77\n\n\t상자 C\n\t4111-1111-1111-1111",
                "소품 인쇄된 재고 코드\n상자 A 010-7456-1324\n"
                        + "상자 B 352-0189-3344-77\n상자 C 4111-1111-1111-1111")) {
            String text = intro + table + "\n\n고객 카드번호: 4000 0000 0000 0002\n"
                    + "고객 휴대전화: 010-1111-2222";
            List<Finding> findings = scan(text).result().findings();
            for (String code : List.of("010-7456-1324", "352-0189-3344-77",
                    "4111-1111-1111-1111")) {
                assertTrue(findings.stream().noneMatch(f -> f.offset() == text.indexOf(code)
                        && f.disposition() != EvidenceDisposition.IGNORE), text);
            }
            for (String real : List.of("4000 0000 0000 0002", "010-1111-2222")) {
                assertTrue(findings.stream().anyMatch(f -> f.offset() == text.indexOf(real)
                        && f.disposition() == EvidenceDisposition.CONFIRM), text);
            }
        }
    }

    @Test
    void inventoryTableWithoutAffirmativeNonUseKeepsCodeShapedValueActive() {
        String text = "아래 숫자는 실제 연락처 및 결제 카드로 사용한다.\n\n"
                + "소품 | 인쇄된 재고 코드\n상자 A | 4111-1111-1111-1111";
        Finding card = one(scan(text).result().findings(), "CREDIT_CARD");
        assertNotEquals(EvidenceDisposition.IGNORE, card.disposition());
    }

    @Test
    void futureQuotedOrContradictedInventoryDeclarationCannotSuppressCard() {
        for (String introduction : List.of(
                "아래 숫자는 소품에 인쇄한 재고 식별자다. 개인 연락처나 결제 수단으로 사용하지 않을 예정이다.",
                "아래 숫자는 소품에 인쇄한 재고 식별자다. 개인 연락처나 결제 수단으로 사용하지 않는다는 설명은 취소됐다.",
                "아래 숫자는 소품에 인쇄한 재고 식별자다. \"개인 연락처나 결제 수단으로 사용하지 않는다\"는 표지만 붙였다.",
                "아래 숫자는 소품에 인쇄한 재고 식별자다. 개인 연락처나 결제 수단으로 사용하지 않는다."
                        + "\n\n정정: 다음 표는 실제 결제 카드 번호를 기록한다.")) {
            String text = introduction + "\n\n소품 | 인쇄된 재고 코드\n상자 A | 4111-1111-1111-1111";
            Finding card = one(scan(text).result().findings(), "CREDIT_CARD");
            assertNotEquals(EvidenceDisposition.IGNORE, card.disposition(), text);
        }
    }

    @Test
    void laterExplicitCorrectionReopensInventoryCardCandidate() {
        String text = "아래 숫자는 소품에 인쇄한 재고 식별자다. "
                + "개인 연락처나 결제 수단으로 사용하지 않는다.\n\n"
                + "소품 | 인쇄된 재고 코드\n"
                + "상자 A | 4111-1111-1111-1111\n\n"
                + "정정: 위 표의 카드형 숫자는 실제 결제 카드 번호로 사용한다.\n"
                + "고객 카드번호: 4000 0000 0000 0002";
        List<Finding> findings = scan(text).result().findings();
        Finding corrected = findings.stream().filter(f -> f.patternName().equals("CREDIT_CARD")
                && f.offset() == text.indexOf("4111-1111-1111-1111")).findFirst().orElseThrow();
        assertNotEquals(EvidenceDisposition.IGNORE, corrected.disposition());
        Finding distinctReal = findings.stream().filter(f -> f.patternName().equals("CREDIT_CARD")
                && f.offset() == text.indexOf("4000 0000 0000 0002")).findFirst().orElseThrow();
        assertEquals(EvidenceDisposition.CONFIRM, distinctReal.disposition());
    }

    @Test
    void laterTableCorrectionCannotDependOnOneVerbEnding() {
        String table = "아래 숫자는 소품에 인쇄한 재고 식별자다. "
                + "개인 연락처나 결제 수단으로 사용하지 않는다.\n\n"
                + "소품 | 인쇄된 재고 코드\n상자 A | 4111-1111-1111-1111\n\n";
        for (String correction : List.of(
                "정정: 위 표의 카드형 숫자는 실제 결제 카드 번호다.",
                "정정: 위 표의 카드형 숫자는 실제 결제 카드 번호입니다.",
                "정정: 위 표의 카드형 숫자가 실제 결제 카드 번호인지 확인 중이다.",
                "정정: '위 표의 카드형 숫자는 실제 결제 카드 번호다'라는 설명을 검토 중이다.")) {
            String text = table + correction;
            Finding card = one(scan(text).result().findings(), "CREDIT_CARD");
            assertNotEquals(EvidenceDisposition.IGNORE, card.disposition(), text);
        }
        assertTrue(scan(table + "정정: 문서 제목의 오탈자만 수정했다.")
                .result().findings().stream().noneMatch(f -> f.patternName().equals("CREDIT_CARD")
                        && f.disposition() != EvidenceDisposition.IGNORE));
    }

    @Test
    void explicitPaymentFieldWithinInventorySectionStaysActive() {
        String text = "아래 숫자는 소품에 인쇄한 재고 식별자다. "
                + "개인 연락처나 결제 수단으로 사용하지 않는다.\n\n"
                + "소품 | 인쇄된 재고 코드\n"
                + "상자 A | 4111-1111-1111-1111\n"
                + "상자 B | 실제 결제 카드 번호: 4000 0000 0000 0002";
        List<Finding> findings = scan(text).result().findings();
        assertTrue(findings.stream().noneMatch(f -> f.offset() == text.indexOf("4111-1111-1111-1111")
                && f.disposition() != EvidenceDisposition.IGNORE));
        assertTrue(findings.stream().anyMatch(f -> f.offset() == text.indexOf("4000 0000 0000 0002")
                && f.patternName().equals("CREDIT_CARD")
                && f.disposition() == EvidenceDisposition.CONFIRM));
    }

    @Test
    void publicStaffReplyWithErrorNounIsWorkContactOnlyOnItsLine() {
        String text = "공개 담당자 서하루에게 목록 오류를 보내려면 archive@example.invalid로 연락한다.\n"
                + "고객 개인 이메일: owner@example.invalid";
        List<Finding> findings = scan(text).result().findings();
        for (String value : List.of("서하루", "archive@example.invalid")) {
            Finding work = findings.stream().filter(f -> f.offset() == text.indexOf(value))
                    .findFirst().orElseThrow();
            assertEquals("BUSINESS", work.context());
            assertEquals(EvidenceDisposition.IGNORE, work.disposition());
        }
        Finding owner = findings.stream().filter(f -> f.offset() == text.indexOf("owner@example.invalid"))
                .findFirst().orElseThrow();
        assertEquals("PRIVATE", owner.context());
        assertNotEquals(EvidenceDisposition.IGNORE, owner.disposition());
    }

    @Test
    void adjacentResidenceAndPersonalPhoneLinkOneNamedPersonOnly() {
        String text = "개인 물품 보관 기록.\n\n"
                + "김나리 씨는 상자를 옮겼다. 새 거처는 가상시 예시구 별길 18, 202호라고 적었다.\n\n"
                + "상자를 찾을 때는 본인 휴대전화 010-1111-2222로 연락해 달라고 했다.";
        List<Finding> findings = scan(text).result().findings();
        Finding name = one(findings, "PERSON_NAME");
        Finding address = one(findings, "ADDRESS");
        Finding phone = one(findings, "PHONE");
        assertEquals("PRIVATE", name.context());
        assertEquals("PRIVATE", address.context());
        assertEquals("PRIVATE", phone.context());
        assertNotNull(name.subjectKey());
        assertEquals(name.subjectKey(), address.subjectKey());
        assertEquals(name.subjectKey(), phone.subjectKey());

        String separate = "김나리 씨는 상자를 옮겼다. 새 거처는 가상시 예시구 별길 18, 202호라고 적었다.\n\n"
                + "청구인 이서원에게는 본인 휴대전화 010-3333-4444로 연락한다.";
        List<Finding> separateFindings = scan(separate).result().findings();
        Finding separatePhone = one(separateFindings, "PHONE");
        assertNull(separatePhone.subjectKey());

        for (String nextOwner : List.of(
                "이서원의 본인 휴대전화 010-3333-4444로 연락해 달라고 했다.",
                "이서원 본인 휴대전화 010-3333-4444로 연락해 달라고 했다.",
                "이서원에게는 본인 휴대전화 010-3333-4444로 연락해 달라고 했다.")) {
            String otherText = "김나리 씨는 상자를 옮겼다. 새 거처는 가상시 예시구 별길 18, 202호라고 적었다.\n\n"
                    + nextOwner;
            List<Finding> otherFindings = scan(otherText).result().findings();
            Finding firstName = one(otherFindings, "PERSON_NAME");
            Finding otherPhone = one(otherFindings, "PHONE");
            assertFalse(firstName.subjectKey() != null
                    && firstName.subjectKey().equals(otherPhone.subjectKey()), otherText);
        }
    }

    @Test
    void separatePersonNameCellsDoNotClaimNearbyFinancialValues() {
        for (String table : List.of(
                "항목 | 기재 내용\n운송인 성명 | 김나리\n반환 수령인 성명 | 이서원\n"
                        + "보증 카드번호 | 4000 0000 0000 0002\n가상은행 환급 계좌 | 224-006-991240",
                "\t항목\n\t기재 내용\n\n\t운송인 성명\n\t김나리\n\n"
                        + "\t반환 수령인 성명\n\t이서원\n\n\t보증 카드번호\n"
                        + "\t4000 0000 0000 0002\n\n\t가상은행 환급 계좌\n\t224-006-991240",
                "항목 기재 내용\n운송인 성명 김나리\n반환 수령인 성명 이서원\n"
                        + "보증 카드번호 4000 0000 0000 0002\n가상은행 환급 계좌 224-006-991240")) {
            List<Finding> findings = scan(table).result().findings();
            Finding first = findings.stream().filter(f -> f.patternName().equals("PERSON_NAME")
                    && f.offset() == table.indexOf("김나리")).findFirst().orElseThrow();
            Finding second = findings.stream().filter(f -> f.patternName().equals("PERSON_NAME")
                    && f.offset() == table.indexOf("이서원")).findFirst().orElseThrow();
            assertNotNull(first.subjectKey());
            assertNotNull(second.subjectKey());
            assertNotEquals(first.subjectKey(), second.subjectKey());
            for (String type : List.of("CREDIT_CARD", "BANK_ACCOUNT")) {
                Finding financial = one(findings, type);
                assertNotEquals(first.subjectKey(), financial.subjectKey());
                assertNotEquals(second.subjectKey(), financial.subjectKey());
            }
        }
    }

    @Test
    void v12WholeCodeBoundaryRejectsRuleAndAiPrefixesButKeepsIndependentValues() {
        String text = "물품 코드: LOT-010-1234-5678-REV\n"
                + "물품 코드: ITEM-4111-1111-1111-1111-X\n"
                + "물품 코드: PRE-010-2222-3333\n"
                + "물품 코드: 010-4444-5555-POST\n"
                + "고객 전화: 010-3333-4444. 다음 항목\n"
                + "고객 카드번호: 4000 0000 0000 0002";
        PolicyRuleScanner.PreparedDocument prepared = PolicyRuleScanner.prepare(text);
        var result = scanner.scanPolicy(ScanRequest.full("f", "v", text, "text/plain"), prepared);
        int falsePhone = text.indexOf("010-1234-5678");
        int falseCard = text.indexOf("4111-1111-1111-1111");
        int prefixPhone = text.indexOf("010-2222-3333");
        int suffixPhone = text.indexOf("010-4444-5555");
        assertNull(prepared.classifyCandidate("PHONE", falsePhone, falsePhone + 13, "ML"));
        assertNull(prepared.classifyCandidate("CREDIT_CARD", falseCard, falseCard + 19, "ML"));
        assertNull(prepared.classifyCandidate("PHONE", prefixPhone, prefixPhone + 13, "ML"));
        assertNull(prepared.classifyCandidate("PHONE", suffixPhone, suffixPhone + 13, "ML"));
        assertTrue(result.result().findings().stream().noneMatch(f ->
                (f.offset() < falsePhone + 13 && f.offset() + f.length() > falsePhone)
                        || (f.offset() < falseCard + 19 && f.offset() + f.length() > falseCard)
                        || (f.offset() < prefixPhone + 13 && f.offset() + f.length() > prefixPhone)
                        || (f.offset() < suffixPhone + 13 && f.offset() + f.length() > suffixPhone)));
        for (String value : List.of("010-3333-4444", "4000 0000 0000 0002")) {
            assertTrue(result.result().findings().stream().anyMatch(f ->
                    f.offset() == text.indexOf(value) && f.disposition() == EvidenceDisposition.CONFIRM),
                    value);
        }
    }

    @Test
    void v12FourColumnPostedContactsStopAtPrivateFieldAcrossLayouts() {
        for (String table : List.of(
                "구분 | 담당자 | 공개 전화 | 공개 이메일\n"
                        + "안내1 | 한지온 | 010-1111-2222 | first@example.invalid\n"
                        + "안내2 | 류서린 | 010-3333-4444 | second@example.invalid",
                "구분\n담당자\n공개 전화\n공개 이메일\n\n"
                        + "안내1\n한지온\n010-1111-2222\nfirst@example.invalid\n\n"
                        + "안내2\n류서린\n010-3333-4444\nsecond@example.invalid",
                "구분 담당자 공개 전화 공개 이메일\n"
                        + "안내1 한지온 010-1111-2222 first@example.invalid\n"
                        + "안내2 류서린 010-3333-4444 second@example.invalid")) {
            String text = "방문객이 이미 볼 수 있도록 게시한 공식 안내 연락처입니다.\n"
                    + table + "\n\n고객 개인 이메일: owner@example.invalid";
            var findings = scan(text).result().findings();
            for (String value : List.of("한지온", "류서린", "010-1111-2222",
                    "010-3333-4444", "first@example.invalid", "second@example.invalid")) {
                Finding publicValue = findings.stream().filter(f -> f.offset() == text.indexOf(value))
                        .findFirst().orElseThrow(() -> new AssertionError(value + " / " + text
                                + " / " + findings));
                assertEquals("PUBLIC", publicValue.context(), text);
                assertEquals(EvidenceDisposition.IGNORE, publicValue.disposition(), text);
            }
            Finding first = findings.stream().filter(f -> f.offset() == text.indexOf("한지온"))
                    .findFirst().orElseThrow();
            Finding second = findings.stream().filter(f -> f.offset() == text.indexOf("류서린"))
                    .findFirst().orElseThrow();
            assertNotNull(first.subjectKey(), text);
            assertNotEquals(first.subjectKey(), second.subjectKey(), text);
            Finding privateValue = findings.stream().filter(f ->
                    f.offset() == text.indexOf("owner@example.invalid")).findFirst().orElseThrow();
            assertEquals("PRIVATE", privateValue.context(), text);
            assertNotEquals(EvidenceDisposition.IGNORE, privateValue.disposition(), text);
        }
    }

    @Test
    void v12PlannedPublicationCannotClearFourColumnRows() {
        String text = "방문객에게 다음 달 게시할 예정인 연락처 표입니다.\n"
                + "구분 | 담당자 | 공개 전화 | 공개 이메일\n"
                + "안내1 | 한지온 | 010-1111-2222 | first@example.invalid";
        var findings = scan(text).result().findings();
        for (String value : List.of("010-1111-2222", "first@example.invalid")) {
            Finding finding = findings.stream().filter(f -> f.offset() == text.indexOf(value))
                    .findFirst().orElseThrow();
            assertNotEquals(EvidenceDisposition.IGNORE, finding.disposition(), text);
        }
    }

    @Test
    void v12WorkRowDoesNotConsumeAnonymousPersonalMemo() {
        String text = "내부 업무 연락표\n업무 역할 | 이름 | 공개 내선\n"
                + "안내팀 | 한지온 | 02-1234-5678\n"
                + "기술팀 | 류서린 | 051-123-4567\n\n"
                + "소유자 미상 개인 전화: 010-3333-4444";
        var findings = scan(text).result().findings();
        for (String value : List.of("한지온", "류서린", "02-1234-5678", "051-123-4567")) {
            Finding work = findings.stream().filter(f -> f.offset() == text.indexOf(value))
                    .findFirst().orElseThrow();
            assertEquals("BUSINESS", work.context());
            assertEquals(EvidenceDisposition.IGNORE, work.disposition());
        }
        Finding unknown = findings.stream().filter(f -> f.offset() == text.indexOf("010-3333-4444"))
                .findFirst().orElseThrow();
        assertEquals("PRIVATE", unknown.context());
        assertEquals(EvidenceDisposition.REVIEW, unknown.disposition());
        assertNull(unknown.subjectKey());
    }

    @Test
    void v12TypedNamesLinkOneOwnerButNotAnotherActorOrBagCard() {
        String text = "신청인 이름: 한지온\n"
                + "신청인 주소: 서울특별시 가상구 체험로 27\n"
                + "신청인 휴대전화: 010-1111-2222\n"
                + "발신자 전화: 010-3333-4444\n"
                + "가방 안 카드번호: 4000 0000 0000 0002";
        var findings = scan(text).result().findings();
        Finding name = one(findings, "PERSON_NAME");
        Finding address = one(findings, "ADDRESS");
        Finding ownerPhone = findings.stream().filter(f -> f.offset() == text.indexOf("010-1111-2222"))
                .findFirst().orElseThrow();
        Finding senderPhone = findings.stream().filter(f -> f.offset() == text.indexOf("010-3333-4444"))
                .findFirst().orElseThrow();
        Finding bagCard = one(findings, "CREDIT_CARD");
        assertNotNull(name.subjectKey());
        assertEquals(name.subjectKey(), address.subjectKey());
        assertEquals(name.subjectKey(), ownerPhone.subjectKey());
        assertNull(senderPhone.subjectKey());
        assertNull(bagCard.subjectKey());
        assertNotEquals(EvidenceDisposition.IGNORE, bagCard.disposition());
    }

    @Test
    void v12OnlyTypedCardVariantsAndExplicitNonpersonExamplesAreAdded() {
        String text = "교육용 가상 예시이며 실제 사람이나 결제에 사용하지 않습니다.\n"
                + "카드번호 예시: 4111-1111-1111-1111\n\n"
                + "고객 카드번호: 4111-**11-**11-1111\n"
                + "고객 카드번호: 4000 0000 0000 0003\n"
                + "무라벨 숫자 4000 0000 0000 0003";
        var findings = scan(text).result().findings();
        Finding example = findings.stream().filter(f -> f.offset() == text.indexOf("4111-1111-1111-1111"))
                .findFirst().orElseThrow();
        assertEquals(EvidenceDisposition.IGNORE, example.disposition());
        Finding masked = findings.stream().filter(f -> f.offset() == text.indexOf("4111-**11-**11-1111"))
                .findFirst().orElseThrow();
        assertEquals(EntityForm.MASKED, masked.form());
        assertEquals(ValidationStatus.UNKNOWN, masked.validationStatus());
        assertEquals(EvidenceDisposition.REVIEW, masked.disposition());
        Finding invalid = findings.stream().filter(f -> f.offset() == text.indexOf("4000 0000 0000 0003"))
                .findFirst().orElseThrow();
        assertEquals(EntityForm.INVALID_CANDIDATE, invalid.form());
        assertEquals(ValidationStatus.FAIL, invalid.validationStatus());
        assertEquals(EvidenceDisposition.REVIEW, invalid.disposition());
        assertTrue(findings.stream().noneMatch(f -> f.offset() == text.lastIndexOf("4000 0000 0000 0003")));
    }

    @Test
    void v12OfficialFacilityAddressDoesNotClaimPersonalField() {
        String text = "현재 게시 중인 공식 방문객 안내\n"
                + "대표 전화: 02-1234-5678\n"
                + "시설 주소: 서울특별시 가상구 체험로 27\n"
                + "고객 개인 전화: 010-1111-2222";
        var findings = scan(text).result().findings();
        Finding officialPhone = findings.stream().filter(f -> f.offset() == text.indexOf("02-1234-5678"))
                .findFirst().orElseThrow();
        Finding facility = one(findings, "ADDRESS");
        Finding personal = findings.stream().filter(f -> f.offset() == text.indexOf("010-1111-2222"))
                .findFirst().orElseThrow();
        assertEquals("PUBLIC", officialPhone.context());
        assertEquals(EvidenceDisposition.IGNORE, officialPhone.disposition());
        assertEquals("PUBLIC", facility.context());
        assertEquals(EvidenceDisposition.IGNORE, facility.disposition());
        assertNotEquals(officialPhone.subjectKey(), facility.subjectKey());
        assertEquals("PRIVATE", personal.context());
        assertNotEquals(EvidenceDisposition.IGNORE, personal.disposition());
    }

    @Test
    void v12PreparedDocumentKeepsPartialCoverageForLongInput() {
        String text = "a".repeat(5_000_001);
        ScanRequest request = ScanRequest.full("f", "v", text, "text/plain");
        PolicyRuleScanner.PreparedDocument prepared = PolicyRuleScanner.prepare(request);
        var result = scanner.scanPolicy(request, prepared);
        assertEquals(ScanCoverage.PARTIAL, result.coverage());
        assertEquals(ScanVerdict.UNDETERMINED, result.result().verdict());
    }

    @Test
    void v12RoleFieldsAreNotPersonNamesAndNarrativeNameEndsBeforeParticle() {
        for (String text : List.of(
                "신청인 주민등록번호는 940731-1724062\n신청인 성명: 마루온",
                "운송인 성명\n온마루\n\n운송인 주민등록번호\n040917-4000004",
                "기사 기록에는 수취인 이름으로 마루온이 있고 주소는 대전광역시 안개구 은빛로 73으로 적혀 있다.")) {
            var findings = scan(text).result().findings();
            assertTrue(findings.stream().noneMatch(f -> f.patternName().equals("PERSON_NAME")
                    && List.of("주민등록번호", "성명").contains(
                    text.substring(f.offset(), f.offset() + f.length()))), text);
            if (text.contains("마루온")) {
                at(text, findings, "마루온");
                assertTrue(findings.stream().noneMatch(f -> f.patternName().equals("PERSON_NAME")
                        && text.substring(f.offset(), f.offset() + f.length()).equals("마루온이")), text);
            }
        }
    }

    @Test
    void v12VerificationCellNeedsAdjacentPersonalClue() {
        for (String separator : List.of(" | ", "\n", "\n\n\t")) {
            String text = "검증표\n개인 단서" + separator + "최이든 서명란의 이름만 확인됨";
            at(text, scan(text).result().findings(), "최이든");
        }
        String unrelated = "개인 단서\n\n다른 기록 항목\n최이든 서명란의 이름만 확인됨";
        assertTrue(scan(unrelated).result().findings().stream()
                .noneMatch(f -> f.patternName().equals("PERSON_NAME")), unrelated);
    }

    @Test
    void v12AdjacentDocxCardLabelAdmitsInvalidCandidateOnly() {
        String text = "접수\nR33\n보증 카드번호\n4111-1111-1111-1112\n\n"
                + "무라벨 숫자\n4111-1111-1111-1112";
        var findings = scan(text).result().findings();
        Finding card = at(text, findings, "4111-1111-1111-1112");
        assertEquals(EntityForm.INVALID_CANDIDATE, card.form());
        assertEquals(ValidationStatus.FAIL, card.validationStatus());
        assertEquals("PRIVATE", card.context());
        assertTrue(findings.stream().noneMatch(f -> f.patternName().equals("CREDIT_CARD")
                && f.offset() == text.lastIndexOf("4111-1111-1111-1112")));
    }

    @Test
    void v12PdfApplicantFieldsStayPrivateAndShareOnlyApplicant() {
        String text = "상담 예약 확인서\n\n신청인: 별하늬\n\n"
                + "외국인등록번호 표기: 920614-5******\n\n"
                + "취소금 환급계좌: 가상은하은행 327-84-190256\n\n"
                + "개인 연락처: 010-4637-8251\n\n"
                + "거주지: 서울특별시 모래구 초승길 28\n\n"
                + "통역사의 사무실 이메일: office@example.invalid";
        var findings = scan(text).result().findings();
        Finding owner = at(text, findings, "별하늬");
        assertNotNull(owner.subjectKey());
        for (String value : List.of("920614-5******", "327-84-190256",
                "010-4637-8251", "서울특별시 모래구 초승길 28")) {
            Finding owned = at(text, findings, value);
            assertEquals("PRIVATE", owned.context(), value);
            assertEquals(owner.subjectKey(), owned.subjectKey(), value);
        }
        Finding office = at(text, findings, "office@example.invalid");
        assertNotEquals(owner.subjectKey(), office.subjectKey());
    }

    @Test
    void v12AnonymousCallerDoesNotOwnRecipientNarrative() {
        String text = "발신자는 본인을 밝히지 않았다. 통화 중 읽은 번호 010-8854-1632 는"
                + " 수취인 번호라고 확인되지 않았다.\n\n"
                + "기사의 배송표에는 수취인 이름으로 마루온이 있고 주소는"
                + " 대전광역시 안개구 은빛로 73으로 적혀 있다.";
        var findings = scan(text).result().findings();
        Finding anonymous = at(text, findings, "010-8854-1632");
        Finding name = at(text, findings, "마루온");
        Finding address = at(text, findings, "대전광역시 안개구 은빛로 73");
        assertEquals("UNKNOWN", anonymous.context());
        assertNull(anonymous.subjectKey());
        assertNotNull(name.subjectKey());
        assertEquals(name.subjectKey(), address.subjectKey());
        assertEquals("PRIVATE", name.context());
    }

    @Test
    void v12PostedWorkRowsAndDetachedMemoKeepTheirScopes() {
        for (String table : List.of(
                "업무 구분 | 직원 | 공개 내선\n열쇠 접수 | 다온율 | 02-735-2410\n"
                        + "반납 확인 | 이슬결 | 02-735-2411",
                "업무 구분\n직원\n공개 내선\n\n열쇠 접수\n다온율\n02-735-2410\n\n"
                        + "반납 확인\n이슬결\n02-735-2411",
                "업무 구분 직원 공개 내선\n열쇠 접수 다온율 02-735-2410\n"
                        + "반납 확인 이슬결 02-735-2411")) {
            String text = "표의 담당자는 시설 직원이며 아래 여백의 수기 연락처는 어느 직원에게도"
                    + " 연결되지 않았다.\n" + table + "\n\n"
                    + "여백 메모: 개인 전화 010-5941-2678, 개인 주소 광주광역시 별무리구 샘길 19.\n"
                    + "두 수기 항목이 한 사람의 것인지는 확인되지 않았다.";
            var findings = scan(text).result().findings();
            for (String value : List.of("다온율", "이슬결", "02-735-2410", "02-735-2411")) {
                Finding work = at(text, findings, value);
                assertEquals("BUSINESS", work.context(), text);
                assertEquals(EvidenceDisposition.IGNORE, work.disposition(), text);
            }
            Finding address = at(text, findings, "광주광역시 별무리구 샘길 19");
            assertEquals("PRIVATE", address.context());
            assertEquals(EvidenceDisposition.REVIEW, address.disposition());
            assertNull(address.subjectKey());
        }
    }

    @Test
    void v12EducationalFormatsStayUnknownButLaterRealFieldIsReviewed() {
        String text = "아래 값은 실행하지 않는 형식 예시다. 사람의 기록이나 지급 수단에서"
                + " 가져오지 않았다.\n\n"
                + "카드처럼 보이는 오답: 4555-0000-0000-0002\n\n"
                + "표본 주민번호의 가림 예: 990101-1******\n\n\n"
                + "실제 고객 카드번호: 4111-1111-1111-1112";
        var findings = scan(text).result().findings();
        for (String value : List.of("4555-0000-0000-0002", "990101-1******")) {
            Finding example = at(text, findings, value);
            assertEquals("UNKNOWN", example.context(), value);
            assertEquals(EvidenceDisposition.IGNORE, example.disposition(), value);
        }
        Finding real = at(text, findings, "4111-1111-1111-1112");
        assertEquals("PRIVATE", real.context());
        assertEquals(EvidenceDisposition.REVIEW, real.disposition());
    }

    @Test
    void v12PublicServiceContactDoesNotClaimFacilityAddress() {
        String text = "공개 수도관 점검 안내\n\n"
                + "시설 안내 담당: 푸른담\n\n대표 전화: 051-740-8820\n\n"
                + "대표 이메일: service@waterworks.invalid\n\n"
                + "점검 대상 공공 건물: 부산광역시 무지개구 물결로 64";
        var findings = scan(text).result().findings();
        Finding name = at(text, findings, "푸른담");
        assertNotNull(name.subjectKey());
        for (String value : List.of("051-740-8820", "service@waterworks.invalid")) {
            Finding contact = at(text, findings, value);
            assertEquals("PUBLIC", contact.context());
            assertEquals(EvidenceDisposition.IGNORE, contact.disposition());
            assertEquals(name.subjectKey(), contact.subjectKey());
        }
        Finding facility = at(text, findings, "부산광역시 무지개구 물결로 64");
        assertEquals("PUBLIC", facility.context());
        assertEquals(EvidenceDisposition.IGNORE, facility.disposition());
        assertNotEquals(name.subjectKey(), facility.subjectKey());
    }

    @Test
    void v12BagOwnerCallbackPhoneSharesOwnerButBagCardDoesNot() {
        for (String separator : List.of("\n", "\n\n", "\n\n\t")) {
            String text = "분실 운송가방 봉인 인계서\n항목 기록\n소유자 여울찬"
                    + separator + "가방 안 카드번호 4539-8613-7204-6158"
                    + separator + "회신할 개인 휴대전화 010-7624-3918";
            var findings = scan(text).result().findings();
            Finding owner = at(text, findings, "여울찬");
            Finding card = at(text, findings, "4539-8613-7204-6158");
            Finding phone = at(text, findings, "010-7624-3918");
            assertEquals("PRIVATE", owner.context());
            assertEquals("PRIVATE", card.context());
            assertEquals("PRIVATE", phone.context());
            assertNotNull(owner.subjectKey());
            assertEquals(owner.subjectKey(), phone.subjectKey(), text);
            assertNotEquals(owner.subjectKey(), card.subjectKey(), text);
        }
    }

    @Test
    void v12BagCallbackStopsAtIndependentRecord() {
        for (String marker : List.of("R32", "기록 B", "R32 회신할 개인 휴대전화:")) {
            String text = marker.endsWith(":")
                    ? "소유자 여울찬\n\n" + marker + " 010-7624-3918"
                    : "소유자 여울찬\n\n" + marker
                    + "\n회신할 개인 휴대전화: 010-7624-3918";
            var findings = scan(text).result().findings();
            Finding owner = at(text, findings, "여울찬");
            Finding phone = at(text, findings, "010-7624-3918");
            assertNotEquals(owner.subjectKey(), phone.subjectKey(), text);
        }
    }

    @Test
    void v12FourColumnWebsiteRowsArePublicAcrossExtractedLayouts() {
        for (String table : List.of(
                "역할 | 담당 | 업무 전화 | 업무 이메일\n"
                        + "조명 | 해오름 | 02-528-3104 | light@stage-co.invalid\n"
                        + "음향 | 온바다 | 02-528-3105 | sound@st.invalid",
                "역할\n담당\n업무 전화\n업무 이메일\n\n"
                        + "조명\n해오름\n02-528-3104\nlight@stage-co.invalid\n\n"
                        + "음향\n온바다\n02-528-3105\nsound@st.invalid",
                "역할 담당 업무 전화 업무 이메일\n"
                        + "조명 해오름 02-528-3104 light@stage-co.invalid\n\n"
                        + "음향 온바다 02-528-3105 sound@st.invalid")) {
            String text = "아래는 공연장 홈페이지에 게시하는 업무 연락처다."
                    + " 개인 연락처는 싣지 않는다.\n" + table
                    + "\n\n고객 개인 이메일: owner@example.invalid";
            var findings = scan(text).result().findings();
            for (String value : List.of("해오름", "온바다", "02-528-3104", "02-528-3105",
                    "light@stage-co.invalid", "sound@st.invalid")) {
                Finding publicValue = at(text, findings, value);
                assertEquals("PUBLIC", publicValue.context(), text);
                assertEquals(EvidenceDisposition.IGNORE, publicValue.disposition(), text);
            }
            Finding owner = at(text, findings, "owner@example.invalid");
            assertEquals("PRIVATE", owner.context(), text);
            assertNotEquals(EvidenceDisposition.IGNORE, owner.disposition(), text);
        }
    }

    @Test
    void v12ApplicantNameIsPrivateEvenInPublicEventAndCardCandidateNeedsField() {
        String text = "공개 행사 신청인 성명: 김가나\n"
                + "검사에 실패한 카드 후보 | 4111-1111-1111-1112\n"
                + "장비 코드 | 4111-1111-1111-1112";
        var findings = scan(text).result().findings();
        Finding applicant = at(text, findings, "김가나");
        Finding card = at(text, findings, "4111-1111-1111-1112");
        assertEquals("PRIVATE", applicant.context());
        assertNotEquals(EvidenceDisposition.IGNORE, applicant.disposition());
        assertEquals(EntityForm.INVALID_CANDIDATE, card.form());
        assertEquals(ValidationStatus.FAIL, card.validationStatus());
        assertEquals("PRIVATE", card.context());
        assertTrue(findings.stream().noneMatch(f -> f.patternName().equals("CREDIT_CARD")
                && f.offset() == text.lastIndexOf("4111-1111-1111-1112")));
    }

    @Test
    void v12ApplicantLinkStopsAtIndependentRecordMarkers() {
        for (String record : List.of("R32\n개인 연락처", "기록 B\n개인 연락처",
                "record C:\n개인 연락처", "R32 개인 연락처", "기록 B 개인 연락처")) {
            String text = "신청인: 별하늬\n\n" + record + ": 010-4637-8251";
            var findings = scan(text).result().findings();
            Finding applicant = at(text, findings, "별하늬");
            Finding otherPhone = at(text, findings, "010-4637-8251");
            assertNotNull(applicant.subjectKey(), text);
            assertNotEquals(applicant.subjectKey(), otherPhone.subjectKey(), text);
        }
        String sameRecord = "신청인: 별하늬\n\n개인 연락처: 010-4637-8251";
        var findings = scan(sameRecord).result().findings();
        assertEquals(at(sameRecord, findings, "별하늬").subjectKey(),
                at(sameRecord, findings, "010-4637-8251").subjectKey());
    }

    @Test
    void v12AnonymousPhoneAssertionStaysWithItsOwnCandidate() {
        for (String join : List.of(". ", ", ", "; ")) {
            String text = "발신자는 본인을 밝히지 않았다. 통화 중 읽은 번호 010-8854-1632는"
                    + " 수취인 번호라고 확인되지 않았다" + join
                    + "신청인 개인 전화: 010-4637-8251";
            var findings = scan(text).result().findings();
            assertEquals("UNKNOWN", at(text, findings, "010-8854-1632").context(), text);
            assertEquals("PRIVATE", at(text, findings, "010-4637-8251").context(), text);
        }
        String wrapped = "발신자는 본인을 밝히지 않았다. 통화 중 읽은 번호 010-8854-1632는"
                + " 수취인 번호라고 확인되지\n\n않았다.\n\n"
                + "신청인 개인 전화: 010-4637-8251";
        var findings = scan(wrapped).result().findings();
        assertEquals("UNKNOWN", at(wrapped, findings, "010-8854-1632").context());
        assertEquals("PRIVATE", at(wrapped, findings, "010-4637-8251").context());
        String separateClause = "신청인 개인 휴대전화: 010-4637-8251;"
                + " 별도 수취인 번호라고 확인되지 않았다.";
        var separateFindings = scan(separateClause).result().findings();
        assertEquals("PRIVATE", at(separateClause, separateFindings, "010-4637-8251").context());
        String commaClause = "신청인 개인 휴대전화: 010-4637-8251,"
                + " 별도 수취인 번호라고 확인되지 않았다.";
        var commaFindings = scan(commaClause).result().findings();
        assertEquals("PRIVATE", at(commaClause, commaFindings, "010-4637-8251").context());
        String sameOwnerAssertion = "통화 중 읽은 번호 010-8854-1632,"
                + " 수취인 번호라고 확인되지 않았다.";
        var sameOwnerFindings = scan(sameOwnerAssertion).result().findings();
        assertEquals("UNKNOWN", at(sameOwnerAssertion, sameOwnerFindings,
                "010-8854-1632").context());
    }

    @Test
    void v12BareTypedNumberLabelDoesNotInventPrivateUse() {
        String text = "번호 검토표\n"
                + "주민등록번호: 990101-1******\n"
                + "외국인등록번호: 920614-5******\n"
                + "카드번호: 4000 0000 0000 0002";
        var findings = scan(text).result().findings();
        for (String value : List.of("990101-1******", "920614-5******",
                "4000 0000 0000 0002")) {
            assertEquals("UNKNOWN", at(text, findings, value).context(), value);
        }
        String owned = "신청인: 솔가림\n\n주민등록번호: 940731-1724062";
        var ownedFindings = scan(owned).result().findings();
        assertEquals("PRIVATE", at(owned, ownedFindings, "940731-1724062").context());
        String damaged = "주민등록번호 일부: 870922-2******\n"
                + "외국인등록번호 일부: 910311-6******\n"
                + "카드번호 일부: 5264-72**-****-0931\n"
                + "검사에 실패한 카드 후보: 4111-1111-1111-1112";
        var damagedFindings = scan(damaged).result().findings();
        for (String value : List.of("870922-2******", "910311-6******",
                "5264-72**-****-0931", "4111-1111-1111-1112")) {
            assertEquals("PRIVATE", at(damaged, damagedFindings, value).context(), value);
        }
    }

    @Test
    void v12ApplicantReplyEmailKeepsPrivateContextAcrossLayoutBlanks() {
        for (String separator : List.of("\n", "\n\n")) {
            String text = "신청인: 솔가림" + separator
                    + "주민등록번호: 940731-1724062" + separator
                    + "개인 회신 주소: 부산광역시 유리구 바람결로 42" + separator
                    + "회신 이메일: solgarim@letter.invalid";
            var findings = scan(text).result().findings();
            Finding applicant = at(text, findings, "솔가림");
            Finding email = at(text, findings, "solgarim@letter.invalid");
            assertEquals("PRIVATE", email.context(), text);
            assertEquals(applicant.subjectKey(), email.subjectKey(), text);
        }
    }

    @Test
    void v12PostedGuideRowsNeedCurrentPublicationAndStopAtPrivateRow() {
        for (String rowSeparator : List.of("\n", "\n\n")) {
            String posted = "이 안내문은 항구 산책 주간의 공개 게시판에 부착됩니다.\n"
                    + "공개 안내 채널\n"
                    + "- 안내인 송하람: 02-0000-6241 / haram.song@example.invalid"
                    + rowSeparator
                    + "• 수어 안내인 진라엘: 051-000-8634 / lael.jin@example.invalid";
            var findings = scan(posted).result().findings();
            for (String value : List.of("송하람", "진라엘")) {
                Finding name = at(posted, findings, value);
                assertEquals("PUBLIC", name.context(), posted);
                assertEquals(EvidenceDisposition.IGNORE, name.disposition(), posted);
            }
        }
        for (String prefix : List.of(
                "공개 게시판에 부착될 예정입니다.\n공개 안내 채널\n",
                "이 안내문은 공개 게시판에 부착됩니다.\n공개 안내 채널\n"
                        + "고객 개인 연락처: 010-1111-2222\n",
                "공개 안내 채널\n")) {
            String text = prefix + "안내인 송하람: 02-0000-6241 / haram.song@example.invalid";
            assertTrue(scan(text).result().findings().stream()
                    .noneMatch(f -> f.patternName().equals("PERSON_NAME")
                            && f.offset() == text.indexOf("송하람")), text);
        }
        String narrative = "안내인 송하람: 출발 장소 안내";
        assertTrue(scan(narrative).result().findings().stream()
                .noneMatch(f -> f.patternName().equals("PERSON_NAME")), narrative);
    }

    @Test
    void v13BilingualNameFieldsLinkOnlyTheirOwnShortFieldGroups() {
        for (String separator : List.of("; ", ";\n", ";\n\n")) {
            String text = "Two-person application intake\n"
                    + "Applicant legal name / 성명 조아린" + separator
                    + "personal phone 010-5627-3841" + separator
                    + "private email arin@linenmail.invalid.\n"
                    + "Joint applicant legal name / 성명 백이든" + separator
                    + "private bank account 327-68-194205" + separator
                    + "reply email eden@flintmail.invalid.";
            var findings = scan(text).result().findings();
            Finding first = at(text, findings, "조아린");
            Finding second = at(text, findings, "백이든");
            assertEquals("PRIVATE", first.context(), text);
            assertEquals("PRIVATE", second.context(), text);
            assertNotNull(first.subjectKey(), text);
            assertNotNull(second.subjectKey(), text);
            assertNotEquals(first.subjectKey(), second.subjectKey(), text);
            assertEquals(first.subjectKey(), at(text, findings, "010-5627-3841").subjectKey(), text);
            assertEquals(first.subjectKey(), at(text, findings, "arin@linenmail.invalid").subjectKey(), text);
            assertEquals(second.subjectKey(), at(text, findings, "327-68-194205").subjectKey(), text);
            assertEquals(second.subjectKey(), at(text, findings, "eden@flintmail.invalid").subjectKey(), text);
        }
        String heading = "성명\n일반 안내 문구";
        assertTrue(scan(heading).result().findings().stream()
                .noneMatch(f -> f.patternName().equals("PERSON_NAME")));
    }

    @Test
    void v13PublishedGroupStopsAtPrivateSlipAcrossLayoutBreaks() {
        for (String separator : List.of("; ", ";\n", ";\n\n")) {
            String text = "Reading room contact board and restricted visitor slip\n"
                    + "Public desk / 공개 안내: staff name 윤서람" + separator
                    + "work phone 02-6273-4185" + separator
                    + "work email desk@cedarhall.invalid.\n"
                    + "The next line is a private visitor incident slip, not part of the public board.\n"
                    + "Visitor legal name / 성명 나도온" + separator
                    + "personal mobile 010-6428-5731" + separator
                    + "home address 가상시 모래구 잔빛로 18.";
            var findings = scan(text).result().findings();
            Finding publicName = at(text, findings, "윤서람");
            Finding visitor = at(text, findings, "나도온");
            assertEquals("PUBLIC", publicName.context(), text);
            assertEquals(EvidenceDisposition.IGNORE, publicName.disposition(), text);
            for (String value : List.of("02-6273-4185", "desk@cedarhall.invalid")) {
                Finding contact = at(text, findings, value);
                assertEquals("PUBLIC", contact.context(), text);
                assertEquals(EvidenceDisposition.IGNORE, contact.disposition(), text);
                assertEquals(publicName.subjectKey(), contact.subjectKey(), text);
            }
            assertEquals("PRIVATE", visitor.context(), text);
            assertNotEquals(publicName.subjectKey(), visitor.subjectKey(), text);
            for (String value : List.of("010-6428-5731", "가상시 모래구 잔빛로 18")) {
                Finding personal = at(text, findings, value);
                assertEquals("PRIVATE", personal.context(), text);
                assertEquals(visitor.subjectKey(), personal.subjectKey(), text);
            }
        }
    }

    @Test
    void v13ExplicitClassroomExamplesRemainCandidatesButDoNotPromote() {
        String text = "Classroom validation worksheet answer key\n"
                + "Every value on this sheet is a fictional classroom syntax example, not a student record.\n"
                + "Example typed name / 성명 문해솔; example phone 010-2246-3379;"
                + " example email sample@practice.invalid.\n"
                + "Example masked card 5555-****-****-4821; deliberately invalid full card"
                + " 4111-1111-1111-1112.\n"
                + "The full token LAB-010-7928-4647-X is a worksheet code.";
        var findings = scan(text).result().findings();
        for (String value : List.of("문해솔", "010-2246-3379", "sample@practice.invalid",
                "5555-****-****-4821", "4111-1111-1111-1112")) {
            Finding example = at(text, findings, value);
            assertEquals(EvidenceDisposition.IGNORE, example.disposition(), value);
            assertEquals("UNKNOWN", example.context(), value);
        }
        assertEquals(EntityForm.MASKED, at(text, findings, "5555-****-****-4821").form());
        assertEquals(EntityForm.INVALID_CANDIDATE,
                at(text, findings, "4111-1111-1111-1112").form());
        assertTrue(findings.stream().noneMatch(f -> f.offset() == text.indexOf("010-7928-4647")));
    }

    @Test
    void v13UnownedRefundAccountIsReviewedWithoutWeakValueMerging() {
        String text = "Official support desk: work email support@refunddesk.invalid;"
                + " office phone 02-6841-7290.\n"
                + "A loose refund slip has bank account 438-92-165074,"
                + " personal-looking mailbox return@quietpost.invalid,"
                + " and mobile 010-8246-5740.\n"
                + "The slip contains no account holder or applicant identifier.";
        var findings = scan(text).result().findings();
        Finding account = at(text, findings, "438-92-165074");
        assertEquals(EvidenceDisposition.REVIEW, account.disposition());
        assertNull(account.subjectKey());
        assertEquals(EvidenceDisposition.IGNORE,
                at(text, findings, "support@refunddesk.invalid").disposition());
        assertEquals(EvidenceDisposition.IGNORE,
                at(text, findings, "02-6841-7290").disposition());
        assertNull(at(text, findings, "return@quietpost.invalid").subjectKey());
        assertEquals(ScanVerdict.REVIEW_REQUIRED, scan(text).result().verdict());
    }

    @Test
    void v13DirectoryPublicationAndInternalWorkHaveDifferentScopes() {
        String published = "Published stage crew directory\n"
                + "Every row here is a public business contact, with no private contact field.\n"
                + "Lighting lead legal name / 담당자 성명 진하람; work phone 02-5138-2641;"
                + " work email light@stagecrew.invalid.\n"
                + "Audio lead legal name / 담당자 성명 류다온; work phone 02-5138-2642;"
                + " work email audio@stagecrew.invalid.";
        var publicFindings = scan(published).result().findings();
        Finding first = at(published, publicFindings, "진하람");
        Finding second = at(published, publicFindings, "류다온");
        assertNotEquals(first.subjectKey(), second.subjectKey());
        for (String value : List.of("진하람", "류다온", "02-5138-2641", "02-5138-2642",
                "light@stagecrew.invalid", "audio@stagecrew.invalid")) {
            Finding contact = at(published, publicFindings, value);
            assertEquals("PUBLIC", contact.context(), value);
            assertEquals(EvidenceDisposition.IGNORE, contact.disposition(), value);
        }
        assertEquals(first.subjectKey(), at(published, publicFindings,
                "light@stagecrew.invalid").subjectKey());
        assertEquals(second.subjectKey(), at(published, publicFindings,
                "audio@stagecrew.invalid").subjectKey());

        String internal = "Internal calibration workbench roster\n"
                + "All contacts below are organization work contacts, not public postings or personal callbacks.\n"
                + "Bench A operator legal name / 담당자 성명 임하솔; work extension 02-4586-3712;"
                + " team email bench-a@calibration.invalid.\n"
                + "Bench B operator legal name / 담당자 성명 구나겸; work extension 02-4586-3713;"
                + " team email bench-b@calibration.invalid.";
        var workFindings = scan(internal).result().findings();
        for (String value : List.of("임하솔", "구나겸", "02-4586-3712", "02-4586-3713",
                "bench-a@calibration.invalid", "bench-b@calibration.invalid")) {
            Finding contact = at(internal, workFindings, value);
            assertEquals("BUSINESS", contact.context(), value);
            assertEquals(EvidenceDisposition.IGNORE, contact.disposition(), value);
        }
    }

    @Test
    void v13GuardianAndEmergencyAlternateAreSeparateOwners() {
        String student = "Classroom examples above the rule: typed example name / 성명 오모아;"
                + " invalid example card 4242-4242-4242-4243.\n"
                + "The attached sealed student envelope below is an actual school record.\n"
                + "Student legal name / 성명 강누리; personal guardian phone 010-7361-4928;"
                + " resident number 151023-3126844.";
        var studentFindings = scan(student).result().findings();
        Finding name = at(student, studentFindings, "강누리");
        Finding guardianPhone = at(student, studentFindings, "010-7361-4928");
        Finding resident = at(student, studentFindings, "151023-3126844");
        assertEquals(EvidenceDisposition.IGNORE,
                at(student, studentFindings, "오모아").disposition());
        assertEquals(EvidenceDisposition.IGNORE,
                at(student, studentFindings, "4242-4242-4242-4243").disposition());
        assertEquals("PRIVATE", name.context());
        assertEquals("PRIVATE", guardianPhone.context());
        assertEquals(name.subjectKey(), resident.subjectKey());
        assertNotNull(guardianPhone.subjectKey());
        assertNotEquals(name.subjectKey(), guardianPhone.subjectKey());

        String emergency = "Emergency relay form for two different people\n"
                + "Patient legal name / 성명 도서율; patient personal phone 010-7194-2863.\n"
                + "Alternate contact legal name / 성명 배이솔; alternate personal phone 010-7194-2864.";
        var emergencyFindings = scan(emergency).result().findings();
        Finding patient = at(emergency, emergencyFindings, "도서율");
        Finding alternate = at(emergency, emergencyFindings, "배이솔");
        assertEquals("EMERGENCY", patient.context());
        assertEquals("EMERGENCY", alternate.context());
        assertNotEquals(patient.subjectKey(), alternate.subjectKey());
        Finding patientPhone = at(emergency, emergencyFindings, "010-7194-2863");
        Finding alternatePhone = at(emergency, emergencyFindings, "010-7194-2864");
        assertEquals("EMERGENCY", patientPhone.context());
        assertEquals("EMERGENCY", alternatePhone.context());
        assertEquals(patient.subjectKey(), patientPhone.subjectKey());
        assertEquals(alternate.subjectKey(), alternatePhone.subjectKey());
    }

    @Test
    void v13ExplicitPostValueOwnerBridgesPdfParagraphBreaksOnlyForThatValue() {
        for (String separator : List.of("\n", "\n\n", "\n\n \n")) {
            String applicant = "Restricted enrollment packet" + separator
                    + "Applicant legal name / 성명 표서안;" + separator
                    + "full resident registration number 920614-1462798." + separator
                    + "Private residence 가상시 샘구 은빛로 25 is the applicant's stated home."
                    + separator + "An older foreign registration number is visible only as masked"
                    + " 920614-5****** and cannot be validated.";
            var applicantFindings = scan(applicant).result().findings();
            Finding applicantName = at(applicant, applicantFindings, "표서안");
            Finding residence = at(applicant, applicantFindings, "가상시 샘구 은빛로 25");
            assertEquals("PRIVATE", residence.context(), applicant);
            assertEquals(applicantName.subjectKey(), residence.subjectKey(), applicant);

            String claimant = "Restricted foreign resident assistance form" + separator
                    + "Claimant legal name / 성명 김보아;" + separator
                    + "full foreign registration number 880503-6482739." + separator
                    + "Personal reply email boa@moonpost.invalid belongs to the same claimant."
                    + separator + "An older resident number appears only as masked"
                    + " 880503-2****** on a damaged copy.";
            var claimantFindings = scan(claimant).result().findings();
            Finding claimantName = at(claimant, claimantFindings, "김보아");
            Finding mailbox = at(claimant, claimantFindings, "boa@moonpost.invalid");
            assertEquals("PRIVATE", mailbox.context(), claimant);
            assertEquals(claimantName.subjectKey(), mailbox.subjectKey(), claimant);
        }
    }

    @Test
    void v13PostValueOwnerDoesNotTransferToOlderMaskedIdentifiers() {
        String applicant = "Restricted enrollment packet\n\n"
                + "Applicant legal name / 성명 표서안;\n\n"
                + "full resident registration number 920614-1462798.\n\n"
                + "Private residence 가상시 샘구 은빛로 25 is the applicant's stated home.\n\n"
                + "An older foreign registration number is visible only as masked"
                + " 920614-5****** and cannot be validated.";
        var applicantFindings = scan(applicant).result().findings();
        Finding applicantName = at(applicant, applicantFindings, "표서안");
        Finding olderForeignId = at(applicant, applicantFindings, "920614-5******");
        assertEquals("UNKNOWN", olderForeignId.context());
        assertNull(olderForeignId.subjectKey());
        assertNotEquals(applicantName.subjectKey(), olderForeignId.subjectKey());

        String claimant = "Restricted foreign resident assistance form\n\n"
                + "Claimant legal name / 성명 김보아;\n\n"
                + "full foreign registration number 880503-6482739.\n\n"
                + "Personal reply email boa@moonpost.invalid belongs to the same claimant.\n\n"
                + "An older resident number appears only as masked"
                + " 880503-2****** on a damaged copy.";
        var claimantFindings = scan(claimant).result().findings();
        Finding claimantName = at(claimant, claimantFindings, "김보아");
        Finding olderResidentId = at(claimant, claimantFindings, "880503-2******");
        assertEquals("UNKNOWN", olderResidentId.context());
        assertNull(olderResidentId.subjectKey());
        assertNotEquals(claimantName.subjectKey(), olderResidentId.subjectKey());

        String ambiguous = "Restricted enrollment packet\n\n"
                + "Applicant legal name / 성명 표서안;\n\n"
                + "full resident registration number 920614-1462798.\n\n"
                + "Private residence 가상시 샘구 은빛로 25 belongs to a different applicant.";
        var ambiguousFindings = scan(ambiguous).result().findings();
        assertNull(at(ambiguous, ambiguousFindings,
                "가상시 샘구 은빛로 25").subjectKey());

        String correctedHome = "Restricted enrollment packet\n\n"
                + "Applicant legal name / 성명 표서안;\n\n"
                + "full resident registration number 920614-1462798.\n\n"
                + "Private residence 가상시 샘구 은빛로 25 is the applicant's stated home,"
                + " but the record was corrected: it belongs to a different applicant.";
        var correctedHomeFindings = scan(correctedHome).result().findings();
        assertEquals("PRIVATE", at(correctedHome, correctedHomeFindings,
                "가상시 샘구 은빛로 25").context());
        assertNull(at(correctedHome, correctedHomeFindings,
                "가상시 샘구 은빛로 25").subjectKey());

        String correctedMailbox = "Restricted foreign resident assistance form\n\n"
                + "Claimant legal name / 성명 김보아;\n\n"
                + "full foreign registration number 880503-6482739.\n\n"
                + "Personal reply email boa@moonpost.invalid belongs to the same claimant,"
                + " but a later correction assigns it to a different claimant.";
        var correctedMailboxFindings = scan(correctedMailbox).result().findings();
        assertEquals("PRIVATE", at(correctedMailbox, correctedMailboxFindings,
                "boa@moonpost.invalid").context());
        assertNull(at(correctedMailbox, correctedMailboxFindings,
                "boa@moonpost.invalid").subjectKey());

        String interveningApplicant = "Restricted enrollment packet\n\n"
                + "Applicant legal name / 성명 표서안;\n\n"
                + "full resident registration number 920614-1462798.\n\n"
                + "The packet then mentions a different applicant before its next field.\n\n"
                + "Private residence 가상시 샘구 은빛로 25 is the applicant's stated home.";
        var interveningFindings = scan(interveningApplicant).result().findings();
        assertNull(at(interveningApplicant, interveningFindings,
                "가상시 샘구 은빛로 25").subjectKey());
    }

    @Test
    void v13PostValueOwnershipRebuttalBlocksEverySubjectFallback() {
        for (String separator : List.of("\n", "\n\n", "\n\n \n")) {
            String applicantPrefix = "Restricted enrollment packet" + separator
                    + "Applicant legal name / 성명 표서안;" + separator
                    + "full resident registration number 920614-1462798." + separator
                    + "Private residence 가상시 샘구 은빛로 25";
            for (String rebuttal : List.of(
                    " is the applicant's stated home, but the record was corrected:"
                            + " it belongs to a different applicant.",
                    " is the applicant's stated home, but it is not the applicant's home.",
                    " is the applicant's stated home, but it never belonged to this applicant.",
                    " is the applicant's stated home, but instead belongs to the other person.",
                    " is the applicant's stated home, however ownership was disputed.",
                    " is the applicant's stated home. 다만 소유 관계가 변경되었다.",
                    " is the applicant's stated home. 정정: 다른 신청인의 주소.")) {
                String text = applicantPrefix + rebuttal;
                Finding address = at(text, scan(text).result().findings(), "가상시 샘구 은빛로 25");
                assertEquals("PRIVATE", address.context(), text);
                assertNull(address.subjectKey(), text);
            }

            String claimantPrefix = "Restricted foreign resident assistance form" + separator
                    + "Claimant legal name / 성명 김보아;" + separator
                    + "full foreign registration number 880503-6482739." + separator
                    + "Personal reply email boa@moonpost.invalid";
            for (String rebuttal : List.of(
                    " belongs to the same claimant, but a later correction assigns it"
                            + " to a different claimant.",
                    " belongs to the same claimant, but it never belonged to this claimant.",
                    " belongs to the same claimant, but instead belongs to the other person.",
                    " belongs to the same claimant, but it is not this claimant's mailbox.",
                    " belongs to the same claimant, but instead it belongs to the colleague.",
                    " belongs to the same claimant, yet ownership was disputed.",
                    " belongs to the same claimant. 하지만 소유 관계가 변경되었다.",
                    " belongs to the same claimant. 정정: 다른 청구인의 메일.")) {
                String text = claimantPrefix + rebuttal;
                Finding email = at(text, scan(text).result().findings(), "boa@moonpost.invalid");
                assertEquals("PRIVATE", email.context(), text);
                assertNull(email.subjectKey(), text);
            }
        }
    }

    @Test
    void v13EmergencyAddressKeepsOwnerWhenLaterTextSeparatesResident() {
        for (String emergencyParagraph : List.of(
                "비상 연락 대상 한미루에게는 010-0000-8084로만 연락하세요."
                        + " 이 사람의 거처는 인천광역시 연수구 샘플로 6, 203호이며"
                        + " 입주 예정자와 다른 사람입니다.",
                "비상 연락 대상 한미루에게는 010-0000-8084로만 연락하세요."
                        + " 이 사람의 거처는 인천광역시 연수구 샘플로 6,\n\n"
                        + "203호이며 입주 예정자와 다른 사람입니다.")) {
            String text = "Overnight Relocation Note\n\n"
                    + "입주 예정자인 이채린은 어제 서울특별시 관악구 모형로 42, 5층에서 나왔습니다."
                    + " 본인 연락은 010-0000-3456이며, 회신 주소는"
                    + " chaerin.lee@example.invalid입니다.\n\n" + emergencyParagraph;
            var findings = scan(text).result().findings();
            Finding resident = at(text, findings, "이채린");
            Finding emergency = at(text, findings, "한미루");
            Finding address = findings.stream()
                    .filter(f -> f.patternName().equals("ADDRESS")
                            && f.offset() == text.indexOf("인천광역시 연수구 샘플로 6"))
                    .findFirst().orElseThrow(() -> new AssertionError(findings.toString()));
            assertNotEquals(resident.subjectKey(), emergency.subjectKey(), text);
            assertEquals(emergency.subjectKey(), address.subjectKey(), text);
            assertEquals("EMERGENCY", address.context(), text);
            assertEquals(EvidenceDisposition.CONFIRM, address.disposition(), text);
        }
    }

    @Test
    void v13TypedCardVariantsRequireWholeTypedValues() {
        String text = "Owner legal name / 성명 신다솜; full payment card"
                + " 4242-4242-4242-4242 is on the claim form.\n"
                + "A separate damaged imprint shows masked card 5264-72**-****-0931.\n"
                + "A rejected handwritten card candidate 4242-4242-4242-4243 fails its digit.\n"
                + "Equipment code TAG-4242-4242-4242-4243-X and unlabeled 4242-4242-4242-4243.";
        var findings = scan(text).result().findings();
        Finding full = at(text, findings, "4242-4242-4242-4242");
        Finding masked = at(text, findings, "5264-72**-****-0931");
        Finding invalid = at(text, findings, "4242-4242-4242-4243");
        assertEquals(EntityForm.FULL, full.form());
        assertEquals(ValidationStatus.PASS, full.validationStatus());
        assertEquals(EntityForm.MASKED, masked.form());
        assertEquals(ValidationStatus.UNKNOWN, masked.validationStatus());
        assertEquals(EntityForm.INVALID_CANDIDATE, invalid.form());
        assertEquals(ValidationStatus.FAIL, invalid.validationStatus());
        assertTrue(findings.stream().noneMatch(f -> f.patternName().equals("CREDIT_CARD")
                && f.offset() == text.indexOf("4242-4242-4242-4243", text.indexOf("Equipment code"))));
        assertTrue(findings.stream().noneMatch(f -> f.patternName().equals("CREDIT_CARD")
                && f.offset() == text.lastIndexOf("4242-4242-4242-4243")));
    }

    @Test
    void v13ExplicitNewSectionCannotInheritPublishedPersonWithoutPeriod() {
        for (String separator : List.of("\n", "\n\n", "\n\n \n")) {
            String text = "Published staff directory\n"
                    + "staff name 윤서람; work phone 02-6273-4185" + separator
                    + "Private sealed visitor slip" + separator
                    + "personal phone 010-6428-5731; personal email visitor@quietpost.invalid";
            var findings = scan(text).result().findings();
            Finding staff = at(text, findings, "윤서람");
            Finding visitorPhone = at(text, findings, "010-6428-5731");
            Finding visitorEmail = at(text, findings, "visitor@quietpost.invalid");
            assertEquals("PUBLIC", staff.context(), text);
            assertEquals(EvidenceDisposition.IGNORE, staff.disposition(), text);
            assertEquals("PRIVATE", visitorPhone.context(), text);
            assertEquals("PRIVATE", visitorEmail.context(), text);
            assertNotEquals(staff.subjectKey(), visitorPhone.subjectKey(), text);
            assertNotEquals(staff.subjectKey(), visitorEmail.subjectKey(), text);
            assertNull(visitorPhone.subjectKey(), text);
            assertNull(visitorEmail.subjectKey(), text);
        }
    }

    @Test
    void v13NegatedPublicDeclarationCannotClearUnnamedPublication() {
        for (String heading : List.of("These contacts are not public.",
                "These contacts were never published.",
                "These are not business contacts.",
                "Public directory to be published later.")) {
            String text = heading + "\n"
                    + "staff name 윤서람; phone 02-6273-4185; email staff@quietpost.invalid.";
            var findings = scan(text).result().findings();
            for (String value : List.of("윤서람", "02-6273-4185", "staff@quietpost.invalid")) {
                Finding contact = at(text, findings, value);
                assertNotEquals("PUBLIC", contact.context(), heading + " / " + value);
                assertNotEquals("BUSINESS", contact.context(), heading + " / " + value);
                assertNotEquals(EvidenceDisposition.IGNORE, contact.disposition(),
                        heading + " / " + value);
            }
            assertNotEquals(ScanVerdict.NOT_SENSITIVE, scan(text).result().verdict(), heading);
        }
    }

    @Test
    void v13NegatedPrivateFieldDoesNotOverridePublishedDirectory() {
        String text = "Published staff directory. No private contact details are included.\n"
                + "staff name 윤서람; work phone 02-6273-4185;"
                + " work email staff@quietpost.invalid.";
        var findings = scan(text).result().findings();
        for (String value : List.of("윤서람", "02-6273-4185", "staff@quietpost.invalid")) {
            Finding contact = at(text, findings, value);
            assertEquals("PUBLIC", contact.context(), value);
            assertEquals(EvidenceDisposition.IGNORE, contact.disposition(), value);
        }
    }

    @Test
    void v13ExplicitNewPersonAndActualRecordBreakPreviousOwnerWithoutPeriod() {
        for (String heading : List.of("Separate claimant personal phone",
                "Actual sealed student record\npersonal phone")) {
            String text = "Applicant legal name / 성명 조아린; private email arin@linenmail.invalid\n"
                    + heading + " 010-5627-3841; personal email other@quietpost.invalid";
            var findings = scan(text).result().findings();
            Finding applicant = at(text, findings, "조아린");
            for (String value : List.of("010-5627-3841", "other@quietpost.invalid")) {
                Finding detached = at(text, findings, value);
                assertNotEquals(applicant.subjectKey(), detached.subjectKey(), text);
                assertNull(detached.subjectKey(), text);
            }
        }
        String classroom = "Classroom examples above the rule: typed example name / 성명 오모아\n"
                + "Actual sealed student record\n"
                + "personal phone 010-7361-4928; personal email student@quietpost.invalid";
        var findings = scan(classroom).result().findings();
        Finding example = at(classroom, findings, "오모아");
        for (String value : List.of("010-7361-4928", "student@quietpost.invalid")) {
            Finding actual = at(classroom, findings, value);
            assertNotEquals(example.subjectKey(), actual.subjectKey(), value);
            assertNull(actual.subjectKey(), value);
            assertEquals("PRIVATE", actual.context(), value);
        }
    }

    @Test
    void v13AccessCardCandidateIsNotPaymentEvidence() {
        String text = "rejected access card candidate 4242-4242-4242-4243"
                + " is a door credential, not a payment card.\n"
                + "rejected handwritten payment card candidate 4242-4242-4242-4243";
        var findings = scan(text).result().findings();
        assertTrue(findings.stream().noneMatch(f -> f.patternName().equals("CREDIT_CARD")
                && f.offset() == text.indexOf("4242-4242-4242-4243")));
        Finding payment = findings.stream().filter(f -> f.patternName().equals("CREDIT_CARD")
                && f.offset() == text.lastIndexOf("4242-4242-4242-4243"))
                .findFirst().orElseThrow();
        assertEquals(EntityForm.INVALID_CANDIDATE, payment.form());
        assertEquals(ValidationStatus.FAIL, payment.validationStatus());
    }

    @Test
    void v13ExampleCueCannotLeakFromPlaceNameAcrossSentence() {
        String text = "합성 상담 메모\n"
                + "가상해솔은 새 집인 가상시 예시구 허구로 88로 옮겼다. "
                + "연락은 개인 메일 homesol@example.invalid로 달라고 했다.\n"
                + "별도로 허구하린은 회의실 예약만 문의했다.";
        Finding email = at(text, scan(text).result().findings(), "homesol@example.invalid");
        assertEquals("PRIVATE", email.context());
        assertEquals(EvidenceDisposition.CONFIRM, email.disposition());
        assertEquals(ValidationStatus.PASS, email.validationStatus());

        String classroom = "Every value is a fictional classroom syntax example, not a student record.\n"
                + "Example typed name / 성명 문해솔; example email sample@practice.invalid.";
        var findings = scan(classroom).result().findings();
        assertEquals(EvidenceDisposition.IGNORE,
                at(classroom, findings, "문해솔").disposition());
        assertEquals(EvidenceDisposition.IGNORE,
                at(classroom, findings, "sample@practice.invalid").disposition());
    }

    @Test
    void v13DetachedStickyNoteDoesNotInheritPublishedDutyOwner() {
        for (String separator : List.of("\n", "\n\n", "\n\n \n")) {
            String text = "Detached note beside a service roster\n"
                    + "Published service contact: duty name / 성명 정해원;" + separator
                    + "office line 02-7482-6105.\n"
                    + "A detached sticky note says only personal mobile 010-8246-5739"
                    + separator + "and residential address 가상시 눈구 모래로 77.\n"
                    + "No name or roster row establishes whose note it is.";
            var findings = scan(text).result().findings();
            Finding name = at(text, findings, "정해원");
            Finding office = at(text, findings, "02-7482-6105");
            assertEquals("PUBLIC", name.context(), text);
            assertEquals(EvidenceDisposition.IGNORE, name.disposition(), text);
            assertEquals(name.subjectKey(), office.subjectKey(), text);
            for (String value : List.of("010-8246-5739", "가상시 눈구 모래로 77")) {
                Finding detached = at(text, findings, value);
                assertEquals("UNKNOWN", detached.context(), text);
                assertEquals(EvidenceDisposition.REVIEW, detached.disposition(), text);
                assertNull(detached.subjectKey(), text);
            }
            assertEquals(ScanVerdict.REVIEW_REQUIRED, scan(text).result().verdict(), text);
        }
    }

    @Test
    void v13LooseRefundSlipKeepsDeskWorkContactsAndReviewsUnownedFields() {
        for (String separator : List.of(" ", "\n", "\n\n")) {
            String text = "Unattached refund routing slip\n"
                    + "Official support desk: work email support@refunddesk.invalid;"
                    + separator + "office phone 02-6841-7290.\n"
                    + "A loose refund slip has bank account 438-92-165074,"
                    + " personal-looking mailbox return@quietpost.invalid,"
                    + separator + "and mobile 010-8246-5740.\n"
                    + "The slip contains no account holder or applicant identifier.";
            var findings = scan(text).result().findings();
            Finding deskEmail = at(text, findings, "support@refunddesk.invalid");
            Finding deskPhone = at(text, findings, "02-6841-7290");
            assertEquals("BUSINESS", deskEmail.context(), text);
            assertEquals("BUSINESS", deskPhone.context(), text);
            assertEquals(EvidenceDisposition.IGNORE, deskEmail.disposition(), text);
            assertEquals(EvidenceDisposition.IGNORE, deskPhone.disposition(), text);
            assertNotNull(deskEmail.subjectKey(), text);
            assertEquals(deskEmail.subjectKey(), deskPhone.subjectKey(), text);
            for (String value : List.of("438-92-165074", "return@quietpost.invalid",
                    "010-8246-5740")) {
                Finding slip = at(text, findings, value);
                assertEquals("UNKNOWN", slip.context(), text);
                assertEquals(EvidenceDisposition.REVIEW, slip.disposition(), text);
                assertNull(slip.subjectKey(), text);
            }
            assertEquals(ScanVerdict.REVIEW_REQUIRED, scan(text).result().verdict(), text);
        }
    }

    @Test
    void v13WrappedRejectedFullCardInheritsOnlyAdjacentTypedCardField() {
        for (String separator : List.of("\n", "\n\n", "\n\n \n")) {
            String text = "Member B legal name / 성명 차라온;" + separator
                    + "masked card 5352-61**-****-7408" + separator
                    + "and rejected full candidate 4539-1470-6328-4071 on a separate request.";
            var findings = scan(text).result().findings();
            Finding name = at(text, findings, "차라온");
            Finding invalid = at(text, findings, "4539-1470-6328-4071");
            assertEquals(EntityForm.INVALID_CANDIDATE, invalid.form(), text);
            assertEquals(ValidationStatus.FAIL, invalid.validationStatus(), text);
            assertEquals(EvidenceDisposition.REVIEW, invalid.disposition(), text);
            assertEquals(name.subjectKey(), invalid.subjectKey(), text);
            Finding ml = PolicyRuleScanner.classify(text, "CREDIT_CARD",
                    invalid.offset(), invalid.offset() + invalid.length(), "ML");
            assertNotNull(ml, text);
            assertEquals(invalid.form(), ml.form());
        }
        String untyped = "rejected full candidate 4539-1470-6328-4071";
        assertTrue(scan(untyped).result().findings().stream()
                .noneMatch(f -> f.patternName().equals("CREDIT_CARD")));
    }

    @Test
    void v14ExplicitNameFieldsLinkOnlyTheirOwnTypedRecords() {
        for (String separator : List.of("\n", "\n\n")) {
            String text = "Two unrelated private records in one transfer.\n"
                    + "Remittance owner: 신마루" + separator
                    + "Bank account for remittance: 120-345-678901" + separator
                    + "Different cardholder name: 노도윤" + separator
                    + "Card number: 3782-822463-10005";
            var findings = scan(text).result().findings();
            Finding remittance = at(text, findings, "신마루");
            Finding account = at(text, findings, "120-345-678901");
            Finding cardholder = at(text, findings, "노도윤");
            Finding card = at(text, findings, "3782-822463-10005");
            assertNotNull(remittance.subjectKey(), text);
            assertEquals(remittance.subjectKey(), account.subjectKey(), text);
            assertEquals(cardholder.subjectKey(), card.subjectKey(), text);
            assertNotEquals(remittance.subjectKey(), cardholder.subjectKey(), text);
        }
        String bare = "The word Name in this description is not a typed field.\n"
                + "A colleague mentioned 신마루 without a name label.";
        assertTrue(scan(bare).result().findings().stream()
                .noneMatch(f -> f.patternName().equals("PERSON_NAME")));
    }

    @Test
    void v14CurrentPublicationAndInternalDeskHaveBoundedOwnerGroups() {
        for (String separator : List.of("\n", "\n\n")) {
            String text = "Confidential intake sheet" + separator
                    + "Name: 박다솜" + separator
                    + "Mobile: 010-6284-1739" + separator
                    + "Home address: 가상시 모의구 연습로 12, 301 호" + separator
                    + "Internal service desk (ordinary work contact):" + separator
                    + "Office phone: 010-9063-4517" + separator
                    + "Office email: desk02@company.invalid" + separator
                    + "Current publicly posted visitor desk phone: 010-2148-7653" + separator
                    + "Current publicly posted visitor desk email: visit12@public.invalid";
            var findings = scan(text).result().findings();
            Finding applicant = at(text, findings, "박다솜");
            Finding mobile = at(text, findings, "010-6284-1739");
            Finding address = at(text, findings, "가상시 모의구 연습로 12, 301 호");
            Finding officePhone = at(text, findings, "010-9063-4517");
            Finding officeEmail = at(text, findings, "desk02@company.invalid");
            Finding publicPhone = at(text, findings, "010-2148-7653");
            Finding publicEmail = at(text, findings, "visit12@public.invalid");
            assertEquals(applicant.subjectKey(), mobile.subjectKey(), text);
            assertEquals(applicant.subjectKey(), address.subjectKey(), text);
            assertEquals("가상시 모의구 연습로 12, 301 호",
                    text.substring(address.offset(), address.offset() + address.length()), text);
            assertEquals("BUSINESS", officeEmail.context(), text);
            assertEquals(EvidenceDisposition.IGNORE, officePhone.disposition(), text);
            assertEquals(officePhone.subjectKey(), officeEmail.subjectKey(), text);
            assertNotNull(officePhone.subjectKey(), text);
            assertEquals("PUBLIC", publicPhone.context(), text);
            assertEquals("PUBLIC", publicEmail.context(), text);
            assertEquals(EvidenceDisposition.IGNORE, publicPhone.disposition(), text);
            assertEquals(publicPhone.subjectKey(), publicEmail.subjectKey(), text);
            assertNotEquals(officePhone.subjectKey(), publicPhone.subjectKey(), text);
            assertNotEquals(applicant.subjectKey(), publicPhone.subjectKey(), text);
        }
    }

    @Test
    void v14FuturePublicationDoesNotOverrideDraftAndPresentArchive() {
        String text = "Publication queue: this draft may be published next month only after approval.\n"
                + "It is not public now. Name: 한보미\n"
                + "Current private phone: 010-7832-4096\n"
                + "Current private email: bomi.han@example.invalid\n"
                + "Already published archive help line:\n"
                + "Public phone: 010-3597-2184\n"
                + "Public email: archive07@public.invalid";
        var findings = scan(text).result().findings();
        Finding draft = at(text, findings, "한보미");
        Finding draftPhone = at(text, findings, "010-7832-4096");
        Finding archivePhone = at(text, findings, "010-3597-2184");
        Finding archiveEmail = at(text, findings, "archive07@public.invalid");
        assertEquals("PRIVATE", draft.context());
        assertEquals(draft.subjectKey(), draftPhone.subjectKey());
        assertEquals(EvidenceDisposition.CONFIRM, draftPhone.disposition());
        assertEquals("PUBLIC", archiveEmail.context());
        assertEquals(EvidenceDisposition.IGNORE, archivePhone.disposition());
        assertEquals(archivePhone.subjectKey(), archiveEmail.subjectKey());
        assertNotEquals(draft.subjectKey(), archivePhone.subjectKey());
    }

    @Test
    void v14ClassroomExamplesStopBeforeActualPaymentWithoutOwnerLeak() {
        for (String separator : List.of("\n", "\n\n")) {
            String text = "Classroom worksheet only; these examples are fictional." + separator
                    + "예시 이름: 고이든" + separator
                    + "예시 주민번호: 900101-1******" + separator
                    + "예시 외국인등록번호: 900101-5******" + separator
                    + "예시 연락처: 010-5864-2097" + separator
                    + "Separate private payment authorization:" + separator
                    + "Card number: 5555-5555-5555-4444";
            var findings = scan(text).result().findings();
            Finding lesson = at(text, findings, "고이든");
            for (String value : List.of("900101-1******", "900101-5******",
                    "010-5864-2097")) {
                Finding example = at(text, findings, value);
                assertEquals("UNKNOWN", example.context(), text);
                assertEquals(EvidenceDisposition.IGNORE, example.disposition(), text);
                assertEquals(lesson.subjectKey(), example.subjectKey(), text);
            }
            Finding card = at(text, findings, "5555-5555-5555-4444");
            assertEquals("PRIVATE", card.context(), text);
            assertEquals(EvidenceDisposition.CONFIRM, card.disposition(), text);
            assertNotEquals(lesson.subjectKey(), card.subjectKey(), text);
        }
    }

    @Test
    void v14IndependentSlipsHaveDistinctExplicitKeysButUnownedFragmentsStayUnlinked() {
        String slips = "Two unrelated sealed routing slips were scanned together.\n"
                + "Slip A — personal callback: 010-7189-4023\n"
                + "Slip B — personal mailbox: yeoul.moon@example.invalid\n"
                + "There is no shared owner or record between the slips.";
        var slipFindings = scan(slips).result().findings();
        Finding firstSlip = at(slips, slipFindings, "010-7189-4023");
        Finding secondSlip = at(slips, slipFindings, "yeoul.moon@example.invalid");
        assertEquals("PRIVATE", firstSlip.context());
        assertEquals(EvidenceDisposition.REVIEW, firstSlip.disposition());
        assertNotNull(firstSlip.subjectKey());
        assertNotNull(secondSlip.subjectKey());
        assertNotEquals(firstSlip.subjectKey(), secondSlip.subjectKey());
        String fragments = "Confidential fragments from unrelated envelopes; no owner appears.\n"
                + "Fragment A contains a return phone: 010-6531-8274\n"
                + "Fragment B contains a separate reply email: reply10@example.invalid";
        var fragmentFindings = scan(fragments).result().findings();
        assertNull(at(fragments, fragmentFindings, "010-6531-8274").subjectKey());
        assertNull(at(fragments, fragmentFindings, "reply10@example.invalid").subjectKey());
        assertEquals(EvidenceDisposition.REVIEW,
                at(fragments, fragmentFindings, "010-6531-8274").disposition());
    }

    @Test
    void v14WrappedSubscriberPhoneAndSeparateScrapKeepTheirDifferentOwnerStatus() {
        String table = "Private table export for one subscriber:\n\n"
                + "Field Value\n\n이름 배온유\n\n휴대전화\n\n010-8692-5143\n\n"
                + "전자우편\n\nonyu.bae@example.invalid";
        var tableFindings = scan(table).result().findings();
        Finding subscriber = at(table, tableFindings, "배온유");
        Finding phone = at(table, tableFindings, "010-8692-5143");
        Finding email = at(table, tableFindings, "onyu.bae@example.invalid");
        assertEquals(EvidenceDisposition.CONFIRM, phone.disposition());
        assertEquals(subscriber.subjectKey(), phone.subjectKey());
        assertEquals(subscriber.subjectKey(), email.subjectKey());

        String equipment = "Equipment code list with ordinary work contacts.\n"
                + "Staff phone: 010-6842-7135\n"
                + "Staff email: assets16@company.invalid\n"
                + "An unrelated private scrap contains only this unowned callback number:\n"
                + "010-3716-9204";
        var equipmentFindings = scan(equipment).result().findings();
        Finding staffPhone = at(equipment, equipmentFindings, "010-6842-7135");
        Finding staffEmail = at(equipment, equipmentFindings, "assets16@company.invalid");
        Finding unowned = at(equipment, equipmentFindings, "010-3716-9204");
        assertEquals("BUSINESS", staffPhone.context());
        assertEquals(staffPhone.subjectKey(), staffEmail.subjectKey());
        assertEquals("PRIVATE", unowned.context());
        assertEquals(EvidenceDisposition.REVIEW, unowned.disposition());
        assertNull(unowned.subjectKey());
    }

    @Test
    void v14CurrentPublicSectionCannotOwnLaterPrivateSealedSlip() {
        for (String separator : List.of("\n", "\n\n")) {
            String text = "Current published staff directory, posted for general access:" + separator
                    + "Published name: 윤서람" + separator
                    + "Published phone: 02-6273-4185" + separator
                    + "Private sealed visitor slip" + separator
                    + "personal phone 010-6428-5731; personal email visitor@quietpost.invalid";
            var findings = scan(text).result().findings();
            Finding publishedName = at(text, findings, "윤서람");
            Finding publishedPhone = at(text, findings, "02-6273-4185");
            Finding privatePhone = at(text, findings, "010-6428-5731");
            Finding privateEmail = at(text, findings, "visitor@quietpost.invalid");
            assertEquals("PUBLIC", publishedPhone.context(), text);
            assertEquals(EvidenceDisposition.IGNORE, publishedName.disposition(), text);
            assertEquals(publishedName.subjectKey(), publishedPhone.subjectKey(), text);
            assertEquals("PRIVATE", privatePhone.context(), text);
            assertEquals("PRIVATE", privateEmail.context(), text);
            assertNull(privatePhone.subjectKey(), text);
            assertNull(privateEmail.subjectKey(), text);
        }
    }

    @Test
    void v14UnownedCueCannotPromoteLaterClassroomOrRoutineContacts() {
        String prior = "Confidential fragments from unrelated envelopes; no owner appears.\n"
                + "Fragment A contains a return phone: 010-6531-8274\n";
        for (String tail : List.of(
                "Classroom-only worksheet: these fields are fictional.\n"
                        + "Example phone: 010-6315-7429\nExample email: example@class.invalid",
                "Current published directory entry, posted for all visitors:\n"
                        + "Directory phone: 010-2294-6158\nDirectory email: contact@public.invalid",
                "Operations sheet with ordinary work contacts.\n"
                        + "Ordinary work phone: 010-9372-6481\n"
                        + "Ordinary work mailbox: ops@company.invalid")) {
            String text = prior + tail;
            var findings = scan(text).result().findings();
            Finding lastPhone = findings.stream().filter(f -> f.patternName().equals("PHONE"))
                    .reduce((first, second) -> second).orElseThrow();
            Finding lastEmail = findings.stream().filter(f -> f.patternName().equals("EMAIL"))
                    .reduce((first, second) -> second).orElseThrow();
            assertEquals(EvidenceDisposition.IGNORE, lastPhone.disposition(), text);
            assertEquals(EvidenceDisposition.IGNORE, lastEmail.disposition(), text);
        }
    }

    @Test
    void v14ImmediatePublishedFieldsOverrideEarlierPrivateStateOnlyWhenCurrent() {
        String prefix = "Private draft applicant record.\n"
                + "Name: 박다솜\nMobile: 010-6284-1739\n";
        String text = prefix + "Published phone: 010-3597-2184\n"
                + "Public email: archive@public.invalid\n"
                + "공개 전화: 010-2148-7653\n공개 이메일: desk@public.invalid";
        var findings = scan(text).result().findings();
        for (String value : List.of("010-3597-2184", "archive@public.invalid",
                "010-2148-7653", "desk@public.invalid")) {
            Finding published = at(text, findings, value);
            assertEquals("PUBLIC", published.context(), value);
            assertEquals(EvidenceDisposition.IGNORE, published.disposition(), value);
        }
        String future = prefix + "Publication queue: this may be published next month.\n"
                + "공개 예정 전화: 010-7651-4928\n"
                + "비공개 이메일: still.private@example.invalid";
        var futureFindings = scan(future).result().findings();
        for (String value : List.of("010-7651-4928", "still.private@example.invalid")) {
            Finding privateField = at(future, futureFindings, value);
            assertNotEquals("PUBLIC", privateField.context(), value);
            assertNotEquals(EvidenceDisposition.IGNORE, privateField.disposition(), value);
        }
    }

    @Test
    void v14RoutineDeskRowsAndOwnerlessCardsCannotInheritOneSectionSubject() {
        String desks = "Current published directory entry, posted for all visitors:\n"
                + "Visitor desk A phone: 010-2148-7653\n"
                + "Visitor desk A email: desk.a@public.invalid\n"
                + "Visitor desk B phone: 010-3597-2184\n"
                + "Visitor desk B email: desk.b@public.invalid";
        var deskFindings = scan(desks).result().findings();
        Finding aPhone = at(desks, deskFindings, "010-2148-7653");
        Finding aEmail = at(desks, deskFindings, "desk.a@public.invalid");
        Finding bPhone = at(desks, deskFindings, "010-3597-2184");
        Finding bEmail = at(desks, deskFindings, "desk.b@public.invalid");
        assertEquals("PUBLIC", aPhone.context());
        assertEquals(EvidenceDisposition.IGNORE, aPhone.disposition());
        assertNotNull(aPhone.subjectKey());
        assertEquals(aPhone.subjectKey(), aEmail.subjectKey());
        assertNotNull(bPhone.subjectKey());
        assertEquals(bPhone.subjectKey(), bEmail.subjectKey());
        assertNotEquals(aPhone.subjectKey(), bPhone.subjectKey());

        String cards = "Private draft payment form\n"
                + "Card number: 4111-1111-1111-1111\n"
                + "Card number: 5555-5555-5555-4444";
        var cardFindings = scan(cards).result().findings();
        Finding firstCard = at(cards, cardFindings, "4111-1111-1111-1111");
        Finding secondCard = at(cards, cardFindings, "5555-5555-5555-4444");
        assertEquals("PRIVATE", firstCard.context());
        assertNull(firstCard.subjectKey());
        assertNull(secondCard.subjectKey());
    }

    @Test
    void v14ArchiveRoleRequiresExplicitCurrentPublicContactFields() {
        String text = "Already published archive help line:\n"
                + "Public phone: 010-3597-2184\n"
                + "Public email: archive@public.invalid\n"
                + "Phone: 010-2148-7653";
        var findings = scan(text).result().findings();
        Finding archivePhone = at(text, findings, "010-3597-2184");
        Finding archiveEmail = at(text, findings, "archive@public.invalid");
        Finding unassignedPhone = at(text, findings, "010-2148-7653");
        assertEquals("PUBLIC", archivePhone.context());
        assertEquals(EvidenceDisposition.IGNORE, archivePhone.disposition());
        assertNotNull(archivePhone.subjectKey());
        assertEquals(archivePhone.subjectKey(), archiveEmail.subjectKey());
        assertNull(unassignedPhone.subjectKey());
    }

    @Test
    void v14DetachedNoteCannotOverrideLaterClassroomOrPublishedContactIgnore() {
        String prefix = "A detached sticky note\n";
        for (String tail : List.of(
                "Classroom-only worksheet: fictional\n"
                        + "Example phone: 010-6315-7429\n"
                        + "Example email: example@class.invalid",
                "Current published directory entry, posted for general access:\n"
                        + "Directory phone: 010-2294-6158\n"
                        + "Directory email: contact@public.invalid")) {
            String text = prefix + tail;
            var findings = scan(text).result().findings();
            Finding phone = one(findings, "PHONE");
            Finding email = one(findings, "EMAIL");
            assertEquals(EvidenceDisposition.IGNORE, phone.disposition(), text);
            assertEquals(EvidenceDisposition.IGNORE, email.disposition(), text);
        }
    }

    @Test
    void v14PublishedHeadingWithSameLineDraftNegationIsNotCurrentPublic() {
        String denied = "Current published directory (draft; not public yet):\n"
                + "Phone: 010-3597-2184";
        Finding deniedPhone = at(denied, scan(denied).result().findings(), "010-3597-2184");
        assertNotEquals("PUBLIC", deniedPhone.context());
        assertNotEquals(EvidenceDisposition.IGNORE, deniedPhone.disposition());

        String posted = "Current published directory, posted for general access:\n"
                + "Phone: 010-2148-7653";
        Finding postedPhone = at(posted, scan(posted).result().findings(), "010-2148-7653");
        assertEquals("PUBLIC", postedPhone.context());
        assertEquals(EvidenceDisposition.IGNORE, postedPhone.disposition());
    }

    @Test
    void v14ActualPaymentAuthorizationEndsClassroomScope() {
        for (String separator : List.of("\n", "\n\n")) {
            String text = "Classroom-only worksheet: these examples are fictional." + separator
                    + "Example phone: 010-6315-7429" + separator
                    + "Actual payment authorization:" + separator
                    + "Card number: 5555-5555-5555-4444";
            var findings = scan(text).result().findings();
            Finding example = at(text, findings, "010-6315-7429");
            Finding card = at(text, findings, "5555-5555-5555-4444");
            assertEquals(EvidenceDisposition.IGNORE, example.disposition(), text);
            assertEquals("PRIVATE", card.context(), text);
            assertEquals(EvidenceDisposition.CONFIRM, card.disposition(), text);
            assertNotNull(card.subjectKey(), text);
        }
    }

    @Test
    void v14ExplicitSingleCardRecordHasRoleOwnerButTwoCardsRemainUnowned() {
        for (String separator : List.of("\n", "\n\n")) {
            String submission = "카드 오류 확인 요청 — 제출 기록은 비공개입니다." + separator
                    + "카드번호: 4111-1111-1111-1112" + separator
                    + "아래 줄은 수업용 가상 예시이며 신청자 기록과 무관합니다." + separator
                    + "연습 이름: 정누리";
            var submitted = scan(submission).result().findings();
            Finding submittedCard = at(submission, submitted, "4111-1111-1111-1112");
            Finding lessonName = at(submission, submitted, "정누리");
            assertNotNull(submittedCard.subjectKey(), submission);
            assertNotEquals(submittedCard.subjectKey(), lessonName.subjectKey(), submission);

            String authorization = "Classroom worksheet only; examples are fictional." + separator
                    + "예시 이름: 고이든" + separator
                    + "Separate private payment authorization:" + separator
                    + "Card number: 5555-5555-5555-4444";
            var authorized = scan(authorization).result().findings();
            Finding paymentCard = at(authorization, authorized, "5555-5555-5555-4444");
            Finding exampleName = at(authorization, authorized, "고이든");
            assertNotNull(paymentCard.subjectKey(), authorization);
            assertNotEquals(paymentCard.subjectKey(), exampleName.subjectKey(), authorization);
        }

        String multiple = "Actual payment authorization:\n"
                + "Card number: 4111-1111-1111-1111\n"
                + "Card number: 5555-5555-5555-4444";
        var findings = scan(multiple).result().findings();
        assertNull(at(multiple, findings, "4111-1111-1111-1111").subjectKey());
        assertNull(at(multiple, findings, "5555-5555-5555-4444").subjectKey());
    }

    @Test
    void v15PublishedNoticeEndsAtSeparateUnpostedVisitRecord() {
        for (String separator : List.of("\n", "\n\n")) {
            String text = "이미 게시된 공개 안내 행:\n"
                    + "안내 전화: 010-2148-7653" + separator
                    + "별도 가정 방문 기록, 미게시" + separator
                    + "방문자: 강이솔" + separator
                    + "개인 이메일: visitor@quietpost.invalid" + separator
                    + "거주 주소: 가상시 모의구 연습로 18";
            var findings = scan(text).result().findings();
            Finding posted = at(text, findings, "010-2148-7653");
            assertEquals("PUBLIC", posted.context(), text);
            assertEquals(EvidenceDisposition.IGNORE, posted.disposition(), text);
            for (String value : List.of("강이솔", "visitor@quietpost.invalid",
                    "가상시 모의구 연습로 18")) {
                Finding privateValue = at(text, findings, value);
                assertEquals("PRIVATE", privateValue.context(), text);
                assertNotEquals(EvidenceDisposition.IGNORE, privateValue.disposition(), text);
            }
        }
    }

    @Test
    void v15FutureOrQuotedPublicationDoesNotReleasePrivateVisit() {
        for (String heading : List.of("공개 예정 안내 행", "'공개 안내'라는 라벨만 있는 초안",
                "Currently posted directory (draft, not posted yet)")) {
            String text = heading + "\n별도 가정 방문 기록, 미게시\n"
                    + "방문자: 강이솔\n개인 이메일: visitor@quietpost.invalid";
            var findings = scan(text).result().findings();
            assertEquals("PRIVATE", at(text, findings, "강이솔").context(), text);
            assertNotEquals(EvidenceDisposition.IGNORE,
                    at(text, findings, "visitor@quietpost.invalid").disposition(), text);
        }
    }

    @Test
    void v15RoleNamesShareOnlyTheirOwnRecordFields() {
        String text = "비공개 회원 신청 기록\n"
                + "회원 이름: 서다인\n개인 전화: 010-5627-3841\n"
                + "개인 메일: member@linenmail.invalid\n"
                + "별도 구매팀 업무 연락처\n"
                + "업무 전화: 02-6273-4185";
        var findings = scan(text).result().findings();
        Finding member = at(text, findings, "서다인");
        assertNotNull(member.subjectKey());
        assertEquals(member.subjectKey(), at(text, findings, "010-5627-3841").subjectKey());
        assertEquals(member.subjectKey(), at(text, findings, "member@linenmail.invalid").subjectKey());
        Finding office = at(text, findings, "02-6273-4185");
        assertNotEquals(member.subjectKey(), office.subjectKey());
        assertEquals(EvidenceDisposition.IGNORE, office.disposition());

        String title = "Name of the practice project: 서다인\n물품 이름: 종이함";
        assertTrue(scan(title).result().findings().stream()
                .noneMatch(f -> f.patternName().equals("PERSON_NAME")));
    }

    @Test
    void v15PdfLogicalFieldsBridgeOneBlankLineButStopAtNewRecord() {
        String text = "비공개 수취 기록\n수취인:\n\n오해린\n"
                + "계좌번호:\n\n327-68-194205\n"
                + "개인 전화:\n\n010-9063-4517\n"
                + "별도 업무팀 연락처\n업무 전화:\n\n02-6273-4185";
        var findings = scan(text).result().findings();
        Finding recipient = at(text, findings, "오해린");
        Finding account = at(text, findings, "327-68-194205");
        Finding personalPhone = at(text, findings, "010-9063-4517");
        Finding workPhone = at(text, findings, "02-6273-4185");
        assertEquals(recipient.subjectKey(), account.subjectKey());
        assertEquals(recipient.subjectKey(), personalPhone.subjectKey());
        assertEquals("PRIVATE", account.context());
        assertEquals(EvidenceDisposition.CONFIRM, account.disposition());
        assertEquals("PRIVATE", personalPhone.context());
        assertEquals(EvidenceDisposition.CONFIRM, personalPhone.disposition());
        assertNotEquals(recipient.subjectKey(), workPhone.subjectKey());
        assertEquals(EvidenceDisposition.IGNORE, workPhone.disposition());
    }

    @Test
    void v15ExplicitEnvelopeKeysStayDistinctAndAnonymousScrapStaysUnowned() {
        String text = "봉인된 비공개 접수\n"
                + "봉투 A\n개인 전화: 010-7189-4023\n"
                + "봉투 B\n개인 메일: yeoul.moon@example.invalid\n"
                + "별도 이름 없는 스크랩\n개인 전화: 010-6531-8274";
        var findings = scan(text).result().findings();
        Finding a = at(text, findings, "010-7189-4023");
        Finding b = at(text, findings, "yeoul.moon@example.invalid");
        Finding anonymous = at(text, findings, "010-6531-8274");
        assertNotNull(a.subjectKey());
        assertNotNull(b.subjectKey());
        assertNotEquals(a.subjectKey(), b.subjectKey());
        assertNull(anonymous.subjectKey());
        assertEquals(EvidenceDisposition.REVIEW, anonymous.disposition());
    }

    @Test
    void v15KoreanClassroomScopeEndsBeforeActualPrivatePayment() {
        String text = "교실 실습 예시이며 실제 고객 기록이 아닙니다.\n"
                + "연습 이름: 차이든\n가린 주민번호: 900101-1******\n"
                + "가린 외국인등록번호: 900101-5******\n"
                + "실제 비공개 결제 기록\n결제 카드번호: 5555-5555-5555-4444";
        var findings = scan(text).result().findings();
        for (String value : List.of("차이든", "900101-1******", "900101-5******")) {
            Finding example = at(text, findings, value);
            assertEquals("UNKNOWN", example.context(), text);
            assertEquals(EvidenceDisposition.IGNORE, example.disposition(), text);
        }
        Finding card = at(text, findings, "5555-5555-5555-4444");
        assertEquals("PRIVATE", card.context());
        assertEquals(EvidenceDisposition.CONFIRM, card.disposition());
    }

    @Test
    void v15PostedMailAndCellArePublicOnlyOnTheirOwnRow() {
        String text = "이미 게시된 일반 문의 mail: help@public.invalid\n"
                + "이미 게시된 일반 문의 cell: 010-2148-7653\n"
                + "별도 비공개 지명자 기록, 미게시\n"
                + "지명자: 류하린\n개인 mail: private@quietpost.invalid\n"
                + "개인 cell: 010-6428-5731";
        var findings = scan(text).result().findings();
        for (String value : List.of("help@public.invalid", "010-2148-7653")) {
            Finding posted = at(text, findings, value);
            assertEquals("PUBLIC", posted.context(), text);
            assertEquals(EvidenceDisposition.IGNORE, posted.disposition(), text);
        }
        Finding owner = at(text, findings, "류하린");
        for (String value : List.of("private@quietpost.invalid", "010-6428-5731")) {
            Finding privateValue = at(text, findings, value);
            assertEquals("PRIVATE", privateValue.context(), text);
            assertNotEquals(EvidenceDisposition.IGNORE, privateValue.disposition(), text);
            assertEquals(owner.subjectKey(), privateValue.subjectKey(), text);
        }
    }

    @Test
    void v15SameRowPublishedContactsDoNotInheritPrivateMemberOwner() {
        String text = "비공개 회원 기록\n회원 이름: 서다인\n"
                + "개인 전화: 010-5627-3841\n"
                + "이미 게시된 일반 문의 mail: help@public.invalid\n"
                + "이미 게시된 일반 문의 cell: 010-2148-7653";
        var findings = scan(text).result().findings();
        Finding member = at(text, findings, "서다인");
        Finding postedMail = at(text, findings, "help@public.invalid");
        Finding postedCell = at(text, findings, "010-2148-7653");
        assertNotNull(member.subjectKey());
        assertNotNull(postedMail.subjectKey());
        assertEquals(postedMail.subjectKey(), postedCell.subjectKey());
        assertNotEquals(member.subjectKey(), postedMail.subjectKey());
        assertEquals(EvidenceDisposition.IGNORE, postedMail.disposition());
        assertEquals(EvidenceDisposition.IGNORE, postedCell.disposition());
    }

    @Test
    void v15PublishedHeadingDoesNotSuppressExplicitEmergencyOrOrdinaryOfficeMail() {
        String text = "이미 게시된 일반 문의 안내\n"
                + "공개 전화: 010-2148-7653\n"
                + "비상 연락 전화: 010-7189-4023\n"
                + "별도 업무팀 연락처\n"
                + "Ordinary office mail: office@company.invalid";
        var findings = scan(text).result().findings();
        Finding posted = at(text, findings, "010-2148-7653");
        Finding emergency = at(text, findings, "010-7189-4023");
        Finding office = at(text, findings, "office@company.invalid");
        assertEquals("PUBLIC", posted.context());
        assertEquals(EvidenceDisposition.IGNORE, posted.disposition());
        assertEquals("EMERGENCY", emergency.context());
        assertNotEquals(EvidenceDisposition.IGNORE, emergency.disposition());
        assertEquals("BUSINESS", office.context());
        assertEquals(EvidenceDisposition.IGNORE, office.disposition());
    }

    @Test
    void v15SectionIndexLimitCannotCarryPublicStateIntoUnindexedText() {
        StringBuilder document = new StringBuilder("이미 게시된 일반 문의 안내\n"
                + "공개 전화: 010-2148-7653\n");
        for (int i = 1; i < 10_000; i++) {
            document.append("이미 게시된 일반 문의 안내\n");
        }
        document.append("별도 가정 방문 기록, 미게시\n방문자: 강이솔");
        String text = document.toString();
        var result = scan(text).result();
        var findings = result.findings();
        assertEquals(EvidenceDisposition.IGNORE,
                at(text, findings, "010-2148-7653").disposition());
        assertNotEquals(EvidenceDisposition.IGNORE,
                at(text, findings, "강이솔").disposition());
        assertNotEquals(ScanVerdict.NOT_SENSITIVE, result.verdict());
    }

    @Test
    void v15SeparateWorkPhoneDoesNotBelongToCardholderOrGuardian() {
        for (String separator : List.of("\n", "\n\n")) {
            String cardRecord = "비공개 결제 위임서" + separator
                    + "카드 명의자: 이다현" + separator
                    + "카드번호: 4111-1111-1111-1111" + separator
                    + "업무 담당 전화: 010-3472-8891";
            var cardFindings = scan(cardRecord).result().findings();
            Finding cardholder = at(cardRecord, cardFindings, "이다현");
            Finding card = at(cardRecord, cardFindings, "4111-1111-1111-1111");
            Finding operator = at(cardRecord, cardFindings, "010-3472-8891");
            assertNotNull(cardholder.subjectKey(), cardRecord);
            assertEquals(cardholder.subjectKey(), card.subjectKey(), cardRecord);
            assertNotNull(operator.subjectKey(), cardRecord);
            assertNotEquals(cardholder.subjectKey(), operator.subjectKey(), cardRecord);
            assertEquals(EvidenceDisposition.IGNORE, operator.disposition(), cardRecord);

            String guardianRecord = "Classroom-only worksheet: examples are fictional." + separator
                    + "Student example name: 조하나" + separator
                    + "Example phone: 010-6315-7429" + separator
                    + "Separate actual confidential guardian callback entry:" + separator
                    + "Guardian name: 서아린" + separator
                    + "Guardian mobile: 010-8427-3165" + separator
                    + "Guardian email: arin.seo@example.invalid" + separator
                    + "Staff office phone: 010-2957-4816";
            var guardianFindings = scan(guardianRecord).result().findings();
            Finding guardian = at(guardianRecord, guardianFindings, "서아린");
            Finding mobile = at(guardianRecord, guardianFindings, "010-8427-3165");
            Finding email = at(guardianRecord, guardianFindings, "arin.seo@example.invalid");
            Finding staff = at(guardianRecord, guardianFindings, "010-2957-4816");
            assertEquals(guardian.subjectKey(), mobile.subjectKey(), guardianRecord);
            assertEquals(guardian.subjectKey(), email.subjectKey(), guardianRecord);
            assertNotNull(staff.subjectKey(), guardianRecord);
            assertNotEquals(guardian.subjectKey(), staff.subjectKey(), guardianRecord);
            assertEquals(EvidenceDisposition.IGNORE, staff.disposition(), guardianRecord);
        }
    }

    @Test
    void v16TypedUnverifiedPrivateValuesRemainReviewEvidenceWithoutDecoyCodes() {
        String maskedAccount = "Private tenancy deposit ledger; the bank account was partly obscured.\n"
                + "Deposit destination account: 193-***-820617";
        var accountScan = scan(maskedAccount).result();
        Finding account = at(maskedAccount, accountScan.findings(), "193-***-820617");
        assertEquals(ScanVerdict.REVIEW_REQUIRED, accountScan.verdict());
        assertEquals(EntityForm.MASKED, account.form());
        assertEquals(ValidationStatus.UNKNOWN, account.validationStatus());
        assertEquals(EvidenceDisposition.REVIEW, account.disposition());
        assertNotNull(account.subjectKey());

        String invalidCard = "Private dispute note for a claimant.\n"
                + "Card digits copied from the claim: 4000 0000 0000 0052\n"
                + "Packaging batch stamp: 4000-0000-0000-0052X";
        var cardScan = scan(invalidCard).result();
        Finding card = at(invalidCard, cardScan.findings(), "4000 0000 0000 0052");
        assertEquals(ScanVerdict.REVIEW_REQUIRED, cardScan.verdict());
        assertEquals(EntityForm.INVALID_CANDIDATE, card.form());
        assertEquals(ValidationStatus.FAIL, card.validationStatus());
        assertEquals(EvidenceDisposition.REVIEW, card.disposition());
        assertNotNull(card.subjectKey());
        assertTrue(cardScan.findings().stream().noneMatch(f -> f.offset()
                == invalidCard.indexOf("4000-0000-0000-0052X")));

        String invalidDate = "Restricted benefits intake copy for a claimant.\n"
                + "Resident registration number as copied: 139901-3123456\n"
                + "Equipment code: 010-0000-2124Q\n"
                + "Order reference: 4000-0000-0000-0024R";
        var residentScan = scan(invalidDate).result();
        Finding resident = at(invalidDate, residentScan.findings(), "139901-3123456");
        assertEquals(ScanVerdict.REVIEW_REQUIRED, residentScan.verdict());
        assertEquals(EntityForm.INVALID_CANDIDATE, resident.form());
        assertEquals(ValidationStatus.FAIL, resident.validationStatus());
        assertEquals(EvidenceDisposition.REVIEW, resident.disposition());
        assertNotNull(resident.subjectKey());
        assertEquals(1, residentScan.findings().size());
    }

    @Test
    void v16PublishedRoleEndsBeforeNamedPrivateRecordAcrossLayoutBlanks() {
        for (String separator : List.of("\n", "\n\n", "\r\n\r\n")) {
            String text = "The help desk listing is already on the public notice board." + separator
                    + "Published help phone: 02-2541-6703" + separator
                    + "Published help mail: guide@synthetic.invalid" + separator
                    + "The following sealed relocation interview was never posted; it is a separate household record."
                    + separator + "Resident interviewed: 김가온" + separator
                    + "Private mobile for that resident: 010-3814-7265" + separator
                    + "New home address for that resident: 가상특별시 예시구 허구로 25, 301호";
            var findings = scan(text).result().findings();
            Finding publicPhone = at(text, findings, "02-2541-6703");
            Finding publicMail = at(text, findings, "guide@synthetic.invalid");
            Finding name = at(text, findings, "김가온");
            Finding mobile = at(text, findings, "010-3814-7265");
            Finding address = at(text, findings, "가상특별시 예시구 허구로 25, 301호");
            assertEquals("PUBLIC", publicPhone.context(), text);
            assertEquals(EvidenceDisposition.IGNORE, publicPhone.disposition(), text);
            assertEquals(publicPhone.subjectKey(), publicMail.subjectKey(), text);
            assertNotNull(publicPhone.subjectKey(), text);
            assertEquals("PRIVATE", name.context(), text);
            assertEquals(name.subjectKey(), mobile.subjectKey(), text);
            assertEquals(name.subjectKey(), address.subjectKey(), text);
            assertNotEquals(name.subjectKey(), publicPhone.subjectKey(), text);
        }
    }

    @Test
    void v16PacketKeysSeparateOwnersAndLooseNotesStayUnowned() {
        String packets = "Two unrelated sealed grant packets arrived together; packet keys identify records, not people.\n"
                + "Packet Cedar-8: private callback phone 010-5128-7406\n"
                + "Packet Cedar-8: private reply mail cedar@synthetic.invalid\n"
                + "Packet Quartz-8: private reply mail quartz@synthetic.invalid";
        var packetFindings = scan(packets).result().findings();
        Finding cedarPhone = at(packets, packetFindings, "010-5128-7406");
        Finding cedarMail = at(packets, packetFindings, "cedar@synthetic.invalid");
        Finding quartzMail = at(packets, packetFindings, "quartz@synthetic.invalid");
        assertNotNull(cedarPhone.subjectKey());
        assertEquals(cedarPhone.subjectKey(), cedarMail.subjectKey());
        assertNotEquals(cedarPhone.subjectKey(), quartzMail.subjectKey());
        assertEquals(EvidenceDisposition.REVIEW, cedarPhone.disposition());
        assertEquals(EvidenceDisposition.REVIEW, cedarMail.disposition());
        assertEquals(EvidenceDisposition.REVIEW, quartzMail.disposition());

        String loose = "These two loose private notes were found in different trays. "
                + "Neither has a person, case key, or shared source.\n"
                + "First loose note: call 010-6137-4820\n"
                + "Other loose note: reply to loose@synthetic.invalid";
        var looseFindings = scan(loose).result().findings();
        assertNull(at(loose, looseFindings, "010-6137-4820").subjectKey());
        Finding looseMail = at(loose, looseFindings, "loose@synthetic.invalid");
        assertNull(looseMail.subjectKey());
        assertEquals(EvidenceDisposition.REVIEW, looseMail.disposition());
    }

    @Test
    void v16NarrativeAndFourColumnGuestRowsKeepSubjectBoundaries() {
        String narrators = "For the private oral-history files, narrator 김가온 supplied mobile "
                + "010-5738-2416; narrator 이다온 supplied home address "
                + "가상특별시 예시구 허구로 12, 302호. Their permissions are separate.";
        var narrativeFindings = scan(narrators).result().findings();
        Finding first = at(narrators, narrativeFindings, "김가온");
        Finding second = at(narrators, narrativeFindings, "이다온");
        assertEquals(first.subjectKey(), at(narrators, narrativeFindings, "010-5738-2416").subjectKey());
        assertEquals(second.subjectKey(), at(narrators, narrativeFindings,
                "가상특별시 예시구 허구로 12, 302호").subjectKey());
        assertNotEquals(first.subjectKey(), second.subjectKey());

        for (String row : List.of(
                "Guest | Mobile | Reply mail | Home mailing address\n"
                        + "김가온 | 010-7341-2685 | guest@synthetic.invalid | "
                        + "가상특별시 예시구 허구로 13, 401호",
                "Guest\nMobile\nReply mail\nHome mailing address\n\n"
                        + "김가온\n010-7341-2685\nguest@synthetic.invalid\n"
                        + "가상특별시 예시구 허구로 13, 401호")) {
            String text = "The following unpublished guest arrival row belongs to one reservation holder.\n"
                    + row;
            var findings = scan(text).result().findings();
            Finding guest = at(text, findings, "김가온");
            assertEquals(guest.subjectKey(), at(text, findings, "010-7341-2685").subjectKey());
            assertEquals(guest.subjectKey(), at(text, findings, "guest@synthetic.invalid").subjectKey());
            assertEquals(guest.subjectKey(), at(text, findings,
                    "가상특별시 예시구 허구로 13, 401호").subjectKey());
            assertNotNull(guest.subjectKey());
        }
    }

    @Test
    void v16PrivateSectionDoesNotMergeExplicitlySeparateRecords() {
        String text = "Restricted case note for two separate claimants.\n"
                + "Record A:\n"
                + "Complainant home phone: 010-8472-3156\n"
                + "Complainant private mail: first@synthetic.invalid\n"
                + "Record B:\n"
                + "Complainant home phone: 010-6284-1735";
        var findings = scan(text).result().findings();
        Finding first = at(text, findings, "010-8472-3156");
        Finding firstMail = at(text, findings, "first@synthetic.invalid");
        Finding second = at(text, findings, "010-6284-1735");
        assertNotNull(first.subjectKey());
        assertEquals(first.subjectKey(), firstMail.subjectKey());
        assertNotNull(second.subjectKey());
        assertNotEquals(first.subjectKey(), second.subjectKey());
    }

    @Test
    void v16IncompleteGuestRowCannotBorrowNextRowsAddress() {
        String text = "The following unpublished guest arrival row belongs to one reservation holder.\n"
                + "Guest | Mobile | Reply mail | Home mailing address\n"
                + "김가온 | 010-4821-6375 | first@synthetic.invalid | \n"
                + "이다온 | 010-3652-7481 | second@synthetic.invalid | "
                + "가상특별시 예시구 허구로 19, 202호";
        var findings = scan(text).result().findings();
        Finding second = at(text, findings, "이다온");
        Finding address = at(text, findings, "가상특별시 예시구 허구로 19, 202호");
        assertEquals(second.subjectKey(), address.subjectKey());
        assertNotNull(second.subjectKey());
        assertTrue(findings.stream().noneMatch(f -> f.patternName().equals("PERSON_NAME")
                && f.offset() == text.indexOf("김가온")));
    }

    @Test
    void v16GuestRowCannotBorrowFromNextMalformedRow() {
        for (String rows : List.of(
                "김가온 | 010-4821-6375 | first@synthetic.invalid | \n"
                        + "이다온 | unavailable | second@synthetic.invalid | "
                        + "가상특별시 예시구 허구로 19, 202호",
                "김가온\n010-4821-6375\nfirst@synthetic.invalid\n"
                        + "이다온\nunavailable\nsecond@synthetic.invalid\n"
                        + "가상특별시 예시구 허구로 19, 202호")) {
            String text = "The following unpublished guest arrival rows are separate.\n"
                    + "Guest | Mobile | Reply mail | Home mailing address\n" + rows;
            var findings = scan(text).result().findings();
            assertTrue(findings.stream().noneMatch(f -> f.patternName().equals("PERSON_NAME")
                    && f.offset() == text.indexOf("김가온")));
            assertNotNull(at(text, findings, "가상특별시 예시구 허구로 19, 202호"));
        }
    }

    @Test
    void v16UnownedCueNeedsAValidNameBeforeItCanReset() {
        String text = "These two loose private notes were found in different trays. "
                + "Neither has a person, case key, or shared source.\n"
                + "Visitor name: unassigned\n"
                + "First loose note phone: 010-4872-1365\n"
                + "Visitor name: 이다온\n"
                + "Visitor mobile: 010-5731-8462";
        var findings = scan(text).result().findings();
        assertNull(at(text, findings, "010-4872-1365").subjectKey());
        Finding visitor = at(text, findings, "이다온");
        Finding visitorPhone = at(text, findings, "010-5731-8462");
        assertNotNull(visitor.subjectKey());
        assertEquals(visitor.subjectKey(), visitorPhone.subjectKey());
    }

    @Test
    void v16KoreanNonNameValuesCannotResetAnonymousScope() {
        for (String placeholder : List.of("고객", "이름")) {
            String text = "These two loose private notes were found in different trays. "
                    + "Neither has a person, case key, or shared source.\n"
                    + "Visitor name: " + placeholder + "\n"
                    + "First loose note phone: 010-4872-1365\n"
                    + "Visitor name: 이다온\n"
                    + "Visitor mobile: 010-5731-8462";
            var findings = scan(text).result().findings();
            assertTrue(findings.stream().noneMatch(f -> f.patternName().equals("PERSON_NAME")
                    && f.offset() == text.indexOf(placeholder)));
            assertNull(at(text, findings, "010-4872-1365").subjectKey());
            Finding visitor = at(text, findings, "이다온");
            assertNotNull(visitor.subjectKey());
            assertEquals(visitor.subjectKey(), at(text, findings, "010-5731-8462").subjectKey());
        }
    }

    @Test
    void v16MaskedCardInNamedTypedGroupKeepsTheOwnerAcrossPdfBlanks() {
        for (String separator : List.of("\n", "\n\n")) {
            String text = "Private draft payment form\n"
                    + "Name: 최라온" + separator
                    + "Card number: 4242-42**-****-4242\n"
                    + "The obscured digits are unavailable to the reviewer.";
            var findings = scan(text).result().findings();
            Finding name = at(text, findings, "최라온");
            Finding maskedCard = at(text, findings, "4242-42**-****-4242");
            assertEquals(EntityForm.MASKED, maskedCard.form());
            assertEquals(EvidenceDisposition.REVIEW, maskedCard.disposition());
            assertNotNull(name.subjectKey());
            assertEquals(name.subjectKey(), maskedCard.subjectKey());
        }
    }

    @Test
    void v16NamedTypedGroupDoesNotCrossNewRecordBeforeMaskedCard() {
        String text = "Private draft payment form\n"
                + "Name: 최라온\n"
                + "New visitor record: separate from the first form\n"
                + "Card number: 4242-42**-****-4242";
        var findings = scan(text).result().findings();
        Finding name = at(text, findings, "최라온");
        Finding card = at(text, findings, "4242-42**-****-4242");
        assertNotNull(card.subjectKey());
        assertNotEquals(name.subjectKey(), card.subjectKey());
    }

    @Test
    void v16MixedSameLineNameAndCardCannotReverseFieldBoundary() {
        String text = "Private draft payment form\n"
                + "Payment card number: legal name / 성명 최라온; 4242-42**-****-4242";
        var findings = scan(text).result().findings();
        Finding card = at(text, findings, "4242-42**-****-4242");
        assertEquals(EntityForm.MASKED, card.form());
        assertEquals(EvidenceDisposition.REVIEW, card.disposition());
    }

    @Test
    void v16RejectedNameValueCannotBecomeTypedCardOwner() {
        String text = "Private draft payment form\n"
                + "Name: 고객\n"
                + "Card number: 4242-42**-****-4242";
        var findings = scan(text).result().findings();
        assertTrue(findings.stream().noneMatch(f -> f.patternName().equals("PERSON_NAME")
                && f.offset() == text.indexOf("고객")));
        Finding card = at(text, findings, "4242-42**-****-4242");
        assertEquals(EvidenceDisposition.REVIEW, card.disposition());
        assertNotNull(card.subjectKey());
        assertFalse(card.subjectKey().startsWith("typed-person-"));
    }

    @Test
    void v16TypedCardWithAlphanumericSuffixIsNotPartialPaymentEvidence() {
        String text = "Private dispute note for a claimant.\n"
                + "Card digits copied from the claim: 4000 0000 0000 0052X\n"
                + "Payment card number: 4111-1111-1111-1111R";
        var result = scan(text).result();
        assertTrue(result.findings().stream().noneMatch(f -> f.patternName().equals("CREDIT_CARD")));
        assertEquals(ScanVerdict.NOT_SENSITIVE, result.verdict());
    }

    @Test
    void v16LooseNoteAnonymityEndsAtExplicitNamedRecord() {
        String text = "These two loose private notes were found in different trays. "
                + "Neither has a person, case key, or shared source.\n"
                + "First loose note: call 010-4872-1365\n"
                + "Visitor name: 이다온\n"
                + "Visitor mobile: 010-5731-8462";
        var findings = scan(text).result().findings();
        assertNull(at(text, findings, "010-4872-1365").subjectKey());
        Finding visitor = at(text, findings, "이다온");
        Finding visitorPhone = at(text, findings, "010-5731-8462");
        assertNotNull(visitor.subjectKey());
        assertEquals(visitor.subjectKey(), visitorPhone.subjectKey());
    }

    @Test
    void v16TypedAccountMayCrossPdfLayoutBlanksButNotAnotherField() {
        String text = "Restricted reimbursement form for a single claimant.\n"
                + "Claimant: 김가온\n"
                + "Claimant remittance account (Harbor Bank):\n\n \n\n"
                + "321-604-880011\n"
                + "Finance office phone: 02-3814-7265";
        var result = scan(text).result();
        Finding name = at(text, result.findings(), "김가온");
        Finding account = at(text, result.findings(), "321-604-880011");
        Finding office = at(text, result.findings(), "02-3814-7265");
        assertEquals(ValidationStatus.NOT_APPLICABLE, account.validationStatus());
        assertEquals(EvidenceDisposition.CONFIRM, account.disposition());
        assertEquals(name.subjectKey(), account.subjectKey());
        assertNotEquals(name.subjectKey(), office.subjectKey());

        String interrupted = "Restricted reimbursement form for a single claimant.\n"
                + "Claimant remittance account:\n\n"
                + "New visitor record: a separate contact.\n"
                + "321-604-880011";
        var interruptedFindings = scan(interrupted).result().findings();
        assertTrue(interruptedFindings.stream().noneMatch(f -> f.patternName().equals("BANK_ACCOUNT")
                && f.disposition() == EvidenceDisposition.CONFIRM));
    }

    @Test
    void v16EmergencyOwnerAddressStaysEmergencyAndWorkLineStaysSeparate() {
        String text = "Emergency shelter pickup sheet, internal to the response team.\n"
                + "Emergency pickup volunteer: 이다온\n"
                + "That volunteer's mobile: 010-6318-7245\n"
                + "That volunteer's temporary home address: 가상특별시 예시구 허구로 31, 2층\n"
                + "Generic agency work mail: response@synthetic.invalid";
        var findings = scan(text).result().findings();
        Finding person = at(text, findings, "이다온");
        Finding address = at(text, findings, "가상특별시 예시구 허구로 31, 2층");
        Finding work = at(text, findings, "response@synthetic.invalid");
        assertEquals("EMERGENCY", address.context());
        assertEquals(person.subjectKey(), address.subjectKey());
        assertEquals("BUSINESS", work.context());
        assertEquals(EvidenceDisposition.IGNORE, work.disposition());
        assertNotEquals(person.subjectKey(), work.subjectKey());
    }

    @Test
    void v16PublicBuildingWingAndUnpostedPickupRoleAreScoped() {
        String publicCard = "This gallery information card is currently published online.\n"
                + "Public contact person: 김가온\n"
                + "Visitor address: 가상특별시 예시구 전시로 5, 안내동\n"
                + "Equipment code: 010-0000-1105X";
        var publicFindings = scan(publicCard).result().findings();
        Finding address = at(publicCard, publicFindings,
                "가상특별시 예시구 전시로 5, 안내동");
        assertEquals("PUBLIC", address.context());
        assertEquals(EvidenceDisposition.IGNORE, address.disposition());
        assertEquals(at(publicCard, publicFindings, "김가온").subjectKey(), address.subjectKey());

        String privateCard = "미공개 개인 물품 수령 카드. 아래 두 칸은 같은 수령자에게 속합니다.\n"
                + "수령 담당자: 이다온\n"
                + "그 수령자의 집 연락처: 010-7428-3615\n"
                + "이 카드는 안내 게시판에 올리지 않았습니다.";
        var privateFindings = scan(privateCard).result().findings();
        Finding recipient = at(privateCard, privateFindings, "이다온");
        Finding phone = at(privateCard, privateFindings, "010-7428-3615");
        assertEquals("PRIVATE", recipient.context());
        assertEquals(EvidenceDisposition.CONFIRM, recipient.disposition());
        assertEquals(recipient.subjectKey(), phone.subjectKey());
    }

    @Test
    void v16NarrativePdfWrapLinksAddressButNotFollowingMaintenanceLine() {
        String text = "In a restricted move request, resident 김가온 asked that future letters go to\n\n"
                + "가상특별시 예시구 허구로 23, 807호, which is that resident's new home. "
                + "The building's ordinary maintenance line is 02-7482-3651.";
        var findings = scan(text).result().findings();
        Finding resident = at(text, findings, "김가온");
        Finding address = at(text, findings, "가상특별시 예시구 허구로 23, 807호");
        Finding maintenance = at(text, findings, "02-7482-3651");
        assertEquals(resident.subjectKey(), address.subjectKey());
        assertEquals("BUSINESS", maintenance.context());
        assertNotNull(maintenance.subjectKey());
        assertNotEquals(resident.subjectKey(), maintenance.subjectKey());
    }

    @Test
    void v16PostedPublicDeskInEmergencyRosterHasItsOwnRole() {
        for (String lineBreak : List.of("\n", "\n\n")) {
            String text = String.join(lineBreak,
                    "재난 대응 자원봉사자 비상연락표. 개인 행은 대외 공개 금지.",
                    "성명: 강새롬",
                    "비상 휴대전화: 010-9136-2748",
                    "대피 주소: 상상시 임시구 안전로 27, 4층",
                    "행사 웹사이트에 이미 게시된 일반 문의 전화: 010-2568-4013",
                    "행사 웹사이트에 이미 게시된 일반 문의 메일: help-j1@public.invalid");
            var findings = scan(text).result().findings();
            Finding name = at(text, findings, "강새롬");
            Finding emergencyPhone = at(text, findings, "010-9136-2748");
            Finding emergencyAddress = at(text, findings, "상상시 임시구 안전로 27, 4층");
            Finding publicPhone = at(text, findings, "010-2568-4013");
            Finding publicMail = at(text, findings, "help-j1@public.invalid");
            assertEquals("EMERGENCY", name.context());
            assertEquals("EMERGENCY", emergencyPhone.context());
            assertEquals("EMERGENCY", emergencyAddress.context());
            assertEquals(name.subjectKey(), emergencyPhone.subjectKey());
            assertEquals(name.subjectKey(), emergencyAddress.subjectKey());
            assertEquals("PUBLIC", publicPhone.context());
            assertEquals("PUBLIC", publicMail.context());
            assertEquals(EvidenceDisposition.IGNORE, publicPhone.disposition());
            assertEquals(EvidenceDisposition.IGNORE, publicMail.disposition());
            assertNotNull(publicPhone.subjectKey());
            assertEquals(publicPhone.subjectKey(), publicMail.subjectKey());
            assertNotEquals(name.subjectKey(), publicPhone.subjectKey());
        }
    }

    @Test
    void truncatedRuleScanIsNeverConcludedSafe() {
        RuleBasedScanner oldScanner = new RuleBasedScanner(PolicyRules.provider());
        String longText = "a".repeat(5_000_001);
        var detail = oldScanner.scanDetailed(ScanRequest.full("f", "v", longText, "text/plain"));
        assertEquals(ScanCoverage.PARTIAL, detail.coverage());
        assertEquals(ScanVerdict.UNDETERMINED, detail.result().verdict());
        assertFalse(detail.result().isConclusive());
    }
}
