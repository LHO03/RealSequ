package com.docversion.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * DLP 검사 작업 및 탐지 항목 접근. (RD-SRS-5.1, 5.2, 5.4)
 *
 * <p>상태 기계는 9.4 버전 비교(version_diffs)와 동일하다.
 * 이미 운용 중인 구조이므로 새로 설계하지 않고 복제했다.
 */
@Mapper
public interface DlpScanMapper {
    @org.apache.ibatis.annotations.Update("UPDATE dlp_scans SET status='PROCESSING',attempts=attempts+1,run_generation=run_generation+1,updated_at=#{now} WHERE id=#{id} AND status='PENDING' AND run_generation=#{generation}")
    int claimGeneration(@Param("id")long id,@Param("generation")long generation,@Param("now")long now);

    @org.apache.ibatis.annotations.Select("SELECT status,run_generation AS runGeneration FROM dlp_scans WHERE id=#{id} FOR UPDATE")
    Map<String,Object> lockState(@Param("id")long id);

    @org.apache.ibatis.annotations.Update("UPDATE dlp_scans SET engine_run_id=#{runId} WHERE id=#{id}")
    int setEngineRun(@Param("id")long id,@Param("runId")String runId);

    @org.apache.ibatis.annotations.Update("UPDATE dlp_scans SET status='PENDING',last_error=#{error},updated_at=#{now} WHERE id=#{id} AND status='PROCESSING' AND run_generation=#{generation}")
    int requeueOwned(@Param("id")long id,@Param("generation")long generation,@Param("error")String error,@Param("now")long now);

    @org.apache.ibatis.annotations.Update("UPDATE dlp_scans SET status='FAILED',last_error=#{error},updated_at=#{now} WHERE id=#{id} AND status='PROCESSING' AND run_generation=#{generation}")
    int failOwned(@Param("id")long id,@Param("generation")long generation,@Param("error")String error,@Param("now")long now);

    /**
     * 검사 작업 적재. 같은 버전·같은 범위의 작업이 이미 있으면 아무것도 하지 않는다.
     * (UNIQUE(version_id, scope) 위반을 예외 대신 무시로 처리)
     */
    int insertPending(@Param("fileId") String fileId,
                      @Param("versionId") String versionId,
                      @Param("scope") String scope,
                      @Param("now") long now);

    /** Version write transaction: propagate any insert failure so the version rolls back. */
    int insertRequired(@Param("fileId") String fileId,
                       @Param("versionId") String versionId,
                       @Param("scope") String scope,
                       @Param("now") long now);

    /** Retained versions with no FULL job, in stable keyset order. */
    List<Map<String, Object>> selectMissingFullAfter(@Param("afterVersionId") String afterVersionId,
                                                      @Param("limit") int limit);

    /** Number of retained versions for which no FULL job exists. */
    long countMissingFull();

    /** FULL job counts by status and verdict for reconciliation observability. */
    List<Map<String, Object>> countFullByState();

    /** PENDING 작업 조회(오래된 것부터). */
    List<Map<String, Object>> selectPending(@Param("limit") int limit);

    /**
     * 원자적 점유. PENDING 상태일 때만 PROCESSING으로 바꾸고 시도 횟수를 올린다.
     * 여러 워커가 동시에 시도해도 UPDATE가 성공한 하나만 1을 돌려받는다.
     */
    int claim(@Param("id") long id, @Param("now") long now);

    /**
     * 정체 작업 회수. 남은 시도가 있으면 PENDING, 한도에 닿았으면 FAILED로 둔다.
     *
     * <p>점유 시 이미 시도 횟수를 올렸으므로 회수에서는 중복으로 올리지 않는다.
     * 세대 번호를 증가시켜 늦게 돌아온 이전 작업자의 결과 저장을 막는다.
     */
    int requeueStale(@Param("threshold") long threshold,
                     @Param("now") long now,
                     @Param("maxAttempts") int maxAttempts);

    /** 판정 완료 기록. */
    int markCompleted(@Param("id") long id,
                      @Param("verdict") String verdict,
                      @Param("totalScore") int totalScore,
                      @Param("threshold") int threshold,
                      @Param("maxSeverity") String maxSeverity,
                      @Param("findingCount") int findingCount,
                      @Param("method") String method,
                      @Param("note") String note,
                      @Param("now") long now);

    /** 재시도 예약(한도 이내). */
    int requeue(@Param("id") long id, @Param("error") String error, @Param("now") long now);

    /** 실패 확정(한도 초과). */
    int markFailed(@Param("id") long id, @Param("error") String error, @Param("now") long now);

    /** 탐지 항목 일괄 저장. */
    int insertFindings(@Param("scanId") long scanId,
                       @Param("findings") List<Map<String, Object>> findings);

    /** 재검사를 위해 기존 탐지 항목 삭제. */
    int deleteFindings(@Param("scanId") long scanId);

    /** 버전·범위별 검사 결과 단건. 없으면 null. */
    Map<String, Object> findByVersionAndScope(@Param("versionId") String versionId,
                                              @Param("scope") String scope);

    /** 검사에 속한 탐지 항목 목록. */
    List<Map<String, Object>> findFindings(@Param("scanId") long scanId);

    /** 문서 단위 검사 이력(최신순). */
    List<Map<String, Object>> findByFile(@Param("fileId") String fileId);

    /** 재검사 요청: 기존 작업을 PENDING으로 되돌린다. */
    int resetToPending(@Param("versionId") String versionId,
                       @Param("scope") String scope,
                       @Param("now") long now);
}
