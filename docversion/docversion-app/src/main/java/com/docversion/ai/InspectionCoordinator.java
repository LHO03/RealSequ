package com.docversion.ai;

import com.docversion.ai.api.*;
import com.docversion.ai.text.TextCoordinates;
import com.docversion.dlp.api.*;
import com.docversion.dlp.scan.PolicyRuleScanner;
import com.docversion.dlp.scan.ScanCoverage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.util.*;

/** Coordinates the model verdict, confirmed card/account rules, and policy comparison. */
@Service
public class InspectionCoordinator {
    public static final String POLICY = "AI_ANY_ENTITY_V1";
    public static final String CONTEXT_POLICY = "CONTEXT_AI_CARD_ACCOUNT_RULE_V1";
    private static final String LEGACY_MODEL_ID = "kakaobank/kf-deberta-base";
    private static final Set<String> LEGACY_TYPES = Set.of("SSN", "CREDIT_CARD", "BANK_ACCOUNT", "PHONE", "EMAIL");
    private static final Set<String> CONTEXT_TYPES = Set.of("NAME", "PHONE", "EMAIL", "ADDRESS", "URL", "RRN");
    private static final Set<String> CONTEXT_MODEL_IDS = Set.of(
            "google-bert/bert-base-multilingual-cased", "FacebookAI/xlm-roberta-base",
            "skt/kobert-base-v1", "klue/bert-base");
    private final ModuleSettings settings;
    private final AiAnalyzer analyzer;
    private final SensitiveDataScanner rules;
    private final DlpPolicyEngine policy = new DlpPolicyEngine();
    private final PolicyRuleScanner cardAccountRules = new PolicyRuleScanner();
    @Value("${docversion.dlp.policy-mode:SHADOW}")
    private String policyMode = "SHADOW";
    public InspectionCoordinator(ModuleSettings settings, AiAnalyzer analyzer, SensitiveDataScanner rules) {
        this.settings=settings; this.analyzer=analyzer; this.rules=rules;
    }
    public record Outcome(ScanResult primary, Map<String,Object> details) {}
    public static boolean isContextModelId(String modelId) {
        return modelId != null && CONTEXT_MODEL_IDS.contains(modelId);
    }
    public String policyMode() { return "ENFORCE".equalsIgnoreCase(policyMode) ? "ENFORCE" : "SHADOW"; }
    void setPolicyModeForTest(String mode) { this.policyMode = mode; }
    public Outcome inspect(ScanRequest request, boolean extractionComplete) {
        Map<String,Object> details=new LinkedHashMap<>();
        details.put("modules",settings.modules());
        details.put("decisionSource",settings.decisionSource());
        details.put("decisionPolicy",settings.ai()?POLICY:settings.dlp()?"RULE_SCORE_V18":"NOT_USED");
        details.put("scope",request.scope().name());
        details.put("coordinateSystem","UTF16_CODE_UNIT");
        String hash=TextCoordinates.sha256(request.text());
        details.put("textSha256",hash);
        details.put("contentId","text:sha256:"+hash);
        ScanResult ruleResult;
        Map<String,Object> rule=new LinkedHashMap<>();
        try {
            ruleResult=settings.dlp()?rules.scan(request):ScanResult.undetermined("NOT_USED","5.x 모듈 미사용");
            rule.put("status",settings.dlp()?"COMPLETED":"NOT_USED");
            rule.put("verdict",ruleResult.verdict().name()); rule.put("score",ruleResult.totalScore());
            rule.put("threshold",ruleResult.threshold()); rule.put("findings",ruleResult.findings());
            rule.put("note",ruleResult.note()); rule.put("coordinateSystem","UTF16_CODE_UNIT");
        } catch (RuntimeException failure) {
            ruleResult=ScanResult.undetermined("RULE","규칙 비교 검사 실패");
            rule.put("status","FAILED"); rule.put("verdict","UNDETERMINED"); rule.put("findings",List.of());
            rule.put("note","규칙 비교 검사 실패");
        }
        details.put("rule",rule);
        if (!settings.ai()) {
            details.put("ai",Map.of("status","NOT_USED","findings",List.of()));
            if (settings.dlp() && !extractionComplete) {
                return finish(request,extractionComplete,null,false,
                        ScanResult.undetermined("RULE","전체 텍스트를 확보하지 못해 판정을 보류했습니다"),details);
            }
            return finish(request,extractionComplete,null,false,ruleResult,details);
        }
        Map<String,Object> ai=new LinkedHashMap<>(); details.put("ai",ai);
        ai.put("findings",List.of());
        if (!extractionComplete || request.text().isBlank()) {
            return failed(request,extractionComplete,details,ai,"INCOMPLETE_TEXT","전체 텍스트를 확보하지 못해 AI 판정을 보류했습니다");
        }
        try {
            AiAnalysisResult result=analyzer.analyze(new AiAnalysisRequest("1", UUID.randomUUID().toString(),
                    "text:sha256:"+hash,hash,request.text(),request.scope().name()));
            ai.put("status",result.status()); ai.put("model",result.model()); ai.put("coverage",result.coverage());
            ai.put("coordinateSystem",result.coordinateSystem()); ai.put("error",result.error());
            if (!"COMPLETED".equals(result.status()) || result.coverage()==null || !result.coverage().complete()
                    || result.coverage().processedCharacters()!=request.text().codePointCount(0,request.text().length())) {
                return failed(request,extractionComplete,details,ai,result.error()==null?"AI_INCOMPLETE":result.error().code(),"AI 검사가 완료되지 않아 판정을 보류했습니다",result);
            }
            String modelId = result.model()==null?null:result.model().modelId();
            boolean contextModel = isContextModelId(modelId);
            if (!contextModel && !LEGACY_MODEL_ID.equals(modelId)) {
                return failed(request,extractionComplete,details,ai,"AI_MODEL_UNKNOWN","등록되지 않은 AI 모델이라 판정을 보류했습니다",result);
            }
            List<Map<String,Object>> displayed=new ArrayList<>(); List<Finding> legacy=new ArrayList<>();
            int[] utf16Offsets=TextCoordinates.codePointToUtf16Offsets(request.text());
            for (AiFinding f: result.findings()) {
                if (f==null || !(contextModel?CONTEXT_TYPES:LEGACY_TYPES).contains(f.type())
                        || f.start()<0 || f.end()<=f.start() || f.end()>=utf16Offsets.length
                        || !Double.isFinite(f.confidence()) || f.confidence()<0 || f.confidence()>1) {
                    return failed(request,extractionComplete,details,ai,"AI_INVALID_FINDING","AI 탐지 항목 형식이 맞지 않아 판정을 보류했습니다",result);
                }
                int from=utf16Offsets[f.start()];
                int to=utf16Offsets[f.end()];
                // Entire value is masked. Confidence is stored independently from policy score/checksum.
                String masked="*".repeat(Math.min(100,f.end()-f.start()));
                displayed.add(Map.of("type",f.type(),"start",f.start(),"end",f.end(),"confidence",f.confidence(),"masked",masked));
                legacy.add(new Finding(f.type(),severity(f.type()),0,from,to-from,masked,false));
            }
            ai.put("findings",displayed);
            if (contextModel) {
                String method=settings.dlp()?"AI_AND_RULE":"AI_CONTEXT_ONLY";
                details.put("decisionSource",method);
                details.put("decisionPolicy",CONTEXT_POLICY);
                PolicyRuleScanner.PolicyScan cardAccountScan=null;
                ScanCoverage cardAccountCoverage=ScanCoverage.UNAVAILABLE;
                if (settings.dlp()) {
                    try {
                        cardAccountScan=cardAccountRules.scanPolicy(request);
                        cardAccountCoverage=cardAccountScan.coverage();
                        for (Finding candidate:cardAccountScan.result().findings()) {
                            if (confirmedCardOrAccount(candidate)) legacy.add(candidate);
                        }
                    } catch (RuntimeException failure) {
                        cardAccountScan=new PolicyRuleScanner.PolicyScan(
                                ScanResult.undetermined("RULE","카드·계좌 규칙 검사 실패"),ScanCoverage.UNAVAILABLE);
                    }
                }
                details.put("cardAccountRuleCoverage",cardAccountCoverage.name());
                legacy=deduplicate(legacy);
                ScanVerdict verdict=legacy.isEmpty()
                        ? cardAccountCoverage==ScanCoverage.COMPLETE?ScanVerdict.NOT_SENSITIVE:ScanVerdict.UNDETERMINED
                        : ScanVerdict.SENSITIVE;
                String note=verdict==ScanVerdict.UNDETERMINED
                        ? settings.dlp()?"카드·계좌 규칙 검사가 완료되지 않아 비민감 판정을 보류했습니다"
                                :"카드·계좌 규칙 검사를 사용하지 않아 비민감 판정을 보류했습니다"
                        : settings.dlp()?"6유형 문맥 AI 탐지와 확인된 카드·계좌 규칙 탐지를 함께 판정했습니다"
                                :"6유형 문맥 AI 탐지 결과로 민감 판정했습니다";
                return finish(request,extractionComplete,result,true,
                        new ScanResult(verdict,0,0,legacy,method,note),details,cardAccountScan);
            }
            ScanVerdict verdict=legacy.isEmpty()?ScanVerdict.NOT_SENSITIVE:ScanVerdict.SENSITIVE;
            return finish(request,extractionComplete,result,true,
                    new ScanResult(verdict,0,0,legacy,"AI_PRIMARY",
                    "AI_ANY_ENTITY_V1: 임계값을 통과한 대상 1건 이상이면 민감. 규칙 점수와 합산하지 않음"),details);
        } catch (RuntimeException failure) {
            return failed(request,extractionComplete,details,ai,"AI_UNAVAILABLE","AI 서비스 연결 또는 응답 검증 실패로 판정을 보류했습니다");
        }
    }
    private Outcome failed(ScanRequest request,boolean extractionComplete,Map<String,Object> details,
                           Map<String,Object> ai,String code,String message) {
        return failed(request,extractionComplete,details,ai,code,message,null);
    }
    private Outcome failed(ScanRequest request,boolean extractionComplete,Map<String,Object> details,
                           Map<String,Object> ai,String code,String message,AiAnalysisResult partial) {
        String modelId=partial!=null && partial.model()!=null?partial.model().modelId():null;
        boolean contextModel=isContextModelId(modelId);
        String method=contextModel?(settings.dlp()?"AI_AND_RULE":"AI_CONTEXT_ONLY")
                :LEGACY_MODEL_ID.equals(modelId)?"AI_PRIMARY":"AI_UNAVAILABLE";
        if (contextModel) {
            details.put("decisionSource",method);
            details.put("decisionPolicy",CONTEXT_POLICY);
        } else if (!LEGACY_MODEL_ID.equals(modelId)) {
            details.put("decisionSource","AI_UNAVAILABLE");
            details.put("decisionPolicy","AI_MODEL_UNAVAILABLE");
        }
        ai.put("status","FAILED"); ai.put("error",Map.of("code",code,"message",message));
        return finish(request,extractionComplete,partial,false,
                ScanResult.undetermined(method,message),details);
    }
    private static boolean confirmedCardOrAccount(Finding finding) {
        if (finding==null || finding.form()!=EntityForm.FULL
                || finding.disposition()!=EvidenceDisposition.CONFIRM) return false;
        return switch (finding.patternName()) {
            case "CREDIT_CARD" -> finding.validationStatus()==ValidationStatus.PASS;
            case "BANK_ACCOUNT" -> finding.validationStatus()==ValidationStatus.NOT_APPLICABLE;
            default -> false;
        };
    }
    private static List<Finding> deduplicate(List<Finding> findings) {
        Map<String,Finding> unique=new LinkedHashMap<>();
        for (Finding finding:findings) {
            String key=finding.patternName()+":"+finding.offset()+":"+finding.length();
            unique.putIfAbsent(key,finding);
        }
        return List.copyOf(unique.values());
    }
    private Outcome finish(ScanRequest request,boolean extractionComplete,AiAnalysisResult aiResult,
                           boolean aiComplete,ScanResult legacy,Map<String,Object> details) {
        return finish(request,extractionComplete,aiResult,aiComplete,legacy,details,null);
    }
    private Outcome finish(ScanRequest request,boolean extractionComplete,AiAnalysisResult aiResult,
                           boolean aiComplete,ScanResult legacy,Map<String,Object> details,
                           PolicyRuleScanner.PolicyScan existingRuleScan) {
        if (!settings.dlp()) return new Outcome(legacy,details);
        // V16 does not represent every contextual model type (notably URL), and it
        // cannot identify which model failed. Keep these decisions primary.
        boolean contextDecision=CONTEXT_POLICY.equals(details.get("decisionPolicy"));
        boolean unknownModelDecision="AI_MODEL_UNAVAILABLE".equals(details.get("decisionPolicy"));
        if ((contextDecision || unknownModelDecision) && "ENFORCE".equals(policyMode())) {
            details.put("policyModeOverride",contextDecision?"CONTEXT_MODEL":"MODEL_UNAVAILABLE");
        }
        DlpPolicyEngine.Assessment assessed;
        try {
            assessed=policy.assess(request,extractionComplete,
                    settings.dlp(),settings.ai(),aiResult,aiComplete,existingRuleScan);
        } catch (RuntimeException failure) {
            Map<String,Object> unavailable=new LinkedHashMap<>();
            unavailable.put("policyVersion",DlpPolicyEngine.VERSION);
            unavailable.put("verdict","UNDETERMINED");
            unavailable.put("coverage","UNAVAILABLE");
            unavailable.put("evidenceCoordinateSystem","UNICODE_CODE_POINT");
            unavailable.put("evidenceTotal",0);
            unavailable.put("evidenceTruncated",false);
            unavailable.put("evidence",List.of());
            unavailable.put("reason","POLICY_EVALUATION_FAILED");
            if ("ENFORCE".equals(policyMode()) && settings.ai()
                    && !contextDecision && !unknownModelDecision) {
                details.putAll(unavailable);
                details.put("decisionSource","POLICY");
                details.put("decisionPolicy",DlpPolicyEngine.VERSION);
                details.put("policyMode","ENFORCE");
                return new Outcome(ScanResult.undetermined("DLP_POLICY_V18","정책 평가 실패"),details);
            }
            details.put("shadowPolicy",unavailable);
            details.put("policyMode","SHADOW");
            return new Outcome(legacy,details);
        }
        if ("ENFORCE".equals(policyMode()) && settings.ai()
                && !contextDecision && !unknownModelDecision) {
            details.putAll(assessed.details());
            details.put("decisionSource","POLICY");
            details.put("decisionPolicy",DlpPolicyEngine.VERSION);
            details.put("policyMode","ENFORCE");
            return new Outcome(assessed.result(),details);
        }
        details.put("shadowPolicy",assessed.details());
        details.put("policyMode","SHADOW");
        return new Outcome(legacy,details);
    }
    private Severity severity(String type) {
        return Set.of("SSN","RRN","CREDIT_CARD","BANK_ACCOUNT").contains(type)?Severity.HIGH:Severity.MEDIUM;
    }
}
