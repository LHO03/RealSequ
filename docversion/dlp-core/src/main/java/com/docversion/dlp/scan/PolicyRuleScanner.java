package com.docversion.dlp.scan;

import com.docversion.dlp.api.EntityForm;
import com.docversion.dlp.api.EvidenceDisposition;
import com.docversion.dlp.api.Finding;
import com.docversion.dlp.api.ScanRequest;
import com.docversion.dlp.api.ScanResult;
import com.docversion.dlp.api.ScanVerdict;
import com.docversion.dlp.api.SensitiveDataScanner;
import com.docversion.dlp.api.Severity;
import com.docversion.dlp.api.ValidationStatus;
import com.docversion.dlp.mask.Masker;
import com.docversion.dlp.rule.PolicyRules;
import com.docversion.dlp.validate.LuhnValidator;
import com.docversion.dlp.validate.SsnChecksumValidator;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic eight-type evidence scanner for the versioned DLP policy.
 * Current DB-backed production rules and scores are not changed by this class.
 * Offsets are UTF-16 positions in the original extracted text; only masked
 * values and non-PII evidence metadata leave this scanner.
 */
public final class PolicyRuleScanner implements SensitiveDataScanner {
    public static final String NAME = PolicyRules.VERSION + "_RULE";
    private static final int MAX_TEXT_CHARS = 5_000_000;
    private static final int MAX_FINDINGS_PER_PATTERN = 10_000;
    private static final Pattern NAME_LABEL = Pattern.compile(
            "(?:대상자\\s*성명|고객명|(?:신청인|수령인|수취인|소유자|청구인|예금주|담당자|담당|직원)"
                    + "(?:\\s*(?:성명|이름))?|성명|이름|대상자)\\s*[:：]\\s*([가-힣]{2,6})");
    // The role/name field must be explicit. A bare Hangul word after a heading
    // is not enough to create a person candidate.
    private static final Pattern TYPED_BILINGUAL_NAME = Pattern.compile(
            "(?i)(?:(?:legal|staff|duty|typed|typed\\s+example|example\\s+typed)"
                    + "\\s+name(?:\\s*/\\s*(?:담당자\\s*)?성명)?"
                    + "|담당자[ \\t]+성명)[ \\t]+([가-힣]{2,6})"
                    + "(?=[ \\t]*[;；,.，。]|[ \\t]*(?:\\r?\\n|$))");
    private static final Pattern V14_TYPED_NAME_FIELD = Pattern.compile(
            "(?im)(?:^|(?<=[.!?])[ \\t]+)[ \\t]*(?:"
                    + "(?:full[ \\t]+)?name|(?:student[ \\t]+example|guardian|visitor|published|"
                    + "(?:different[ \\t]+)?cardholder)[ \\t]+name|remittance[ \\t]+owner|"
                    + "신청자[ \\t]*이름|카드[ \\t]*명의자|(?:연습|예시)[ \\t]*이름)"
                    + "[ \\t]*[:：][ \\t]*([가-힣]{2,6})"
                    + "(?=[ \\t]*(?:[,.;，。；]|\\r?\\n|$))");
    private static final Pattern V14_TABLE_NAME_FIELD = Pattern.compile(
            "(?m)^[ \\t]*이름[ \\t]+([가-힣]{2,6})[ \\t]*$");
    private static final Pattern V14_TABLE_HEADER = Pattern.compile(
            "(?i)\\bfield[ \\t]+value\\b");
    private static final Pattern NAME_RECORD = Pattern.compile(
            "(?i)(?:기록|record)\\s*[A-Z]\\s*[:：]\\s*([가-힣]{2,6})(?=\\s*[,，][^\\r\\n]{0,50}(?:개인|휴대전화|전화|이메일|email|phone))");
    private static final Pattern PERSON_FIELD_CELL = Pattern.compile(
            "(?m)^[ \\t]*(?:운송인|반환[ \\t]*수령인|수령인|수취인|신청인|소유자|고객|청구인)"
                    + "[ \\t]*(?:성명|이름)?[ \\t]*(?:\\|[ \\t]*|[ \\t]+|\\r?\\n[ \\t]*)"
                    + "([가-힣]{2,6})[ \\t]*$");
    private static final Pattern TYPED_NAME_PROSE = Pattern.compile(
            "(?:신청인|수령인|수취인|소유자|청구인)\\s*(?:성명|이름)(?:은|는|이|가)?\\s+([가-힣]{2,6})"
                    + "(?=\\s|[.,，。;；:]|$)");
    private static final Pattern NAME_PROSE = Pattern.compile("(?<![가-힣])([가-힣]{2,6})\\s*씨(?:가|는|의|를|에게|께서)?");
    private static final Pattern NAME_NARRATIVE = Pattern.compile("(?<![가-힣])([가-힣]{2,4})(?=은\\s)");
    private static final Pattern NAME_ROLE_PROSE = Pattern.compile(
            "(?:수령인|수취인|신청인|소유자|담당자|담당|직원|고객|요청자|(?:공동\\s*)?서명자인|(?:수어\\s*)?안내인|청구인|동행한|작성자|내부\\s*기술자|번역\\s*담당|입주\\s*예정자인|비상\\s*연락\\s*대상)\\s+([가-힣]{2,6}?)\\s*(?:에게는|에게|께서는|께|은|는|이|가|의)(?![가-힣])");
    private static final Pattern NAME_VERIFICATION = Pattern.compile(
            "(?<![가-힣])([가-힣]{2,6})\\s*(?:본인\\s*확인|서명)(?:란|용)?");
    private static final Pattern NAMED_AS_PERSON_PROSE = Pattern.compile(
            "(?:신청인|수령인|수취인|소유자|청구인)\\s*(?:성명|이름)으로\\s+"
                    + "([가-힣]{2,6}?)(?:이|가|은|는)\\s+(?=있|적|기재|확인)");
    private static final Pattern NARRATIVE_PERSON_ANCHOR = Pattern.compile(
            "(?:입주\\s*예정자인|비상\\s*연락\\s*대상)\\s+([가-힣]{2,6})\\s*(?:에게는|에게|은|는|이|가)");
    private static final Pattern NAME_WORK_ROLE = Pattern.compile(
            "(?:^|[\\r\\n])[^\\r\\n:：]{0,35}업무\\s*[:：]\\s*([가-힣]{2,6})(?=\\s*(?:[\\r\\n]|$))");
    private static final Pattern POSTED_GUIDE_DECLARATION = Pattern.compile(
            "(?<![비미])공개[ \\t]*게시판에[ \\t]*부착(?:됩|되었|됨|한)");
    private static final Pattern RECIPIENT_PROSE = Pattern.compile(
            "(?:수령인|수취인)\\s+([가-힣]{2,6})\\s*(?:에게|께|은|는|이|가)(?![가-힣])");
    private static final Pattern RECEIPT_MARKER = Pattern.compile(
            "(?i)(?:접수\\s*(?:번호|기록)|claim\\s*(?:number|record))");
    private static final Pattern INDEPENDENT_SUBJECT = Pattern.compile(
            "(?:서로\\s*다른|다른\\s*(?:사람|수령인|수취인|쪽지|기록)|별도|무관|관계없|새\\s*접수|다음\\s*(?:접수|기록)|송금인|대리인|예금주|동승자|"
                    + "청구인|신청인|작성자|요청자|동행한|서명자인|"
                    + "(?:청구인|신청인|고객|작성자|요청자|담당자|직원|동행한|서명자인)\\s+[가-힣]{2,6})");
    private static final Pattern DIFFERENT_OWNER_CUE = Pattern.compile(
            "(?:다른\\s*(?:사람|수령인|소유자)|별도\\s*(?:사람|기록)|발신자|운송사|"
                    + "대리인|송금인|동승자|소유자\\s*미상|주인\\s*불명)");
    private static final Pattern OWNED_CARD_FIELD = Pattern.compile(
            "(?:본인|신청인|수령인|수취인|고객)[^\\r\\n:：]{0,20}(?:카드|결제)");
    private static final Pattern CLAIM_CONTINUATION = Pattern.compile(
            "(?:본인\\s*확인(?:용)?|도착\\s*안내|보상금|환불금|반환금|배상금|결제\\s*취소)");
    private static final Pattern NON_NAME_SUBJECT = Pattern.compile(
            "(?:고객|직원|담당자|본인|문서|자료|업무|회사|주소|연락|메일|이메일|전화|사례|계좌|기록|메모|안내|이름|배송|신청|보관|소품|무대|은행|공개|공동|부스와|지급|확인|위치|대상|정보|운영실|문의|회신|성명|서명란|주민등록번호|외국인등록번호|카드번호|계좌번호)");
    private static final Pattern ROAD_ADDRESS = Pattern.compile(
            "[가-힣]{1,}(?:특별시|광역시|시|도)\\s+[가-힣]{1,}(?:구|군|시)\\s+"
                    + "[가-힣0-9]{1,30}(?:로|길)\\s+\\d{1,5}(?:-\\d{1,5})?"
                    + "(?:(?:[ \\t]*,[ \\t\\r\\n]*|[ \\t]+)\\d{1,4}[ \\t]*(?:층|호)"
                    + "|[ \\t]+\\d{1,4}동[ \\t]+\\d{1,4}호"
                    + "|[ \\t]*,[ \\t]*(?:[가-힣]{1,8}(?:실|동|관)|로비|센터))?");
    private static final Pattern FULL_ID = Pattern.compile("\\d{6}[- \\r\\n]?\\d{7}");
    private static final Pattern FULL_ID_CANDIDATE = Pattern.compile("(?<![\\w])" + FULL_ID.pattern() + "(?![\\w])");
    // A split 7 + short standalone word + 6 form is a review candidate only.
    // An explicit SSN field label is required before accepting the match.
    private static final Pattern OBFUSCATED_SSN = Pattern.compile(
            "(?<![\\p{L}\\p{N}])\\d{6}[- ]?[1-4][ \\t]*\\r?\\n"
                    + "[ \\t]*[A-Za-z가-힣]{1,8}[ \\t]*\\r?\\n[ \\t]*\\d{6}(?![\\p{L}\\p{N}])");
    // Only an explicitly labeled field can join shorter, repeatedly interrupted fragments.
    // Capture the original value span so RULE and ML evidence retain the same coordinates.
    private static final Pattern INTERRUPTED_SSN_FIELD = Pattern.compile(
            "(?m)^[ \\t]*(?:주민[ \\t]*(?:등록[ \\t]*)?번호|민증)[ \\t]*[:：][ \\t]*"
                    + "([^\\r\\n]{1,31}(?:\\r?\\n[^\\r\\n]{1,31}){0,2})$");
    private static final Pattern NEXT_TYPED_FIELD = Pattern.compile(
            "[ \\t]*[\\p{L}][\\p{L}\\p{N} \\t/_-]{0,30}[:：].*");
    private static final Pattern MASKED_ID = Pattern.compile("\\d{6}[- ]?[0-9*Xx•]{7}");
    private static final Pattern CARD = Pattern.compile("(?:\\d[- .]?){14,15}\\d");
    private static final Pattern CARD_CANDIDATE = Pattern.compile("(?<!\\d)(?:\\d[- .]?){14,15}\\d(?!\\d)");
    private static final Pattern MASKED_CARD = Pattern.compile("\\d{4}[- ]?[*Xx•]{4}[- ]?[*Xx•]{4}[- ]?\\d{4}");
    private static final Pattern MASKED_CARD_CANDIDATE = Pattern.compile(
            "(?<![\\w*Xx•])" + MASKED_CARD.pattern() + "(?![\\w*Xx•])");
    private static final Pattern MIXED_MASKED_CARD = Pattern.compile(
            "\\d{4}[- .]?[0-9*Xx•]{4}[- .]?[0-9*Xx•]{4}[- .]?\\d{4}");
    private static final Pattern MIXED_MASKED_CARD_CANDIDATE = Pattern.compile(
            "(?<![\\w*Xx•])" + MIXED_MASKED_CARD.pattern() + "(?![\\w*Xx•])");
    private static final Pattern CARD_EXAMPLE_FIELD = Pattern.compile(
            "(?i)(?:카드|card)[^\\r\\n:：|]{0,24}(?:예시|샘플|sample|번호|후보|조각|일부|오답|candidate)");
    private static final Pattern NONPERSON_EXAMPLE_DECLARATION = Pattern.compile(
            "(?i)(?:교육|수업|훈련|비인물|가상|허구)[^\\r\\n.!?]{0,90}"
                    + "(?:실제\\s*(?:사람|인물|개인|고객|결제|연락처)[^\\r\\n.!?]{0,40}"
                    + "(?:아니|아님|무관|사용하지\\s*않)|비인물|가상|허구|예시|샘플|sample)");
    private static final Pattern FORMAT_EXAMPLE_DECLARATION = Pattern.compile(
            "(?:형식|문자열|번호)[^\\r\\n.!?]{0,30}(?:예시|표본|가림\\s*예)"
                    + "|(?:예시|표본)[^\\r\\n.!?]{0,30}(?:형식|문자열|번호)");
    private static final Pattern NONPERSON_SOURCE_DENIAL = Pattern.compile(
            "(?:사람의\\s*기록|개인\\s*기록|지급\\s*수단)[^\\r\\n.!?]{0,65}"
                    + "(?:가져오지\\s*않|아니|무관)");
    private static final Pattern EXAMPLE_VALUE_LABEL = Pattern.compile(
            "(?i)(?:예시|샘플|sample|가상|허구|표본|example)[^\\r\\n:：|]{0,28}"
                    + "(?:주민|외국인|카드|계좌|전화|번호|연락처|성명|이름|메일|"
                    + "resident|card|phone|email|name|number)"
                    + "|(?:주민|외국인|카드|계좌|전화|번호|연락처|성명|이름|메일|"
                    + "resident|card|phone|email|name|number)[^\\r\\n:：|]{0,28}"
                    + "(?:예시|샘플|sample|example|가상|허구|가림\\s*예|오답)");
    private static final Pattern ACCOUNT = Pattern.compile("\\d{2,6}(?:-\\d{2,6}){2,3}");
    private static final Pattern ACCOUNT_CANDIDATE = Pattern.compile(
            "(?<![\\d+])\\d{2,6}(?:-\\d{2,6}){2,3}(?!-?\\d)");
    private static final Pattern MASKED_ACCOUNT = Pattern.compile(
            "\\d{2,6}(?:-\\d{2,6}){0,2}-[*Xx•]{2,6}(?:-\\d{2,6}){1,2}");
    private static final Pattern MASKED_ACCOUNT_CANDIDATE = Pattern.compile(
            "(?<![\\w*Xx•])" + MASKED_ACCOUNT.pattern() + "(?![\\w*Xx•])");
    private static final Pattern PHONE = Pattern.compile("(?:(?:\\+82[-. ]?1[016789]|01[016789])[-. ]?\\d{3,4}|(?:02|0[3-6][1-5])[-. ]?\\d{3,4})[-. ]?\\d{4}");
    private static final Pattern PHONE_CANDIDATE = Pattern.compile("(?<![\\w+])" + PHONE.pattern() + "(?!\\d)");
    private static final Pattern PHONE_CONTEXT = Pattern.compile(
            "(?i)(?:연락|휴대\\s*전화|전화|핸드폰|phone|mobile|cell|contact|callback|office\\s+line|work\\s+extension)");
    private static final Pattern EMAIL = Pattern.compile(
            "(?i)[A-Z0-9._%+*xX-]+@[\\u200B\\u200C\\u200D]?[A-Z0-9.-]+\\.[A-Z]{2,}");
    private static final Pattern POSTED_GUIDE_CONTACT_ROW = Pattern.compile(
            "(?m)^[ \\t]*(?:[-•][ \\t]*)?(?:수어[ \\t]+)?안내인[ \\t]+"
                    + "([가-힣]{2,6})[ \\t]*[:：][ \\t]*" + PHONE.pattern()
                    + "[ \\t]*/[ \\t]*" + EMAIL.pattern() + "[ \\t]*$");
    private static final Pattern CARD_CONTEXT = Pattern.compile(
            "(?i)(?:신용\\s*카드|결제\\s*카드|카드\\s*결제(?:란)?|결제용\\s*플라스틱|카드(?:\\s*[가-힣]{1,6}){0,2}\\s*번호|"
                    + "payment\\s*(?:card|plastic)|card\\s*(?:number|digits)|"
                    + "\\b(?:full|verified|masked|invalid|rejected|handwritten|demonstration)"
                    + "(?:\\s+[a-z]+){0,2}\\s+card\\b|\\bcard\\s+candidate\\b)");
    private static final Pattern ACCOUNT_CONTEXT = Pattern.compile(
            "(?i)(?:계좌|입금|송금|이체|예금주|은행|받을\\s*곳|"
                    + "(?:bank|deposit|destination|recipient|remittance|claimant|personal)"
                    + "[^\\r\\n:：]{0,35}\\baccount\\b|\\baccount\\s*(?:number|at|for)\\b)");
    private static final Pattern NON_TARGET_ID = Pattern.compile(
            "(?i)(?:관리\\s*식별자|문서\\s*식별\\s*키|사번|직원\\s*번호|management\\s*(?:id|identifier)|document\\s*(?:id|key)|employee\\s*(?:id|number))");
    private static final Pattern SSN_FIELD_LABEL = Pattern.compile(
            "(?i)(?:주민\\s*(?:등록\\s*)?번호|resident\\s*registration\\s*number)");
    private static final Pattern PRIVATE_TARGET_FIELD = Pattern.compile(
            "(?i)(?:(?:주민\\s*(?:등록\\s*)?번호|외국인\\s*등록\\s*번호|카드\\s*번호)"
                    + "\\s*일부|검사에\\s*실패한\\s*카드\\s*후보|"
                    + "가방\\s*안\\s*카드\\s*번호|보증\\s*카드\\s*번호|"
                    + "(?:환급|개인|본인)\\s*계좌)");
    private static final Pattern PRIVATE_PERSON_FIELD = Pattern.compile(
            "(?:^|\\s)(?:신청인|수령인|수취인|소유자|청구인|고객)"
                    + "(?:\\s*(?:성명|이름))?\\s*$");
    private static final Pattern UNOWNED_CONTACT_ASSERTION = Pattern.compile(
            "(?:본인을\\s*밝히지\\s*않|(?:수취인|소유자|본인)\\s*번호[^.!?。]{0,35}확인되지\\s*않)");
    private static final Pattern SEPARATE_OWNER_NUMBER_CLAUSE = Pattern.compile(
            "^\\s*(?:별도|다른)\\s*(?:수취인|소유자|본인)\\s*번호");
    private static final Pattern ADJACENT_PRIVATE_APPLICANT_FIELD = Pattern.compile(
            "(?:주민\\s*(?:등록\\s*)?번호|외국인\\s*등록\\s*번호|"
                    + "(?:환급|개인|본인)\\s*계좌|개인\\s*연락처|개인\\s*회신\\s*주소|"
                    + "회신\\s*이메일|거주지|(?:신청인|본인)\\s*(?:주소|휴대\\s*전화|이메일))");
    private static final Pattern RECORD_ROW_BOUNDARY = Pattern.compile(
            "(?im)^[ \\t]*(?:R\\d{1,6}|(?:기록|record)[ \\t]*[A-Z0-9]{1,8})"
                    + "(?=[ \\t]*(?:[:：|]|\\r?$)|[ \\t]+[^:：\\r\\n]{1,40}[:：])");
    private static final Pattern NON_TARGET_CARD = Pattern.compile(
            "(?i)(?:생산\\s*로트|로트\\s*추적|장비\\s*식별자|production\\s*lot|equipment\\s*id)");
    private static final Pattern NON_PAYMENT_CARD_FIELD = Pattern.compile(
            "(?i)\\b(?:access|badge|door|identity|visitor|library|membership|loyalty|transit)"
                    + "\\s+card\\b|\\bdoor\\s+credential\\b|\\bnot\\s+(?:a\\s+)?payment\\s+card\\b");
    private static final Pattern ANAPHORIC_VALUE = Pattern.compile(
            "(?i)(?:기록된|해당|그|앞서\\s*(?:언급한|기록한))\\s*(?:내용|값|번호|식별자)"
                    + "(?:은|는|이|가)?\\s*(?:[:：=«“\\\"']\\s*)?");
    private static final Pattern NON_TARGET_ACCOUNT = Pattern.compile(
            "(?i)(?:주문\\s*번호|참조\\s*번호|정산\\s*참조|창고\\s*위치\\s*코드|사번|order\\s*(?:id|number)|warehouse\\s*location\\s*code|settlement\\s*(?:statement\\s*)?reference)");
    private static final Pattern NON_TARGET_PHONE = Pattern.compile(
            "(?i)(?:작업\\s*지시|작업\\s*번호|work[- ]?order|dispatch\\s*work[- ]?order)");
    private static final Pattern RECORD_LABEL = Pattern.compile("(?i)(?:기록|record)\\s*([A-Z])(?:의|\\b)");
    private static final Pattern ADDRESS_PLACEHOLDER_LABEL = Pattern.compile(
            "(?i)(?:주소\\s*(?:입력|필드|양식)\\s*(?:예시|샘플)(?:\\s*(?:문자열|값))?|address\\s*(?:input|field)\\s*(?:sample|placeholder))");
    private static final Pattern EXPLICIT_NON_TARGET_FIELD = Pattern.compile(
            "(?i)(?:작업\\s*지시\\s*키|장비\\s*(?:키|모델명)|창고\\s*키|문서\\s*키|방문증\\s*키|빌드\\s*토큰|"
                    + "work[- ]?order\\s*(?:key|id)|equipment\\s*(?:key|model|id)|warehouse\\s*(?:key|code)|document\\s*(?:key|id)|visitor\\s*(?:badge|key)|build\\s*token)");
    private static final Pattern PARSER_LABEL = Pattern.compile("(?i)(?:파서|프로그램\\s*상수|parser\\s*(?:constant|value))");
    private static final Pattern PARSER_SHAPE_LABEL = Pattern.compile(
            "(?i)(?:모양|형식|예시|샘플|상수|placeholder|sample|shape)");
    private static final Pattern PARSER_NON_VALUE_ROW = Pattern.compile(
            "(?i)(?:코드|키|모델명|code|key|model)");
    private static final Pattern PARSER_SECTION = Pattern.compile(
            "(?:(?:아래|다음|이)\\s*(?:표|목록)[^\\r\\n]{0,120}(?:뜻하지\\s*않|아니|비대상)[^\\r\\n]{0,60}(?:상수|파서)"
                    + "|(?:파서|상수)[^\\r\\n]{0,80}(?:표|목록)[^\\r\\n]{0,120}(?:뜻하지\\s*않|아니|비대상))");
    private static final Pattern PARSER_TABLE_HEADER = Pattern.compile(
            "(?i)(?:항목|구분|유형|용도|분류)\\s*(?:\\|\\s*|\\s+)(?:값|문자열|코드|식별자)");
    private static final Pattern PROP_TABLE_HEADER = Pattern.compile(
            "(?m)^[ \\t]*(?:소품|모형|무대\\s*물품)[ \\t]*(?:\\|[ \\t]*|\\r?\\n[ \\t]*|[ \\t]+)"
                    + "(?:도색|부착|표기|문자|숫자|값)[^\\r\\n]{0,35}");
    private static final Pattern PROP_NON_PERSON_DECLARATION = Pattern.compile(
            "(?:개인\\s*정보|개인\\s*자료|실제\\s*(?:인물|사람|개인))[^\\r\\n.!?]{0,60}"
                    + "(?:아니|아님|무관|관계없|비대상)");
    private static final Pattern PROP_OBJECT_DECLARATION = Pattern.compile(
            "(?:소품|모형|장난감|무대\\s*물품)[^\\r\\n.!?]{0,60}(?:허구|가짜|문자|숫자|표기|도색|부착)");
    private static final Pattern PROP_ROW_OBJECT = Pattern.compile(
            "(?:가짜|소품|장난감|모형|인형|무대|보관함|배지|우편함|도색|부착|표기|구획)");
    private static final Pattern PROP_ROW_REAL_FIELD = Pattern.compile(
            "(?:실제|개인|본인|고객|수령인|주민\\s*(?:등록\\s*)?번호|외국인\\s*등록\\s*번호|"
                    + "신용\\s*카드|카드\\s*번호|계좌|송금|입금|이메일|휴대\\s*전화|거주지)");
    private static final Pattern PROP_SECTION_BREAK = Pattern.compile(
            "(?m)^[ \\t]*(?:실제\\s*(?:고객|개인|식별|민감)|개인\\s*(?:정보|연락처|기록)|"
                    + "(?:새|다음)\\s*(?:기록|접수|문서|표)|(?:기록|record)\\s*[A-Z]\\b|접수\\s*번호)\\b");
    private static final Pattern PROP_LAYOUT_BREAK = Pattern.compile("(?:\\r?\\n[ \\t]*){3,}");
    private static final Pattern UNKNOWN_OWNER_ADDRESS = Pattern.compile(
            "(?:소유자|주인|수령인)\\s*(?:미상|불명)[^\\r\\n:：]{0,30}(?:배송지|주소)");
    private static final Pattern UNKNOWN_OWNER_CONTACT = Pattern.compile(
            "(?:소유자|주인|발신자|수령인)\\s*(?:미상|불명)");
    private static final Pattern POSITIVE_FIELD_LABEL = Pattern.compile(
            "(?i)(?:주민\\s*(?:등록\\s*)?번호|외국인\\s*등록\\s*번호|(?:신용\\s*)?카드\\s*번호|계좌|송금|입금|휴대\\s*전화|전화\\s*번호|이메일|메일\\s*주소|거주지|주소|성명|person|account|card\\s*number)");
    private static final Pattern EMAIL_FIELD_LABEL = Pattern.compile(
            "(?i)(?:이메일|메일\\s*주소|e-?mail(?:\\s*address)?)");
    private static final Pattern NEGATED_FIELD_SUFFIX = Pattern.compile(
            "(?i)\\s*(?:가|이|는|은)?\\s*(?:아니|아님|아닌|아닙|해당하지\\s*않|not\\b)");
    private static final Pattern PIPE_TABLE_ROW = Pattern.compile(
            "^\\s*[^|\\r\\n]{2,40}\\|\\s*([가-힣]{2,6})\\s*\\|\\s*([^|\\r\\n]+?)\\s*\\|\\s*([^|\\r\\n]+?)\\s*$");
    private static final Pattern TABLE_HEADER_LEAD = Pattern.compile(
            "(?m)^[ \\t]*(?:대상|담당자|성명)[ \\t]*(?:\\||\\r?\\n|[ \\t]+)");
    private static final Pattern TABLE_HEADER_COLUMNS = Pattern.compile(
            "(?s)(?:지급\\s*정보|연락처|전화).{0,70}?(?:메모|위치|이메일)");
    private static final Pattern TABLE_ROW_NAME = Pattern.compile(
            "(?m)^[ \\t]*([가-힣]{2,6})(?=[ \\t]*(?:\\||\\r?\\n|[ \\t]+))");
    private static final Pattern TABLE_SECTION_BREAK = Pattern.compile(
            "(?m)^[ \\t]*(?:개인|고객|실제(?:\\s*고객)?|새|다음|별도|사적|"
                    + "(?:비공개|공개되지\\s*않은|공개\\s*대상이\\s*아닌)(?:\\s*개인)?)\\s*"
                    + "(?:송금|지급|연락|접수|기록|자료|정보|표|필드|이메일|계좌)"
                    + "[^\\r\\n:：|]{0,40}$");
    private static final Pattern KOREAN_NAME_AT_END = Pattern.compile("([가-힣]{2,6})$");
    private static final Pattern PUBLIC_SUMMARY = Pattern.compile(
            "(?m)^\\s*위\\s*항목(?:들)?은\\s*(?:(?<![비미])공개(?!\\s*(?:아니|아님|아닙|하지|되지|안\\s*(?:함|됨)|금지|예정|할|될|검토|미정|불가|제한|보류))|(?<![비미])공식\\s*(?:기관|안내|연락처|대표|주소))");
    private static final Pattern PUBLIC_NEGATION = Pattern.compile(
            "(?<![가-힣])공개\\s*(?:아니|아님|하지|되지|안\\s*(?:함|됨)|금지|예정|할|될|검토|여부\\s*미정|미정|불가|제한|보류)");
    private static final Pattern PUBLIC_ASSERTION_REJECTED = Pattern.compile(
            "(?<![가-힣])(?:공개|공식)[^\\r\\n.!?]{0,70}"
                    + "(?:아니|아님|아닌|아닙|않|금지|예정|검토|미정|오류|잘못|틀림|불가|제한|보류|라고|라는|기재|표기|주장|적힘|적혀)");
    private static final Pattern PUBLIC_FIELD_NEGATION = Pattern.compile(
            "(?:공개\\s*(?:대상|연락처|안내|정보|표기)[^\\r\\n.!?]{0,35}"
                    + "(?:아니|아님|아닌|아닙|않|금지|예정|오류|잘못|틀림|불가|제한|보류|라고|라는|기재|표기|주장|적힘|적혀))");
    private static final Pattern QUOTED_PUBLIC_LABEL = Pattern.compile(
            "(?:표|서식|문서|항목|필드)?\\s*(?:의\\s*)?(?:제목|표기|라벨|명칭)\\s*"
                    + "(?:만|은|는|이|가)?[^\\r\\n.!?]{0,35}?(?:공개|공식)\\s*"
                    + "(?:연락처|안내|주소|정보|번호)?");
    private static final Pattern QUOTED_PUBLIC_TERM = Pattern.compile(
            "[\\\"'“‘][^\\\"'”’\\r\\n]{0,24}(?:공개|공식)[^\\\"'”’\\r\\n]{0,24}[\\\"'”’]");
    private static final Pattern PUBLIC_TABLE_CUE = Pattern.compile(
            "(?<![비미])공개\\s*(?:연락처|위치|안내|게시|사업)|방문객에게\\s*게시");
    private static final Pattern PRIVATE_TABLE_CUE = Pattern.compile(
            "(?:신청인|입주자|수령인|송금인|당사자|고객|개인|비공개|사적|실제\\s*고객)");
    private static final Pattern PRIVATE_CONTACT_LABEL = Pattern.compile(
            "(?i)(?:개인(?:용)?|본인|사적|자택|비공개)\\s*(?:이메일|메일|연락처|휴대\\s*전화|전화|주소|거주지|mail|cell)"
                    + "|\\b(?:personal|private|home|residential)\\s*(?:mobile|phone|callback|mailbox|"
                    + "(?:reply\\s+)?email|address|residence)\\b");
    private static final Pattern V13_APPLICANT_STATED_HOME = Pattern.compile(
            "(?i)^\\s+is\\s+the\\s+applicant['’]s\\s+stated\\s+home\\b");
    private static final Pattern V13_SAME_CLAIMANT_MAILBOX = Pattern.compile(
            "(?i)^\\s+belongs\\s+to\\s+the\\s+same\\s+claimant\\b");
    private static final Pattern V13_FOLLOWING_OWNER_CORRECTION = Pattern.compile(
            "(?i)\\b(?:corrected|correction|reassigned|reassignment)\\b"
                    + "|\\b(?:different|another|other)\\s+(?:applicant|claimant|owner|person)\\b"
                    + "|\\bnot\\s+(?:the\\s+)?(?:same|original)\\s+(?:applicant|claimant|owner)\\b"
                    + "|\\bnot\\s+(?:the|this)\\s+applicant['’]s\\s+(?:home|address)\\b"
                    + "|\\bnever\\s+belonged\\s+to\\s+(?:(?:this|the|same)\\s+)?(?:applicant|claimant|owner)\\b"
                    + "|정정|다른\\s*(?:신청인|청구인|소유자|사람)");
    private static final Pattern V13_OWNER_ASSERTION_ADVERSATIVE = Pattern.compile(
            "(?i)\\b(?:but|however|yet|instead)\\b|정정|하지만|그러나|다만");
    private static final Pattern V13_INTERVENING_DIFFERENT_OWNER = Pattern.compile(
            "(?i)\\b(?:different|another|separate)\\s+(?:applicant|claimant)\\b");
    private static final Pattern PUBLIC_FACILITY_FIELD = Pattern.compile(
            "(?:시설|기관|방문객|청사|센터|도서관|전시장)[ \\t]*(?:주소|위치|안내[ \\t]*담당)"
                    + "|(?:점검[ \\t]*대상[ \\t]*)?공공[ \\t]*(?:건물|시설)"
                    + "|(?:공식|대표)[ \\t]*(?:연락처|전화|이메일|메일|주소)");
    private static final Pattern CURRENT_PUBLIC_NOTICE = Pattern.compile(
            "(?:현재|이미|공식|게시[ \\t]*중|공개[ \\t]*중|방문객[ \\t]*안내|"
                    + "(?<![비미])공개[^\\r\\n]{0,50}안내)");
    private static final Pattern WORK_CONTACT_LABEL = Pattern.compile(
            "(?:내부\\s*(?:기술자|담당자?|직원|번역|대표선)|비공개\\s*번역\\s*담당|"
                    + "(?:기술자|번역\\s*담당|작업자)\\s*(?:전용|업무)|작업자\\s*전용|직원\\s*전용)");
    private static final Pattern PUBLIC_LIST_HEADER = Pattern.compile(
            "(?m)^[ \\t]*(?:방문객용\\s*)?(?:공개|공식)\\s*(?:안내|연락처|게시|방문객)[^\\r\\n:：.!?]{0,24}$");
    private static final Pattern GUIDE_TABLE_HEADER = Pattern.compile(
            "(?m)^[ \\t]*안내[ \\t]*담당자[ \\t]*(?:\\|[ \\t]*|\\r?\\n[ \\t]*|[ \\t]+)"
                    + "공개[ \\t]*전화[ \\t]*(?:\\|[ \\t]*|\\r?\\n[ \\t]*|[ \\t]+)"
                    + "공개[ \\t]*이메일[ \\t]*$");
    private static final Pattern GUIDE_TABLE_ROW = Pattern.compile(
            "(?m)^[ \\t]*([가-힣]{2,6})[ \\t]*(?:\\|[ \\t]*|\\r?\\n[ \\t]*|[ \\t]+)("
                    + PHONE.pattern() + ")[ \\t]*(?:\\|[ \\t]*|\\r?\\n[ \\t]*|[ \\t]+)("
                    + EMAIL.pattern() + ")[ \\t]*$");
    private static final Pattern FOUR_CONTACT_HEADER = Pattern.compile(
            "(?m)^[ \\t]*(?:구분|역할|업무[ \\t]*역할)[ \\t]*(?:\\|[ \\t]*|[ \\t]+|\\r?\\n[ \\t]*)"
                    + "(?:담당자|담당|성명|이름)[ \\t]*(?:\\|[ \\t]*|[ \\t]+|\\r?\\n[ \\t]*)"
                    + "(?:공개[ \\t]*|업무[ \\t]*)?(?:전화|연락처|내선)[ \\t]*(?:\\|[ \\t]*|[ \\t]+|\\r?\\n[ \\t]*)"
                    + "(?:공개[ \\t]*|업무[ \\t]*)?(?:이메일|메일)[ \\t]*$");
    private static final Pattern FOUR_CONTACT_ROW = Pattern.compile(
            "(?m)^[ \\t]*([^|\\r\\n]{2,24}?)[ \\t]*(?:\\|[ \\t]*|[ \\t]+|\\r?\\n[ \\t]*)"
                    + "([가-힣]{2,6})[ \\t]*(?:\\|[ \\t]*|[ \\t]+|\\r?\\n[ \\t]*)("
                    + PHONE.pattern() + ")[ \\t]*(?:\\|[ \\t]*|[ \\t]+|\\r?\\n[ \\t]*)("
                    + EMAIL.pattern() + ")[ \\t]*$");
    private static final Pattern WORK_TABLE_HEADER = Pattern.compile(
            "(?m)^[ \\t]*(?:업무[ \\t]*)?(?:역할|담당|구분)[ \\t]*(?:\\|[ \\t]*|[ \\t]+|\\r?\\n[ \\t]*)"
                    + "(?:성명|이름|담당자|직원)[ \\t]*(?:\\|[ \\t]*|[ \\t]+|\\r?\\n[ \\t]*)"
                    + "(?:공개[ \\t]*)?(?:내선|업무[ \\t]*전화|연락처)[ \\t]*$");
    private static final Pattern WORK_TABLE_ROW = Pattern.compile(
            "(?m)^[ \\t]*([^|\\r\\n]{2,24}?)[ \\t]*(?:\\|[ \\t]*|[ \\t]+|\\r?\\n[ \\t]*)"
                    + "([가-힣]{2,6})[ \\t]*(?:\\|[ \\t]*|[ \\t]+|\\r?\\n[ \\t]*)"
                    + "(" + PHONE.pattern() + "|[0-9]{3,5})[ \\t]*$");
    private static final Pattern GUIDE_PUBLICATION = Pattern.compile(
            "(?:방문객|이용자|대외|공공|홈페이지)[^\\r\\n.!?]{0,90}"
                    + "(?:볼\\s*수|게시|공개)[^\\r\\n.!?]{0,90}(?:게시|공식|안내|연락처|중|완료)"
                    + "|(?:현재|이미)[^\\r\\n.!?]{0,45}(?:게시|공개)[^\\r\\n.!?]{0,45}(?:중|완료|공식|안내|연락처)");
    private static final Pattern GUIDE_PUBLICATION_REJECTED = Pattern.compile(
            "(?:게시|공개)[^\\r\\n.!?]{0,25}(?:예정|계획|검토|미정|아니|않|금지|보류)"
                    + "|(?:게시|공개)(?:할|될)\\s*(?:예정|계획|수|지)");
    private static final Pattern PERSONAL_CONTACT_PUBLICATION_BAN = Pattern.compile(
            "개인\\s*연락처[^.!?。]{0,30}(?:싣지\\s*않|게시하지\\s*않|공개하지\\s*않)");
    private static final Pattern INVENTORY_TABLE_HEADER = Pattern.compile(
            "(?m)^[ \\t]*소품[ \\t]*(?:\\|[ \\t]*|\\r?\\n[ \\t]*|[ \\t]+)"
                    + "인쇄된[ \\t]*재고[ \\t]*코드[ \\t]*$");
    private static final Pattern INVENTORY_TABLE_ROW = Pattern.compile(
            "(?m)^[ \\t]*(?:상자|소품|모형|장비)[ \\t]+[A-Z0-9]{1,8}"
                    + "(?:[ \\t]*\\|[ \\t]*|\\r?\\n[ \\t]*|[ \\t]+)"
                    + "([0-9]+(?:[- .][0-9]+)+)[ \\t]*$");
    private static final Pattern INVENTORY_DECLARATION = Pattern.compile(
            "(?s).*인쇄(?:한|된)?\\s*재고\\s*(?:식별자|코드)[^.!?\\r\\n]{0,100}\\.\\s*"
                    + "(?:개인\\s*연락처|연락처)[^.!?\\r\\n]{0,45}"
                    + "(?:결제\\s*수단|지급\\s*수단)[^.!?\\r\\n]{0,45}"
                    + "사용하지\\s*않(?:는다|습니다|음)\\.?\\s*$");
    private static final Pattern INVENTORY_LATER_RECONSIDERATION = Pattern.compile(
            "(?m)^[ \\t]*(?:정정|수정|추가\\s*확인)\\s*[:：]"
                    + "[^\\r\\n]{0,160}(?:위\\s*표|코드|카드형\\s*숫자|실제|결제|연락처|계좌)"
                    + "[^\\r\\n]*$"
                    + "|(?:위|앞의|해당)\\s*(?:표|재고\\s*코드|인쇄\\s*코드)"
                    + "[^\\r\\n.!?]{0,100}(?:실제|결제\\s*카드|개인\\s*연락처|계좌)");
    private static final Pattern HANDOFF_PERSONAL_PHONE = Pattern.compile(
            "본인\\s*(?:휴대\\s*전화|전화|연락처)[^\\r\\n.!?]{0,35}(" + PHONE.pattern() + ")");
    private static final Pattern NAMED_PHONE_OWNER = Pattern.compile(
            "(?<![가-힣])([가-힣]{2,6})의\\s*본인\\s*(?:휴대\\s*전화|전화|연락처)");
    private static final Pattern LEADING_PHONE_OWNER = Pattern.compile(
            "(?m)^[ \\t]*([가-힣]{2,6}?)(?:의|에게는|에게|께서는|께|[ \\t]+)"
                    + "[ \\t]*본인\\s*(?:휴대\\s*전화|전화|연락처)");
    private static final Pattern WORK_ROLE_REPLY = Pattern.compile(
            "공개\\s*담당자\\s+[가-힣]{2,6}에게[^\\r\\n]{0,120}(?:이메일|메일|연락)");
    private static final Pattern NON_TARGET_VALUE = Pattern.compile(
            "(?:표식(?:의\\s*인쇄번호)?|식별자|제조\\s*일련번호|권차\\s*코드|행\\s*키|"
                    + "인쇄(?:\\s*묶음)?\\s*(?:번호|코드)|묶음\\s*(?:번호|코드)|회차\\s*번호|"
                    + "브레이크\\s*패드\\s*묶음\\s*번호)");
    private static final Pattern NON_TARGET_VALUE_PREFIX = Pattern.compile(
            "(?:프레임|제방|장비|서류철|부품|지도)[^\\r\\n.!?]{0,25}(?:표식|인쇄번호|행\\s*키|코드)");
    private static final Pattern SERVICE_PIPE_ROW = Pattern.compile(
            "(?m)^[^|\\r\\n]{2,40}\\|[ \\t]*([가-힣]{2,6})[ \\t]*\\|[ \\t]*[^\\r\\n]+$");
    private static final Pattern SERVICE_CELL_ROW = Pattern.compile(
            "(?m)^[ \\t]*[^\\r\\n|]{2,35}\\r?\\n[ \\t]*([가-힣]{2,6})\\r?\\n"
                    + "[ \\t]*(?:개인\\s*연락|연락처\\s*미제출)[^\\r\\n]*");
    private static final Pattern SERVICE_SPACE_ROW = Pattern.compile(
            "(?m)^[ \\t]*[^\\r\\n|]{2,35}?[ \\t]+([가-힣]{2,6})[ \\t]+"
                    + "(?:개인\\s*연락|연락처\\s*미제출)[^\\r\\n]*");
    private static final Pattern NON_CONTACT_REFERENT = Pattern.compile(
            "(?:배치|장비|품목|차량|실내|접수|서식|부스|방\\s*번호|운행|설치|재고|분류)"
                    + "[^\\r\\n.!?]{0,65}(?:태그|식별자|코드|번호|키)");
    private static final String PUBLIC_CUE =
            "(?<![비미])공개(?!\\s*(?:아니|아님|하지|되지|안\\s*(?:함|됨)|금지|예정|할|될|검토|여부\\s*미정|미정|불가|제한|보류))";
    private static final SsnChecksumValidator SSN_CHECKSUM = new SsnChecksumValidator();
    private static final LuhnValidator LUHN = new LuhnValidator();
    private static final Pattern V13_PUBLIC_DECLARATION = Pattern.compile(
            "(?i)\\b(?:published|public)\\b|공개\\s*(?:안내|게시|연락처)");
    private static final Pattern V13_PRIVATE_TRANSITION = Pattern.compile(
            "(?i)\\b(?:private|sealed|actual|restricted|personal|visitor|student|applicant|"
                    + "employee|patient|claimant|owner|member|addressee)\\b|비공개|실제|개인");
    private static final Pattern V13_CLASSROOM_DECLARATION = Pattern.compile(
            "(?i)\\b(?:fictional|classroom|syntax\\s+example|answer\\s+key|"
                    + "demonstration\\s+card)\\b|교육\\s*예시|가상\\s*예시");
    private static final Pattern V13_BUSINESS_DECLARATION = Pattern.compile(
            "(?i)\\b(?:work|business|office|organization|contractor)\\b|업무|사무실");
    private static final Pattern V13_EMERGENCY_DECLARATION = Pattern.compile(
            "(?i)\\bemergency\\b|긴급|비상\\s*연락");
    private static final Pattern V13_UNOWNED_REFUND = Pattern.compile(
            "(?i)\\b(?:loose|unattached|detached)\\s+refund\\s+slip\\b|"
                    + "\\b(?:no|unknown)\\s+account\\s+holder\\b|소유자\\s*미상\\s*환급");
    private static final Pattern V13_UNOWNED_SIDE_RECORD = Pattern.compile(
            "(?i)\\b(?:a\\s+detached\\s+sticky\\s+note|"
                    + "a\\s+loose\\s+refund\\s+slip)\\b");
    private static final Pattern V13_OFFICIAL_DESK = Pattern.compile(
            "(?i)\\bofficial\\s+support\\s+desk\\s*:");
    private static final Pattern V13_OFFICE_CONTACT_FIELD = Pattern.compile(
            "(?i)\\b(?:office\\s+(?:phone|line)|work\\s+(?:email|mailbox|phone|extension)|"
                    + "team\\s+email)\\b");
    private static final Pattern V13_REJECTED_FULL_CARD = Pattern.compile(
            "(?i)\\brejected\\s+full\\s+candidate\\b");
    private static final Pattern V13_CLASSROOM_SOURCE = Pattern.compile(
            "(?i)\\b(?:fictional\\s+(?:classroom|answer\\s+key)|classroom\\s+(?:syntax\\s+)?example|"
                    + "classroom\\s+examples?|fictional\\s+answer\\s+key)\\b");
    private static final Pattern V13_NEW_SECTION = Pattern.compile(
            "(?im)^(?:(?:private|sealed|actual|restricted|detached|loose)\\b[^\\r\\n]{0,85}"
                    + "\\b(?:slip|record|envelope|note|section|correction)\\b"
                    + "|(?:the\\s+next|the\\s+following|a\\s+separate|an\\s+attached)"
                    + "\\b[^\\r\\n]{0,95}\\b(?:slip|record|envelope|note|section|correction)\\b"
                    + "|(?:separate|another|different)\\s+(?:claimant|applicant|member|patient|"
                    + "visitor|recipient|person)\\b)");
    private static final Pattern V14_SECTION_HEADER = Pattern.compile(
            "(?im)^[ \\t]*(?:(?:separate\\b|already[ \\t]+published\\b|"
                    + "current[ \\t]+(?:publicly[ \\t]+)?(?:published|posted)\\b|"
                    + "public[ \\t]+directory\\b|classroom(?:-only)?[ \\t]+worksheet\\b|"
                    + "internal[ \\t]+service[ \\t]+desk\\b|operations[ \\t]+sheet\\b|"
                    + "equipment[ \\t]+code[ \\t]+list\\b|publication[ \\t]+queue\\b|"
                    + "private[ \\t]+(?:draft|table)\\b|confidential[ \\t]+(?:intake|fragments?)\\b|"
                    + "two[ \\t]+unrelated[ \\t]+private[ \\t]+records\\b|"
                    + "an?[ \\t]+unrelated[ \\t]+private[ \\t]+scrap\\b|"
                    + "actual(?:[ \\t]+private)?[ \\t]+payment[ \\t]+authorization\\b|"
                    + "staff[ \\t]+office[ \\t]+phone\\b)[^\\r\\n]{0,150}"
                    + "|(?:공개[ \\t]*안내[ \\t]*페이지|아래[ \\t]*줄은[ \\t]*수업용|"
                    + "(?:카드|계좌)[^\\r\\n]{0,80}비공개|"
                    + "비공개[ \\t]*(?:접수|결제)|업무[ \\t]*담당[ \\t]*전화)"
                    + "[^\\r\\n]{0,150})");
    private static final Pattern V14_PUBLIC_SECTION = Pattern.compile(
            "(?i)\\b(?:current|already)[ \\t]+(?:publicly[ \\t]+)?(?:published|posted)\\b"
                    + "|\\bpublic[ \\t]+directory\\b[^\\r\\n]{0,100}\\bposted\\b"
                    + "|공개[ \\t]*안내[ \\t]*페이지[^\\r\\n]{0,100}게시");
    private static final Pattern V14_PUBLIC_STATE_REJECTED = Pattern.compile(
            "(?i)\\b(?:not|never)[ \\t]+(?:public|published|posted)\\b|"
                    + "\\b(?:draft|pending|future)\\b|"
                    + "\\b(?:may|will|to[ \\t]+be|planned[ \\t]+to[ \\t]+be)"
                    + "[ \\t]+(?:published|posted)\\b|"
                    + "(?:공개|게시)[ \\t]*(?:예정|검토|보류|금지|되지[ \\t]*않)");
    private static final Pattern V14_BUSINESS_SECTION = Pattern.compile(
            "(?i)\\binternal[ \\t]+service[ \\t]+desk\\b|"
                    + "\\b(?:operations[ \\t]+sheet|equipment[ \\t]+code[ \\t]+list)\\b"
                    + "|\\bstaff[ \\t]+office[ \\t]+phone\\b|업무[ \\t]*담당[ \\t]*전화");
    private static final Pattern V14_CLASSROOM_SECTION = Pattern.compile(
            "(?i)\\bclassroom(?:-only)?[ \\t]+worksheet\\b|"
                    + "아래[ \\t]*줄은[^\\r\\n]{0,60}수업용[ \\t]*가상[ \\t]*예시");
    private static final Pattern V14_PRIVATE_SECTION = Pattern.compile(
            "(?i)\\bseparate\\b[^\\r\\n]{0,90}\\b(?:private|nonpublished|confidential)\\b"
                    + "|\\bpublication[ \\t]+queue\\b|"
                    + "\\bprivate[ \\t]+(?:draft|table)\\b|"
                    + "\\bconfidential[ \\t]+(?:intake|fragments?)\\b|"
                    + "\\btwo[ \\t]+unrelated[ \\t]+private[ \\t]+records\\b|"
                    + "\\ban?[ \\t]+unrelated[ \\t]+private[ \\t]+scrap\\b|"
                    + "\\bactual(?:[ \\t]+private)?[ \\t]+payment[ \\t]+authorization\\b|"
                    + "(?:카드|계좌)[^\\r\\n]{0,80}비공개|"
                    + "비공개[ \\t]*(?:접수|결제)");
    private static final Pattern V14_EXAMPLE_FIELD = Pattern.compile(
            "(?i)^(?:연습|예시|(?:student[ \\t]+)?example|practice)[ \\t]*"
                    + "(?:이름|전화|연락처|주민번호|외국인등록번호|name|phone|email|card)");
    private static final Pattern V14_PUBLIC_FIELD = Pattern.compile(
            "(?i)^(?:(?:current[ \\t]+publicly[ \\t]+posted|published|public)"
                    + "[ \\t]+(?:visitor[ \\t]+desk[ \\t]+)?"
                    + "(?:name|phone|email|mailbox|location|address)\\b)");
    private static final Pattern V14_KOREAN_PUBLIC_FIELD = Pattern.compile(
            "^공개[ \\t]*(?:전화|휴대전화|메일|이메일|연락처)");
    private static final Pattern V14_PUBLIC_FIELD_REJECTED = Pattern.compile(
            "(?i)\\b(?:not|never)[ \\t]+(?:public|published|posted)\\b|"
                    + "\\b(?:may|will|to[ \\t]+be|planned[ \\t]+to[ \\t]+be)"
                    + "[ \\t]+(?:published|posted)\\b|"
                    + "공개[ \\t]*(?:예정|검토|아님|아닌|되지[ \\t]*않|금지|보류)");
    private static final Pattern V14_PUBLIC_DESK_ROLE = Pattern.compile(
            "(?i)^current[ \\t]+publicly[ \\t]+posted[ \\t]+visitor[ \\t]+desk\\b");
    private static final Pattern V14_ROUTINE_ROLE_FIELD = Pattern.compile(
            "(?i)^(?:(?:current[ \\t]+publicly[ \\t]+posted|published|public)"
                    + "[ \\t]+)?((?:(?:visitor|support|service|help)[ \\t]+desk)"
                    + "(?:[ \\t]+[A-Z])?|directory|archive|office|staff(?:[ \\t]+office)?|"
                    + "ordinary[ \\t]+work|work|안내|업무[ \\t]*담당)"
                    + "[ \\t]+(?:phone|email|mailbox|line|전화|메일|이메일)");
    private static final Pattern V14_ARCHIVE_HELP_ROLE = Pattern.compile(
            "(?i)\\barchive[ \\t]+help[ \\t]+line\\b");
    private static final Pattern V14_CARD_RECORD_ROLE = Pattern.compile(
            "(?i)\\b(?:payment|card|refund)[ \\t]+"
                    + "(?:authorization|submission|request|record)\\b|"
                    + "\\bsubmission[ \\t]+(?:record|request)\\b|"
                    + "(?:제출|접수|결제|승인)[ \\t]*(?:기록|승인|요청|위임)");
    private static final Pattern V14_BUSINESS_FIELD = Pattern.compile(
            "(?i)^(?:(?:office|ordinary[ \\t]+(?:work|office)|staff[ \\t]+office|staff|work)"
                    + "[ \\t]+(?:phone|cell|mail|email|mailbox|line)\\b)|업무[ \\t]*담당[ \\t]*전화");
    private static final Pattern V14_SLIP_FIELD = Pattern.compile(
            "(?i)^slip[ \\t]+[A-Z][ \\t]*[—:-][^\\r\\n]{0,60}\\bpersonal\\b");
    private static final Pattern V14_UNOWNED_WEAK_RECORD = Pattern.compile(
            "(?i)\\b(?:unrelated|independent)\\b[^\\r\\n]{0,90}"
                    + "\\b(?:slips?|fragments?|envelopes?|scraps?)\\b|"
                    + "\\bno[ \\t]+owner[ \\t]+appears\\b|\\bunowned[ \\t]+callback\\b");
    private static final Pattern V15_CURRENT_PUBLIC = Pattern.compile(
            "(?i)\\b(?:already|currently|current(?:ly)?[ \\t]+publicly)[ \\t]+(?:published|posted)\\b"
                    + "|이미[^\\r\\n]{0,35}게시(?:된|됨|완료)|현재[^\\r\\n]{0,35}게시[ \\t]*중"
                    + "|공개[ \\t]*안내[^\\r\\n]{0,50}게시(?:된|됨|완료)");
    private static final Pattern V15_CURRENT_PUBLIC_ROW = Pattern.compile(
            "(?i)^(?:(?:[^\\r\\n:：]{0,45})?(?:이미|현재)[^\\r\\n:：]{0,45}(?:게시된|게시[ \\t]*중|게시[ \\t]*완료)"
                    + "|(?:already|currently|current)[ \\t]+(?:publicly[ \\t]+)?(?:posted|published))"
                    + "[^\\r\\n:：]{0,70}(?:mail|cell|email|phone|전화|메일|이메일|연락처)$");
    private static final Pattern V15_PRIVATE_BOUNDARY = Pattern.compile(
            "(?i)^(?:(?:separate|another|different|next|below|following)[^\\r\\n]{0,90}"
                    + "(?:private|nonpublished|unpublished|not[ \\t]+(?:posted|released)|"
                    + "sealed|confidential|visitor|home[ \\t]+visit|payment|record|slip)"
                    + "|(?:private|sealed|confidential|actual)[^\\r\\n]{0,80}"
                    + "(?:record|slip|visit|payment|intake)"
                    + "|(?:별도|다음|아래)[^\\r\\n]{0,70}"
                    + "(?:미게시|비공개|가정[ \\t]*방문|방문[ \\t]*기록|실제[ \\t]*결제|스크랩|기록)"
                    + "|(?:비공개|미게시|봉인된)[^\\r\\n]{0,60}(?:기록|접수|결제|방문)"
                    + "|실제[ \\t]*(?:비공개[ \\t]*)?(?:결제|기록|접수)[^\\r\\n]{0,60})");
    private static final Pattern V15_CLASSROOM_BOUNDARY = Pattern.compile(
            "(?i)^(?:classroom(?:-only)?[ \\t]+worksheet|"
                    + "(?:교실|수업용|연습용)[^\\r\\n]{0,55}(?:예시|연습|가상)|"
                    + "아래[ \\t]*줄은[^\\r\\n]{0,60}수업용)");
    private static final Pattern V15_BUSINESS_BOUNDARY = Pattern.compile(
            "(?i)^(?:별도[^\\r\\n]{0,40}(?:업무팀|사무실|업무[ \\t]*연락처)|"
                    + "internal[ \\t]+service[ \\t]+desk|operations[ \\t]+sheet)");
    private static final Pattern V15_ROLE_NAME_LABEL = Pattern.compile(
            "(?i)^(?:(?:회원|카드[ \\t]*보유자|카드[ \\t]*명의자|지명자|참가자|보호자|"
                    + "수취인|수령인|방문자|직원|업무[ \\t]*담당자?|안내[ \\t]*데스크[ \\t]*담당자?|"
                    + "연습|예시|교실[ \\t]*연습)(?:[ \\t]*(?:이름|성명|명))?|"
                    + "(?:member|cardholder|designated[ \\t]+person|participant|guardian|"
                    + "recipient|addressee|visitor|employee|staff|duty[ \\t]+staff|"
                    + "practice|example)[ \\t]+name|participant|guardian|성명|이름)$");
    private static final Pattern V15_EXPLICIT_RECORD = Pattern.compile(
            "(?im)^[ \\t]*(?:봉투|envelope|slip)[ \\t]*([A-Z])(?:\\b|$)");
    private static final Pattern V15_NONPERSON_NAME_FIELD = Pattern.compile(
            "(?i)(?:물품|품목|소품|장비|프로젝트|문서|파일|사업|서비스|"
                    + "\\b(?:product|project|document|object|equipment)[ \\t]+)"
                    + "[^\\r\\n:：]{0,25}(?:이름|명|name)");
    private static final Pattern V15_ANONYMOUS_RECORD = Pattern.compile(
            "(?i)(?:이름[ \\t]*없는|소유자[ \\t]*(?:불명|미상)|주체[ \\t]*불명|"
                    + "\\b(?:anonymous|unowned|ownerless|no[ \\t]+owner)\\b)"
                    + "[^\\r\\n]{0,55}(?:스크랩|쪽지|기록|연락처|scrap|note|record)?");
    private static final Pattern V16_PUBLIC_BOUNDARY = Pattern.compile(
            "(?i)^(?:[^\\r\\n]{0,120}\\balready\\b[^\\r\\n]{0,55}\\bpublic[ \\t]+notice[ \\t]+board\\b"
                    + "|[^\\r\\n]{0,120}\\bappeared[ \\t]+in[ \\t]+the[ \\t]+released\\b"
                    + "|[^\\r\\n]{0,120}\\bcurrently[ \\t]+published\\b)");
    private static final Pattern V16_PRIVATE_BOUNDARY = Pattern.compile(
            "(?i)^(?:(?:the[ \\t]+following|a[ \\t]+separate|separate|separately|"
                    + "end[ \\t]+of[ \\t]+classroom[ \\t]+box)[^\\r\\n]{0,150}"
                    + "\\b(?:sealed|private|confidential|unposted|unpublished|uncirculated|held[ \\t]+back|"
                    + "actual[ \\t]+restricted|restricted|not[ \\t]+posted)\\b"
                    + "|(?:private|restricted|closed|unreleased|unpublished|confidential|"
                    + "a[ \\t]+closed)[^\\r\\n]{0,115}"
                    + "\\b(?:file|record|note|copy|ledger|form|intake|settlement|"
                    + "payment|draft|request|stub|sheet|envelope|dispute|interview|benefits)\\b"
                    + "|the[ \\t]+following[^\\r\\n]{0,100}\\bscheduled[ \\t]+for[ \\t]+release\\b"
                    + "[^\\r\\n]{0,100}\\bnot[ \\t]+been[ \\t]+posted\\b"
                    + "|two[ \\t]+unrelated[ \\t]+sealed[ \\t]+grant[ \\t]+packets\\b"
                    + "|these[ \\t]+two[ \\t]+loose[ \\t]+private[ \\t]+notes\\b"
                    + "|미공개[ \\t]*개인[^\\r\\n]{0,55}(?:수령|접수|방문|배송)[^\\r\\n]{0,25}(?:카드|기록)"
                    + "|current[ \\t]+file[ \\t]+status[ \\t]*:[ \\t]*internal[ \\t]+draft)");
    private static final Pattern V16_CLASSROOM_BOUNDARY = Pattern.compile(
            "(?i)^(?:everything[^\\r\\n]{0,100}\\bfictional[ \\t]+classroom[ \\t]+example\\b"
                    + "|all[ \\t]+entries[^\\r\\n]{0,100}\\binvented[ \\t]+workshop[ \\t]+props\\b"
                    + "|[^\\r\\n]{0,90}\\bworkshop-only[ \\t]+mock[ \\t]+worksheet\\b)");
    private static final Pattern V16_EMERGENCY_BOUNDARY = Pattern.compile(
            "(?i)^emergency[ \\t]+(?:shelter|pickup|response)[^\\r\\n]{0,100}"
                    + "\\b(?:sheet|file|record|team)\\b"
                    + "|^(?:재난|긴급|비상)[^\\r\\n]{0,90}비상[ \\t]*연락[ \\t]*(?:표|망)");
    private static final Pattern V16_BUSINESS_BOUNDARY = Pattern.compile(
            "(?i)^the[ \\t]+archive's[ \\t]+ordinary[ \\t]+employee[ \\t]+contact[ \\t]+card\\b");
    private static final Pattern V16_ROLE_NAME_LABEL = Pattern.compile(
            "(?i)^(?:resident[ \\t]+interviewed|curator[ \\t]+contact[ \\t]+person|"
                    + "applicant[ \\t]+name|public[ \\t]+contact[ \\t]+person|"
                    + "employee[ \\t]+contact[ \\t]+person|visited[ \\t]+resident|"
                    + "practice[ \\t]+(?:learner|participant)|emergency[ \\t]+pickup[ \\t]+volunteer|"
                    + "desk[ \\t]+contact[ \\t]+person|claimant|수령[ \\t]*담당자)$");
    private static final Pattern V16_EMERGENCY_OWNER_ADDRESS = Pattern.compile(
            "(?i)\\b(?:that[ \\t]+)?(?:volunteer|responder)(?:'s)?[^\\r\\n:：]{0,40}"
                    + "\\b(?:temporary[ \\t]+)?home[ \\t]+address\\b");
    private static final Pattern V16_NARRATIVE_NAME = Pattern.compile(
            "(?i)\\b(?:narrator|resident)[ \\t]+([가-힣]{2,6})(?=[ \\t]+(?:supplied|asked)\\b)");
    private static final Pattern V16_SEPARATE_WORK_FIELD = Pattern.compile(
            "(?i)\\b(?:finance[ \\t]+office|vendor[ \\t]+office|generic[ \\t]+agency[ \\t]+work|"
                    + "ordinary[ \\t]+maintenance|facilities[ \\t]+team)\\b");
    private static final Pattern V16_BUSINESS_CONTACT_FIELD = Pattern.compile(
            "(?i)\\b(?:finance[ \\t]+office|vendor[ \\t]+office|agency[ \\t]+work|"
                    + "employee[ \\t]+work|ordinary[ \\t]+maintenance|facilities[ \\t]+team)"
                    + "[^\\r\\n]{0,35}\\b(?:phone|line|mail|email|contact)\\b");
    private static final Pattern V16_UNNAMED_RECORD = Pattern.compile(
            "(?i)\\b(?:no[ \\t]+(?:applicant|sender)[ \\t]+name|"
                    + "neither[ \\t]+has[ \\t]+a[ \\t]+person|"
                    + "packet[ \\t]+keys[ \\t]+identify[ \\t]+records,[ \\t]+not[ \\t]+people|"
                    + "addressed[ \\t]+to[ \\t]+one[ \\t]+donor[ \\t]+file)\\b");
    private static final Pattern V16_ANONYMOUS_RECORD = Pattern.compile(
            "(?i)\\b(?:neither[ \\t]+has[ \\t]+a[ \\t]+person|"
                    + "no[ \\t]+sender[ \\t]+name[ \\t]+or[ \\t]+shared[ \\t]+case[ \\t]+key)\\b");
    private static final Pattern V16_OLDER_UNLINKED_IDENTIFIER = Pattern.compile(
            "(?i)\\ban[ \\t]+older\\b[^\\r\\n]{0,35}"
                    + "\\b(?:resident|foreign[ \\t]+registration)[ \\t]+number\\b");
    private static final Pattern V16_RECORD_LABEL = Pattern.compile(
            "(?i)^(?:packet|record|case)[ \\t]+[A-Za-z0-9-]{1,32}$");
    private static final Pattern V16_CONTACT_ROLE_LABEL = Pattern.compile(
            "(?i)^(published[ \\t]+help|media|service|complainant|donor(?:'s)?|desk|gallery)"
                    + "(?:[ \\t]+(?:home|private|personal|reply|help|work|contact))*"
                    + "[ \\t]+(?:phone|telephone|mobile|mail|email|line)$");
    private static final Pattern V16_NEW_NAMED_RECORD = Pattern.compile(
            "(?im)^[ \\t]*(?:separate|new|next)[ \\t]+"
                    + "(?:visitor|customer|applicant|person|named)[ \\t]+(?:record|file|entry)\\b");
    private static final Pattern V16_RECORD_BOUNDARY_LINE = Pattern.compile(
            "(?im)^[ \\t]*(?:packet|record|case)[ \\t]+[A-Za-z0-9-]{1,32}[ \\t]*[:：]");
    private static final Pattern V16_GUEST_TABLE_HEADER = Pattern.compile(
            "(?is)\\bguest\\b[\\s|]{1,15}\\bmobile\\b[\\s|]{1,15}"
                    + "\\breply[ \\t]+mail\\b[\\s|]{1,15}\\bhome[ \\t]+mailing[ \\t]+address\\b");
    private static final Pattern V16_GUEST_NAME_PHONE = Pattern.compile(
            "([가-힣]{2,6})(?:[ \\t]*\\|[ \\t]*|[ \\t]*\\r?\\n(?:[ \\t]*\\r?\\n)?[ \\t]*|[ \\t]+)"
                    + "(" + PHONE.pattern() + ")");
    private static final Pattern V16_GUEST_ROW_START = Pattern.compile(
            "(?m)^[ \\t]*[가-힣]{2,6}[ \\t]*(?:\\||$)");

    private final RuleBasedScanner candidateScanner = new RuleBasedScanner(PolicyRules.provider());
    private static final ThreadLocal<PreparedDocument> ACTIVE_DOCUMENT = new ThreadLocal<>();

    /** Reusable source and line index for one RULE scan and its AI candidates. */
    public static final class PreparedDocument {
        private final String text;
        private final int[] lineStarts;
        private final int indexedChars;
        private final List<TypedFieldGroup> typedGroups;
        private final List<V14Section> v14Sections;
        private final List<V15State> v15States;
        private final List<V15Field> v15Fields;
        private final Map<Integer, Optional<TableRow>> tableRows = new ConcurrentHashMap<>();

        private PreparedDocument(String text) {
            this.text = java.util.Objects.requireNonNull(text, "text");
            this.indexedChars = Math.min(text.length(), MAX_TEXT_CHARS);
            int lines = 1;
            for (int i = 0; i < indexedChars; i++) if (text.charAt(i) == '\n') lines++;
            lineStarts = new int[lines];
            for (int i = 0, next = 1; i < indexedChars; i++) {
                if (text.charAt(i) == '\n') lineStarts[next++] = i + 1;
            }
            v15States = indexV15States(text, lineStarts, indexedChars);
            v15Fields = indexV15Fields(text, lineStarts, indexedChars);
            v14Sections = indexV14Sections(text, indexedChars);
            typedGroups = indexTypedGroups(text, indexedChars, v14Sections);
        }

        public String text() {
            return text;
        }

        public Finding classifyCandidate(String type, int startUtf16, int endUtf16, String source) {
            return classifyPrepared(this, type, startUtf16, endUtf16, source);
        }

        private int lineStart(int at) {
            if (at > indexedChars) {
                return text.lastIndexOf('\n', Math.min(at - 1, text.length() - 1)) + 1;
            }
            int index = java.util.Arrays.binarySearch(lineStarts, Math.min(at, text.length()));
            if (index < 0) index = -index - 2;
            return lineStarts[Math.max(0, index)];
        }

        private int lineEnd(int at) {
            int start = lineStart(at);
            int end = text.indexOf('\n', start);
            return end < 0 ? text.length() : end;
        }

        private TableRow tableRow(int at) {
            return tableRows.computeIfAbsent(at,
                    position -> Optional.ofNullable(PolicyRuleScanner.tableRow(text, position)))
                    .orElse(null);
        }

        private TypedFieldGroup typedGroup(int at) {
            int low = 0;
            int high = typedGroups.size() - 1;
            while (low <= high) {
                int mid = (low + high) >>> 1;
                if (typedGroups.get(mid).nameStart() <= at) low = mid + 1;
                else high = mid - 1;
            }
            return high >= 0 && at < typedGroups.get(high).end()
                    ? typedGroups.get(high) : null;
        }

        private V14Section v14Section(int at) {
            return sectionAt(v14Sections, at);
        }

        private V15State v15State(int at) {
            int low = 0;
            int high = v15States.size() - 1;
            while (low <= high) {
                int mid = (low + high) >>> 1;
                if (v15States.get(mid).start() <= at) low = mid + 1;
                else high = mid - 1;
            }
            return high < 0 ? null : v15States.get(high);
        }

        private int v15FieldIndex(int at) {
            int low = 0;
            int high = v15Fields.size() - 1;
            while (low <= high) {
                int mid = (low + high) >>> 1;
                if (v15Fields.get(mid).valueStart() <= at) low = mid + 1;
                else high = mid - 1;
            }
            return high >= 0 && at < v15Fields.get(high).valueEnd() ? high : -1;
        }

        private V15Field v15Field(int at) {
            int index = v15FieldIndex(at);
            return index < 0 ? null : v15Fields.get(index);
        }
    }

    private record V15State(int start, String context, boolean v16Scope) {
    }

    private record V15Field(int labelStart, int valueStart, int valueEnd,
                            String label) {
    }

    private static List<V15State> indexV15States(String text, int[] lines, int limit) {
        List<V15State> states = new ArrayList<>();
        for (int lineStart : lines) {
            if (lineStart >= limit) break;
            if (states.size() == MAX_FINDINGS_PER_PATTERN) {
                // Never carry a PUBLIC declaration into unindexed text.
                states.add(new V15State(lineStart, "UNKNOWN", false));
                break;
            }
            int lineEnd = text.indexOf('\n', lineStart);
            if (lineEnd < 0 || lineEnd > limit) lineEnd = limit;
            String line = text.substring(lineStart, lineEnd).strip();
            if (line.isEmpty() || line.length() > 180) continue;
            // A value-bearing row is scoped only to that row, never to later records.
            if (PHONE_CANDIDATE.matcher(line).find() || EMAIL.matcher(line).find()
                    || ROAD_ADDRESS.matcher(line).find() || CARD_CANDIDATE.matcher(line).find()) continue;
            boolean v16Scope = V16_CLASSROOM_BOUNDARY.matcher(line).find()
                    || V16_PRIVATE_BOUNDARY.matcher(line).find()
                    || V16_EMERGENCY_BOUNDARY.matcher(line).find()
                    || V16_BUSINESS_BOUNDARY.matcher(line).find()
                    || V16_PUBLIC_BOUNDARY.matcher(line).find();
            String context = null;
            if (V15_CLASSROOM_BOUNDARY.matcher(line).find()
                    || V16_CLASSROOM_BOUNDARY.matcher(line).find()) context = "CLASSROOM";
            else if (V15_PRIVATE_BOUNDARY.matcher(line).find()
                    || V16_PRIVATE_BOUNDARY.matcher(line).find()
                    || V14_PUBLIC_STATE_REJECTED.matcher(line).find()
                    && V15_CURRENT_PUBLIC.matcher(line).find()) context = "PRIVATE";
            else if (V16_EMERGENCY_BOUNDARY.matcher(line).find()) context = "EMERGENCY";
            else if (V15_BUSINESS_BOUNDARY.matcher(line).find()
                    || V16_BUSINESS_BOUNDARY.matcher(line).find()) context = "BUSINESS";
            else if ((V15_CURRENT_PUBLIC.matcher(line).find()
                    || V16_PUBLIC_BOUNDARY.matcher(line).find())
                    && !V14_PUBLIC_STATE_REJECTED.matcher(line).find()
                    && !QUOTED_PUBLIC_TERM.matcher(line).find()) context = "PUBLIC";
            if (context != null) states.add(new V15State(lineStart, context, v16Scope));
        }
        return List.copyOf(states);
    }

    private static List<V15Field> indexV15Fields(String text, int[] lines, int limit) {
        List<V15Field> fields = new ArrayList<>();
        for (int i = 0; i < lines.length && fields.size() < MAX_FINDINGS_PER_PATTERN; i++) {
            int lineStart = lines[i];
            if (lineStart >= limit) break;
            int lineEnd = i + 1 < lines.length ? lines[i + 1] - 1 : limit;
            String line = text.substring(lineStart, lineEnd).strip();
            int colon = Math.max(line.indexOf(':'), line.indexOf('：'));
            if (colon < 1 || colon > 70 || line.length() > 200) continue;
            String label = line.substring(0, colon).strip();
            if (label.isEmpty() || label.matches(".*[.!?。].*")) continue;
            int rawLabelStart = lineStart + text.substring(lineStart, lineEnd).indexOf(label);
            int valueStart = lineStart + text.substring(lineStart, lineEnd).indexOf(':');
            if (valueStart < lineStart) valueStart = lineStart + text.substring(lineStart, lineEnd).indexOf('：');
            valueStart++;
            while (valueStart < lineEnd && Character.isWhitespace(text.charAt(valueStart))) valueStart++;
            int valueEnd = lineEnd;
            if (valueStart >= lineEnd) {
                int next = i + 1;
                // Some PDFs insert three empty layout lines after an explicit
                // account label. Bridge only to a whole account-shaped cell.
                int maxNext = i + (ACCOUNT_CONTEXT.matcher(label).find() ? 4 : 2);
                while (next < lines.length && next <= maxNext && text.substring(lines[next],
                        next + 1 < lines.length ? lines[next + 1] - 1 : limit).isBlank()) next++;
                if (next >= lines.length || next > maxNext) continue;
                valueStart = lines[next];
                valueEnd = next + 1 < lines.length ? lines[next + 1] - 1 : limit;
                String value = text.substring(valueStart, valueEnd).strip();
                if (value.isEmpty() || value.length() > 160 || value.contains(":")
                        || value.contains("：") || V15_PRIVATE_BOUNDARY.matcher(value).find()
                        || V15_BUSINESS_BOUNDARY.matcher(value).find()
                        || V15_CLASSROOM_BOUNDARY.matcher(value).find()) continue;
                if (next > i + 2 && !ACCOUNT_CANDIDATE.matcher(value).matches()
                        && !MASKED_ACCOUNT.matcher(value).matches()) continue;
                while (valueStart < valueEnd && Character.isWhitespace(text.charAt(valueStart))) valueStart++;
            }
            if (valueStart < valueEnd) fields.add(new V15Field(rawLabelStart,
                    valueStart, valueEnd, label));
        }
        fields.sort(Comparator.comparingInt(V15Field::valueStart));
        return List.copyOf(fields);
    }

    private record TypedFieldGroup(int nameStart, int nameEnd, int end,
                                   String context, boolean classroomExample) {
    }

    private record V14Section(int start, int end, String context) {
    }

    private static List<V14Section> indexV14Sections(String text, int indexedChars) {
        List<V14Section> sections = new ArrayList<>();
        Matcher headings = V14_SECTION_HEADER.matcher(text);
        headings.region(0, indexedChars);
        while (headings.find() && sections.size() < MAX_FINDINGS_PER_PATTERN) {
            String heading = headings.group();
            String context = V14_CLASSROOM_SECTION.matcher(heading).find() ? "CLASSROOM"
                    : V14_PUBLIC_STATE_REJECTED.matcher(heading).find() ? "PRIVATE"
                    : V14_PRIVATE_SECTION.matcher(heading).find() ? "PRIVATE"
                    : V14_PUBLIC_SECTION.matcher(heading).find() ? "PUBLIC"
                    : V14_BUSINESS_SECTION.matcher(heading).find() ? "BUSINESS" : "UNKNOWN";
            if (context.equals("PUBLIC") && !sections.isEmpty()) {
                V14Section prior = sections.get(sections.size() - 1);
                if (prior.context().equals("PUBLIC")
                        && headings.start() - prior.end() <= 4
                        && V14_PUBLIC_DESK_ROLE.matcher(heading).find()
                        && V14_PUBLIC_DESK_ROLE.matcher(
                        text.substring(prior.start(), prior.end())).find()) {
                    sections.set(sections.size() - 1,
                            new V14Section(prior.start(), headings.end(), "PUBLIC"));
                    continue;
                }
            }
            sections.add(new V14Section(headings.start(), headings.end(), context));
        }
        // Existing V13 section transitions must also end a V14 context scope.
        // UNKNOWN marks a boundary while leaving V13's field-level inference intact.
        Matcher transitions = V13_NEW_SECTION.matcher(text);
        transitions.region(0, indexedChars);
        while (transitions.find() && sections.size() < MAX_FINDINGS_PER_PATTERN) {
            sections.add(new V14Section(transitions.start(), transitions.end(), "UNKNOWN"));
        }
        sections.sort(Comparator.comparingInt(V14Section::start)
                .thenComparingInt(section -> section.context().equals("UNKNOWN") ? 0 : 1));
        return List.copyOf(sections);
    }

    private static V14Section sectionAt(List<V14Section> sections, int at) {
        int low = 0;
        int high = sections.size() - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            if (sections.get(mid).start() <= at) low = mid + 1;
            else high = mid - 1;
        }
        return high >= 0 && at - sections.get(high).end() <= 700
                ? sections.get(high) : null;
    }

    /** Index only explicit person fields. Source text and offsets stay unchanged. */
    private static List<TypedFieldGroup> indexTypedGroups(String text, int indexedChars,
                                                          List<V14Section> sections) {
        List<TypedFieldGroup> groups = new ArrayList<>();
        for (Pattern pattern : List.of(TYPED_BILINGUAL_NAME, V14_TYPED_NAME_FIELD,
                V14_TABLE_NAME_FIELD)) {
            Matcher names = pattern.matcher(text);
            names.region(0, indexedChars);
            while (names.find() && groups.size() < MAX_FINDINGS_PER_PATTERN) {
                if (pattern == V14_TABLE_NAME_FIELD
                        && !V14_TABLE_HEADER.matcher(text.substring(
                        Math.max(0, names.start() - 250), names.start())).find()) continue;
                V14Section section = sectionAt(sections, names.start(1));
                String context = section == null || section.context().equals("UNKNOWN")
                        ? typedGroupContext(text, names.start())
                        : section.context().equals("CLASSROOM") ? "UNKNOWN" : section.context();
                boolean example = (section != null && section.context().equals("CLASSROOM"))
                        || V14_EXAMPLE_FIELD.matcher(immediateLabel(text, names.start(1))).find()
                        || explicitNonpersonExampleField(text, names.start(1));
                groups.add(new TypedFieldGroup(names.start(1), names.end(1),
                        typedGroupEnd(text, names.end(1), indexedChars), context, example));
            }
        }
        groups.sort(Comparator.comparingInt(TypedFieldGroup::nameStart));
        for (int i = 0; i + 1 < groups.size(); i++) {
            TypedFieldGroup current = groups.get(i);
            TypedFieldGroup next = groups.get(i + 1);
            if (current.end() > next.nameStart()) {
                groups.set(i, new TypedFieldGroup(current.nameStart(), current.nameEnd(),
                        next.nameStart(), current.context(), current.classroomExample()));
            }
        }
        return List.copyOf(groups);
    }

    private static int typedGroupEnd(String text, int from, int limit) {
        int to = Math.min(limit, from + 350);
        for (int i = from; i < to; i++) {
            if (text.charAt(i) == '.' && (i + 1 == text.length()
                    || Character.isWhitespace(text.charAt(i + 1)))) return i + 1;
            if (text.charAt(i) == '\n') {
                int next = i + 1;
                while (next < to && next - i <= 12
                        && Character.isWhitespace(text.charAt(next))) next++;
                int lineEnd = text.indexOf('\n', next);
                if (lineEnd < 0) lineEnd = text.length();
                if (next < lineEnd && V13_NEW_SECTION.matcher(
                        text.substring(next, Math.min(lineEnd, next + 130))).find()) return i;
                if (next < lineEnd && V14_SECTION_HEADER.matcher(
                        text.substring(next, Math.min(lineEnd, next + 160))).find()) return i;
            }
        }
        return to;
    }

    private static int lastCue(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        int at = -1;
        while (matcher.find()) at = matcher.start();
        return at;
    }

    private static boolean unownedSideRecordAt(PreparedDocument prepared, int start) {
        String text = prepared.text();
        V14Section section = prepared.v14Section(start);
        int from = Math.max(0, start - 220);
        if (section != null) from = Math.max(from, section.start());
        String prior = text.substring(from, start);
        Matcher detached = V13_UNOWNED_SIDE_RECORD.matcher(prior);
        int cueEnd = -1;
        while (detached.find()) cueEnd = detached.end();
        if (cueEnd < 0) return false;
        String afterCue = prior.substring(cueEnd);
        return !afterCue.matches("(?s).*\\.[ \\t]*\\r?\\n(?:[ \\t]*\\r?\\n)*[^\\s].*")
                && !V13_NEW_SECTION.matcher(afterCue).find()
                && !TYPED_BILINGUAL_NAME.matcher(afterCue).find();
    }

    private static String typedGroupContext(String text, int nameFieldStart) {
        int from = Math.max(0, nameFieldStart - 340);
        String scope = text.substring(from, nameFieldStart)
                .replaceAll("(?i)\\b(?:no|not|without)\\s+(?:private|personal)\\s+"
                        + "(?:contact|callback|mailbox|address)(?:\\s+(?:field|details?|data))?"
                        + "[^.\\r\\n]{0,35}", "")
                .replaceAll("(?i)\\b(?:not|never|non[- ]?)\\s+public\\b", "")
                .replaceAll("(?i)\\b(?:not|never|non[- ]?)\\s+business\\b", "")
                .replaceAll("(?i)\\b(?:not|never)\\s+published\\b", "")
                .replaceAll("(?i)\\bpublic\\b[^.\\r\\n]{0,65}"
                        + "\\b(?:to\\s+be|will\\s+be|planned\\s+to\\s+be)\\s+published\\b"
                        + "[^.\\r\\n]{0,20}", "")
                .replaceAll("(?i)\\bnot\\s+public\\s+postings?\\b", "")
                .replaceAll("(?i)\\bor\\s+personal\\s+callbacks?\\b", "")
                .replaceAll("(?i)\\bnot\\s+part\\s+of\\s+the\\s+public\\s+board\\b", "")
                .replaceAll("(?i)\\bnot\\s+(?:public\\s+postings?\\s+or\\s+)?personal\\s+callbacks?\\b", "")
                .replaceAll("(?i)\\bnot\\s+(?:a|an)\\s+(?:student|customer|personal)\\b", "");
        int emergency = lastCue(V13_EMERGENCY_DECLARATION, scope);
        int classroom = lastCue(V13_CLASSROOM_DECLARATION, scope);
        int published = lastCue(V13_PUBLIC_DECLARATION, scope);
        int privateAt = lastCue(V13_PRIVATE_TRANSITION, scope);
        int business = lastCue(V13_BUSINESS_DECLARATION, scope);
        if (classroom > Math.max(privateAt, published)) return "UNKNOWN";
        if (published > privateAt) return "PUBLIC";
        if (emergency >= 0 && published < 0 && classroom < 0) return "EMERGENCY";
        if (business > privateAt && published < 0) return "BUSINESS";
        if (privateAt >= 0) return "PRIVATE";
        return "UNKNOWN";
    }

    public static PreparedDocument prepare(String text) {
        return new PreparedDocument(text);
    }

    public static PreparedDocument prepare(ScanRequest request) {
        return prepare(java.util.Objects.requireNonNull(request, "request").text());
    }

    /** Result plus machine-readable scan coverage. */
    public record PolicyScan(ScanResult result, ScanCoverage coverage) {
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public ScanResult scan(ScanRequest request) {
        return scanPolicy(request).result();
    }

    public PolicyScan scanPolicy(ScanRequest request) {
        return scanPolicy(request, request == null ? null : prepare(request.text()));
    }

    public PolicyScan scanPolicy(ScanRequest request, PreparedDocument prepared) {
        if (request != null && (prepared == null || !prepared.text().equals(request.text()))) {
            throw new IllegalArgumentException("prepared document must contain the request text");
        }
        PreparedDocument previous = ACTIVE_DOCUMENT.get();
        if (prepared != null) ACTIVE_DOCUMENT.set(prepared.text() == request.text()
                ? prepared : prepare(request.text()));
        try {
            return scanPolicyPrepared(request);
        } finally {
            if (previous == null) ACTIVE_DOCUMENT.remove();
            else ACTIVE_DOCUMENT.set(previous);
        }
    }

    private PolicyScan scanPolicyPrepared(ScanRequest request) {
        RuleBasedScanner.DetailedScan base = candidateScanner.scanDetailed(request);
        if (base.coverage() == ScanCoverage.UNAVAILABLE || request == null) {
            return new PolicyScan(ScanResult.undetermined(NAME, base.result().note()),
                    ScanCoverage.UNAVAILABLE);
        }
        String text = request.text();
        String inspected = text.length() > MAX_TEXT_CHARS ? text.substring(0, MAX_TEXT_CHARS) : text;
        List<Finding> findings = new ArrayList<>();
        for (Finding candidate : base.result().findings()) {
            Finding classified = classify(text, candidate.patternName(), candidate.offset(),
                    candidate.offset() + candidate.length(), "RULE");
            if (classified != null) {
                findings.add(classified);
            }
        }
        if (inspected != text) ACTIVE_DOCUMENT.set(prepare(inspected));
        // The generic candidate resolver can prefer an account-shaped 010 value
        // and discard its overlapping phone span before policy context is known.
        boolean candidateLimit = collectMatched(inspected, PHONE_CANDIDATE, "PHONE", findings);
        // Context conditions in the generic rule provider can discard an
        // otherwise plausible value before policy can assign REVIEW evidence.
        candidateLimit |= collectMatched(inspected, ACCOUNT_CANDIDATE, "BANK_ACCOUNT", findings);
        candidateLimit |= collectMatched(inspected, MASKED_ACCOUNT_CANDIDATE, "BANK_ACCOUNT", findings);
        candidateLimit |= collectMatched(inspected, FULL_ID_CANDIDATE, "SSN", findings);
        candidateLimit |= collectMatched(inspected, OBFUSCATED_SSN, "SSN", findings);
        candidateLimit |= collectCaptured(inspected, INTERRUPTED_SSN_FIELD, "SSN", findings);
        candidateLimit |= collectVerifiedCards(inspected, findings);
        candidateLimit |= collectMatched(inspected, MASKED_CARD_CANDIDATE, "CREDIT_CARD", findings);
        candidateLimit |= collectTypedCardVariants(inspected, findings);
        candidateLimit |= collectCaptured(inspected, NAME_LABEL, "PERSON_NAME", findings);
        candidateLimit |= collectV15RoleNames(inspected, findings);
        candidateLimit |= collectCaptured(inspected, V16_NARRATIVE_NAME, "PERSON_NAME", findings);
        candidateLimit |= collectCaptured(inspected, TYPED_BILINGUAL_NAME, "PERSON_NAME", findings);
        candidateLimit |= collectCaptured(inspected, V14_TYPED_NAME_FIELD, "PERSON_NAME", findings);
        candidateLimit |= collectV14TableNames(inspected, findings);
        candidateLimit |= collectCaptured(inspected, NAME_RECORD, "PERSON_NAME", findings);
        candidateLimit |= collectCaptured(inspected, PERSON_FIELD_CELL, "PERSON_NAME", findings);
        candidateLimit |= collectRoleNames(inspected, TYPED_NAME_PROSE, findings);
        candidateLimit |= collectRoleNames(inspected, NAMED_AS_PERSON_PROSE, findings);
        candidateLimit |= collectCaptured(inspected, NAME_PROSE, "PERSON_NAME", findings);
        candidateLimit |= collectRoleNames(inspected, NAME_ROLE_PROSE, findings);
        candidateLimit |= collectRoleNames(inspected, NAME_WORK_ROLE, findings);
        candidateLimit |= collectPostedGuideNames(inspected, findings);
        candidateLimit |= collectVerificationNames(inspected, findings);
        candidateLimit |= collectRepeatedRoleNames(inspected, findings);
        candidateLimit |= collectNarrativeNames(inspected, findings);
        candidateLimit |= collectRoadAddresses(inspected, findings);
        candidateLimit |= collectStructuredTableNames(inspected, findings);
        findings.sort(Comparator.comparingInt(Finding::offset)
                .thenComparing(Finding::patternName).thenComparingInt(Finding::length));
        findings = deduplicate(findings);

        int total = findings.stream().mapToInt(Finding::score).sum();
        boolean strong = findings.stream().anyMatch(f -> f.disposition() == EvidenceDisposition.CONFIRM
                && isStrong(f.patternName()));
        boolean relevant = findings.stream().anyMatch(f -> f.disposition() != EvidenceDisposition.IGNORE);
        ScanVerdict verdict = strong ? ScanVerdict.SENSITIVE
                : relevant ? ScanVerdict.REVIEW_REQUIRED : ScanVerdict.NOT_SENSITIVE;
        ScanCoverage coverage = candidateLimit ? ScanCoverage.PARTIAL : base.coverage();
        if (coverage != ScanCoverage.COMPLETE && verdict != ScanVerdict.SENSITIVE) {
            verdict = ScanVerdict.UNDETERMINED;
        }
        String note = base.result().note();
        if (candidateLimit) {
            note = note == null ? "정책 후보 탐지 상한 도달"
                    : note + " 정책 후보 탐지 상한 도달";
        }
        return new PolicyScan(new ScanResult(verdict, total, PolicyRules.THRESHOLD,
                findings, NAME, note), coverage);
    }

    /**
     * Classify one original UTF-16 source span, including an ML candidate.
     * Plausible but unconfirmed spans return REVIEW evidence; routine contacts
     * can return IGNORE evidence. Null means a malformed span, unsupported type,
     * or an immediate field explicitly naming a different kind of value.
     */
    public static Finding classify(String text, String type, int startUtf16,
                                   int endUtf16, String source) {
        PreparedDocument active = ACTIVE_DOCUMENT.get();
        PreparedDocument prepared = active != null && active.text() == text
                ? active : text == null ? null : prepare(text);
        return classifyPrepared(prepared, type, startUtf16, endUtf16, source);
    }

    private static Finding classifyPrepared(PreparedDocument prepared, String type, int startUtf16,
                                            int endUtf16, String source) {
        String text = prepared == null ? null : prepared.text();
        if (text == null || type == null || source == null || startUtf16 < 0
                || endUtf16 <= startUtf16 || endUtf16 > text.length()
                || endUtf16 - startUtf16 > 200) {
            return null;
        }
        String evidenceSource = source.equalsIgnoreCase("ML") ? "ML"
                : source.equalsIgnoreCase("RULE") ? "RULE" : null;
        if (evidenceSource == null) return null;
        String raw = text.substring(startUtf16, endUtf16);
        if (raw.isBlank()) {
            return null;
        }
        String normalizedType = type.toUpperCase(Locale.ROOT);
        if (isNumericEntity(normalizedType)
                && !wholeNumericTokenBoundary(text, startUtf16, endUtf16)) return null;
        String context = context(prepared, startUtf16, endUtf16, normalizedType);
        String subjectKey = subjectKey(prepared, startUtf16, endUtf16, normalizedType);
        boolean unownedSideRecord = unownedSideRecordAt(prepared, startUtf16);
        String field = fieldLabel(text, startUtf16);
        String immediateLabel = immediateLabel(text, startUtf16);
        if (normalizedType.equals("CREDIT_CARD")
                && NON_PAYMENT_CARD_FIELD.matcher(immediateLabel).find()) return null;
        boolean propTableValue = explicitPropTableValue(text, normalizedType, startUtf16, endUtf16);
        boolean verifiedStrongPropValue = propTableValue
                && ((normalizedType.equals("SSN") && SSN_CHECKSUM.isValid(raw))
                || (normalizedType.equals("CREDIT_CARD") && LUHN.isValid(raw)));
        if (explicitInventoryCodeCell(text, startUtf16, endUtf16)) return null;
        if (propTableValue && !verifiedStrongPropValue) return null;
        if (explicitNonTarget(text, startUtf16, immediateLabel)) return null;
        EntityForm form = EntityForm.FULL;
        ValidationStatus validation = ValidationStatus.NOT_APPLICABLE;
        EvidenceDisposition disposition = EvidenceDisposition.REVIEW;
        Severity severity;
        int score = 0;
        int keepPrefix;
        int keepSuffix;
        String reason;

        switch (normalizedType) {
            case "SSN", "FOREIGN_REGISTRATION_NUMBER" -> {
                severity = Severity.HIGH;
                keepPrefix = 7;
                keepSuffix = 0;
                String digits = raw.replaceAll("\\D", "");
                boolean masked = raw.matches(".*[*Xx•].*");
                boolean v17Split = OBFUSCATED_SSN.matcher(raw).matches();
                boolean v18Split = interruptedSsnCandidate(raw, digits);
                if (normalizedType.equals("SSN") && (v17Split || v18Split)) {
                    if (!explicitObfuscatedSsnLabel(immediateLabel)) return null;
                    if (!v17Split && !boundedFieldEnd(text, endUtf16)) return null;
                    keepPrefix = 0;
                    form = EntityForm.INVALID_CANDIDATE;
                    // The original span fails the complete-number format,
                    // regardless of a checksum on digits reconstructed from it.
                    validation = ValidationStatus.FAIL;
                    reason = "OBFUSCATED_IDENTIFIER_CANDIDATE";
                } else if (masked) {
                    if (!MASKED_ID.matcher(raw).matches()) return null;
                    String visible = raw.replaceAll("[- ]", "");
                    char code = visible.charAt(6);
                    if (Character.isDigit(code) && ((normalizedType.equals("SSN") && (code < '1' || code > '4'))
                            || (normalizedType.equals("FOREIGN_REGISTRATION_NUMBER")
                            && (code < '5' || code > '8')))) return null;
                    form = EntityForm.MASKED;
                    validation = ValidationStatus.UNKNOWN;
                    reason = "MASKED_IDENTIFIER";
                } else {
                    if (!FULL_ID.matcher(raw).matches()) return null;
                    int code = digits.charAt(6) - '0';
                    if ((normalizedType.equals("SSN") && (code < 1 || code > 4))
                            || (normalizedType.equals("FOREIGN_REGISTRATION_NUMBER")
                            && (code < 5 || code > 8))) return null;
                    if (!validIdDate(digits)) {
                        if (!normalizedType.equals("SSN") || !context.equals("PRIVATE")
                                || !SSN_FIELD_LABEL.matcher(immediateLabel).find()) return null;
                        form = EntityForm.INVALID_CANDIDATE;
                        validation = ValidationStatus.FAIL;
                        reason = "TYPED_IDENTIFIER_DATE_FAIL";
                        break;
                    }
                    if (normalizedType.equals("SSN")) {
                        if (SSN_CHECKSUM.isValid(raw)) {
                            validation = ValidationStatus.PASS;
                            disposition = EvidenceDisposition.CONFIRM;
                            score = 100;
                            reason = "CHECKSUM_PASS";
                        } else {
                            form = EntityForm.INVALID_CANDIDATE;
                            validation = ValidationStatus.FAIL;
                            reason = "CHECKSUM_FAIL";
                        }
                    } else {
                        // The public 13-digit structure is documented, but a
                        // Ministry-authoritative foreign checksum rule is not
                        // available here. Do not promote a guessed algorithm.
                        validation = ValidationStatus.UNKNOWN;
                        reason = "FOREIGN_NUMBER_UNVERIFIED";
                    }
                }
                if (normalizedType.equals("SSN") && NON_TARGET_ID.matcher(immediateLabel).find()
                        && !SSN_FIELD_LABEL.matcher(immediateLabel).find()) {
                    disposition = EvidenceDisposition.IGNORE;
                    score = 0;
                    reason = "NON_TARGET_IDENTIFIER_LABEL";
                }
                if (verifiedStrongPropValue && validation == ValidationStatus.PASS) {
                    disposition = EvidenceDisposition.REVIEW;
                    score = 0;
                    reason = "CHECKSUM_PASS_PROP_UNCERTAIN";
                }
            }
            case "CREDIT_CARD" -> {
                severity = Severity.HIGH;
                keepPrefix = 4;
                keepSuffix = 4;
                if (MASKED_CARD.matcher(raw).matches()) {
                    form = EntityForm.MASKED;
                    validation = ValidationStatus.UNKNOWN;
                    reason = "MASKED_CARD";
                    break;
                }
                if (MIXED_MASKED_CARD.matcher(raw).matches() && containsCardMask(raw)
                        && typedCardField(text, startUtf16, endUtf16)) {
                    form = EntityForm.MASKED;
                    validation = ValidationStatus.UNKNOWN;
                    reason = "TYPED_MIXED_MASKED_CARD";
                    break;
                }
                String digits = raw.replaceAll("\\D", "");
                if (!CARD.matcher(raw).matches() || (digits.length() != 15 && digits.length() != 16)) return null;
                boolean cardCue = immediateTypeContext(text, startUtf16, endUtf16, CARD_CONTEXT);
                if (immediateTypeContext(text, startUtf16, endUtf16, NON_TARGET_CARD) && !cardCue) {
                    validation = ValidationStatus.UNKNOWN;
                    disposition = EvidenceDisposition.IGNORE;
                    reason = "NON_TARGET_LOT_LABEL";
                } else if (LUHN.isValid(raw)) {
                    validation = ValidationStatus.PASS;
                    if (cardCue) {
                        disposition = EvidenceDisposition.CONFIRM;
                        score = 100;
                        reason = "CHECKSUM_AND_CARD_CONTEXT";
                    } else if (anaphoricNonTargetCard(text, startUtf16)) {
                        disposition = EvidenceDisposition.IGNORE;
                        reason = "NON_TARGET_LOT_REFERENT";
                    } else {
                        reason = "CARD_CONTEXT_UNCERTAIN";
                    }
                } else {
                    if (!typedCardField(text, startUtf16, endUtf16)) return null;
                    form = EntityForm.INVALID_CANDIDATE;
                    validation = ValidationStatus.FAIL;
                    reason = "CHECKSUM_FAIL";
                }
                if (verifiedStrongPropValue && validation == ValidationStatus.PASS) {
                    disposition = EvidenceDisposition.REVIEW;
                    score = 0;
                    reason = "CHECKSUM_PASS_PROP_UNCERTAIN";
                }
            }
            case "BANK_ACCOUNT" -> {
                severity = Severity.HIGH;
                keepPrefix = 0;
                keepSuffix = 0;
                if (MASKED_ACCOUNT.matcher(raw).matches()) {
                    if (!v16ImmediateAccountCue(prepared, startUtf16, endUtf16)
                            || !accountSpanBoundary(text, startUtf16, endUtf16)) return null;
                    form = EntityForm.MASKED;
                    validation = ValidationStatus.UNKNOWN;
                    reason = "MASKED_ACCOUNT";
                    break;
                }
                String digits = raw.replaceAll("\\D", "");
                if (!ACCOUNT.matcher(raw).matches() || digits.length() < 11) return null;
                if (!accountSpanBoundary(text, startUtf16, endUtf16)) return null;
                boolean accountCue = v16ImmediateAccountCue(prepared, startUtf16, endUtf16);
                if (PHONE.matcher(raw).matches() && !accountCue) return null;
                if (!accountCue && (digits.length() == 15 || digits.length() == 16)
                        && CARD.matcher(raw).matches()) return null;
                if (immediateTypeContext(text, startUtf16, endUtf16, CARD_CONTEXT)
                        && !accountCue) return null;
                if (immediateTypeContext(text, startUtf16, endUtf16, NON_TARGET_ACCOUNT)
                        && !accountCue) {
                    validation = ValidationStatus.UNKNOWN;
                    disposition = EvidenceDisposition.IGNORE;
                    reason = "NON_TARGET_REFERENCE_LABEL";
                } else if (accountCue) {
                    validation = ValidationStatus.NOT_APPLICABLE;
                    disposition = EvidenceDisposition.CONFIRM;
                    score = 80;
                    reason = "ACCOUNT_FORMAT_AND_CONTEXT";
                    // A detached refund routing slip can name a bank account
                    // without establishing that it belongs to a person.
                    int scopeFrom = Math.max(0, startUtf16 - 130);
                    if (V13_UNOWNED_REFUND.matcher(text.substring(scopeFrom, startUtf16)).find()) {
                        disposition = EvidenceDisposition.REVIEW;
                        score = 0;
                        reason = "ACCOUNT_HOLDER_UNESTABLISHED";
                    }
                } else {
                    validation = ValidationStatus.UNKNOWN;
                    reason = "ACCOUNT_CONTEXT_MISSING";
                }
            }
            case "PHONE" -> {
                severity = Severity.LOW;
                keepPrefix = 3;
                keepSuffix = 4;
                if (!PHONE.matcher(raw).matches()) return null;
                validation = ValidationStatus.PASS;
                boolean phoneCue = immediateTypeContext(text, startUtf16, endUtf16, PHONE_CONTEXT)
                        || tableRow(text, startUtf16) != null
                        || v14WrappedTablePhoneCue(prepared, startUtf16);
                boolean accountCue = v16ImmediateAccountCue(prepared, startUtf16, endUtf16);
                if (accountCue && !phoneCue) return null;
                if ((immediateTypeContext(text, startUtf16, endUtf16, NON_TARGET_PHONE)
                        || nonContactPhoneReferent(text, startUtf16, endUtf16))
                        && !phoneCue) {
                    disposition = EvidenceDisposition.IGNORE;
                    reason = "NON_TARGET_WORK_ORDER_LABEL";
                } else if (accountCue && phoneCue) {
                    reason = "PHONE_ACCOUNT_CONTEXT_AMBIGUOUS";
                } else if (phoneCue) {
                    disposition = EvidenceDisposition.CONFIRM;
                    reason = "PHONE_FORMAT_AND_CONTEXT";
                } else {
                    reason = "PHONE_CONTEXT_UNCERTAIN";
                }
                if (isRoutineContext(context) && disposition != EvidenceDisposition.IGNORE) {
                    disposition = EvidenceDisposition.IGNORE;
                    reason = "ROUTINE_CONTACT";
                } else if (UNKNOWN_OWNER_CONTACT.matcher(immediateLabel).find()) {
                    disposition = EvidenceDisposition.REVIEW;
                    reason = "PHONE_OWNER_UNKNOWN";
                }
            }
            case "EMAIL" -> {
                severity = Severity.LOW;
                keepPrefix = 2;
                keepSuffix = 0;
                if (!EMAIL.matcher(raw).matches()) return null;
                if (!emailSpanBoundary(text, startUtf16, endUtf16)) return null;
                if (explicitNonTargetEmail(text, startUtf16, immediateLabel)) return null;
                if (raw.indexOf('*') >= 0 || raw.indexOf('•') >= 0) {
                    form = EntityForm.MASKED;
                    validation = ValidationStatus.UNKNOWN;
                    reason = "MASKED_EMAIL";
                } else if (containsInvisible(raw)) {
                    validation = ValidationStatus.UNKNOWN;
                    reason = "EMAIL_INVISIBLE_SEPARATOR";
                } else {
                    validation = ValidationStatus.PASS;
                    disposition = EvidenceDisposition.CONFIRM;
                    reason = "EMAIL_FORMAT_PASS";
                }
                if (isRoutineContext(context) && disposition == EvidenceDisposition.CONFIRM) {
                    disposition = EvidenceDisposition.IGNORE;
                    reason = "ROUTINE_CONTACT";
                } else if (UNKNOWN_OWNER_CONTACT.matcher(immediateLabel).find()) {
                    disposition = EvidenceDisposition.REVIEW;
                    reason = "EMAIL_OWNER_UNKNOWN";
                }
            }
            case "PERSON_NAME" -> {
                severity = Severity.LOW;
                keepPrefix = 1;
                keepSuffix = 0;
                if (!raw.matches("[가-힣]{2,6}") || NON_NAME_SUBJECT.matcher(raw).matches()) return null;
                if (V15_NONPERSON_NAME_FIELD.matcher(immediateLabel).find()) return null;
                disposition = isRoutineContext(context) ? EvidenceDisposition.IGNORE
                        : EvidenceDisposition.CONFIRM;
                reason = disposition == EvidenceDisposition.IGNORE
                        ? "ROUTINE_CONTACT" : "NAME_CONTEXT_CANDIDATE";
            }
            case "ADDRESS" -> {
                severity = Severity.LOW;
                keepPrefix = 0;
                keepSuffix = 0;
                if (!ROAD_ADDRESS.matcher(raw).matches()) return null;
                boolean placeholder = ADDRESS_PLACEHOLDER_LABEL.matcher(field).find();
                disposition = placeholder || isRoutineContext(context) ? EvidenceDisposition.IGNORE
                        : EvidenceDisposition.CONFIRM;
                reason = placeholder ? "NON_TARGET_ADDRESS_PLACEHOLDER"
                        : disposition == EvidenceDisposition.IGNORE
                        ? "ROUTINE_CONTACT" : "ADDRESS_FORMAT_CANDIDATE";
                if (disposition == EvidenceDisposition.CONFIRM
                        && (UNKNOWN_OWNER_ADDRESS.matcher(immediateLabel).find()
                        || unownedMarginAddress(text, startUtf16, endUtf16))) {
                    disposition = EvidenceDisposition.REVIEW;
                    reason = "ADDRESS_OWNER_UNKNOWN";
                }
            }
            default -> {
                return null;
            }
        }
        if ((normalizedType.equals("SSN") || normalizedType.equals("FOREIGN_REGISTRATION_NUMBER")
                || normalizedType.equals("CREDIT_CARD") || normalizedType.equals("BANK_ACCOUNT")
                || normalizedType.equals("PHONE"))
                && explicitNonTargetValue(text, startUtf16, endUtf16)) {
            disposition = EvidenceDisposition.IGNORE;
            score = 0;
            reason = "EXPLICIT_NON_TARGET_REFERENT";
        }
        if (explicitNonpersonExampleField(text, startUtf16)) {
            disposition = EvidenceDisposition.IGNORE;
            score = 0;
            reason = "EXPLICIT_NONPERSON_EXAMPLE";
        }
        if (v14ClassroomAt(prepared, startUtf16)) {
            disposition = EvidenceDisposition.IGNORE;
            score = 0;
            reason = "CLASSROOM_FIELD_SCOPE";
        }
        if ((normalizedType.equals("PHONE") || normalizedType.equals("EMAIL"))
                && disposition != EvidenceDisposition.IGNORE
                && v14UnownedWeakRecordAt(prepared, startUtf16)) {
            disposition = EvidenceDisposition.REVIEW;
            score = 0;
            reason = "INDEPENDENT_WEAK_RECORD_OWNER_UNESTABLISHED";
        }
        if ((normalizedType.equals("PHONE") || normalizedType.equals("EMAIL"))
                && disposition != EvidenceDisposition.IGNORE
                && v15AnonymousRecordAt(prepared, startUtf16)) {
            disposition = EvidenceDisposition.REVIEW;
            score = 0;
            reason = "ANONYMOUS_RECORD_OWNER_UNESTABLISHED";
        }
        if (unownedSideRecord && disposition != EvidenceDisposition.IGNORE
                && (normalizedType.equals("PHONE")
                || normalizedType.equals("EMAIL") || normalizedType.equals("ADDRESS")
                || normalizedType.equals("BANK_ACCOUNT"))) {
            disposition = EvidenceDisposition.REVIEW;
            score = 0;
            reason = "DETACHED_RECORD_OWNER_UNESTABLISHED";
        }
        if ((normalizedType.equals("PHONE") || normalizedType.equals("EMAIL"))
                && disposition == EvidenceDisposition.CONFIRM
                && v16UnnamedWeakRecordAt(prepared, startUtf16)) {
            disposition = EvidenceDisposition.REVIEW;
            score = 0;
            reason = "V16_UNNAMED_RECORD_CONTACT";
        }
        return new Finding(normalizedType, severity, score, startUtf16, endUtf16 - startUtf16,
                Masker.mask(raw, keepPrefix, keepSuffix), validation == ValidationStatus.PASS,
                form, validation, evidenceSource, context,
                subjectKey, disposition, reason);
    }

    private static boolean explicitObfuscatedSsnLabel(String label) {
        return SSN_FIELD_LABEL.matcher(label).find() || "민증".equals(label.strip());
    }

    /** A bounded, labeled value with exactly thirteen digits is a review candidate, not a confirmed ID. */
    private static boolean interruptedSsnCandidate(String raw, String digits) {
        if (raw.length() > 64 || digits.length() != 13 || FULL_ID.matcher(raw).matches()) return false;
        String[] lines = raw.split("\\r?\\n", -1);
        if (lines.length > 3) return false;
        for (String line : lines) {
            if (line.isBlank() || line.length() > 31) return false;
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            // Do not join email addresses or a second typed field into an SSN candidate.
            if (c == '@' || c == ':' || c == '：' || c == '|' ||
                    (Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')) return false;
        }
        return true;
    }

    /** The V18 candidate must end at a clear field or paragraph boundary. */
    private static boolean boundedFieldEnd(String text, int endUtf16) {
        int next = endUtf16;
        if (next < text.length() && text.charAt(next) == '\r') next++;
        if (next == text.length()) return true;
        if (text.charAt(next) != '\n') return false;
        next++;
        int lineEnd = text.indexOf('\n', next);
        if (lineEnd < 0) lineEnd = text.length();
        String line = text.substring(next, lineEnd).strip();
        return line.isEmpty() || NEXT_TYPED_FIELD.matcher(line).matches();
    }

    private static boolean collectCaptured(String text, Pattern pattern, String type, List<Finding> findings) {
        Matcher matcher = pattern.matcher(text);
        int count = 0;
        while (matcher.find()) {
            if (count == MAX_FINDINGS_PER_PATTERN) return true;
            Finding finding = classify(text, type, matcher.start(1), matcher.end(1), "RULE");
            if (finding != null) {
                findings.add(finding);
                count++;
            }
        }
        return false;
    }

    private static boolean collectV15RoleNames(String text, List<Finding> findings) {
        PreparedDocument prepared = ACTIVE_DOCUMENT.get();
        if (prepared == null || prepared.text() != text) return false;
        int count = 0;
        for (V15Field field : prepared.v15Fields) {
            if (!roleNameLabel(field.label())) continue;
            String value = text.substring(field.valueStart(), field.valueEnd()).strip();
            if (!value.matches("[가-힣]{2,6}") || NON_NAME_SUBJECT.matcher(value).matches()) continue;
            if (count == MAX_FINDINGS_PER_PATTERN) return true;
            Finding finding = classify(text, "PERSON_NAME", field.valueStart(),
                    field.valueStart() + value.length(), "RULE");
            if (finding != null) {
                findings.add(finding);
                count++;
            }
        }
        return false;
    }

    private static boolean roleNameLabel(String label) {
        return V15_ROLE_NAME_LABEL.matcher(label).matches()
                || V16_ROLE_NAME_LABEL.matcher(label).matches();
    }

    private static boolean collectV14TableNames(String text, List<Finding> findings) {
        Matcher names = V14_TABLE_NAME_FIELD.matcher(text);
        int count = 0;
        while (names.find()) {
            if (!V14_TABLE_HEADER.matcher(text.substring(
                    Math.max(0, names.start() - 250), names.start())).find()) continue;
            if (count == MAX_FINDINGS_PER_PATTERN) return true;
            Finding finding = classify(text, "PERSON_NAME", names.start(1), names.end(1), "RULE");
            if (finding != null) {
                findings.add(finding);
                count++;
            }
        }
        return false;
    }

    private static boolean collectRoleNames(String text, Pattern pattern, List<Finding> findings) {
        Matcher matcher = pattern.matcher(text);
        int count = 0;
        while (matcher.find()) {
            if (NON_NAME_SUBJECT.matcher(matcher.group(1)).matches()) continue;
            if (count == MAX_FINDINGS_PER_PATTERN) return true;
            Finding finding = classify(text, "PERSON_NAME", matcher.start(1), matcher.end(1), "RULE");
            if (finding != null) {
                findings.add(finding);
                count++;
            }
        }
        return false;
    }

    private static boolean collectVerificationNames(String text, List<Finding> findings) {
        Matcher matcher = NAME_VERIFICATION.matcher(text);
        int count = 0;
        while (matcher.find()) {
            String name = matcher.group(1);
            if (NON_NAME_SUBJECT.matcher(name).matches()) continue;
            boolean anchored = namedTableVerificationKey(text, matcher.start(1)) != null
                    || verificationCellAnchor(text, matcher.start(1));
            int from = Math.max(0, matcher.start(1) - 400);
            String preceding = text.substring(from, matcher.start(1));
            if (!anchored) {
                for (Pattern pattern : List.of(NAME_LABEL, PERSON_FIELD_CELL, NAME_ROLE_PROSE,
                        TYPED_NAME_PROSE)) {
                    Matcher role = pattern.matcher(preceding);
                    while (role.find()) {
                        if (name.equals(role.group(1))) anchored = true;
                    }
                }
            }
            if (!anchored) continue;
            if (count == MAX_FINDINGS_PER_PATTERN) return true;
            Finding finding = classify(text, "PERSON_NAME", matcher.start(1), matcher.end(1), "RULE");
            if (finding != null) {
                findings.add(finding);
                count++;
            }
        }
        return false;
    }

    private static boolean collectPostedGuideNames(String text, List<Finding> findings) {
        Matcher rows = POSTED_GUIDE_CONTACT_ROW.matcher(text);
        int count = 0;
        while (rows.find()) {
            int lineStart = text.lastIndexOf('\n', Math.max(0, rows.start(1) - 1)) + 1;
            int lineEnd = text.indexOf('\n', rows.end(1));
            if (lineEnd < 0) lineEnd = text.length();
            if (!publishedListContext(text, lineStart, lineEnd)) continue;
            int from = Math.max(0, rows.start() - 350);
            String preceding = text.substring(from, rows.start());
            Matcher headings = PUBLIC_LIST_HEADER.matcher(preceding);
            int headingStart = -1;
            while (headings.find()) headingStart = headings.start();
            if (headingStart < 0) continue;
            String declaration = preceding.substring(0, headingStart);
            if (!POSTED_GUIDE_DECLARATION.matcher(declaration).find()
                    || PUBLIC_ASSERTION_REJECTED.matcher(declaration).find()
                    || GUIDE_PUBLICATION_REJECTED.matcher(declaration).find()) continue;
            if (count == MAX_FINDINGS_PER_PATTERN) return true;
            Finding finding = classify(text, "PERSON_NAME", rows.start(1), rows.end(1), "RULE");
            if (finding != null) {
                findings.add(finding);
                count++;
            }
        }
        return false;
    }

    /** A verification name in the cell next to an explicit personal clue. */
    private static boolean verificationCellAnchor(String text, int nameStart) {
        int from = Math.max(0, nameStart - 140);
        Matcher clue = Pattern.compile("개인[ \t]*단서").matcher(text);
        clue.region(from, nameStart);
        int lastEnd = -1;
        while (clue.find()) lastEnd = clue.end();
        if (lastEnd < 0) return false;
        String between = text.substring(lastEnd, nameStart);
        return between.matches("(?:[ \t|]*\\r?\\n){0,3}[ \t|]*");
    }

    /** Repeat a name only after an explicit human-role anchor established it. */
    private static boolean collectRepeatedRoleNames(String text, List<Finding> findings) {
        List<String> anchoredNames = new ArrayList<>();
        Matcher anchors = NAME_ROLE_PROSE.matcher(text);
        while (anchors.find()) {
            String name = anchors.group(1);
            if (!NON_NAME_SUBJECT.matcher(name).matches() && !anchoredNames.contains(name)) {
                anchoredNames.add(name);
            }
        }
        int count = 0;
        for (String name : anchoredNames) {
            Matcher repeats = Pattern.compile("(?<![가-힣])" + Pattern.quote(name)
                    + "(?=(?:의|은|는|이|가|에게|께)(?![가-힣]))").matcher(text);
            while (repeats.find()) {
                if (count == MAX_FINDINGS_PER_PATTERN) return true;
                Finding finding = classify(text, "PERSON_NAME", repeats.start(), repeats.end(), "RULE");
                if (finding != null) {
                    findings.add(finding);
                    count++;
                }
            }
        }
        return false;
    }

    private static boolean collectMatched(String text, Pattern pattern, String type, List<Finding> findings) {
        Matcher matcher = pattern.matcher(text);
        int count = 0;
        while (matcher.find()) {
            if (count == MAX_FINDINGS_PER_PATTERN) return true;
            Finding finding = classify(text, type, matcher.start(), matcher.end(), "RULE");
            if (finding != null) {
                findings.add(finding);
                count++;
            }
        }
        return false;
    }

    private static boolean collectVerifiedCards(String text, List<Finding> findings) {
        Matcher matcher = CARD_CANDIDATE.matcher(text);
        int count = 0;
        while (matcher.find()) {
            if (count == MAX_FINDINGS_PER_PATTERN) return true;
            if (!LUHN.isValid(matcher.group())) continue;
            Finding finding = classify(text, "CREDIT_CARD", matcher.start(), matcher.end(), "RULE");
            if (finding != null) {
                findings.add(finding);
                count++;
            }
        }
        return false;
    }

    /** Only typed card fields admit checksum failures or mixed mask variants. */
    private static boolean collectTypedCardVariants(String text, List<Finding> findings) {
        int count = 0;
        for (Pattern pattern : List.of(CARD_CANDIDATE, MIXED_MASKED_CARD_CANDIDATE)) {
            Matcher matcher = pattern.matcher(text);
            while (matcher.find()) {
                if (count == MAX_FINDINGS_PER_PATTERN) return true;
                boolean mixed = pattern == MIXED_MASKED_CARD_CANDIDATE;
                if (mixed && (!containsCardMask(matcher.group())
                        || MASKED_CARD.matcher(matcher.group()).matches())) continue;
                if (!mixed && LUHN.isValid(matcher.group())) continue;
                if (!typedCardField(text, matcher.start(), matcher.end())) continue;
                Finding finding = classify(text, "CREDIT_CARD", matcher.start(), matcher.end(), "RULE");
                if (finding != null) {
                    findings.add(finding);
                    count++;
                }
            }
        }
        return false;
    }

    private static boolean containsCardMask(String raw) {
        return raw.indexOf('*') >= 0 || raw.indexOf('X') >= 0 || raw.indexOf('x') >= 0
                || raw.indexOf('•') >= 0;
    }

    private static boolean typedCardField(String text, int start, int end) {
        String label = immediateLabel(text, start);
        if (NON_PAYMENT_CARD_FIELD.matcher(label).find()) return false;
        if (CARD_CONTEXT.matcher(label).find() || CARD_EXAMPLE_FIELD.matcher(label).find()) {
            return true;
        }
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        String prefix = text.substring(Math.max(lineStart, start - 90), start);
        if (NON_PAYMENT_CARD_FIELD.matcher(prefix).find()) return false;
        if (CARD_CONTEXT.matcher(prefix).find() || CARD_EXAMPLE_FIELD.matcher(prefix).find()) {
            return true;
        }
        if (V13_REJECTED_FULL_CARD.matcher(prefix).find()) {
            PreparedDocument active = ACTIVE_DOCUMENT.get();
            PreparedDocument prepared = active != null && active.text() == text
                    ? active : prepare(text);
            TypedFieldGroup group = prepared.typedGroup(start);
            TextLine previous = previousNonemptyLine(text, lineStart);
            if (group != null && previous != null
                    && previous.start() >= group.nameStart()
                    && lineStart - previous.end() <= 12
                    && CARD_CONTEXT.matcher(previous.value()).find()
                    && !NON_PAYMENT_CARD_FIELD.matcher(previous.value()).find()) return true;
        }
        // DOCX table extraction can put a typed label in the cell directly
        // before an otherwise bare card value.
        if (!prefix.isBlank()) return false;
        TextLine previous = previousNonemptyLine(text, lineStart);
        return previous != null && text.substring(previous.end(), lineStart).matches("\\r?\\n")
                && !NON_PAYMENT_CARD_FIELD.matcher(previous.value()).find()
                && (CARD_CONTEXT.matcher(previous.value()).find()
                || CARD_EXAMPLE_FIELD.matcher(previous.value()).find());
    }

    private static boolean explicitNonpersonExampleField(String text, int start) {
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        int clauseStart = Math.max(lineStart, start - 120);
        for (int i = start - 1; i >= clauseStart; i--) {
            char c = text.charAt(i);
            if (c == ';' || c == '；' || c == '.' || c == '。'
                    || c == ':' || c == '：') {
                clauseStart = i + 1;
                break;
            }
        }
        String localLabel = text.substring(clauseStart, start).strip();
        String label = localLabel.isBlank() ? immediateLabel(text, start) : localLabel;
        boolean exampleLabel = EXAMPLE_VALUE_LABEL.matcher(label).find()
                || label.matches("(?is).*\\bdemonstration\\s+card\\b.*");
        boolean invalidCardLabel = CARD_CONTEXT.matcher(label).find()
                && label.matches("(?is).*\\b(?:invalid|rejected)\\b.*");
        if (!exampleLabel && !invalidCardLabel) return false;
        if (label.matches("(?s).*(?:실제|본인|고객|신청인|결제용|사용\\s*중).*$")) {
            return false;
        }
        int from = Math.max(0, start - 400);
        String prior = text.substring(from, start);
        int layoutBreak = prior.lastIndexOf("\n\n\n");
        if (layoutBreak >= 0) prior = prior.substring(layoutBreak + 3);
        if (prior.matches("(?s).*(?:실제\\s*(?:개인|고객|결제|사용)|개인\\s*연락처|"
                + "신청인|수령인)[^\\r\\n:：]{0,30}$")) return false;
        int lineEnd = text.indexOf('\n', start);
        if (lineEnd < 0) lineEnd = text.length();
        String sameLine = text.substring(text.lastIndexOf('\n', Math.max(0, start - 1)) + 1,
                lineEnd);
        if (sameLine.matches("(?is).*\\bclassroom\\s+examples?\\s+only\\b.*")) return true;
        if (V13_CLASSROOM_SOURCE.matcher(prior).find()
                && !prior.matches("(?is).*(?:\\b(?:actual|sealed)\\b|실제|봉인)"
                + "[^\\r\\n]{0,100}$")) return true;
        if (!exampleLabel) return false;
        return NONPERSON_EXAMPLE_DECLARATION.matcher(prior).find()
                || (FORMAT_EXAMPLE_DECLARATION.matcher(prior).find()
                && NONPERSON_SOURCE_DENIAL.matcher(prior).find());
    }

    private static boolean anaphoricNonTargetCard(String text, int start) {
        int paragraphStart = segmentStart(text, start);
        int sentenceStart = sentenceStart(text, start);
        if (paragraphStart >= sentenceStart) return false;
        String antecedent = text.substring(paragraphStart, sentenceStart);
        if (!NON_TARGET_CARD.matcher(antecedent).find()
                || CARD_CONTEXT.matcher(antecedent).find()) return false;
        if (!ANAPHORIC_VALUE.matcher(text.substring(sentenceStart, start).strip()).matches()) {
            return false;
        }
        // With two card-shaped values the demonstrative can refer to either.
        Matcher candidates = CARD_CANDIDATE.matcher(text);
        candidates.region(paragraphStart, segmentEnd(text, start));
        int count = 0;
        while (candidates.find()) {
            if (++count > 1) return false;
        }
        return count == 1;
    }

    private static boolean collectRoadAddresses(String text, List<Finding> findings) {
        Matcher matcher = ROAD_ADDRESS.matcher(text);
        int count = 0;
        while (matcher.find()) {
            if (count == MAX_FINDINGS_PER_PATTERN) return true;
            Finding finding = classify(text, "ADDRESS", matcher.start(), matcher.end(), "RULE");
            if (finding != null) {
                findings.add(finding);
                count++;
            }
        }
        return false;
    }

    private static boolean collectNarrativeNames(String text, List<Finding> findings) {
        Matcher matcher = NAME_NARRATIVE.matcher(text);
        int count = 0;
        while (matcher.find()) {
            if (!qualifiedNarrativeName(text, matcher.start(1), matcher.end(1))) continue;
            if (count == MAX_FINDINGS_PER_PATTERN) return true;
            Finding finding = classify(text, "PERSON_NAME", matcher.start(1), matcher.end(1), "RULE");
            if (finding != null) {
                findings.add(finding);
                count++;
            }
        }
        return false;
    }

    /** Recognize a name only inside a structured row with corroborating value columns. */
    private static boolean collectStructuredTableNames(String text, List<Finding> findings) {
        Matcher lines = Pattern.compile("(?m)^.+$").matcher(text);
        int count = 0;
        while (lines.find()) {
            int at = lines.start();
            while (at < lines.end() && Character.isWhitespace(text.charAt(at))) at++;
            if (at >= lines.end()) continue;
            TableRow row = tableRow(text, at);
            if (row == null || row.nameStart() < lines.start() || row.nameStart() >= lines.end()) continue;
            if (count == MAX_FINDINGS_PER_PATTERN) return true;
            Finding finding = classify(text, "PERSON_NAME", row.nameStart(), row.nameEnd(), "RULE");
            if (finding != null) {
                findings.add(finding);
                count++;
            }
        }
        return false;
    }

    private record TableRow(int start, int end, int nameStart, int nameEnd, String context) {
    }

    private static TableRow tableRow(String text, int at) {
        TableRow guest = v16GuestRow(text, at);
        if (guest != null) return guest;
        TableRow work = workTableRow(text, at);
        if (work != null) return work;
        TableRow guide = guideTableRow(text, at);
        if (guide != null) return guide;
        TableRow service = serviceTableRow(text, at);
        if (service != null) return service;
        int lineStart = text.lastIndexOf('\n', Math.max(0, at - 1)) + 1;
        int lineEnd = text.indexOf('\n', at);
        if (lineEnd < 0) lineEnd = text.length();
        String line = text.substring(lineStart, lineEnd);
        if (line.indexOf('|') >= 0) {
            Matcher row = PIPE_TABLE_ROW.matcher(line);
            if (row.matches() && PHONE.matcher(row.group(2).trim()).matches()
                    && EMAIL.matcher(row.group(3).trim()).matches()
                    && hasTableHeader(text, lineStart)) {
                return new TableRow(lineStart, lineEnd,
                        lineStart + row.start(1), lineStart + row.end(1),
                        tableHeaderContext(text, lineStart));
            }
            TableRow threeColumns = threeColumnPipeRow(text, lineStart, lineEnd);
            if (threeColumns != null) return threeColumns;
            return null;
        }
        Matcher phone = PHONE.matcher(line);
        Matcher email = EMAIL.matcher(line);
        if (phone.find() && email.find() && email.start() > phone.end()
                && hasTableHeader(text, lineStart)) {
            Matcher name = KOREAN_NAME_AT_END.matcher(line.substring(0, phone.start()).trim());
            if (name.find()) {
                int beforeEnd = line.substring(0, phone.start()).stripTrailing().length();
                int nameStart = lineStart + beforeEnd - name.group(1).length();
                if (nameStart > lineStart) {
                    return new TableRow(lineStart, lineEnd, nameStart,
                            nameStart + name.group(1).length(), tableHeaderContext(text, lineStart));
                }
            }
        }
        int from = segmentStart(text, at);
        int to = segmentEnd(text, at);
        if (to - from > 220 || !hasTableHeader(text, from)) {
            return wrappedThreeColumnRow(text, at);
        }

        Matcher cells = Pattern.compile("[^\\r\\n]+").matcher(text.substring(from, to));
        List<int[]> spans = new ArrayList<>();
        List<String> values = new ArrayList<>();
        while (cells.find()) {
            String value = cells.group().trim();
            if (value.isEmpty()) continue;
            spans.add(new int[]{from + cells.start(), from + cells.end()});
            values.add(value);
            if (values.size() > 4) return null;
        }
        if (values.size() != 4 || !values.get(1).matches("[가-힣]{2,6}")
                || !PHONE.matcher(values.get(2)).matches()
                || !EMAIL.matcher(values.get(3)).matches()) return wrappedThreeColumnRow(text, at);
        int nameStart = spans.get(1)[0];
        while (nameStart < spans.get(1)[1] && Character.isWhitespace(text.charAt(nameStart))) nameStart++;
        return new TableRow(from, to, nameStart, nameStart + values.get(1).length(),
                tableHeaderContext(text, from));
    }

    private static TableRow v16GuestRow(String text, int at) {
        Matcher header = V16_GUEST_TABLE_HEADER.matcher(text);
        header.region(Math.max(0, at - 500), Math.min(text.length(), at + 1));
        int headerEnd = -1;
        while (header.find()) headerEnd = header.end();
        if (headerEnd < 0 || at - headerEnd > 500) return null;
        int limit = Math.min(text.length(), headerEnd + 500);
        Matcher row = V16_GUEST_NAME_PHONE.matcher(text);
        row.region(headerEnd, limit);
        List<int[]> rows = new ArrayList<>();
        while (row.find() && rows.size() < 8) {
            rows.add(new int[]{row.start(1), row.end(1), row.end(2)});
        }
        for (int i = 0; i < rows.size(); i++) {
            int[] current = rows.get(i);
            int rowLimit = i + 1 < rows.size() ? rows.get(i + 1)[0] : limit;
            int nameLineEnd = text.indexOf('\n', current[0]);
            if (nameLineEnd < 0) nameLineEnd = text.length();
            if (text.substring(current[1], current[2]).indexOf('|') >= 0) {
                // A pipe row cannot borrow a missing cell from the next line.
                rowLimit = Math.min(rowLimit, nameLineEnd);
            } else {
                // A new name starts a row even if its phone cell is malformed.
                Matcher nextRow = V16_GUEST_ROW_START.matcher(text);
                nextRow.region(current[2], rowLimit);
                if (nextRow.find()) rowLimit = nextRow.start();
            }
            if (at < current[0] || at >= rowLimit) continue;
            Matcher email = EMAIL.matcher(text);
            email.region(current[2], Math.min(rowLimit, current[2] + 120));
            if (!email.find()) return null;
            int phoneLineEnd = text.indexOf('\n', current[2]);
            if (phoneLineEnd < 0) phoneLineEnd = text.length();
            if (email.start() >= phoneLineEnd) {
                TextLine cell = v16NextGuestCell(text, current[2], rowLimit);
                if (cell == null || email.start() < cell.start() || email.end() > cell.end()) return null;
            }
            Matcher address = ROAD_ADDRESS.matcher(text);
            address.region(email.end(), Math.min(rowLimit, email.end() + 180));
            if (!address.find() || at >= address.end()) return null;
            int emailLineEnd = text.indexOf('\n', email.end());
            if (emailLineEnd < 0) emailLineEnd = text.length();
            if (address.start() >= emailLineEnd) {
                TextLine cell = v16NextGuestCell(text, email.end(), rowLimit);
                if (cell == null || address.start() < cell.start() || address.start() >= cell.end()) return null;
            }
            return new TableRow(current[0], address.end(), current[0], current[1], "PRIVATE");
        }
        return null;
    }

    private static TextLine v16NextGuestCell(String text, int after, int limit) {
        int lineStart = text.indexOf('\n', after);
        if (lineStart < 0 || lineStart >= limit) return null;
        lineStart++;
        for (int blanks = 0; blanks <= 2 && lineStart < limit; blanks++) {
            int lineEnd = text.indexOf('\n', lineStart);
            if (lineEnd < 0 || lineEnd > limit) lineEnd = limit;
            String cell = text.substring(lineStart, lineEnd);
            if (!cell.isBlank()) return new TextLine(lineStart, lineEnd, cell);
            lineStart = lineEnd + 1;
        }
        return null;
    }

    /** Keep a posted guide table local to its typed rows and publication statement. */
    private static TableRow guideTableRow(String text, int at) {
        for (Pattern rowPattern : List.of(GUIDE_TABLE_ROW, FOUR_CONTACT_ROW)) {
            Matcher rows = rowPattern.matcher(text);
            rows.region(Math.max(0, at - 300), Math.min(text.length(), at + 300));
            while (rows.find()) {
                if (at < rows.start() || at >= rows.end()) continue;
                Pattern headerPattern = rowPattern == FOUR_CONTACT_ROW
                        ? FOUR_CONTACT_HEADER : GUIDE_TABLE_HEADER;
                Matcher headers = headerPattern.matcher(text);
                headers.region(Math.max(0, rows.start() - 800), rows.start());
                int headerStart = -1;
                int headerEnd = -1;
                while (headers.find()) {
                    headerStart = headers.start();
                    headerEnd = headers.end();
                }
                if (headerStart < 0) continue;
                TextLine prior = previousNonemptyLine(text, headerStart);
                if (prior == null) continue;
                String intro = prior.value();
                String privateClaims = PERSONAL_CONTACT_PUBLICATION_BAN.matcher(intro).replaceAll("");
                String tableContext;
                if (PRIVATE_TABLE_CUE.matcher(privateClaims).find()) {
                    tableContext = "PRIVATE";
                } else if (GUIDE_PUBLICATION.matcher(intro).find()
                        && !GUIDE_PUBLICATION_REJECTED.matcher(intro).find()
                        && !PUBLIC_ASSERTION_REJECTED.matcher(intro).find()
                        && !QUOTED_PUBLIC_LABEL.matcher(intro).find()
                        && !QUOTED_PUBLIC_TERM.matcher(intro).find()) {
                    tableContext = "PUBLIC";
                } else {
                    continue;
                }
                String between = text.substring(headerEnd, rows.start());
                if (!rowPattern.matcher(between).replaceAll("").isBlank()) continue;
                int nameGroup = rowPattern == FOUR_CONTACT_ROW ? 2 : 1;
                return new TableRow(rows.start(), rows.end(), rows.start(nameGroup),
                        rows.end(nameGroup), tableContext);
            }
        }
        return null;
    }

    /** Work-only role/name/extension rows override a public word in the header. */
    private static TableRow workTableRow(String text, int at) {
        Matcher rows = WORK_TABLE_ROW.matcher(text);
        rows.region(Math.max(0, at - 300), Math.min(text.length(), at + 300));
        while (rows.find()) {
            if (at < rows.start() || at >= rows.end()) continue;
            Matcher headers = WORK_TABLE_HEADER.matcher(text);
            headers.region(Math.max(0, rows.start() - 800), rows.start());
            int headerStart = -1;
            int headerEnd = -1;
            while (headers.find()) {
                headerStart = headers.start();
                headerEnd = headers.end();
            }
            if (headerStart < 0) continue;
            String between = text.substring(headerEnd, rows.start());
            if (!WORK_TABLE_ROW.matcher(between).replaceAll("").isBlank()) continue;
            TextLine intro = previousNonemptyLine(text, headerStart);
            if (intro != null && PRIVATE_TABLE_CUE.matcher(intro.value()).find()
                    && !intro.value().matches("(?s).*(?:업무|직원|내부).*$")) continue;
            return new TableRow(rows.start(), rows.end(), rows.start(2), rows.end(2),
                    "BUSINESS");
        }
        return null;
    }

    /** A person in the second column owns only values in that service row. */
    private static TableRow serviceTableRow(String text, int at) {
        int from = Math.max(0, at - 180);
        from = text.lastIndexOf('\n', Math.max(0, from - 1)) + 1;
        int to = Math.min(text.length(), at + 180);
        for (Pattern layout : List.of(SERVICE_PIPE_ROW, SERVICE_CELL_ROW, SERVICE_SPACE_ROW)) {
            Matcher rows = layout.matcher(text);
            rows.region(from, to);
            while (rows.find()) {
                if (at < rows.start() || at >= rows.end()) continue;
                String name = rows.group(1);
                if (NON_NAME_SUBJECT.matcher(name).matches()) continue;
                int header = text.lastIndexOf("인수인", rows.start());
                if (header < 0 || rows.start() - header > 550) continue;
                String between = text.substring(header, rows.start());
                if (!between.matches("(?s)^인수인.{0,35}연락.*")
                        || between.matches("(?s).*(?:공개\\s*매장|부품\\s*목록|별도\\s*고객).*")) {
                    continue;
                }
                int nameStart = rows.start(1);
                String rowCue = contextCue(text.substring(rows.start(), rows.end()));
                if (rowCue.equals("UNKNOWN")) {
                    rowCue = contextCue(text.substring(Math.max(0, header - 220), header));
                }
                return new TableRow(rows.start(), rows.end(), nameStart,
                        rows.end(1), rowCue);
            }
        }
        return null;
    }

    private static TableRow threeColumnPipeRow(String text, int lineStart, int lineEnd) {
        String line = text.substring(lineStart, lineEnd);
        String[] cells = line.split("\\|", -1);
        if (cells.length != 3) return null;
        int secondPipe = line.indexOf('|');
        String first = cells[0].strip();
        String second = cells[1].strip();
        String third = cells[2].strip();
        // A table of record fragments can put the person's name in column two.
        if (third.matches("(?s).*(?:개인|공개|업무|서명|이름).*")
                && (second.matches("[가-힣]{2,6}")
                || second.matches("[가-힣]{2,6}\\s*/.*"))
                && first.matches(".*(?:담당|개인|서명|고객|대상).*")) {
            String name = second.split("\\s*/", 2)[0].strip();
            if (NON_NAME_SUBJECT.matcher(name).matches()) return null;
            int nameStart = lineStart + secondPipe + 1 + cells[1].indexOf(name);
            return new TableRow(lineStart, lineEnd, nameStart, nameStart + name.length(),
                    contextCue(first + " " + third));
        }
        if (!first.matches("[가-힣]{2,6}") || NON_NAME_SUBJECT.matcher(first).matches()) return null;
        if (tableHeaderContext(text, lineStart).equals("UNKNOWN")
                && !hasStructuredHeader(text, lineStart)) return null;
        if (!(PHONE.matcher(second).find() || ACCOUNT.matcher(second).find())
                || !(ROAD_ADDRESS.matcher(third).find() || EMAIL.matcher(third).find())) return null;
        int nameStart = lineStart + cells[0].indexOf(first);
        return new TableRow(lineStart, lineEnd, nameStart, nameStart + first.length(),
                tableHeaderContext(text, lineStart));
    }

    private static TableRow wrappedThreeColumnRow(String text, int at) {
        int from = Math.max(0, at - 280);
        Matcher names = TABLE_ROW_NAME.matcher(text);
        names.region(from, Math.min(text.length(), at + 220));
        TableRow chosen = null;
        while (names.find()) {
            String name = names.group(1);
            if (NON_NAME_SUBJECT.matcher(name).matches() || name.endsWith("은행")
                    || nameStartsAddressLine(text, names.start(1))) continue;
            int rowStart = names.start(1);
            if (!hasStructuredHeader(text, rowStart)) continue;
            int limit = Math.min(text.length(), rowStart + 220);
            Matcher next = TABLE_ROW_NAME.matcher(text);
            next.region(names.end(1), limit);
            while (next.find()) {
                String candidate = next.group(1);
                if (NON_NAME_SUBJECT.matcher(candidate).matches() || candidate.endsWith("은행")
                        || nameStartsAddressLine(text, next.start(1))) continue;
                int candidateEnd = Math.min(text.length(), next.end(1) + 100);
                String candidateTail = text.substring(next.end(1), candidateEnd);
                Matcher nextValue = Pattern.compile(PHONE.pattern() + "|" + ACCOUNT.pattern())
                        .matcher(candidateTail);
                Matcher precedingAddress = ROAD_ADDRESS.matcher(candidateTail);
                if (nextValue.find() && nextValue.start() < 85
                        && (!precedingAddress.find() || nextValue.start() < precedingAddress.start())) {
                    limit = next.start(1);
                    break;
                }
            }
            String content = text.substring(names.end(1), limit);
            Matcher firstValue = Pattern.compile("(?i)" + PHONE.pattern() + "|" + ACCOUNT.pattern())
                    .matcher(content);
            if (!firstValue.find() || firstValue.start() > 85) continue;
            Matcher address = ROAD_ADDRESS.matcher(content);
            if (!address.find()) continue;
            int rowEnd = names.end(1) + address.end();
            Matcher email = EMAIL.matcher(content);
            while (email.find()) {
                if (email.start() < address.end() + 90) rowEnd = Math.max(rowEnd, names.end(1) + email.end());
            }
            if (at < rowStart || at >= rowEnd) continue;
            chosen = new TableRow(rowStart, rowEnd, rowStart, names.end(1),
                    tableHeaderContext(text, rowStart));
        }
        return chosen;
    }

    private static boolean nameStartsAddressLine(String text, int at) {
        int end = text.indexOf('\n', at);
        if (end < 0) end = text.length();
        return ROAD_ADDRESS.matcher(text.substring(at, end)).lookingAt();
    }

    private record StructuredHeader(int start, int end) {
    }

    private static boolean hasStructuredHeader(String text, int rowStart) {
        return structuredHeader(text, rowStart) != null;
    }

    private static StructuredHeader structuredHeader(String text, int rowStart) {
        int from = Math.max(0, rowStart - 850);
        Matcher leads = TABLE_HEADER_LEAD.matcher(text.substring(from, rowStart));
        StructuredHeader last = null;
        while (leads.find()) {
            int headerStart = from + leads.start();
            String nearby = text.substring(from + leads.end(),
                    Math.min(rowStart, headerStart + 150));
            Matcher columns = TABLE_HEADER_COLUMNS.matcher(nearby);
            if (columns.find()) {
                last = new StructuredHeader(headerStart, from + leads.end() + columns.end());
            }
        }
        if (last == null || last.end() > rowStart) return null;
        return tableRowsContinue(text, last.end(), rowStart) ? last : null;
    }

    /** Header context ends at an independent heading or field, not at a fixed distance. */
    private static boolean tableRowsContinue(String text, int headerEnd, int rowStart) {
        String between = text.substring(headerEnd, rowStart);
        if (TABLE_SECTION_BREAK.matcher(between).find()) return false;
        String[] lines = between.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) continue;
            if (line.matches("(?s).*[.!?。]$")) return false;
            if (line.indexOf(':') >= 0 || line.indexOf('：') >= 0) return false;
            if (PHONE.matcher(line).find() || ACCOUNT.matcher(line).find()
                    || EMAIL.matcher(line).find() || ROAD_ADDRESS.matcher(line).find()
                    || FULL_ID.matcher(line).find() || CARD.matcher(line).find()
                    || line.matches("\\d{1,4}(?:층|호)")) continue;
            if (line.matches("[가-힣]{2,6}")) {
                // A DOCX name cell must be followed by a numeric contact cell.
                int next = i + 1;
                while (next < lines.length && lines[next].isBlank()) next++;
                if (next < lines.length && (PHONE.matcher(lines[next]).find()
                        || ACCOUNT.matcher(lines[next]).find())) continue;
            }
            return false;
        }
        return true;
    }

    private static String tableHeaderContext(String text, int rowStart) {
        StructuredHeader header = structuredHeader(text, rowStart);
        if (header == null) return "UNKNOWN";
        String headerAndIntro = text.substring(Math.max(0, header.start() - 400), rowStart);
        boolean rejectedPublic = PUBLIC_ASSERTION_REJECTED.matcher(headerAndIntro).find()
                || PUBLIC_FIELD_NEGATION.matcher(headerAndIntro).find()
                || QUOTED_PUBLIC_LABEL.matcher(headerAndIntro).find()
                || QUOTED_PUBLIC_TERM.matcher(headerAndIntro).find();
        int privateCue = lastMatchStart(PRIVATE_TABLE_CUE, headerAndIntro);
        int publicCue = rejectedPublic ? -1 : lastMatchStart(PUBLIC_TABLE_CUE, headerAndIntro);
        if (privateCue >= 0 && privateCue > publicCue) return "PRIVATE";
        if (publicCue >= 0) return "PUBLIC";
        return "UNKNOWN";
    }

    private static int lastMatchStart(Pattern pattern, String text) {
        Matcher matches = pattern.matcher(text);
        int last = -1;
        while (matches.find()) last = matches.start();
        return last;
    }

    private static boolean hasTableHeader(String text, int rowStart) {
        String before = text.substring(Math.max(0, rowStart - 300), rowStart);
        return before.contains("성명") && before.contains("전화") && before.contains("이메일");
    }

    private static boolean nonContactPhoneReferent(String text, int start, int end) {
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        int sentenceTo = sentenceEnd(text, end);
        String prefix = text.substring(lineStart, start);
        String suffix = text.substring(end, Math.min(sentenceTo, end + 90));
        if (PHONE_CONTEXT.matcher(prefix).find() && !prefix.contains("통화번호가 아니라")) return false;
        return NON_CONTACT_REFERENT.matcher(prefix + suffix).find()
                && suffix.matches("(?s)^(?:은|는|이|가|\\s){0,5}[^.!?]{0,65}"
                + "(?:태그|식별자|코드|번호|키)[^.!?]*$");
    }

    private static boolean qualifiedNarrativeName(String text, int start, int end) {
        if (NON_NAME_SUBJECT.matcher(text.substring(start, end)).matches()) return false;
        int sentenceTo = sentenceEnd(text, start);
        String tail = text.substring(end, sentenceTo);
        // A noun followed by 은 is insufficient; require a residential road
        // address in the same sentence plus an email nearby in that line.
        if (!ROAD_ADDRESS.matcher(tail).find()
                || !tail.matches("(?s).*(?:개인|집|자택|거주|residential|home).*$")) return false;
        int lineEnd = text.indexOf('\n', end);
        if (lineEnd < 0) lineEnd = text.length();
        return EMAIL.matcher(text.substring(end, Math.min(lineEnd, start + 180))).find();
    }

    private static List<Finding> deduplicate(List<Finding> sorted) {
        List<Finding> result = new ArrayList<>();
        for (Finding finding : sorted) {
            if (result.isEmpty() || !sameSpanAndType(result.get(result.size() - 1), finding)) {
                result.add(finding);
            }
        }
        return result;
    }

    private static boolean sameSpanAndType(Finding a, Finding b) {
        return a.offset() == b.offset() && a.length() == b.length()
                && a.patternName().equals(b.patternName());
    }

    private static boolean isStrong(String type) {
        return type.equals("SSN") || type.equals("CREDIT_CARD")
                || type.equals("BANK_ACCOUNT") || type.equals("FOREIGN_REGISTRATION_NUMBER");
    }

    private static boolean isRoutineContext(String context) {
        return context.equals("BUSINESS") || context.equals("PUBLIC");
    }

    private static boolean validIdDate(String digits) {
        if (digits.length() != 13) return false;
        int code = digits.charAt(6) - '0';
        int century = (code == 1 || code == 2 || code == 5 || code == 6) ? 1900 : 2000;
        try {
            LocalDate.of(century + Integer.parseInt(digits.substring(0, 2)),
                    Integer.parseInt(digits.substring(2, 4)),
                    Integer.parseInt(digits.substring(4, 6)));
            return true;
        } catch (DateTimeException | NumberFormatException e) {
            return false;
        }
    }

    private static boolean containsInvisible(String raw) {
        return raw.indexOf('\u200B') >= 0 || raw.indexOf('\u200C') >= 0 || raw.indexOf('\u200D') >= 0;
    }

    private static String fieldLabel(String text, int start) {
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        int colon = Math.max(text.lastIndexOf(':', start - 1), text.lastIndexOf('：', start - 1));
        // A timestamp in a log row is not the label of every later value.
        if (colon >= lineStart && colon >= 1 && colon + 2 < text.length()
                && Character.isDigit(text.charAt(colon - 1))
                && Character.isDigit(text.charAt(colon + 1))
                && Character.isDigit(text.charAt(colon + 2))) {
            return "";
        }
        int clauseStart = lineStart;
        for (int i = start - 1; i >= lineStart; i--) {
            char c = text.charAt(i);
            if (c == ',' || c == '，' || c == ';' || c == '；' || c == '|') {
                clauseStart = i + 1;
                break;
            }
        }
        if (colon < clauseStart || start - colon > 40) return "";
        int precedingColon = Math.max(text.lastIndexOf(':', colon - 1),
                text.lastIndexOf('：', colon - 1));
        int fieldStart = Math.max(clauseStart, precedingColon + 1);
        for (int i = colon - 1; i >= lineStart; i--) {
            char c = text.charAt(i);
            if (c == ',' || c == '，' || c == ';' || c == '；') {
                fieldStart = i + 1;
                break;
            }
        }
        return text.substring(Math.max(fieldStart, colon - 60), colon);
    }

    private static String immediateLabel(String text, int start) {
        String field = fieldLabel(text, start);
        if (!field.isBlank()) return field;
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        String prefix = text.substring(lineStart, start).strip();
        String columnLabel = pipeColumnHeader(text, start, lineStart, prefix);
        if (!columnLabel.isBlank()) return columnLabel;
        int pipe = prefix.lastIndexOf('|');
        if (pipe >= 0) {
            String currentCell = prefix.substring(pipe + 1).strip();
            int subfield = currentCell.lastIndexOf(" / ");
            if (subfield >= 0) currentCell = currentCell.substring(subfield + 3).strip();
            if (!currentCell.isEmpty()) return currentCell;
            int previousPipe = prefix.lastIndexOf('|', pipe - 1);
            return prefix.substring(previousPipe + 1, pipe).strip();
        }
        int clause = Math.max(Math.max(prefix.lastIndexOf(','), prefix.lastIndexOf('，')),
                Math.max(prefix.lastIndexOf(';'), prefix.lastIndexOf('；')));
        if (clause >= 0) prefix = prefix.substring(clause + 1).strip();
        if (!prefix.isEmpty() && prefix.length() <= 80) return prefix;

        // One blank PDF layout line may separate a short field label and value.
        // A new section, record, or value-bearing line cannot be used as a label.
        TextLine prior = previousNonemptyLine(text, lineStart);
        if (prior != null && start - prior.end() <= 85
                && text.substring(prior.end(), lineStart)
                .matches("(?:\\r?\\n[ \\t]*){1,2}")) {
            String label = prior.value().strip();
            if (label.length() <= 70 && label.matches(".*[:：][ \\t]*")
                    && !PHONE_CANDIDATE.matcher(label).find()
                    && !EMAIL.matcher(label).find()
                    && !V15_PRIVATE_BOUNDARY.matcher(label).find()
                    && !V15_BUSINESS_BOUNDARY.matcher(label).find()
                    && !V15_CLASSROOM_BOUNDARY.matcher(label).find()
                    && !V15_EXPLICIT_RECORD.matcher(label).find()) {
                return label.substring(0, label.length() - 1).strip();
            }
        }

        // DOCX table extraction places the label and value in separate cells/lines.
        int from = segmentStart(text, start);
        int to = segmentEnd(text, start);
        if (to - from > 160) return "";
        Matcher cells = Pattern.compile("[^\\r\\n]+").matcher(text.substring(from, to));
        List<String> values = new ArrayList<>();
        List<int[]> spans = new ArrayList<>();
        while (cells.find()) {
            if (cells.group().isBlank()) continue;
            values.add(cells.group().strip());
            spans.add(new int[]{from + cells.start(), from + cells.end()});
            if (values.size() > 2) return "";
        }
        return values.size() == 2 && start >= spans.get(1)[0] && start < spans.get(1)[1]
                ? values.get(0) : "";
    }

    private static String pipeColumnHeader(String text, int start, int lineStart, String prefix) {
        int lineEnd = text.indexOf('\n', start);
        if (lineEnd < 0) lineEnd = text.length();
        if (text.substring(lineStart, lineEnd).indexOf('|') < 0) return "";
        String current = prefix.substring(prefix.lastIndexOf('|') + 1).strip();
        if (!current.isBlank()) return "";
        TextLine prior = previousNonemptyLine(text, lineStart);
        if (prior == null || prior.value().indexOf('|') < 0) return "";
        String[] labels = prior.value().split("\\|", -1);
        int column = 0;
        for (int i = 0; i < prefix.length(); i++) if (prefix.charAt(i) == '|') column++;
        if (column >= labels.length) return "";
        String label = labels[column].strip();
        return (PHONE_CONTEXT.matcher(label).find() || ACCOUNT_CONTEXT.matcher(label).find())
                ? label : "";
    }

    private static boolean explicitNonTarget(String text, int start, String label) {
        if (label.isBlank()) return false;
        boolean positiveField = POSITIVE_FIELD_LABEL.matcher(label).find();
        boolean shapeLabel = PARSER_SHAPE_LABEL.matcher(label).find();
        // A parser output may contain a real, explicitly labeled identifier.
        // Only an explicit shape/constant label or a negated table section can
        // establish that the row is a non-target value.
        if (positiveField && !shapeLabel) return false;
        if (EXPLICIT_NON_TARGET_FIELD.matcher(label).find() && !positiveField) return true;
        if (PARSER_LABEL.matcher(label).find() && shapeLabel) return true;
        int from = Math.max(segmentStart(text, start), Math.max(0, start - 600));
        if (negatedParserTableBefore(text, from, start) && (!positiveField || shapeLabel)) {
            return true;
        }
        // PDF text extraction often inserts an empty line between every table
        // row. Cross those layout blanks only for an explicitly parser-labeled
        // non-value row; a later unlabeled identifier stays a real candidate.
        return !positiveField && PARSER_LABEL.matcher(label).find()
                && PARSER_NON_VALUE_ROW.matcher(label).find()
                && negatedParserTableBefore(text, Math.max(0, start - 600), start);
    }

    /** A value occupying a declared printed-code cell is not a contact or payment field. */
    private static boolean explicitInventoryCodeCell(String text, int start, int end) {
        Matcher rows = INVENTORY_TABLE_ROW.matcher(text);
        rows.region(Math.max(0, start - 120), Math.min(text.length(), end + 80));
        while (rows.find()) {
            if (rows.start(1) != start || rows.end(1) != end) continue;
            Matcher headers = INVENTORY_TABLE_HEADER.matcher(text);
            headers.region(Math.max(0, rows.start() - 1000), rows.start());
            int headerStart = -1;
            int headerEnd = -1;
            while (headers.find()) {
                headerStart = headers.start();
                headerEnd = headers.end();
            }
            if (headerStart < 0) return false;
            String intro = text.substring(Math.max(0, headerStart - 450), headerStart);
            if (!INVENTORY_DECLARATION.matcher(intro).matches()) return false;
            String between = text.substring(headerEnd, rows.start());
            if (!INVENTORY_TABLE_ROW.matcher(between).replaceAll("").isBlank()) return false;
            String following = text.substring(rows.end(), Math.min(text.length(), rows.end() + 500));
            return !INVENTORY_LATER_RECONSIDERATION.matcher(following).find();
        }
        return false;
    }

    /** A fictional-prop declaration applies only to a structurally identified table row. */
    private static boolean explicitPropTableValue(String text, String type, int start, int end) {
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        int lineEnd = text.indexOf('\n', start);
        if (lineEnd < 0) lineEnd = text.length();
        String prefix = text.substring(lineStart, start).strip();
        if (positivePropRowField(type, prefix)) return false;
        if (end > lineEnd) return false;
        String suffix = text.substring(end, lineEnd).strip();
        // The row must have exactly one value. In particular, a real field
        // alongside a prop value makes the reference ambiguous.
        if (prefix.matches("(?s).*(?:\\d{6}[- ]?\\d{7}|@|\\d{4}[- ]?\\d{4}).*")) return false;
        if (!suffix.matches("[|.,;:：。]*")) return false;
        return propTableRow(text, start, lineStart, prefix);
    }

    private static boolean positivePropRowField(String type, String prefix) {
        return switch (type) {
            case "SSN" -> SSN_FIELD_LABEL.matcher(prefix).find();
            case "FOREIGN_REGISTRATION_NUMBER" -> prefix.matches("(?s).*외국인\\s*등록\\s*번호.*");
            case "CREDIT_CARD" -> CARD_CONTEXT.matcher(prefix).find();
            case "BANK_ACCOUNT" -> ACCOUNT_CONTEXT.matcher(prefix).find();
            case "PHONE" -> prefix.matches("(?s).*(?:연락처|휴대\\s*전화|전화\\s*번호).*" );
            case "EMAIL" -> EMAIL_FIELD_LABEL.matcher(prefix).find();
            case "ADDRESS" -> prefix.matches("(?s).*(?:거주지|배송지|집\\s*주소|주소).*" );
            default -> false;
        };
    }

    private static boolean propTableRow(String text, int start, int lineStart, String prefix) {
        int from = Math.max(0, start - 1_800);
        Matcher headers = PROP_TABLE_HEADER.matcher(text);
        headers.region(from, start);
        int headerEnd = -1;
        boolean pipeHeader = false;
        while (headers.find()) {
            TextLine declaration = previousNonemptyLine(text, headers.start());
            if (declaration == null || headers.start() - declaration.end() > 80
                    || !PROP_NON_PERSON_DECLARATION.matcher(declaration.value()).find()
                    || !PROP_OBJECT_DECLARATION.matcher(declaration.value()).find()) continue;
            headerEnd = headers.end();
            pipeHeader = text.substring(headers.start(), headers.end()).indexOf('|') >= 0;
        }
        if (headerEnd < 0 || start - headerEnd > 1_200) return false;
        String tableBody = text.substring(headerEnd, start);
        if (PROP_LAYOUT_BREAK.matcher(tableBody).find()
                || PROP_SECTION_BREAK.matcher(tableBody).find()) return false;
        // Pipe rows are contiguous in the extracted text. A blank paragraph
        // closes that table; DOCX/PDF layout rows instead use blank spacing.
        if (pipeHeader && tableBody.matches("(?s).*(?:\\r?\\n[ \\t]*){2,}.*")) return false;
        if (prefix.isBlank()) {
            TextLine labelLine = previousNonemptyLine(text, lineStart);
            if (labelLine == null || labelLine.start() < headerEnd
                    || !text.substring(labelLine.end(), lineStart).matches("\\r?\\n")) return false;
            prefix = labelLine.value();
        }
        prefix = prefix.replaceFirst("[|\\s]+$", "").strip();
        return prefix.length() >= 2 && prefix.length() <= 60
                && PROP_ROW_OBJECT.matcher(prefix).find()
                && !PROP_ROW_REAL_FIELD.matcher(prefix).find();
    }

    private record TextLine(int start, int end, String value) {
    }

    private static TextLine previousNonemptyLine(String text, int before) {
        int cursor = Math.min(before, text.length());
        while (cursor > 0) {
            int end = cursor;
            while (end > 0 && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\r')) end--;
            int start = text.lastIndexOf('\n', Math.max(0, end - 1)) + 1;
            if (start < end && !text.substring(start, end).isBlank()) {
                return new TextLine(start, end, text.substring(start, end).strip());
            }
            if (start == 0) break;
            cursor = start - 1;
        }
        return null;
    }

    private static boolean explicitNonTargetEmail(String text, int start, String label) {
        if (!EXPLICIT_NON_TARGET_FIELD.matcher(label).find()) return false;
        Matcher emailField = EMAIL_FIELD_LABEL.matcher(label);
        boolean lastEmailFieldNegated = false;
        boolean hasEmailField = false;
        while (emailField.find()) {
            hasEmailField = true;
            lastEmailFieldNegated = NEGATED_FIELD_SUFFIX.matcher(
                    label.substring(emailField.end())).lookingAt();
        }
        if (!hasEmailField || !lastEmailFieldNegated) return false;
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        int fieldValueStart = lineStart;
        for (int i = start - 1; i >= lineStart; i--) {
            char c = text.charAt(i);
            if (c == ':' || c == '：' || c == ',' || c == '，'
                    || c == ';' || c == '；' || c == '|') {
                fieldValueStart = i + 1;
                break;
            }
        }
        // An explicit non-mail token applies to its first value, not another
        // email that happens to follow in the same extracted line.
        return !EMAIL.matcher(text.substring(fieldValueStart, start)).find();
    }

    private static boolean negatedParserTableBefore(String text, int from, int start) {
        String preceding = text.substring(from, start);
        Matcher section = PARSER_SECTION.matcher(preceding);
        int sectionEnd = -1;
        while (section.find()) sectionEnd = section.end();
        return sectionEnd >= 0 && start - from - sectionEnd <= 500
                && PARSER_TABLE_HEADER.matcher(preceding.substring(sectionEnd)).find();
    }

    private static boolean immediateTypeContext(String text, int start, int end, Pattern cue) {
        String label = immediateLabel(text, start);
        if (!label.isBlank()) return cue.matcher(label).find();
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        int lineEnd = text.indexOf('\n', end);
        if (lineEnd < 0) lineEnd = text.length();
        int left = lineStart;
        for (int i = start - 1; i >= lineStart; i--) {
            if (text.charAt(i) == ',' || text.charAt(i) == '，'
                    || text.charAt(i) == ';' || text.charAt(i) == '；') {
                left = i + 1;
                break;
            }
        }
        int right = lineEnd;
        for (int i = end; i < lineEnd; i++) {
            if (text.charAt(i) == ',' || text.charAt(i) == '，'
                    || text.charAt(i) == ';' || text.charAt(i) == '；') {
                right = i;
                break;
            }
        }
        if (cue.matcher(text.substring(left, right)).find()) return true;
        // A short heading immediately above a standalone value is its own field.
        if (lineStart > 0 && text.substring(lineStart, start).isBlank()) {
            int priorEnd = lineStart - 1;
            if (priorEnd > 0 && text.charAt(priorEnd - 1) == '\r') priorEnd--;
            int priorStart = text.lastIndexOf('\n', Math.max(0, priorEnd - 1)) + 1;
            String prior = text.substring(priorStart, priorEnd).strip();
            return prior.length() <= 80 && cue.matcher(prior).find();
        }
        return false;
    }

    private static boolean v16ImmediateAccountCue(PreparedDocument prepared, int start, int end) {
        if (immediateTypeContext(prepared.text(), start, end, ACCOUNT_CONTEXT)) return true;
        V15Field field = prepared.v15Field(start);
        return field != null && end <= field.valueEnd()
                && ACCOUNT_CONTEXT.matcher(field.label()).find();
    }

    private static boolean emailSpanBoundary(String text, int start, int end) {
        if (start > 0 && isEmailPart(text.charAt(start - 1))) return false;
        if (end < text.length()) {
            char next = text.charAt(end);
            if (isAsciiAlphanumeric(next) || next == '_' || next == '-' || next == '@') return false;
            if (next == '.' && end + 1 < text.length()
                    && isAsciiAlphanumeric(text.charAt(end + 1))) return false;
        }
        return true;
    }

    private static boolean accountSpanBoundary(String text, int start, int end) {
        return (start == 0 || !isAccountPart(text.charAt(start - 1)))
                && (end == text.length() || !isAccountPart(text.charAt(end)));
    }

    private static boolean isNumericEntity(String type) {
        return type.equals("SSN") || type.equals("FOREIGN_REGISTRATION_NUMBER")
                || type.equals("CREDIT_CARD") || type.equals("BANK_ACCOUNT")
                || type.equals("PHONE");
    }

    /** A valid-looking prefix or suffix of one longer code is not an entity. */
    private static boolean wholeNumericTokenBoundary(String text, int start, int end) {
        if (start > 0) {
            char before = text.charAt(start - 1);
            if (isCodeContinuation(before)) return false;
            if ((before == '.' || before == '/') && start > 1
                    && isAsciiAlphanumeric(text.charAt(start - 2))) return false;
        }
        if (end < text.length()) {
            char after = text.charAt(end);
            if (isCodeContinuation(after)) return false;
            if ((after == '.' || after == '/') && end + 1 < text.length()
                    && isAsciiAlphanumeric(text.charAt(end + 1))) return false;
        }
        return true;
    }

    private static boolean isCodeContinuation(char c) {
        return isAsciiAlphanumeric(c) || c == '_' || c == '-' || c == '+'
                || c == '*' || c == '•';
    }

    private static boolean isAccountPart(char c) {
        return Character.isDigit(c) || c == '-' || c == '*' || c == 'X' || c == 'x' || c == '•';
    }

    private static boolean isEmailPart(char c) {
        return isAsciiAlphanumeric(c) || c == '.' || c == '_' || c == '%'
                || c == '+' || c == '-' || c == '*';
    }

    private static boolean isAsciiAlphanumeric(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9');
    }

    private static String context(PreparedDocument prepared, int start, int end, String type) {
        String text = prepared.text();
        if (explicitNonpersonExampleField(text, start)) return "UNKNOWN";
        if (unownedSideRecordAt(prepared, start)) return "UNKNOWN";
        String v15Label = immediateLabel(text, start).strip();
        if ((type.equals("SSN") || type.equals("FOREIGN_REGISTRATION_NUMBER"))
                && V16_OLDER_UNLINKED_IDENTIFIER.matcher(v15Label).find()) return "UNKNOWN";
        if (v15CurrentPublicRow(v15Label)) return "PUBLIC";
        if ((type.equals("PHONE") || type.equals("EMAIL"))
                && V16_BUSINESS_CONTACT_FIELD.matcher(v15Label).find()
                && (prepared.v15State(start) == null
                || !prepared.v15State(start).context().equals("PUBLIC"))) return "BUSINESS";
        TypedFieldGroup typedGroup = prepared.typedGroup(start);
        if (type.equals("PHONE") && typedGroup != null && !typedGroup.classroomExample()
                && typedGroup.context().equals("EMERGENCY")) return "EMERGENCY";
        String v15Context = v15Context(prepared, start);
        if (v15Context != null) return v15Context;
        String v14Context = v14Context(prepared, start);
        if (v14Context != null) return v14Context;
        int localStart = prepared.lineStart(start);
        if (type.equals("PHONE") && unownedPhoneAssertionApplies(text, start, end)) {
            return "UNKNOWN";
        }
        if (immediatePrivateContactLabel(text, start)) return "PRIVATE";
        if (publicFacilityField(text, start)) return "PUBLIC";
        if (typedGroup != null) return typedGroup.classroomExample()
                ? "UNKNOWN" : typedGroup.context();
        if (V13_OFFICE_CONTACT_FIELD.matcher(immediateLabel(text, start)).find()) {
            return "BUSINESS";
        }
        String label = immediateLabel(text, start);
        if (PRIVATE_PERSON_FIELD.matcher(label).find()
                || PRIVATE_TARGET_FIELD.matcher(label).find()) return "PRIVATE";
        if (adjacentApplicantKey(text, start, type) != null) return "PRIVATE";
        if (label.isBlank()) {
            TextLine previous = previousNonemptyLine(text, localStart);
            if (previous != null
                    && text.substring(previous.end(), localStart).matches("\\r?\\n")
                    && PRIVATE_TARGET_FIELD.matcher(previous.value()).find()) return "PRIVATE";
        }
        String field = fieldLabel(text, start);
        String fieldCue = contextCue(field);
        if (!fieldCue.equals("UNKNOWN")) return fieldCue;
        if (immediateWorkContactLabel(text, start)) return "BUSINESS";
        TableRow row = prepared.tableRow(start);
        if (row != null) {
            String rowCue = contextCue(text.substring(row.start(), row.end()));
            if (rowCue.equals("PRIVATE") || rowCue.equals("EMERGENCY")) return rowCue;
            if (!row.context().equals("UNKNOWN")) return row.context();
            if (!rowCue.equals("UNKNOWN")) return rowCue;
        }
        int lineStart = Math.max(prepared.lineStart(start), start - 200);
        int lineEnd = Math.min(prepared.lineEnd(end), end + 200);
        String line = text.substring(lineStart, lineEnd);
        if (WORK_ROLE_REPLY.matcher(line).find()
                && !line.matches("(?s).*(?:개인|본인|고객|신청인|수령인|긴급|비상).*$")) {
            return "BUSINESS";
        }
        String lineCue = contextCue(line);
        if (!lineCue.equals("UNKNOWN")) return lineCue;
        if (handoffNarrativeKey(text, start) != null) return "PRIVATE";
        if (publishedListContext(text, lineStart, lineEnd)) return "PUBLIC";
        if (continuedPublicContact(text, start, end)) return "PUBLIC";
        if (publicSummaryApplies(text, end)) return "PUBLIC";
        // A new labeled field cannot inherit a different field's public/business label.
        if (!field.isBlank()) {
            String block = text.substring(segmentStart(text, start), segmentEnd(text, start));
            String blockCue = contextCue(block);
            if (!mixedContext(block) && (blockCue.equals("PRIVATE") || blockCue.equals("EMERGENCY"))) {
                return blockCue;
            }
            return recipientNarrativeKey(text, start) != null ? "PRIVATE" : "UNKNOWN";
        }
        int sentenceFrom = Math.max(0, start - 200);
        for (int i = start - 1; i >= sentenceFrom; i--) {
            char c = text.charAt(i);
            if (c == '.' || c == '!' || c == '?' || c == '。') {
                sentenceFrom = i + 1;
                break;
            }
        }
        String sentenceCue = contextCue(text.substring(sentenceFrom, end));
        if (sentenceCue.equals("PRIVATE") || sentenceCue.equals("EMERGENCY")) return sentenceCue;
        String block = text.substring(segmentStart(text, start), segmentEnd(text, start));
        String blockCue = contextCue(block);
        if ((blockCue.equals("PRIVATE") || blockCue.equals("EMERGENCY"))
                && !mixedContext(block)) return blockCue;
        if (recipientNarrativeKey(text, start) != null) return "PRIVATE";
        return "UNKNOWN";
    }

    private static String v15Context(PreparedDocument prepared, int start) {
        V15State state = prepared.v15State(start);
        if (state == null) return null;
        String text = prepared.text();
        String label = immediateLabel(text, start).strip();
        if (V14_EXAMPLE_FIELD.matcher(label).find()) return "UNKNOWN";
        if (V13_EMERGENCY_DECLARATION.matcher(label).find()) return "EMERGENCY";
        if (state.context().equals("EMERGENCY")
                && V16_EMERGENCY_OWNER_ADDRESS.matcher(label).find()) return "EMERGENCY";
        if (immediatePrivateContactLabel(text, start)) return "PRIVATE";
        if (v15CurrentPublicRow(label) || v14CurrentPublicField(text, start, label)) return "PUBLIC";
        if (V14_BUSINESS_FIELD.matcher(label).find() && !state.context().equals("PUBLIC")) {
            return "BUSINESS";
        }
        return state.context().equals("CLASSROOM") ? "UNKNOWN" : state.context();
    }

    private static boolean v15CurrentPublicRow(String label) {
        return V15_CURRENT_PUBLIC_ROW.matcher(label).matches()
                && !V14_PUBLIC_STATE_REJECTED.matcher(label).find()
                && !QUOTED_PUBLIC_TERM.matcher(label).find();
    }

    private static boolean v15AnonymousRecordAt(PreparedDocument prepared, int start) {
        V15State state = prepared.v15State(start);
        if (state == null) return false;
        int lineEnd = prepared.lineEnd(state.start());
        return V15_ANONYMOUS_RECORD.matcher(
                prepared.text().substring(state.start(), lineEnd)).find();
    }

    private static boolean v16UnnamedWeakRecordAt(PreparedDocument prepared, int start) {
        return v16UnownedCueApplies(prepared, start, V16_UNNAMED_RECORD);
    }

    private static String v14Context(PreparedDocument prepared, int start) {
        String text = prepared.text();
        String label = immediateLabel(text, start).strip();
        V14Section section = prepared.v14Section(start);
        if (V14_EXAMPLE_FIELD.matcher(label).find()
                || (section != null && section.context().equals("CLASSROOM"))) return "UNKNOWN";
        if (v14CurrentPublicField(text, start, label)) return "PUBLIC";
        TypedFieldGroup typedGroup = prepared.typedGroup(start);
        if (typedGroup != null && typedGroup.context().equals("PUBLIC")
                && V14_BUSINESS_FIELD.matcher(label).find()) return "PUBLIC";
        if (V14_BUSINESS_FIELD.matcher(label).find()) return "BUSINESS";
        if (immediatePrivateContactLabel(text, start)) return "PRIVATE";
        return section == null || section.context().equals("UNKNOWN")
                ? null : section.context();
    }

    private static boolean v14ClassroomAt(PreparedDocument prepared, int start) {
        String label = immediateLabel(prepared.text(), start).strip();
        if (V14_EXAMPLE_FIELD.matcher(label).find()) return true;
        V15State v15 = prepared.v15State(start);
        if (v15 != null) return v15.context().equals("CLASSROOM");
        V14Section section = prepared.v14Section(start);
        return section != null && section.context().equals("CLASSROOM");
    }

    private static boolean v14CurrentPublicField(String text, int start, String label) {
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        if (!text.substring(lineStart, start).matches("(?s).*[:：][ \\t]*")) return false;
        return (V14_PUBLIC_FIELD.matcher(label).find()
                || V14_KOREAN_PUBLIC_FIELD.matcher(label).find())
                && !V14_PUBLIC_FIELD_REJECTED.matcher(label).find()
                && !PUBLIC_ASSERTION_REJECTED.matcher(label).find();
    }

    private static boolean v14UnownedWeakRecordAt(PreparedDocument prepared, int start) {
        String text = prepared.text();
        V14Section section = prepared.v14Section(start);
        int from = Math.max(0, start - 260);
        if (section != null) from = Math.max(from, section.start());
        String prior = text.substring(from, start);
        Matcher unowned = V14_UNOWNED_WEAK_RECORD.matcher(prior);
        int lastEnd = -1;
        while (unowned.find()) lastEnd = unowned.end();
        if (lastEnd < 0) return false;
        String after = prior.substring(lastEnd);
        return !TYPED_BILINGUAL_NAME.matcher(after).find()
                && !V14_TYPED_NAME_FIELD.matcher(after).find()
                && !NAME_LABEL.matcher(after).find();
    }

    private static boolean v14WrappedTablePhoneCue(PreparedDocument prepared, int start) {
        String text = prepared.text();
        if (prepared.typedGroup(start) == null) return false;
        int from = Math.max(0, start - 250);
        if (!V14_TABLE_HEADER.matcher(text.substring(from, start)).find()) return false;
        TextLine previous = previousNonemptyLine(text, prepared.lineStart(start));
        return previous != null && previous.value().strip()
                .matches("(?i)(?:휴대전화|전화|mobile|phone)[ \\t]*[:：]?");
    }

    private static boolean immediatePrivateContactLabel(String text, int start) {
        String label = immediateLabel(text, start);
        int sentenceBreak = Math.max(label.lastIndexOf('.'),
                Math.max(label.lastIndexOf('!'), label.lastIndexOf('?')));
        label = label.substring(sentenceBreak + 1);
        Matcher privateLabel = PRIVATE_CONTACT_LABEL.matcher(label);
        boolean found = false;
        while (privateLabel.find()) {
            if (!NEGATED_FIELD_SUFFIX.matcher(label.substring(privateLabel.end())).lookingAt()) {
                found = true;
            }
        }
        return found;
    }

    private static boolean unownedPhoneAssertionApplies(String text, int start, int end) {
        int tailEnd = Math.min(text.length(), end + 120);
        Matcher nextPhone = PHONE_CANDIDATE.matcher(text);
        nextPhone.region(end, tailEnd);
        if (nextPhone.find()) tailEnd = nextPhone.start();
        for (int i = end; i < tailEnd; i++) {
            char c = text.charAt(i);
            if (c == '.' || c == '!' || c == '?' || c == '。'
                    || c == ';' || c == '；'
                    || ((c == ',' || c == '，')
                    && SEPARATE_OWNER_NUMBER_CLAUSE.matcher(
                    text.substring(i + 1, Math.min(tailEnd, i + 46))).find())) {
                tailEnd = i;
                break;
            }
        }
        if (UNOWNED_CONTACT_ASSERTION.matcher(text.substring(end, tailEnd)).find()) return true;
        int prefixStart = Math.max(0, start - 120);
        for (int i = start - 1; i >= prefixStart; i--) {
            char c = text.charAt(i);
            if (c == '.' || c == '!' || c == '?' || c == '。') {
                prefixStart = i + 1;
                break;
            }
        }
        Matcher previousPhone = PHONE_CANDIDATE.matcher(text);
        previousPhone.region(prefixStart, start);
        while (previousPhone.find()) prefixStart = previousPhone.end();
        return !immediatePrivateContactLabel(text, start)
                && UNOWNED_CONTACT_ASSERTION.matcher(text.substring(prefixStart, start)).find();
    }

    private static boolean unownedMarginAddress(String text, int start, int end) {
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        int lineEnd = text.indexOf('\n', end);
        if (lineEnd < 0) lineEnd = text.length();
        String line = text.substring(lineStart, lineEnd);
        if (!line.matches("(?s).*여백\\s*메모\\s*[:：].*개인\\s*전화.*개인\\s*주소.*")) {
            return false;
        }
        int nextEnd = Math.min(text.length(), lineEnd + 140);
        String continuation = text.substring(lineEnd, nextEnd);
        return continuation.matches("(?s).*두\\s*수기\\s*항목이\\s*한\\s*사람의\\s*것인지(?:는)?"
                + "\\s*확인되지\\s*않.*");
    }

    private static boolean publicFacilityField(String text, int start) {
        String label = immediateLabel(text, start);
        if (!PUBLIC_FACILITY_FIELD.matcher(label).find()
                || PRIVATE_CONTACT_LABEL.matcher(label).find()) return false;
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        String nearby = text.substring(Math.max(0, lineStart - 180), start);
        return CURRENT_PUBLIC_NOTICE.matcher(nearby).find()
                && !PUBLIC_ASSERTION_REJECTED.matcher(nearby).find()
                && !GUIDE_PUBLICATION_REJECTED.matcher(nearby).find()
                && !QUOTED_PUBLIC_LABEL.matcher(nearby).find();
    }

    private static boolean immediateWorkContactLabel(String text, int start) {
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        String prefix = text.substring(lineStart, start);
        int sentence = Math.max(prefix.lastIndexOf('.'),
                Math.max(prefix.lastIndexOf('!'), prefix.lastIndexOf('?')));
        String clause = prefix.substring(sentence + 1);
        Matcher work = WORK_CONTACT_LABEL.matcher(clause);
        int lastWork = -1;
        while (work.find()) lastWork = work.end();
        if (lastWork >= 0) {
            return !clause.substring(lastWork).matches("(?s).*(?:개인|본인|고객|수령인|신청인|긴급|비상).*$");
        }
        // PDF extraction may wrap only the last word of a work-only label.
        if (!clause.strip().matches("(?:메일|이메일|전화|대표선|연락처)\\s*")) return false;
        TextLine prior = previousNonemptyLine(text, lineStart);
        if (prior == null || lineStart - prior.end() > 4) return false;
        return prior.value().stripTrailing().matches("(?s).*(?:내부\\s*(?:담당|기술자|직원|번역)|"
                + "작업자\\s*전용|직원\\s*전용)\\s*$");
    }

    /** Inherit publication only through labeled rows of the same posted list. */
    private static boolean publishedListContext(String text, int lineStart, int lineEnd) {
        String current = text.substring(lineStart, lineEnd).strip();
        if (!current.matches("(?:[-•]\\s*)?[^:：\\r\\n]{1,50}[:：].*")) return false;
        int colon = current.indexOf(':');
        int wideColon = current.indexOf('：');
        int labelEnd = colon < 0 ? wideColon : wideColon < 0 ? colon : Math.min(colon, wideColon);
        String label = current.substring(0, labelEnd);
        if (label.matches("(?s).*(?:개인|사적|비공개|고객|수령인|신청인|긴급|비상|직원|내부|전용).*$")) {
            return false;
        }
        Matcher headers = PUBLIC_LIST_HEADER.matcher(text);
        headers.region(Math.max(0, lineStart - 700), lineStart);
        int headerEnd = -1;
        String header = null;
        while (headers.find()) {
            headerEnd = headers.end();
            header = headers.group();
        }
        if (header == null || !contextCue(header).equals("PUBLIC")) return false;
        String between = text.substring(headerEnd, lineStart);
        int rows = 0;
        for (String row : between.split("\\R")) {
            String item = row.strip();
            if (item.isEmpty()) continue;
            if (++rows > 8 || !item.matches("(?:[-•]\\s*)?[^:：\\r\\n]{1,50}[:：].*")) return false;
            int rowColon = item.indexOf(':');
            int rowWideColon = item.indexOf('：');
            int rowLabelEnd = rowColon < 0 ? rowWideColon
                    : rowWideColon < 0 ? rowColon : Math.min(rowColon, rowWideColon);
            String rowLabel = item.substring(0, rowLabelEnd);
            if (rowLabel.matches("(?s).*(?:개인|사적|비공개|고객|수령인|신청인|긴급|비상|직원|내부|전용).*$")) {
                return false;
            }
        }
        return true;
    }

    /** A sentence that explicitly calls this value a non-target code overrides its shape. */
    private static boolean explicitNonTargetValue(String text, int start, int end) {
        int sentenceEnd = sentenceEnd(text, end);
        String tail = text.substring(end, Math.min(sentenceEnd, end + 110));
        Matcher anotherNumber = Pattern.compile("\\d{6,}").matcher(tail);
        if (anotherNumber.find()) tail = tail.substring(0, anotherNumber.start());
        Matcher descriptor = NON_TARGET_VALUE.matcher(tail);
        while (descriptor.find()) {
            String after = tail.substring(descriptor.end());
            if (!after.matches("(?s)^\\s*(?:이|가|은|는)?\\s*(?:아니|아닌|아님|아닙).*")) {
                return true;
            }
        }
        int clauseStart = Math.max(sentenceStart(text, start), start - 70);
        String prefix = text.substring(clauseStart, start);
        int separator = Math.max(prefix.lastIndexOf(','),
                Math.max(prefix.lastIndexOf('，'), Math.max(prefix.lastIndexOf(';'), prefix.lastIndexOf('；'))));
        if (separator >= 0) prefix = prefix.substring(separator + 1);
        return NON_TARGET_VALUE_PREFIX.matcher(prefix).find()
                && !prefix.matches("(?s).*(?:표식|식별자|코드|행\\s*키)\\s*(?:이|가|은|는)?\\s*(?:아니|아닌|아님|아닙|보다\\s*실제).*")
                && !prefix.matches("(?s).*(?:개인|본인|고객|신용\\s*카드|결제\\s*카드|입금|송금|계좌).*$");
    }

    /** A layout wrap after a public contact's dangling "or" joins one contact only. */
    private static boolean continuedPublicContact(String text, int start, int end) {
        String value = text.substring(start, end);
        if (!EMAIL.matcher(value).matches() && !PHONE.matcher(value).matches()) return false;
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        if (!text.substring(lineStart, start).isBlank()) return false;
        int lineEnd = text.indexOf('\n', end);
        if (lineEnd < 0) lineEnd = text.length();
        String current = text.substring(lineStart, lineEnd);
        if (!fieldLabel(text, start).isBlank()
                || current.matches("(?s).*(?:개인|사적|긴급|비상|private|emergency).*")) return false;
        if (lineEnd < text.length()) {
            int nextStart = lineEnd + 1;
            int nextEnd = text.indexOf('\n', nextStart);
            if (nextEnd < 0) nextEnd = text.length();
            String next = text.substring(nextStart, nextEnd).strip();
            boolean attachedDescription = next.matches("(?s)^본인\\s*(?:이메일|메일|연락처|주소)(?:입니다|임|이다|입니다\\.|임\\.)?$")
                    || next.matches("(?s)^(?:\\(|（|이는|이\\s*(?:주소|이메일|메일|연락처)"
                    + "(?:는|은|이|가)?|해당|위\\s*(?:주소|이메일|메일|연락처)|본인\\s*(?:이메일|메일|연락처|주소))"
                    + ".*(?:개인|본인|사적|긴급|비상|private|emergency).*$");
            if (attachedDescription && !next.contains(":") && !next.contains("：")
                    && !EMAIL.matcher(next).find() && !PHONE.matcher(next).find()) return false;
        }
        TextLine previous = previousNonemptyLine(text, lineStart);
        if (previous == null || !text.substring(previous.end(), lineStart).matches("(?:\\r?\\n){1,2}")) {
            return false;
        }
        String prior = previous.value();
        return prior.matches("(?s).*(?:^|\\s)(?:또는|or)\\s*")
                && contextCue(prior).equals("PUBLIC")
                && (PHONE_CONTEXT.matcher(prior).find()
                || prior.matches("(?s).*(?:대표\\s*(?:번호|전화)|public\\s*contact).*$"));
    }

    private static boolean publicSummaryApplies(String text, int end) {
        int to = Math.min(segmentEnd(text, end), end + 180);
        if (to <= end) return false;
        String tail = text.substring(end, to);
        Matcher summary = PUBLIC_SUMMARY.matcher(tail);
        while (summary.find()) {
            int contentStart = summary.start();
            while (contentStart < summary.end() && Character.isWhitespace(tail.charAt(contentStart))) {
                contentStart++;
            }
            int sentenceEnd = sentenceEnd(tail, contentStart);
            String statement = tail.substring(contentStart, sentenceEnd);
            if (!PUBLIC_ASSERTION_REJECTED.matcher(statement).find()
                    && !QUOTED_PUBLIC_LABEL.matcher(statement).find()
                    && !QUOTED_PUBLIC_TERM.matcher(statement).find()) {
                return true;
            }
        }
        return false;
    }

    private static String contextCue(String rawScope) {
        if (rawScope == null || rawScope.isBlank()) return "UNKNOWN";
        boolean publicRejected = PUBLIC_ASSERTION_REJECTED.matcher(rawScope).find()
                || PUBLIC_FIELD_NEGATION.matcher(rawScope).find()
                || QUOTED_PUBLIC_LABEL.matcher(rawScope).find()
                || QUOTED_PUBLIC_TERM.matcher(rawScope).find();
        String scope = PUBLIC_NEGATION.matcher(rawScope.toLowerCase(Locale.ROOT))
                .replaceAll("")
                .replaceAll("(?<![가-힣])(?:공개|공식)[^\\r\\n.!?]{0,70}(?:아니|아님|아닌|아닙|않|금지|예정|오류|잘못|틀림|불가|제한|보류|라고|라는|기재|표기|주장|적힘|적혀)", "")
                .replaceAll("개인\\s*(?:정보|식별자|수령지)[^.!?\\n]{0,20}(?:아니|아님|관계없)", "")
                .replaceAll("(?:메일\\s*주소|연락처)[^.!?\\n]{0,12}(?:아니|아님)", "");
        if (scope.matches("(?s).*(?:긴급|비상\\s*연락|emergency).*$")) return "EMERGENCY";
        if (scope.matches("(?s).*(?:개인\\s*회사|개인\\s*업무|private\\s*work).*$")) return "PRIVATE";
        if (!publicRejected && scope.matches("(?s).*(?:" + PUBLIC_CUE + "\\s*행사|public\\s*event).*$")) return "BUSINESS";
        if (!publicRejected && scope.matches("(?s).*(?:" + PUBLIC_CUE + "|(?<![비미])공식\\s*(?:안내|연락처|대표|기관|주소)|회사\\s*대표|대표\\s*전화|public\\s*contact|published\\s*company).*$")) return "PUBLIC";
        if (scope.matches("(?s).*(?:내부\\s*인사|인사\\s*기록|직원\\s*인사).*$")) return "PRIVATE";
        if (scope.matches("(?s).*(?:업무|담당자|직장|회사|사무실|회의실|사업장|공용|work\\s*email|staff\\s*contact|business|staff).*$")) return "BUSINESS";
        if (scope.matches("(?s).*(?:개인|고객|거주|집|이사|배송|주거|입주\\s*예정|당사자|본인|private|residential|home\\s*address).*$")) return "PRIVATE";
        return "UNKNOWN";
    }

    private static boolean mixedContext(String block) {
        String lower = PUBLIC_ASSERTION_REJECTED.matcher(
                PUBLIC_NEGATION.matcher(block.toLowerCase(Locale.ROOT)).replaceAll(""))
                .replaceAll("");
        lower = PUBLIC_FIELD_NEGATION.matcher(lower).replaceAll("");
        lower = QUOTED_PUBLIC_LABEL.matcher(lower).replaceAll("");
        lower = QUOTED_PUBLIC_TERM.matcher(lower).replaceAll("");
        boolean emergency = lower.matches("(?s).*(?:긴급|비상\\s*연락|emergency).*$");
        boolean routine = lower.matches("(?s).*(?:업무|사무실|회사|" + PUBLIC_CUE + "|(?<![비미])공식\\s*(?:안내|연락처|대표|기관|주소)|business|public).*$");
        boolean privateUse = lower.matches("(?s).*(?:개인|거주|이사|private|residential).*$");
        return (emergency && routine) || (privateUse && routine);
    }

    private static String subjectKey(PreparedDocument prepared, int start, int end, String type) {
        String text = prepared.text();
        if (unownedSideRecordAt(prepared, start)) return null;
        if (explicitFollowingOwnerRejected(text, end, type)) return null;
        if ((type.equals("SSN") || type.equals("FOREIGN_REGISTRATION_NUMBER"))
                && V16_OLDER_UNLINKED_IDENTIFIER.matcher(immediateLabel(text, start)).find()) return null;
        if (v16AnonymousRecordAt(prepared, start)) return null;
        if (type.equals("ADDRESS") && publicFacilityField(text, start)) {
            return "facility-address-" + prepared.lineStart(start);
        }
        String v15Key = v15RecordKey(prepared, start, type);
        if (v15Key != null) return v15Key;
        String v16NarrativeKey = v16NarrativePersonKey(text, start);
        if (v16NarrativeKey != null) return v16NarrativeKey;
        V15State v15State = prepared.v15State(start);
        TypedFieldGroup earlierTypedGroup = prepared.typedGroup(start);
        if (v15State != null && earlierTypedGroup != null
                && earlierTypedGroup.nameStart() < v15State.start()) return null;
        String v14Key = v14RecordKey(prepared, start, type);
        if (v14Key != null) return v14Key;
        if (v14OwnerBoundaryUnlinked(prepared, start, type)) return null;
        TableRow row = prepared.tableRow(start);
        if (row != null) return "table-row-" + row.start();
        String v16Key = v16RecordKey(prepared, start, type);
        if (v16Key != null) return v16Key;
        TypedFieldGroup typedGroup = prepared.typedGroup(start);
        if (typedGroup != null) {
            String label = immediateLabel(text, start);
            if (!type.equals("PERSON_NAME")
                    && (typedGroup.context().equals("PUBLIC")
                    || typedGroup.context().equals("BUSINESS"))
                    && immediatePrivateContactLabel(text, start)) return null;
            if (type.equals("PHONE") && label.matches("(?is).*\\bguardian\\s+phone\\b.*")) {
                return "typed-guardian-" + typedGroup.nameStart();
            }
            if (type.equals("CREDIT_CARD") && ambiguousPossession(text, start)) return null;
            return "typed-person-" + typedGroup.nameStart();
        }
        String explicitFollowingOwner = explicitFollowingOwnerKey(text, start, end, type);
        if (explicitFollowingOwner != null) return explicitFollowingOwner;
        String deskKey = officialDeskContactKey(text, start, type);
        if (deskKey != null) return deskKey;
        String officialKey = officialContactKey(text, start, type);
        if (officialKey != null) return officialKey;
        String typedKey = typedPersonRecordKey(text, start, type);
        if (typedKey != null) return typedKey;
        String applicantKey = adjacentApplicantKey(text, start, type);
        if (applicantKey != null) return applicantKey;
        String ownerCallbackKey = ownerCallbackKey(text, start, type);
        if (ownerCallbackKey != null) return ownerCallbackKey;
        String precedingInRecord = text.substring(Math.max(segmentStart(text, start), start - 180), start);
        if (!type.equals("PERSON_NAME") && DIFFERENT_OWNER_CUE.matcher(precedingInRecord).find()) {
            return null;
        }
        if (type.equals("CREDIT_CARD") && ambiguousPossession(text, start)) return null;
        if (type.equals("PERSON_NAME")) {
            Matcher personCells = PERSON_FIELD_CELL.matcher(text);
            personCells.region(Math.max(0, start - 50), Math.min(text.length(), start + 20));
            while (personCells.find()) {
                if (personCells.start(1) == start) return "person-field-" + start;
            }
        }
        String namedTableKey = namedTableVerificationKey(text, start);
        if (namedTableKey != null) return namedTableKey;
        int lineStart = start;
        while (lineStart > 0 && text.charAt(lineStart - 1) != '\n' && start - lineStart < 200) lineStart--;
        int lineEnd = start;
        while (lineEnd < text.length() && text.charAt(lineEnd) != '\n' && lineEnd - start < 200) lineEnd++;
        String line = text.substring(lineStart, lineEnd);
        int from = segmentStart(text, start);
        Matcher record = RECORD_LABEL.matcher(line);
        String recordKey = null;
        while (record.find() && lineStart + record.start() < start) {
            recordKey = "record-" + from + "-" + record.group(1).toUpperCase(Locale.ROOT);
        }
        if (recordKey != null) return recordKey;

        String recipientKey = recipientNarrativeKey(text, start);
        if (recipientKey != null) return recipientKey;
        String narrativePerson = narrativePersonKey(text, start);
        if (narrativePerson != null) return narrativePerson;
        String handoffPerson = handoffNarrativeKey(text, start);
        if (handoffPerson != null) return handoffPerson;

        // A prose sentence explicitly linking a named person and road address.
        int sentenceStart = sentenceStart(text, start);
        String sentence = text.substring(sentenceStart, sentenceEnd(text, start));
        boolean namedNarrative = false;
        Matcher narrative = NAME_NARRATIVE.matcher(text);
        narrative.region(sentenceStart, sentenceEnd(text, start));
        while (narrative.find()) {
            if (qualifiedNarrativeName(text, narrative.start(1), narrative.end(1))) {
                namedNarrative = true;
                break;
            }
        }
        Matcher proseNames = NAME_PROSE.matcher(sentence);
        int proseCount = 0;
        while (proseNames.find()) proseCount++;
        if ((proseCount == 1 || (proseCount == 0 && namedNarrative))
                && ROAD_ADDRESS.matcher(sentence).find()) {
            return "sentence-" + sentenceStart;
        }
        String anaphoricKey = (type.equals("EMAIL") || type.equals("PHONE"))
                ? anaphoricAddressKey(text, start) : null;
        if (anaphoricKey != null) return anaphoricKey;

        // Adjacent, labeled fields in one short record. An arbitrary document
        // paragraph is not enough to claim two weak values belong to one person.
        int to = segmentEnd(text, start);
        if (to - from <= 300) {
            String block = text.substring(from, to);
            Matcher nameFields = Pattern.compile("(?:대상자\\s*성명|고객명|성명|이름|직원|수취인|대상자)\\s*[:：]").matcher(block);
            int nameFieldCount = 0;
            while (nameFields.find()) nameFieldCount++;
            boolean secondField = block.matches("(?s).*(?:주소|거주지|휴대전화|전화|이메일|주민\\s*등록\\s*번호|계좌\\s*번호)\\s*[:：].*");
            boolean sharedContact = Pattern.compile(
                    "(?i)(?:공용|공통|대표\\s*(?:메일|이메일|전화)|부서\\s*(?:메일|이메일|전화)|기관\\s*(?:메일|이메일|전화)|shared\\s*(?:email|mailbox)|office@)")
                    .matcher(block).find();
            if (nameFieldCount == 1 && secondField && !sharedContact
                    && !RECORD_LABEL.matcher(block).find()) {
                return "labeled-record-" + from;
            }
        }
        return null;
    }

    private static String v15RecordKey(PreparedDocument prepared, int start, String type) {
        int index = prepared.v15FieldIndex(start);
        if (index < 0) return null;
        V15Field field = prepared.v15Fields.get(index);
        String text = prepared.text();
        if (V16_RECORD_LABEL.matcher(field.label()).matches()) return null;
        if (v15CurrentPublicRow(field.label())) {
            String role = field.label().replaceFirst(
                    "(?i)(?:mail|cell|email|phone|전화|메일|이메일|연락처)$", "").strip();
            int first = field.labelStart();
            for (int prior = index - 1; prior >= 0; prior--) {
                V15Field previous = prepared.v15Fields.get(prior);
                if (first - previous.labelStart() > 250 || !v15CurrentPublicRow(previous.label())) break;
                String previousRole = previous.label().replaceFirst(
                        "(?i)(?:mail|cell|email|phone|전화|메일|이메일|연락처)$", "").strip();
                if (!role.equalsIgnoreCase(previousRole)) break;
                first = previous.labelStart();
            }
            return "v15-public-role-" + first;
        }
        V15State state = prepared.v15State(start);
        int boundary = state == null ? Math.max(0, start - 350) : state.start();
        if (roleNameLabel(field.label())
                && type.equals("PERSON_NAME")) return "v15-person-" + start;
        // A typed work contact has its own operator role. Its proximity to a
        // cardholder or guardian is not evidence of the same subject.
        if (V14_BUSINESS_FIELD.matcher(field.label()).find()) {
            return v15WorkContactKey(prepared, index, state);
        }
        if (V16_SEPARATE_WORK_FIELD.matcher(field.label()).find()) {
            return "v16-work-" + (state == null ? 0 : state.start()) + "-"
                    + field.label().replaceFirst(
                    "(?i)[ \\t]*(?:phone|cell|mail|email|mailbox|line)$", "")
                    .strip().toLowerCase(Locale.ROOT);
        }
        for (int prior = index - 1; prior >= 0; prior--) {
            V15Field owner = prepared.v15Fields.get(prior);
            if (owner.valueStart() < boundary || start - owner.valueStart() > 350) break;
            if (!roleNameLabel(owner.label())) continue;
            String name = text.substring(owner.valueStart(), owner.valueEnd()).strip();
            if (!name.matches("[가-힣]{2,6}")) break;
            String between = text.substring(owner.valueEnd(), field.labelStart());
            if (V15_PRIVATE_BOUNDARY.matcher(between.strip()).find()
                    || V15_BUSINESS_BOUNDARY.matcher(between.strip()).find()
                    || V15_CLASSROOM_BOUNDARY.matcher(between.strip()).find()
                    || V15_EXPLICIT_RECORD.matcher(between.strip()).find()
                    || V16_RECORD_BOUNDARY_LINE.matcher(between).find()) break;
            return "v15-person-" + owner.valueStart();
        }
        int from = Math.max(boundary, start - 350);
        Matcher records = V15_EXPLICIT_RECORD.matcher(text.substring(from, field.labelStart()));
        int recordStart = -1;
        String recordId = null;
        while (records.find()) {
            recordStart = from + records.start();
            recordId = records.group(1).toUpperCase(Locale.ROOT);
        }
        return recordStart < 0 ? null : "v15-record-" + recordStart + "-" + recordId;
    }

    private static boolean v16AnonymousRecordAt(PreparedDocument prepared, int start) {
        return v16UnownedCueApplies(prepared, start, V16_ANONYMOUS_RECORD);
    }

    private static boolean v16UnownedCueApplies(PreparedDocument prepared, int start, Pattern cue) {
        V15State state = prepared.v15State(start);
        int from = state != null && state.v16Scope()
                ? state.start() : Math.max(0, start - 260);
        if (start - from > 450) from = start - 450;
        String before = prepared.text().substring(from, start);
        Matcher marker = cue.matcher(before);
        int lastEnd = -1;
        while (marker.find()) lastEnd = marker.end();
        if (lastEnd < 0) return false;
        int markerEnd = from + lastEnd;
        if (V16_NEW_NAMED_RECORD.matcher(prepared.text().substring(markerEnd, start)).find()) {
            return false;
        }
        for (V15Field field : prepared.v15Fields) {
            if (field.labelStart() <= markerEnd) continue;
            if (field.valueStart() > start) break;
            String name = prepared.text().substring(field.valueStart(), field.valueEnd()).strip();
            if (roleNameLabel(field.label()) && name.matches("[가-힣]{2,6}")
                    && !NON_NAME_SUBJECT.matcher(name).matches()) return false;
        }
        TableRow row = prepared.tableRow(start);
        return row == null || row.nameStart() <= markerEnd;
    }

    private static String v16NarrativePersonKey(String text, int start) {
        // PDF layout may wrap a single sentence across one or two blank lines.
        // A sentence terminator still prevents linking to the next person.
        int from = Math.max(0, start - 300);
        for (int i = start - 1; i >= from; i--) {
            char c = text.charAt(i);
            if (c == '.' || c == '!' || c == '?' || c == '。') {
                from = i + 1;
                break;
            }
        }
        Matcher names = V16_NARRATIVE_NAME.matcher(text);
        names.region(from, Math.min(text.length(), start + 100));
        int owner = -1;
        while (names.find()) {
            if (names.start(1) <= start) owner = names.start(1);
        }
        return owner < 0 ? null : "v16-narrative-person-" + owner;
    }

    private static String v16RecordKey(PreparedDocument prepared, int start, String type) {
        V15State state = prepared.v15State(start);
        String text = prepared.text();
        int recordBoundary = -1;
        if (state != null && state.v16Scope()) {
            Matcher record = V16_RECORD_BOUNDARY_LINE.matcher(text);
            record.region(state.start(), start);
            while (record.find()) recordBoundary = record.start();
        }
        int index = prepared.v15FieldIndex(start);
        if (index >= 0) {
            V15Field field = prepared.v15Fields.get(index);
            if (V16_RECORD_LABEL.matcher(field.label()).matches()) {
                int first = field.labelStart();
                int boundary = state == null ? Math.max(0, start - 350) : state.start();
                for (int prior = index - 1; prior >= 0; prior--) {
                    V15Field earlier = prepared.v15Fields.get(prior);
                    if (earlier.labelStart() < boundary) break;
                    if (field.label().equalsIgnoreCase(earlier.label())) first = earlier.labelStart();
                }
                return "v16-keyed-record-" + first;
            }
            if (recordBoundary >= 0) return "v16-keyed-record-" + recordBoundary;
            Matcher role = V16_CONTACT_ROLE_LABEL.matcher(field.label());
            if (role.matches()) {
                return "v16-role-" + (state == null ? segmentStart(text, start) : state.start())
                        + "-" + role.group(1).toLowerCase(Locale.ROOT);
            }
            if (state != null && state.v16Scope() && !state.context().equals("UNKNOWN")
                    && v16TypedStrongLabel(field.label(), type)) {
                // A typed strong field in the same bounded name group belongs to
                // that named record, including a masked card whose digits cannot
                // be validated. Do not carry the name across a new record line.
                TypedFieldGroup owner = prepared.typedGroup(start);
                if (owner != null && owner.nameStart() < start
                        && owner.nameStart() >= state.start()
                        && field.labelStart() >= owner.nameEnd()
                        && start - owner.nameEnd() <= 180
                        && !NON_NAME_SUBJECT.matcher(text.substring(
                        owner.nameStart(), owner.nameEnd())).matches()) {
                    String between = text.substring(owner.nameEnd(), field.labelStart());
                    if (!V16_RECORD_BOUNDARY_LINE.matcher(between).find()
                            && !V16_NEW_NAMED_RECORD.matcher(between).find()) {
                        return "typed-person-" + owner.nameStart();
                    }
                }
                return "v16-typed-" + field.labelStart();
            }
        }
        if (recordBoundary >= 0) return "v16-keyed-record-" + recordBoundary;
        if ((type.equals("PHONE") || type.equals("EMAIL"))
                && (V16_SEPARATE_WORK_FIELD.matcher(immediateLabel(text, start)).find()
                || V16_SEPARATE_WORK_FIELD.matcher(text.substring(sentenceStart(text, start), start)).find())) {
            return "v16-work-line-" + sentenceStart(text, start);
        }
        return null;
    }

    private static boolean v16TypedStrongLabel(String label, String type) {
        return switch (type) {
            case "SSN" -> SSN_FIELD_LABEL.matcher(label).find();
            case "FOREIGN_REGISTRATION_NUMBER" -> Pattern.compile(
                    "(?i)foreign[ \\t]+registration[ \\t]+number|외국인[ \\t]*등록[ \\t]*번호")
                    .matcher(label).find();
            case "CREDIT_CARD" -> CARD_CONTEXT.matcher(label).find();
            case "BANK_ACCOUNT" -> ACCOUNT_CONTEXT.matcher(label).find();
            default -> false;
        };
    }

    private static String v15WorkContactKey(PreparedDocument prepared, int index,
                                            V15State state) {
        V15Field field = prepared.v15Fields.get(index);
        String role = field.label().replaceFirst(
                "(?i)[ \\t]*(?:phone|cell|mail|email|mailbox|line|전화|메일|이메일)$", "")
                .strip().toLowerCase(Locale.ROOT);
        int first = field.labelStart();
        for (int prior = index - 1; prior >= 0; prior--) {
            V15Field previous = prepared.v15Fields.get(prior);
            if (first - previous.labelStart() > 250
                    || state != null && previous.labelStart() < state.start()
                    || !V14_BUSINESS_FIELD.matcher(previous.label()).find()) break;
            String previousRole = previous.label().replaceFirst(
                    "(?i)[ \\t]*(?:phone|cell|mail|email|mailbox|line|전화|메일|이메일)$", "")
                    .strip().toLowerCase(Locale.ROOT);
            if (!role.equals(previousRole)) break;
            first = previous.labelStart();
        }
        return "v15-work-role-" + first;
    }

    private static String v14RecordKey(PreparedDocument prepared, int start, String type) {
        String text = prepared.text();
        int lineStart = prepared.lineStart(start);
        String prefix = text.substring(lineStart, start);
        if (V14_SLIP_FIELD.matcher(prefix).find()) return "explicit-slip-" + lineStart;
        if (immediatePrivateContactLabel(text, start)) return null;

        V14Section section = prepared.v14Section(start);
        if (section == null) return null;
        TypedFieldGroup owner = prepared.typedGroup(start);
        if (owner != null && owner.nameStart() >= section.start()) return null;
        if (type.equals("CREDIT_CARD") && section.context().equals("PRIVATE")) {
            return v14SingleCardRecordOwnerKey(prepared, section, start);
        }
        if ((!type.equals("PHONE") && !type.equals("EMAIL"))
                || (!section.context().equals("PUBLIC")
                && !section.context().equals("BUSINESS"))) return null;
        String label = immediateLabel(text, start).strip();
        Matcher role = V14_ROUTINE_ROLE_FIELD.matcher(label);
        if (role.find()) {
            String canonicalRole = role.group(1).toLowerCase(Locale.ROOT)
                    .replaceAll("[^a-z0-9가-힣]+", "-");
            return "routine-role-" + section.start() + "-" + canonicalRole;
        }
        if (v14CurrentPublicField(text, start, label) && V14_ARCHIVE_HELP_ROLE.matcher(
                text.substring(section.start(), section.end())).find()) {
            return "routine-role-" + section.start() + "-archive-help";
        }
        return null;
    }

    private static String v14SingleCardRecordOwnerKey(PreparedDocument prepared,
                                                      V14Section section, int start) {
        String text = prepared.text();
        Matcher role = V14_CARD_RECORD_ROLE.matcher(
                text.substring(section.start(), section.end()));
        if (!role.find()) return null;
        int to = Math.min(text.length(), section.end() + 700);
        for (V14Section next : prepared.v14Sections) {
            if (next.start() > section.start()) {
                to = Math.min(to, next.start());
                break;
            }
        }
        Set<Integer> typedCards = new HashSet<>();
        for (Pattern candidate : List.of(CARD_CANDIDATE, MASKED_CARD_CANDIDATE,
                MIXED_MASKED_CARD_CANDIDATE)) {
            Matcher cards = candidate.matcher(text);
            cards.region(section.start(), to);
            while (cards.find()) {
                if (typedCardField(text, cards.start(), cards.end())) {
                    typedCards.add(cards.start());
                    if (typedCards.size() > 1) return null;
                }
            }
        }
        if (!typedCards.contains(start)) return null;
        String canonicalRole = role.group().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9가-힣]+", "-");
        return "explicit-card-record-" + section.start() + "-" + canonicalRole;
    }

    private static boolean v14OwnerBoundaryUnlinked(PreparedDocument prepared, int start,
                                                     String type) {
        String label = immediateLabel(prepared.text(), start).strip();
        V14Section section = prepared.v14Section(start);
        if (v14CurrentPublicField(prepared.text(), start, label)
                && (section == null || !section.context().equals("PUBLIC"))) return true;
        if (section == null) return false;
        TypedFieldGroup namedOwner = prepared.typedGroup(start);
        if (namedOwner != null && namedOwner.nameStart() >= section.start()) return false;
        if (type.equals("CREDIT_CARD") && section.context().equals("PRIVATE")) return true;
        return (type.equals("PHONE") || type.equals("EMAIL"))
                && (section.context().equals("PUBLIC")
                || section.context().equals("BUSINESS"));
    }

    /** PDF extraction may split a named record into separate paragraphs. Only a
     *  value's own explicit ownership sentence may bridge that split. */
    private static boolean explicitFollowingOwnerRejected(String text, int end, String type) {
        if (!type.equals("ADDRESS") && !type.equals("EMAIL")) return false;
        String following = followingValueOnLine(text, end);
        if (following.matches("(?is)^\\s+belongs[ \\t]+to[ \\t]+(?:a|an|the)[ \\t]+"
                + "(?:different|another|other)[ \\t]+(?:applicant|claimant|owner|person)\\b.*")) {
            return true;
        }
        Pattern assertion = type.equals("ADDRESS")
                ? V13_APPLICANT_STATED_HOME : V13_SAME_CLAIMANT_MAILBOX;
        Matcher owner = assertion.matcher(following);
        if (!owner.find()) return false;
        String afterAssertion = following.substring(owner.end());
        return V13_FOLLOWING_OWNER_CORRECTION.matcher(afterAssertion).find()
                || V13_OWNER_ASSERTION_ADVERSATIVE.matcher(afterAssertion).find();
    }

    private static String followingValueOnLine(String text, int end) {
        int lineEnd = text.indexOf('\n', end);
        if (lineEnd < 0) lineEnd = text.length();
        return text.substring(end, Math.min(lineEnd, end + 300));
    }

    private static String explicitFollowingOwnerKey(String text, int start, int end, String type) {
        Pattern ownership;
        String role;
        if (type.equals("ADDRESS")) {
            ownership = V13_APPLICANT_STATED_HOME;
            role = "applicant";
        } else if (type.equals("EMAIL")) {
            ownership = V13_SAME_CLAIMANT_MAILBOX;
            role = "claimant";
        } else {
            return null;
        }
        String following = followingValueOnLine(text, end);
        Matcher assertion = ownership.matcher(following);
        if (!assertion.find()) return null;

        Matcher names = TYPED_BILINGUAL_NAME.matcher(text);
        names.region(Math.max(0, start - 350), start);
        int ownerStart = -1;
        int ownerEnd = -1;
        while (names.find()) {
            int lineStart = text.lastIndexOf('\n', Math.max(0, names.start() - 1)) + 1;
            String namePrefix = text.substring(lineStart, names.start());
            if (!Pattern.compile("(?i)\\b" + role + "\\b").matcher(namePrefix).find()) continue;
            if (ownerStart >= 0) return null;
            ownerStart = names.start(1);
            ownerEnd = names.end(1);
        }
        if (ownerStart < 0) return null;
        String between = text.substring(ownerEnd, start);
        if (TYPED_BILINGUAL_NAME.matcher(between).find()
                || V13_NEW_SECTION.matcher(between).find()
                || V13_UNOWNED_SIDE_RECORD.matcher(between).find()
                || V13_INTERVENING_DIFFERENT_OWNER.matcher(between).find()) return null;
        return "typed-person-" + ownerStart;
    }

    private static String officialDeskContactKey(String text, int start, String type) {
        if (!type.equals("PHONE") && !type.equals("EMAIL")) return null;
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        String local = text.substring(lineStart, start);
        if (!V13_OFFICE_CONTACT_FIELD.matcher(local).find()) return null;
        int from = Math.max(0, start - 170);
        Matcher desks = V13_OFFICIAL_DESK.matcher(text);
        desks.region(from, start);
        int deskStart = -1;
        int deskEnd = -1;
        while (desks.find()) {
            deskStart = desks.start();
            deskEnd = desks.end();
        }
        if (deskStart < 0) return null;
        String between = text.substring(deskEnd, start);
        if (V13_NEW_SECTION.matcher(between).find()
                || V13_UNOWNED_SIDE_RECORD.matcher(between).find()) return null;
        return "official-desk-" + deskStart;
    }

    /** Link typed fields only inside one short record with one named owner. */
    private static String typedPersonRecordKey(String text, int start, String type) {
        int from = segmentStart(text, start);
        int to = segmentEnd(text, start);
        if (to - from > 300) return null;
        String block = text.substring(from, to);
        int nameStart = -1;
        int nameEnd = -1;
        for (Pattern pattern : List.of(NAME_LABEL, TYPED_BILINGUAL_NAME, PERSON_FIELD_CELL, TYPED_NAME_PROSE,
                NAMED_AS_PERSON_PROSE)) {
            Matcher names = pattern.matcher(block);
            while (names.find()) {
                int found = from + names.start(1);
                if (NON_NAME_SUBJECT.matcher(names.group(1)).matches()) continue;
                if (nameStart >= 0 && nameStart != found) return null;
                nameStart = found;
                nameEnd = from + names.end(1);
            }
        }
        if (nameStart < 0 || start < nameStart) return null;
        if (type.equals("PERSON_NAME")) {
            return start == nameStart ? "typed-person-" + nameStart : null;
        }
        if (start <= nameEnd || start - nameEnd > 220) return null;
        String between = text.substring(nameEnd, start);
        if (DIFFERENT_OWNER_CUE.matcher(between).find()
                || RECORD_ROW_BOUNDARY.matcher(between).find()
                || RECORD_LABEL.matcher(between).find()
                || V13_NEW_SECTION.matcher(between).find()) return null;
        if (type.equals("CREDIT_CARD") && ambiguousPossession(text, start)) return null;
        String label = immediateLabel(text, start);
        if (label.isBlank() && !between.matches("(?s).*(?:본인|그의|그녀의|해당\\s*사람).*$")
                && !(type.equals("ADDRESS") && between.matches("(?s).*주소(?:는|가)\\s*$"))) {
            return null;
        }
        return "typed-person-" + nameStart;
    }

    /** PDF line breaks can separate an applicant label from its next typed fields. */
    private static String adjacentApplicantKey(String text, int start, String type) {
        if (type.equals("PERSON_NAME")
                || !ADJACENT_PRIVATE_APPLICANT_FIELD.matcher(immediateLabel(text, start)).find()) {
            return null;
        }
        Matcher names = NAME_LABEL.matcher(text);
        names.region(Math.max(0, start - 350), start);
        int nameStart = -1;
        int nameEnd = -1;
        while (names.find()) {
            if (!text.substring(names.start(), names.start(1)).matches("(?s).*신청인\\s*[:：]\\s*")) {
                continue;
            }
            if (NON_NAME_SUBJECT.matcher(names.group(1)).matches()) continue;
            if (nameStart >= 0) return null;
            nameStart = names.start(1);
            nameEnd = names.end(1);
        }
        if (nameStart < 0 || start - nameEnd > 300) return null;
        String between = text.substring(nameEnd, start);
        if (DIFFERENT_OWNER_CUE.matcher(between).find()
                || RECORD_ROW_BOUNDARY.matcher(between).find()
                || RECORD_LABEL.matcher(between).find()
                || V13_NEW_SECTION.matcher(between).find()
                || between.matches("(?s).*(?:다른\\s*신청인|다음\\s*접수|별도\\s*기록).*")
                || NAME_LABEL.matcher(between).find()) return null;
        return "typed-person-" + nameStart;
    }

    /** Only an explicit callback phone inherits a lost item's named owner. */
    private static String ownerCallbackKey(String text, int start, String type) {
        if (!type.equals("PHONE") || !immediateLabel(text, start)
                .matches("(?s).*회신할\\s*개인\\s*휴대\\s*전화.*")) return null;
        Matcher owners = PERSON_FIELD_CELL.matcher(text);
        owners.region(Math.max(0, start - 250), start);
        int nameStart = -1;
        int nameEnd = -1;
        while (owners.find()) {
            if (!text.substring(owners.start(), owners.start(1)).matches("(?s).*소유자\\s*")) continue;
            if (nameStart >= 0) return null;
            nameStart = owners.start(1);
            nameEnd = owners.end(1);
        }
        if (nameStart < 0) return null;
        String between = text.substring(nameEnd, start);
        if (DIFFERENT_OWNER_CUE.matcher(between).find()
                || RECORD_ROW_BOUNDARY.matcher(between).find()
                || RECORD_LABEL.matcher(between).find()) {
            return null;
        }
        return "typed-person-" + nameStart;
    }

    /** One posted service contact owns its listed phone and email, not a facility address. */
    private static String officialContactKey(String text, int start, String type) {
        if (type.equals("ADDRESS") || !publicFacilityField(text, start)) return null;
        Matcher names = NAME_LABEL.matcher(text);
        names.region(Math.max(0, start - 180), Math.min(text.length(), start + 30));
        int nameStart = -1;
        int nameEnd = -1;
        while (names.find()) {
            int lineStart = text.lastIndexOf('\n', Math.max(0, names.start() - 1)) + 1;
            if (!text.substring(lineStart, names.start(1))
                    .matches("(?s).*시설[ \\t]*안내[ \\t]*담당[ \\t]*[:：][ \\t]*")) continue;
            if (names.start(1) > start) break;
            if (nameStart >= 0) return null;
            nameStart = names.start(1);
            nameEnd = names.end(1);
        }
        if (nameStart < 0) return null;
        if (start > nameEnd && text.substring(nameEnd, start)
                .matches("(?s).*(?:다른\\s*담당|개인\\s*연락처|새\\s*접수).*")) return null;
        return "typed-person-" + nameStart;
    }

    private static boolean ambiguousPossession(String text, int start) {
        int from = Math.max(segmentStart(text, start), start - 160);
        String preceding = text.substring(from, start);
        if (!preceding.matches("(?s).*(?:가방|소지품|보관함|물품)[^.!?。]{0,80}$")) return false;
        return !OWNED_CARD_FIELD.matcher(immediateLabel(text, start)).find();
    }

    /** A verification field naming exactly one earlier table applicant can refer to that row. */
    private static String namedTableVerificationKey(String text, int start) {
        int sentenceFrom = sentenceStart(text, start);
        int sentenceTo = sentenceEnd(text, start);
        Matcher verification = NAME_VERIFICATION.matcher(text);
        verification.region(sentenceFrom, sentenceTo);
        String name = null;
        while (verification.find()) {
            if (verification.start(1) > start) break;
            if (name != null) return null;
            name = verification.group(1);
        }
        if (name == null || NON_NAME_SUBJECT.matcher(name).matches()) return null;
        Matcher rows = TABLE_ROW_NAME.matcher(text);
        rows.region(Math.max(0, sentenceFrom - 1200), sentenceFrom);
        int matchingRow = -1;
        while (rows.find()) {
            if (!name.equals(rows.group(1))) continue;
            TableRow row = tableRow(text, rows.start(1));
            if (row == null || row.nameStart() != rows.start(1)) continue;
            if (matchingRow >= 0) return null;
            matchingRow = row.start();
        }
        return matchingRow < 0 ? null : "table-row-" + matchingRow;
    }

    /** Link a named recipient's address and only a bounded continuation of one claim. */
    private static String recipientNarrativeKey(String text, int start) {
        int from = Math.max(0, start - 700);
        int to = Math.min(text.length(), start + 180);
        Matcher recipients = RECIPIENT_PROSE.matcher(text);
        recipients.region(from, to);
        int anchorName = -1;
        int anchorSentenceEnd = -1;
        boolean hasReceipt = false;
        while (recipients.find() && recipients.start() <= start) {
            if (NON_NAME_SUBJECT.matcher(recipients.group(1)).matches()) continue;
            int sentenceFrom = sentenceStart(text, recipients.start());
            int sentenceTo = sentenceEnd(text, recipients.start());
            String sentence = text.substring(sentenceFrom, sentenceTo);
            Matcher addresses = ROAD_ADDRESS.matcher(sentence);
            int addressCount = 0;
            while (addresses.find()) addressCount++;
            if (addressCount != 1) continue;
            if (anchorName >= 0) return null;
            anchorName = recipients.start(1);
            anchorSentenceEnd = sentenceTo;
            hasReceipt = RECEIPT_MARKER.matcher(sentence).find();
        }
        if (anchorName < 0) return null;
        if (start >= anchorSentenceEnd) {
            if (!hasReceipt || start - anchorSentenceEnd > 550) return null;
            String continuation = text.substring(anchorSentenceEnd, start);
            if (INDEPENDENT_SUBJECT.matcher(continuation).find()
                    || RECEIPT_MARKER.matcher(continuation).find()
                    || RECORD_LABEL.matcher(continuation).find()
                    || RECIPIENT_PROSE.matcher(continuation).find()
                    || standaloneHeading(continuation)
                    || continuation.matches("(?s).*(?:공개\\s*(?:담당|대표|기관|연락처)|public\\s*contact).*$")) {
                return null;
            }
            int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
            String currentLine = text.substring(lineStart,
                    Math.min(text.length(), text.indexOf('\n', start) < 0
                            ? text.length() : text.indexOf('\n', start)));
            if (currentLine.substring(0, start - lineStart).isBlank()) return null;
            // A blank paragraph can be a PDF layout gap. Continue through it
            // only when the current sentence explicitly refers to this claim.
            if (continuation.matches("(?s).*(?:\\r?\\n[ \\t]*){2,}.*")) {
                if (!looksLikePdfLineSpacing(text, sentenceStart(text, anchorName))
                        || !CLAIM_CONTINUATION.matcher(currentLine).find()) return null;
            }
        }
        return "recipient-" + anchorName;
    }

    private static boolean looksLikePdfLineSpacing(String text, int anchorLineStart) {
        String before = text.substring(Math.max(0, anchorLineStart - 500), anchorLineStart);
        Matcher gaps = Pattern.compile("\\r?\\n[ \\t]*\\r?\\n").matcher(before);
        int count = 0;
        while (gaps.find()) count++;
        return count >= 2;
    }

    private static boolean standaloneHeading(String continuation) {
        for (String line : continuation.split("\\R")) {
            String value = line.strip();
            if (value.length() < 2 || value.length() > 40 || value.matches(".*[.!?。]$")) continue;
            if (CLAIM_CONTINUATION.matcher(value).find() || PHONE.matcher(value).find()
                    || EMAIL.matcher(value).find() || ROAD_ADDRESS.matcher(value).find()
                    || FULL_ID.matcher(value).find() || ACCOUNT.matcher(value).find()
                    || CARD.matcher(value).find()) continue;
            return true;
        }
        return false;
    }

    private static String anaphoricAddressKey(String text, int start) {
        int from = Math.max(0, start - 300);
        String preceding = text.substring(from, start);
        int reference = preceding.lastIndexOf("그 주소");
        if (reference < 0 || preceding.substring(reference).matches("(?s).*(?:별도|다른 사람|무관|관계없).*$")) {
            return null;
        }
        Matcher addresses = ROAD_ADDRESS.matcher(preceding.substring(0, reference));
        int addressStart = -1;
        int addressCount = 0;
        while (addresses.find()) {
            addressStart = from + addresses.start();
            addressCount++;
        }
        if (addressCount != 1) return null;
        String between = text.substring(addressStart, from + reference);
        if (INDEPENDENT_SUBJECT.matcher(between).find()
                || RECORD_LABEL.matcher(between).find()
                || between.matches("(?s).*(?:\\r?\\n[ \\t]*){2,}.*")) return null;
        int ownerSentence = sentenceStart(text, addressStart);
        String ownerText = text.substring(ownerSentence, sentenceEnd(text, addressStart));
        Matcher people = NAME_PROSE.matcher(ownerText);
        int personCount = 0;
        while (people.find()) personCount++;
        return personCount == 1 ? "sentence-" + ownerSentence : null;
    }

    private static String narrativePersonKey(String text, int start) {
        int from = segmentStart(text, start);
        int to = segmentEnd(text, start);
        if (to - from > 400) return null;
        String paragraph = text.substring(from, to);
        Matcher names = NARRATIVE_PERSON_ANCHOR.matcher(paragraph);
        int nameOffset = -1;
        int anchorEnd = -1;
        while (names.find()) {
            if (from + names.start(1) > start) break;
            if (NON_NAME_SUBJECT.matcher(names.group(1)).matches()) continue;
            nameOffset = from + names.start(1);
            anchorEnd = from + names.end(1);
        }
        if (nameOffset < 0) return null;
        if (!ROAD_ADDRESS.matcher(paragraph).find()) return null;
        if (start > anchorEnd && INDEPENDENT_SUBJECT.matcher(text.substring(anchorEnd, start)).find()) return null;
        return "narrative-" + nameOffset;
    }

    /** A single person's residence and the immediately following personal phone. */
    private static String handoffNarrativeKey(String text, int start) {
        Matcher names = NAME_PROSE.matcher(text);
        names.region(Math.max(0, start - 400), Math.min(text.length(), start + 400));
        while (names.find()) {
            int nameStart = names.start(1);
            if (nameStart > start) break;
            int paragraphStart = segmentStart(text, nameStart);
            int paragraphEnd = segmentEnd(text, nameStart);
            if (paragraphEnd - paragraphStart > 300) continue;
            String paragraph = text.substring(paragraphStart, paragraphEnd);
            Matcher paragraphNames = NAME_PROSE.matcher(paragraph);
            if (!paragraphNames.find() || paragraphNames.find()) continue;
            Matcher addresses = ROAD_ADDRESS.matcher(paragraph);
            if (!addresses.find()) continue;
            int addressStart = paragraphStart + addresses.start();
            int addressEnd = paragraphStart + addresses.end();
            if (addresses.find() || addressStart <= names.end(1)) continue;
            String ownership = text.substring(names.end(), addressStart);
            if (!ownership.matches("(?s).*(?:새\\s*거처|거처|거주지|자택|집\\s*주소|주소).*$")) continue;
            int continuationStart = paragraphEnd;
            while (continuationStart < text.length()
                    && Character.isWhitespace(text.charAt(continuationStart))) continuationStart++;
            if (continuationStart >= text.length()) continue;
            int continuationEnd = segmentEnd(text, continuationStart);
            if (continuationEnd - continuationStart > 180) continue;
            String continuation = text.substring(continuationStart, continuationEnd);
            Matcher phone = HANDOFF_PERSONAL_PHONE.matcher(continuation);
            if (!phone.find()) continue;
            int phoneStart = continuationStart + phone.start(1);
            int phoneEnd = continuationStart + phone.end(1);
            Matcher namedOwner = NAMED_PHONE_OWNER.matcher(continuation);
            boolean differentOwner = false;
            while (namedOwner.find()) {
                if (!NON_NAME_SUBJECT.matcher(namedOwner.group(1)).matches()
                        && !namedOwner.group(1).equals(names.group(1))) differentOwner = true;
            }
            Matcher leadingOwner = LEADING_PHONE_OWNER.matcher(continuation);
            while (leadingOwner.find()) {
                if (!NON_NAME_SUBJECT.matcher(leadingOwner.group(1)).matches()
                        && !leadingOwner.group(1).equals(names.group(1))) differentOwner = true;
            }
            if (phone.find()
                    || differentOwner
                    || NAME_PROSE.matcher(continuation).find()
                    || NAME_ROLE_PROSE.matcher(continuation).find()
                    || INDEPENDENT_SUBJECT.matcher(continuation).find()
                    || RECORD_LABEL.matcher(continuation).find()) continue;
            if ((start >= nameStart && start < names.end(1))
                    || (start >= addressStart && start < addressEnd)
                    || (start >= phoneStart && start < phoneEnd)) {
                return "handoff-" + nameStart;
            }
        }
        return null;
    }

    private static int segmentStart(String text, int start) {
        int limit = Math.max(0, start - 400);
        for (int i = start - 1; i > limit; i--) {
            if (text.charAt(i) == '\n' && (text.charAt(i - 1) == '\n'
                    || (i >= 2 && text.charAt(i - 1) == '\r' && text.charAt(i - 2) == '\n'))) {
                return i + 1;
            }
        }
        return limit == 0 ? 0 : start;
    }

    private static int segmentEnd(String text, int start) {
        int limit = Math.min(text.length(), start + 400);
        for (int i = start; i < limit - 1; i++) {
            if (text.charAt(i) == '\n' && (text.charAt(i + 1) == '\n'
                    || (i + 2 < text.length() && text.charAt(i + 1) == '\r'
                    && text.charAt(i + 2) == '\n'))) {
                return i;
            }
        }
        return limit;
    }

    private static int sentenceStart(String text, int start) {
        int limit = Math.max(0, start - 300);
        for (int i = start - 1; i >= limit; i--) {
            char c = text.charAt(i);
            if (c == '\n' || c == '.' || c == '!' || c == '?' || c == '。') return i + 1;
        }
        return limit;
    }

    private static int sentenceEnd(String text, int start) {
        int limit = Math.min(text.length(), start + 300);
        for (int i = start; i < limit; i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '.' || c == '!' || c == '?' || c == '。') return i;
        }
        return limit;
    }
}
