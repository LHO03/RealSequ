package com.docversion.mapper;

import org.apache.ibatis.annotations.*;
import java.util.List;
import java.util.Map;

@Mapper
public interface InspectionRunMapper {
    @Insert("INSERT INTO inspection_runs (run_id,scan_id,content_id,owner_uid,text_sha256,scope,decision_source,details_json,created_at) "
            +"VALUES (#{runId},#{scanId},#{contentId},#{owner},#{hash},#{scope},#{source},#{json},#{now})")
    int insert(@Param("runId")String runId,@Param("scanId")Long scanId,@Param("contentId")String contentId,
               @Param("owner")String owner,@Param("hash")String hash,@Param("scope")String scope,
               @Param("source")String source,@Param("json")String json,@Param("now")long now);
    @Select("SELECT run_id AS runId,owner_uid AS owner,details_json AS detailsJson,created_at AS createdAt FROM inspection_runs WHERE run_id=#{id}")
    Map<String,Object> find(@Param("id")String id);
    @Select("SELECT run_id AS runId,decision_source AS decisionSource,text_sha256 AS textSha256,created_at AS createdAt FROM inspection_runs WHERE scan_id=#{scanId} ORDER BY created_at DESC,run_id DESC LIMIT 100")
    List<Map<String,Object>> list(@Param("scanId")long scanId);
}
