package com.docversion.dlp.rule;

import com.docversion.dlp.api.Severity;

import java.util.List;

/**
 * Versioned deterministic candidate rules for the new DLP policy's shadow run.
 * The current database-backed production rules remain unchanged. Name and
 * address spans require capture groups and are added by PolicyRuleScanner.
 */
public final class PolicyRules {
    public static final String VERSION = "DLP_5X_POLICY_V18";
    public static final int THRESHOLD = 50;

    private PolicyRules() {
    }

    public static RuleProvider provider() {
        return new StaticRuleProvider(List.of(
                rule("SSN", "주민등록번호",
                        "(?<!\\d)\\d{6}[- \\r\\n]?[1-4]\\d{6}(?!\\d)",
                        Severity.HIGH, 0, 100, "SSN_CHECKSUM", null, 0, 7, 0),
                rule("FOREIGN_REGISTRATION_NUMBER", "외국인등록번호",
                        "(?<!\\d)\\d{6}[- \\r\\n]?[5-8]\\d{6}(?!\\d)",
                        Severity.HIGH, 0, 0, null, null, 0, 7, 0),
                rule("SSN", "일부 가려진 주민등록번호",
                        "(?<!\\d)\\d{6}[- ]?(?:[1-4][*Xx•]{6}|[*Xx•]{7})(?![\\w*Xx•])",
                        Severity.HIGH, 0, 0, null, null, 0, 6, 0),
                rule("FOREIGN_REGISTRATION_NUMBER", "일부 가려진 외국인등록번호",
                        "(?<!\\d)\\d{6}[- ]?[5-8][*Xx•]{6}(?![\\w*Xx•])",
                        Severity.HIGH, 0, 0, null, null, 0, 6, 0),
                rule("CREDIT_CARD", "신용카드번호",
                        "(?<!\\d)(?:\\d[- .]?){14,15}\\d(?!\\d)",
                        Severity.HIGH, 0, 100, "LUHN",
                        "(?i)(?:신용\\s*카드|결제\\s*카드|결제용\\s*플라스틱|카드(?:\\s*[가-힣]{1,6}){0,2}\\s*번호|payment\\s*(?:card|plastic)|card\\s*number)",
                        240, 4, 4),
                rule("CREDIT_CARD", "일부 가려진 신용카드번호",
                        "(?<![\\w*Xx•])\\d{4}[- ]?[*Xx•]{4}[- ]?[*Xx•]{4}[- ]?\\d{4}(?![\\w*Xx•])",
                        Severity.HIGH, 0, 0, null,
                        "(?i)(?:신용\\s*카드|결제\\s*카드|카드(?:\\s*[가-힣]{1,6}){0,2}\\s*번호|payment\\s*card|card\\s*number)",
                        100, 4, 4),
                rule("BANK_ACCOUNT", "계좌번호",
                        "(?<![\\d+])\\d{2,6}(?:-\\d{2,6}){2,3}(?!-?\\d)",
                        Severity.HIGH, 80, 80, null,
                        "(?i)(?:계좌|입금|송금|이체|예금주|은행|받을\\s*곳|bank\\s*account|remittance|deposit\\s*account)",
                        100, 0, 0),
                rule("BANK_ACCOUNT", "일부 가려진 계좌번호",
                        "(?<![\\w*Xx•])\\d{2,6}(?:-\\d{2,6}){0,2}-[*Xx•]{2,6}(?:-\\d{2,6}){1,2}(?![\\w*Xx•])",
                        Severity.HIGH, 0, 0, null,
                        "(?i)(?:계좌|입금|송금|이체|예금주|은행|받을\\s*곳|bank\\s*account|remittance|deposit\\s*account)",
                        100, 0, 0),
                rule("PHONE", "전화번호",
                        "(?<![\\w+])(?:(?:\\+82[-. ]?1[016789]|01[016789])[-. ]?\\d{3,4}|(?:02|0[3-6][1-5])[-. ]?\\d{3,4})[-. ]?\\d{4}(?!\\d)",
                        Severity.LOW, 0, 0, null, null, 0, 3, 4),
                rule("EMAIL", "이메일주소",
                        "(?i)(?<![\\w@])[A-Z0-9._%+*xX-]+@[\\u200B\\u200C\\u200D]?[A-Z0-9.-]+\\.[A-Z]{2,}(?![\\w@])",
                        Severity.LOW, 0, 0, null, null, 0, 2, 0)
        ), THRESHOLD);
    }

    private static PatternRule rule(String name, String label, String regex, Severity severity,
                                    int score, int verifiedScore, String validator,
                                    String context, int window, int prefix, int suffix) {
        return PatternRule.compile(name, label, regex, severity, score, verifiedScore,
                validator, context, window, 0, prefix, suffix);
    }
}
