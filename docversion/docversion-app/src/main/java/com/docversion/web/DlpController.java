package com.docversion.web;

import com.docversion.dlp.DbRuleProvider;
import com.docversion.dlp.api.ScanScope;
import com.docversion.mapper.DlpScanMapper;
import com.docversion.mapper.FilesVersionMapper;
import com.docversion.mapper.VersionDiffMapper;
import com.docversion.service.DocumentAccessPolicy;
import com.docversion.service.ForbiddenOperationException;
import com.docversion.service.ResourceNotFoundException;
import com.docversion.service.InvalidRequestException;
import com.docversion.service.WorkflowConflictException;
import com.docversion.mapper.InspectionRunMapper;
import com.docversion.ai.ModuleSettings;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * DLP 검사 결과 조회 및 규칙 관리. (RD-SRS-5.1, 5.4, 5.6)
 *
 * <p>경로는 대상의 귀속에 따라 나눈다.
 * 문서에 귀속되는 것은 기존 문서 접근 정책을 그대로 재사용하고,
 * 전역에 해당하는 규칙 관리는 관리자 권한을 요구한다.
 * 새 기능을 추가할 때 인가 로직을 다시 작성하지 않아도 되는 것이
 * 접근 정책을 단일 관문으로 구성해 둔 이점이다.
 *
 * <p><b>응답에 탐지 원문을 포함하지 않는다.</b> 조회 권한이 있는 사용자라도
 * 민감 데이터의 원문을 화면에 노출할 이유가 없다. 규칙 이름, 심각도, 위치,
 * 마스킹된 값만 돌려준다. 탐지 결과 자체가 2차 유출 경로가 되어서는 안 된다.
 */
@RestController
@RequestMapping("/api")
public class DlpController {

    private final DlpScanMapper scans;
    private final DocumentAccessPolicy access;
    private final DbRuleProvider ruleProvider;
    // 재검사 시 고착된 추출 상태를 되돌리기 위해 필요하다.
    private final FilesVersionMapper versions;
    private final VersionDiffMapper diffs;
    private final InspectionRunMapper runs;
    private final ObjectMapper json;
    private final ModuleSettings modules;

    public DlpController(DlpScanMapper scans,
                         DocumentAccessPolicy access,
                         DbRuleProvider ruleProvider,
                         FilesVersionMapper versions,VersionDiffMapper diffs,
                         InspectionRunMapper runs,ObjectMapper json,ModuleSettings modules) {
        this.scans = scans;
        this.access = access;
        this.ruleProvider = ruleProvider;
        this.versions = versions;
        this.diffs = diffs;
        this.runs=runs; this.json=json; this.modules=modules;
    }

    /**
     * 버전별 검사 결과. (RD-SRS-5.1)
     *
     * <p>버전의 전체 검사에는 scope=FULL 결과를 사용한다. verdict와 검사 완료 상태,
     * 적용 정책, coverage를 별도 필드로 제공한다. UNDETERMINED는 판정 불가다.
     */
    @GetMapping("/documents/{fileId}/versions/{versionId}/dlp")
    @org.springframework.transaction.annotation.Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String, Object> getScan(Principal principal,
                                       @PathVariable String fileId,
                                       @PathVariable String versionId,
                                       @RequestParam(defaultValue = "FULL") String scope) {
        access.requireRead(fileId, principal.getName());
        validateScope(scope);

        Map<String, Object> scan = scans.findByVersionAndScope(versionId, scope);
        if (scan == null) {
            throw new ResourceNotFoundException("검사 결과가 없습니다: version=" + versionId + " scope=" + scope);
        }
        // 다른 문서의 버전을 조회하려는 시도 차단.
        if (!fileId.equals(String.valueOf(scan.get("fileId")))) {
            throw new ResourceNotFoundException("검사 결과가 없습니다: version=" + versionId);
        }

        Map<String, Object> out = new HashMap<>(scan);
        long scanId = ((Number) scan.get("id")).longValue();
        out.put("findings", scans.findFindings(scanId));
        Object runId=scan.get("engineRunId");
        if (runId!=null && "COMPLETED".equals(scan.get("status"))) {
            Map<String,Object> row=runs.find(runId.toString());
            if (row!=null) {
                try { out.putAll(json.readValue(row.get("detailsJson").toString(),Map.class)); }
                catch (Exception invalid) { throw new IllegalStateException("검사 실행 기록을 읽을 수 없습니다"); }
            }
        } else {
            String state=String.valueOf(scan.get("status"));
            boolean legacy="COMPLETED".equals(state)&&"RULE".equals(scan.get("method"));
            out.put("decisionSource",legacy?"RULE":modules.decisionSource());
            out.put("modules",modules.modules());
            out.put("ai",Map.of("status",legacy||!modules.ai()?"NOT_USED":"COMPLETED".equals(state)?"FAILED":state,"findings",List.of()));
            out.put("rule",Map.of("status",legacy?"COMPLETED":modules.dlp()?state:"NOT_USED",
                    "verdict",scan.get("verdict")==null?"UNDETERMINED":scan.get("verdict"),
                    "score",scan.get("totalScore")==null?0:scan.get("totalScore"),"findings",legacy?out.get("findings"):List.of()));
        }
        return out;
    }

    @GetMapping("/documents/{fileId}/versions/{versionId}/dlp/runs")
    public List<Map<String,Object>> runs(Principal principal,@PathVariable String fileId,
                                         @PathVariable String versionId,@RequestParam(defaultValue="FULL")String scope) {
        access.requireRead(fileId,principal.getName()); validateScope(scope);
        Map<String,Object> scan=scans.findByVersionAndScope(versionId,scope);
        if (scan==null || !fileId.equals(scan.get("fileId"))) throw new ResourceNotFoundException("검사 결과가 없습니다");
        return runs.list(((Number)scan.get("id")).longValue());
    }

    /** 문서 단위 검사 이력. (RD-SRS-5.1) */
    @GetMapping("/documents/{fileId}/dlp")
    public List<Map<String, Object>> listScans(Principal principal,
                                               @PathVariable String fileId) {
        access.requireRead(fileId, principal.getName());
        return scans.findByFile(fileId);
    }

    /**
     * 재검사 요청. 기존 작업을 PENDING으로 되돌린다.
     *
     * <p>소유자로 제한한다. 검사는 계산 자원을 소모하므로 열람 권한만으로
     * 반복 요청할 수 있게 두지 않는다.
     */
    @PostMapping("/documents/{fileId}/versions/{versionId}/dlp/rescan")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @org.springframework.transaction.annotation.Transactional
    public Map<String, Object> rescan(Principal principal,
                                      @PathVariable String fileId,
                                      @PathVariable String versionId,
                                      @RequestParam(defaultValue = "FULL") String scope) {
        if (!modules.inspectionEnabled()) {
            throw new org.springframework.web.server.ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "검사 모듈 미사용");
        }
        // requireOwner는 접근 정책에 없다. 열람 자격을 먼저 확인한 뒤
        // 소유자 여부를 별도로 대조한다. 재검사는 계산 자원을 소모하므로
        // 구독자가 반복 요청할 수 있게 두지 않는다.
        String owner = access.requireRead(fileId, principal.getName());
        validateScope(scope);
        if (!owner.equals(principal.getName())) {
            throw new ForbiddenOperationException("재검사는 문서 소유자만 요청할 수 있습니다.");
        }

        // 요청 경로의 문서에 속한 버전인지 대조한다. (F6)
        //
        // 위 인가는 fileId에 대해서만 이루어진다. versionId는 그대로 통과하므로,
        // 자기 문서의 fileId에 남의 버전 식별자를 붙이면 그 버전의 검사가 되돌려진다.
        // 조회 API(getScan)는 이미 같은 대조를 하고 있었고 여기만 빠져 있었다.
        Map<String, Object> version = versions.findVersionForContent(versionId);
        if (version == null || !fileId.equals(String.valueOf(version.get("fileId")))) {
            throw new ResourceNotFoundException(
                    "해당 문서의 버전이 아닙니다: file=" + fileId + " version=" + versionId);
        }

        long now = Instant.now().getEpochSecond();

        // 고착된 추출 상태를 함께 되돌린다. (FULL 검사만 해당)
        //
        // VersionTextService는 text_status가 UNSUPPORTED/FAILED면 재추출 없이 null을
        // 돌려주므로, 한 번 추출에 실패한 버전은 재검사를 아무리 요청해도 계속
        // 판정 불가로 남았다. 추출기를 고치거나 라이브러리를 추가해도 마찬가지였다.
        //
        // DELTA도 새 버전의 추출 텍스트를 사용하지만, 변경 범위의 근거인 비교 결과에
        // 이전 버전의 추출 범위가 함께 기록된다. 미기록·불완전 비교는 아래에서 재계산한다.
        boolean textReset = false;
        if (ScanScope.FULL.name().equals(scope)) {
            textReset = versions.resetTextStatusIfUnresolved(versionId) > 0;
        } else {
            Map<String, Object> diff = diffs.findCompletedByToVersion(versionId);
            Object sourceCoverage = diff == null ? null : diff.get("sourceTextComplete");
            boolean sourceComplete = Boolean.TRUE.equals(sourceCoverage)
                    || sourceCoverage instanceof Number n && n.intValue() == 1;
            if (diff != null && !sourceComplete) {
                String fromVersionId = String.valueOf(diff.get("fromVersionId"));
                if (!fileId.equals(diff.get("fileId")) || !versionId.equals(diff.get("toVersionId"))) {
                    throw new IllegalStateException("변경분 비교의 문서·버전 정보가 일치하지 않습니다");
                }
                if (diffs.resetIncompleteCompletedToPending(fileId, fromVersionId, versionId, now) == 1) {
                    // 미기록·불완전 EXTRACTED 캐시는 명시적 재검사에서만 다시 추출한다.
                    int invalidated = versions.invalidateIncompleteTextCoverageForRescan(fromVersionId)
                            + versions.invalidateIncompleteTextCoverageForRescan(versionId);
                    int unresolved = versions.resetTextStatusIfUnresolved(fromVersionId)
                            + versions.resetTextStatusIfUnresolved(versionId);
                    textReset = invalidated + unresolved > 0;
                }
            }
        }

        int updated = scans.resetToPending(versionId, scope, now);
        if (updated == 0) {
            Map<String,Object> current=scans.findByVersionAndScope(versionId,scope);
            if (current!=null && "PROCESSING".equals(current.get("status")))
                throw new WorkflowConflictException("진행 중인 검사 완료 후 재검사를 요청하세요");
            // 검사 이력이 없으면 새로 적재한다.
            scans.insertPending(fileId, versionId, scope, now);
        }
        return Map.of("ok", true, "status", "PENDING", "textReset", textReset);
    }

    // ----------------------------------------------------------
    // 규칙 관리 (RD-SRS-5.6은 리얼시큐 Web 담당이나, 서버는 조회 수단을 제공해야 한다)
    //
    // 관리자 제한은 메서드 어노테이션이 아니라 SecurityConfig의 경로 인가로 건다.
    // 보존정책(/api/retention/**)이 같은 방식이며, 인가 규칙을 한 곳에 모아두면
    // 어느 경로가 어떤 권한을 요구하는지 한눈에 보인다.
    // ----------------------------------------------------------

    /** 현재 적재된 규칙 요약. 정규식 원문은 관리자만 볼 수 있다. */
    @GetMapping("/dlp/rules")
    public Map<String, Object> rules() {
        return Map.of(
                "threshold", ruleProvider.threshold(),
                "count", ruleProvider.activeRules().size(),
                "rules", ruleProvider.activeRules().stream()
                        .map(r -> Map.of(
                                "name", r.name(),
                                "displayName", r.displayName(),
                                "severity", r.severity().name(),
                                "score", r.score(),
                                "scoreVerified", r.scoreVerified(),
                                "validator", r.validatorName() == null ? "" : r.validatorName(),
                                "hasContext", r.hasContextCondition()))
                        .toList());
    }

    /**
     * 규칙 재적재. 관리 화면에서 규칙을 고친 뒤 호출한다.
     *
     * <p>규칙을 DB에 둔 이유가 무중단 갱신이므로, 재배포 없이 반영할 통로가 필요하다.
     */
    @PostMapping("/dlp/rules/reload")
    public Map<String, Object> reload() {
        int n = ruleProvider.reload();
        return Map.of("ok", true, "count", n);
    }

    private void validateScope(String scope) {
        if (!"FULL".equals(scope)&&!"DELTA".equals(scope)) throw new InvalidRequestException("scope는 FULL 또는 DELTA여야 합니다");
    }
}
