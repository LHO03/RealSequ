package com.docversion.ai;

import com.docversion.dlp.api.*;
import com.docversion.mapper.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.*;

@Service
public class DlpResultStore {
    private final DlpScanMapper scans;
    private final InspectionRunMapper runs;
    private final ObjectMapper json;
    public DlpResultStore(DlpScanMapper scans,InspectionRunMapper runs,ObjectMapper json) {
        this.scans=scans; this.runs=runs; this.json=json;
    }
    /** Remote inference has already finished; only a short DB transaction is held here. */
    @Transactional
    public boolean save(long id,long generation,ScanResult result,Map<String,Object> details) {
        Map<String,Object> state=scans.lockState(id);
        if (state==null || !"PROCESSING".equals(state.get("status"))
                || ((Number)state.get("runGeneration")).longValue()!=generation) return false;
        scans.deleteFindings(id);
        List<Map<String,Object>> rows=new ArrayList<>();
        for (Finding f:result.findings()) rows.add(Map.of("patternName",f.patternName(),"severity",f.severity().name(),
                "score",f.score(),"verified",f.verified()?1:0,"matchOffset",f.offset(),"matchLength",f.length(),
                "maskedValue",f.maskedValue(),"scored",f.score()>0?1:0));
        for (int i=0;i<rows.size();i+=1000) scans.insertFindings(id,rows.subList(i,Math.min(i+1000,rows.size())));
        long now=Instant.now().getEpochSecond();
        if (details!=null) {
            String runId=UUID.randomUUID().toString();
            Map<String,Object> saved=new LinkedHashMap<>(details);
            saved.put("runId",runId); saved.put("verdict",result.verdict().name());
            try {
                runs.insert(runId,id,String.valueOf(details.get("contentId")),null,String.valueOf(details.get("textSha256")),
                        String.valueOf(details.get("scope")),String.valueOf(details.get("decisionSource")),json.writeValueAsString(saved),now);
            } catch (JsonProcessingException e) { throw new IllegalStateException("검사 결과 직렬화 실패"); }
            scans.setEngineRun(id,runId);
        }
        scans.markCompleted(id,result.verdict().name(),result.totalScore(),result.threshold(),
                result.highestSeverity()==null?null:result.highestSeverity().name(),result.findings().size(),result.method(),result.note(),now);
        return true;
    }
}
