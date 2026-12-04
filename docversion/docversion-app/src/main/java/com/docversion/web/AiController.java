package com.docversion.web;

import com.docversion.ai.*;
import com.docversion.ai.http.RemoteAiAnalyzer;
import com.docversion.dlp.api.*;
import com.docversion.mapper.InspectionRunMapper;
import com.docversion.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.security.Principal;
import java.time.Instant;
import java.util.*;

/** Common authenticated host routes. Free-text analysis does not require the 9.x workflow. */
@RestController
@RequestMapping("/api")
public class AiController {
    private final ModuleSettings settings;
    private final RemoteAiAnalyzer analyzer;
    private final InspectionCoordinator coordinator;
    private final InspectionRunMapper runs;
    private final ObjectMapper json;
    public AiController(ModuleSettings settings,RemoteAiAnalyzer analyzer,InspectionCoordinator coordinator,
                        InspectionRunMapper runs,ObjectMapper json) {
        this.settings=settings; this.analyzer=analyzer; this.coordinator=coordinator; this.runs=runs; this.json=json;
    }
    @GetMapping("/modules")
    public Map<String,Object> modules() {
        Map<String,Object> service=Map.of("status","NOT_USED");
        if (settings.ai()) {
            try { service=analyzer.health(); }
            catch (RuntimeException error) { service=Map.of("status","DOWN"); }
        }
        boolean contextModel=false;
        boolean legacyModel=false;
        if (settings.ai() && "UP".equals(service.get("status"))
                && service.get("model") instanceof Map<?,?> model
                && model.get("modelId") instanceof String modelId) {
            contextModel=InspectionCoordinator.isContextModelId(modelId);
            legacyModel="kakaobank/kf-deberta-base".equals(modelId);
        }
        boolean unavailable=settings.ai()&&!contextModel&&!legacyModel;
        boolean enforce=settings.ai()&&settings.dlp()&&!contextModel
                &&!unavailable&&"ENFORCE".equals(coordinator.policyMode());
        String decisionMode=unavailable?"AI_UNAVAILABLE":enforce?"DLP_POLICY":settings.ai()
                ?contextModel?(settings.dlp()?"AI_AND_RULE":"AI_CONTEXT_ONLY"):"AI_PRIMARY"
                :settings.dlp()?"RULE_ONLY":"NOT_USED";
        String decisionPolicy=unavailable?"AI_MODEL_UNAVAILABLE":enforce?DlpPolicyEngine.VERSION:settings.ai()
                ?contextModel?InspectionCoordinator.CONTEXT_POLICY:InspectionCoordinator.POLICY
                :settings.dlp()?"RULE_SCORE_V18":"NOT_USED";
        return Map.of("modules",settings.modules(),"decisionMode",decisionMode,
                "decisionPolicy",decisionPolicy,
                "policyMode",contextModel||unavailable?"SHADOW":coordinator.policyMode(),
                "shadowPolicyVersion",settings.dlp()?DlpPolicyEngine.VERSION:"NOT_USED",
                "aiService",service,"implementedAiRequirements",settings.ai()?(settings.dlp()?List.of("6.1","5.5"):List.of("6.1")):List.of());
    }
    public record AnalyzeBody(String text) { @Override public String toString() { return "AnalyzeBody[redacted]"; } }
    @PostMapping("/ai/analyze")
    public Map<String,Object> analyze(Principal principal,@RequestBody AnalyzeBody body) throws Exception {
        if (!settings.ai()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"6.x 모듈 미사용");
        return inspect(principal,body);
    }
    @PostMapping("/inspect")
    public Map<String,Object> inspect(Principal principal,@RequestBody AnalyzeBody body) throws Exception {
        if (!settings.inspectionEnabled()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"검사 모듈 미사용");
        if (body.text()==null || body.text().isBlank() || body.text().codePointCount(0,body.text().length())>50000)
            throw new InvalidRequestException("검사할 텍스트는 1~50,000자여야 합니다");
        String run=UUID.randomUUID().toString();
        var outcome=coordinator.inspect(ScanRequest.full("direct",run,body.text(),"text/plain"),true);
        Map<String,Object> out=new LinkedHashMap<>(outcome.details());
        out.put("runId",run); out.put("verdict",outcome.primary().verdict().name());
        out.put("status","COMPLETED"); out.put("totalScore",outcome.primary().totalScore());
        out.put("threshold",outcome.primary().threshold()); out.put("findings",outcome.primary().findings());
        runs.insert(run,null,String.valueOf(out.get("contentId")),principal.getName(),String.valueOf(out.get("textSha256")),
                "FULL",String.valueOf(out.get("decisionSource")),json.writeValueAsString(out),Instant.now().getEpochSecond());
        return out;
    }
    @GetMapping("/ai/analyses/{runId}")
    public Map<String,Object> get(Principal principal,@PathVariable String runId) throws Exception {
        Map<String,Object> row=runs.find(runId);
        if (row==null || !principal.getName().equals(row.get("owner"))) throw new ResourceNotFoundException("분석 결과가 없습니다");
        return json.readValue(row.get("detailsJson").toString(),Map.class);
    }
}
