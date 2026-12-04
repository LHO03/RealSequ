package com.docversion.ai;

import com.docversion.ai.api.*;
import com.docversion.ai.http.RemoteAiAnalyzer;
import com.docversion.ai.text.TextCoordinates;
import com.docversion.dlp.DlpScanWorker;
import com.docversion.diff.DiffJobWorker;
import com.docversion.dlp.api.ScanResult;
import com.docversion.domain.FileContent;
import com.docversion.domain.VersionInfo;
import com.docversion.mapper.DlpScanMapper;
import com.docversion.mapper.InspectionRunMapper;
import com.docversion.mapper.FilesVersionMapper;
import com.docversion.mapper.VersionDiffMapper;
import com.docversion.service.DocumentVersionService;
import com.docversion.service.WorkflowConflictException;
import com.docversion.text.VersionTextService;
import com.docversion.web.DlpController;
import com.docversion.web.AiController;
import com.docversion.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Actual V19 migration, DB rules, version event, extraction, worker, transactional result store and
 * controller readback. Only the remote model boundary is mocked; no training or inference runs.
 */
@SpringBootTest(properties = {
        "docversion.modules.ai=true", "docversion.modules.dlp=true", "docversion.modules.versioning=true",
        "docversion.scheduling.enabled=false", "spring.profiles.active=demo"
})
@Testcontainers
class AiInspectionIntegrationTest {
    private static final Principal ALICE = () -> "alice";
    private static final String PHONE = "010-1234-5678";
    private static final String SSN = "900101-1234567";
    private static final String TEXT = "😀 주민등록번호 " + SSN + "\n연락처 " + PHONE + "\n";
    // Provenance fixture from ai-service/verification_cpu.json, not a claim of inference in this test.
    private static final AiModelInfo MODEL = new AiModelInfo("kakaobank/kf-deberta-base",
            "363b171d71443b0874b0bf9cea053eb5b1650633",
            "5386be68b1af368713df8b13ed500d43e23783ed3de34801c99373ecccb317c9", .7,
            "BertTokenizerFast;transformers=4.49.0;tokenizers=0.21.4");
    private static final String CONTEXT_TEXT = "Classroom-only worksheet: these examples are fictional.\n"
            + "Example phone: 010-6315-7429\nActual payment authorization:\n"
            + "Applicant: 김가온\nCard number: 5555-5555-5555-4444";
    private static final AiModelInfo CONTEXT_MODEL = new AiModelInfo(
            "google-bert/bert-base-multilingual-cased", "context-fixture",
            "c".repeat(64), .5, "context-tokenizer-fixture");

    @Container static MariaDBContainer<?> mariadb = new MariaDBContainer<>("mariadb:10.11")
            .withDatabaseName("nextcloud").withUsername("nextcloud").withPassword("nextcloud");
    private static final Path STORAGE_DIR = tempStorage();

    private static Path tempStorage() {
        try { return Files.createTempDirectory("docversion-ai-integration-"); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }

    @DynamicPropertySource static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", mariadb::getJdbcUrl);
        registry.add("spring.datasource.username", mariadb::getUsername);
        registry.add("spring.datasource.password", mariadb::getPassword);
        registry.add("docversion.storage.base-path", () -> STORAGE_DIR.toString());
    }

    @MockBean RemoteAiAnalyzer analyzer;
    @Autowired DocumentVersionService documents;
    @Autowired DlpScanWorker worker;
    @Autowired DlpScanMapper scans;
    @Autowired InspectionRunMapper runs;
    @Autowired DlpResultStore resultStore;
    @Autowired DlpController controller;
    @Autowired AiController direct;
    @Autowired GlobalExceptionHandler advice;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired VersionTextService versionText;
    @Autowired FilesVersionMapper filesVersions;
    @Autowired VersionDiffMapper diffs;
    @Autowired DiffJobWorker diffWorker;

    private VersionInfo upload(String name) {
        VersionInfo version = documents.createInitialVersion("alice", "/ai-integration/" + name,
                FileContent.ofText(TEXT, "text/plain"));
        assertThat(scan(version).get("status")).isEqualTo("PENDING");
        return version;
    }
    private Map<String, Object> scan(VersionInfo version) {
        return scans.findByVersionAndScope(version.getVersionId(), "FULL");
    }
    private Map<String, Object> read(VersionInfo version) {
        return controller.getScan(ALICE, version.getFileId(), version.getVersionId(), "FULL");
    }
    private void process(VersionInfo version) {
        for (int i = 0; i < 5 && "PENDING".equals(scan(version).get("status")); i++) worker.runOnce(20);
        assertThat(scan(version).get("status")).isEqualTo("COMPLETED");
    }
    private AiAnalysisResult completed(AiAnalysisRequest request, boolean complete, boolean finding) {
        assertThat(request.text()).isEqualTo(TEXT);
        assertThat(request.textSha256()).isEqualTo(TextCoordinates.sha256(TEXT));
        assertThat(request.contentId()).isEqualTo("text:sha256:" + request.textSha256());
        int total = TEXT.codePointCount(0, TEXT.length());
        int start = TextCoordinates.utf16ToCodePoint(TEXT, TEXT.indexOf(PHONE));
        return new AiAnalysisResult("1", request.requestId(), request.textSha256(), "COMPLETED", "UNICODE_CODE_POINT",
                new AiCoverage(complete, complete ? total : total - 1, total, 2), MODEL,
                finding ? List.of(new AiFinding("PHONE", start, start + PHONE.length(), .91)) : List.of(), null);
    }
    private String storedJson(VersionInfo version) {
        String runId = scan(version).get("engineRunId").toString();
        return runs.find(runId).get("detailsJson").toString();
    }
    @SuppressWarnings("unchecked") private static Map<String, Object> section(Map<String, Object> output, String key) {
        return (Map<String, Object>) output.get(key);
    }

    @Test void completedAiIsPrimaryAndComparisonAndProvenanceSurviveDatabaseAndControllerReadback() throws Exception {
        when(analyzer.analyze(any())).thenAnswer(call -> completed(call.getArgument(0), true, true));
        VersionInfo version = upload("success.txt");
        process(version);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE version='19' AND success=1", Integer.class))
                .as("Use the actual V19 schema rather than an in-memory substitute").isEqualTo(1);
        Map<String, Object> output = read(version);
        assertThat(output).containsEntry("status", "COMPLETED").containsEntry("verdict", "SENSITIVE")
                .containsEntry("decisionSource", "AI").containsEntry("method", "AI_PRIMARY")
                .containsEntry("coordinateSystem", "UTF16_CODE_UNIT");
        assertThat(((Number) output.get("totalScore")).intValue()).isZero();
        assertThat(section(output, "rule")).containsEntry("status", "COMPLETED").containsEntry("verdict", "SENSITIVE");
        assertThat(((Number) section(output, "rule").get("score")).intValue()).isGreaterThanOrEqualTo(50);
        assertThat(section(output, "ai")).containsEntry("status", "COMPLETED").containsEntry("coordinateSystem", "UNICODE_CODE_POINT");
        assertThat(section(output, "shadowPolicy"))
                .containsEntry("policyVersion", DlpPolicyEngine.VERSION)
                .containsEntry("coverage", "COMPLETE")
                .containsEntry("evidenceCoordinateSystem", "UNICODE_CODE_POINT");
        assertThat(((Number) section(output, "shadowPolicy").get("evidenceTotal")).intValue()).isPositive();
        List<?> legacy = (List<?>) output.get("findings");
        assertThat(legacy).hasSize(1); // Rule SSN is not unioned into the primary findings.
        Map<?, ?> finding = (Map<?, ?>) legacy.getFirst();
        assertThat(finding.get("patternName")).isEqualTo("PHONE");
        assertThat(((Number) finding.get("matchOffset")).intValue()).isEqualTo(TEXT.indexOf(PHONE));
        assertThat(((Number) finding.get("matchLength")).intValue()).isEqualTo(PHONE.length());
        assertThat(((Number) finding.get("score")).intValue()).isZero();
        assertThat(((Number) finding.get("verified")).intValue()).isZero();
        assertThat(finding.get("maskedValue").toString()).matches("\\*+");

        String stored = storedJson(version);
        JsonNode data = json.readTree(stored);
        assertThat(data.path("ai").path("model").path("modelId").asText()).isEqualTo(MODEL.modelId());
        assertThat(data.path("ai").path("model").path("revision").asText()).isEqualTo(MODEL.revision());
        assertThat(data.path("ai").path("model").path("checkpointSha256").asText()).isEqualTo(MODEL.checkpointSha256());
        assertThat(data.path("ai").path("model").path("threshold").asDouble()).isEqualTo(.7);
        assertThat(data.path("ai").path("findings").get(0).path("confidence").asDouble()).isEqualTo(.91);
        assertThat(data.path("ai").path("findings").get(0).path("masked").asText()).matches("\\*+");
        assertThat(data.path("textSha256").asText()).isEqualTo(TextCoordinates.sha256(TEXT));
        assertThat(data.path("verdict").asText()).isEqualTo("SENSITIVE");
        assertThat(data.path("coordinateSystem").asText()).isEqualTo("UTF16_CODE_UNIT");
        assertThat(data.path("shadowPolicy").path("policyVersion").asText()).isEqualTo(DlpPolicyEngine.VERSION);
        assertThat(stored).doesNotContain(TEXT, SSN, PHONE);
        assertThat(json.writeValueAsString(output)).doesNotContain(TEXT, SSN, PHONE);
        assertThat(controller.runs(ALICE, version.getFileId(), version.getVersionId(), "FULL")).hasSize(1);
    }

    @Test void contextualDirectInspectionPersistsNameAndConfirmedCardInPrimaryResult() throws Exception {
        when(analyzer.health()).thenReturn(Map.of("status", "UP",
                "model", Map.of("modelId", CONTEXT_MODEL.modelId())));
        assertThat(direct.modules()).containsEntry("decisionMode", "AI_AND_RULE")
                .containsEntry("decisionPolicy", InspectionCoordinator.CONTEXT_POLICY)
                .containsEntry("policyMode", "SHADOW");
        when(analyzer.analyze(any())).thenAnswer(call -> {
            AiAnalysisRequest request = call.getArgument(0);
            assertThat(request.text()).isEqualTo(CONTEXT_TEXT);
            int total = CONTEXT_TEXT.codePointCount(0, CONTEXT_TEXT.length());
            int start = TextCoordinates.utf16ToCodePoint(CONTEXT_TEXT, CONTEXT_TEXT.indexOf("김가온"));
            return new AiAnalysisResult("1", request.requestId(), request.textSha256(), "COMPLETED",
                    "UNICODE_CODE_POINT", new AiCoverage(true, total, total, 1), CONTEXT_MODEL,
                    List.of(new AiFinding("NAME", start, start + 3, .94)), null);
        });

        Map<String,Object> output = direct.inspect(ALICE, new AiController.AnalyzeBody(CONTEXT_TEXT));
        assertThat(output).containsEntry("status", "COMPLETED")
                .containsEntry("verdict", "SENSITIVE")
                .containsEntry("decisionSource", "AI_AND_RULE")
                .containsEntry("decisionPolicy", InspectionCoordinator.CONTEXT_POLICY)
                .containsEntry("cardAccountRuleCoverage", "COMPLETE");
        List<?> findings = (List<?>) output.get("findings");
        assertThat(findings).extracting(f -> ((com.docversion.dlp.api.Finding) f).patternName())
                .contains("NAME", "CREDIT_CARD");

        String runId = output.get("runId").toString();
        Map<String,Object> persisted = direct.get(ALICE, runId);
        assertThat(persisted).containsEntry("verdict", "SENSITIVE")
                .containsEntry("decisionSource", "AI_AND_RULE")
                .containsEntry("decisionPolicy", InspectionCoordinator.CONTEXT_POLICY);
        JsonNode saved = json.readTree(runs.find(runId).get("detailsJson").toString());
        assertThat(saved.path("ai").path("model").path("modelId").asText()).isEqualTo(CONTEXT_MODEL.modelId());
        assertThat(saved.path("ai").path("findings").get(0).path("type").asText()).isEqualTo("NAME");
        assertThat(saved.path("findings").findValuesAsText("patternName"))
                .contains("NAME", "CREDIT_CARD");
        assertThat(saved.toString()).doesNotContain(CONTEXT_TEXT, "김가온", "5555-5555-5555-4444");
    }

    @Test void failedAiIsPersistedAsUndeterminedEvenWhenActualDatabaseRulesAreSensitive() throws Exception {
        when(analyzer.analyze(any())).thenAnswer(call -> {
            AiAnalysisRequest request = call.getArgument(0);
            return new AiAnalysisResult("1", request.requestId(), request.textSha256(), "FAILED", "UNICODE_CODE_POINT",
                    null, null, List.of(), new AiError("MODEL_UNAVAILABLE", "Model unavailable"));
        });
        VersionInfo version = upload("failure.txt");
        process(version);
        Map<String, Object> output = read(version);
        assertThat(output).containsEntry("verdict", "UNDETERMINED")
                .containsEntry("decisionSource", "AI_UNAVAILABLE")
                .containsEntry("decisionPolicy", "AI_MODEL_UNAVAILABLE");
        assertThat((List<?>) output.get("findings")).isEmpty();
        assertThat(section(output, "rule")).containsEntry("verdict", "SENSITIVE");
        assertThat(section(output, "ai")).containsEntry("status", "FAILED");
        JsonNode data = json.readTree(storedJson(version));
        assertThat(data.path("ai").path("error").path("code").asText()).isEqualTo("MODEL_UNAVAILABLE");
        assertThat(data.path("rule").path("score").asInt()).isGreaterThanOrEqualTo(50);
        assertThat(data.path("verdict").asText()).isEqualTo("UNDETERMINED");
        assertThat(storedJson(version)).doesNotContain(TEXT, SSN, PHONE);
        assertThat(controller.runs(ALICE, version.getFileId(), version.getVersionId(), "FULL")).hasSize(1);
    }

    @Test void incompleteCoverageIsNotSafeAndProcessingRescanOrStaleSaveCannotReplaceCurrentGeneration() throws Exception {
        when(analyzer.analyze(any())).thenAnswer(call -> completed(call.getArgument(0), false, false));
        VersionInfo version = upload("incomplete-and-generation.txt");
        process(version);
        Map<String, Object> output = read(version);
        assertThat(output).containsEntry("verdict", "UNDETERMINED");
        assertThat(section(output, "ai")).containsEntry("status", "FAILED");
        assertThat(json.readTree(storedJson(version)).path("ai").path("coverage").path("complete").asBoolean()).isFalse();

        Map<String, Object> old = scan(version);
        long id = ((Number) old.get("id")).longValue();
        long oldGeneration = ((Number) old.get("runGeneration")).longValue();
        controller.rescan(ALICE, version.getFileId(), version.getVersionId(), "FULL");
        Map<String, Object> pending = scan(version);
        long pendingGeneration = ((Number) pending.get("runGeneration")).longValue();
        assertThat(pendingGeneration).isGreaterThan(oldGeneration);
        assertThat(scans.claimGeneration(id, pendingGeneration, Instant.now().getEpochSecond())).isEqualTo(1);
        Map<String, Object> processing = scan(version);
        long currentGeneration = ((Number) processing.get("runGeneration")).longValue();
        assertThat(processing.get("status")).isEqualTo("PROCESSING");

        WorkflowConflictException conflict = assertThrows(WorkflowConflictException.class,
                () -> controller.rescan(ALICE, version.getFileId(), version.getVersionId(), "FULL"));
        assertThat(advice.conflict(conflict).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(((Number) scan(version).get("runGeneration")).longValue()).isEqualTo(currentGeneration);
        assertThat(controller.runs(ALICE, version.getFileId(), version.getVersionId(), "FULL")).hasSize(1);
        assertThat(resultStore.save(id, oldGeneration, ScanResult.of(List.of(), 50, "RULE"), null))
                .as("An old completion must not turn an in-flight AI run into a safe rule result").isFalse();
        assertThat(scan(version).get("status")).isEqualTo("PROCESSING");
        assertThat(((Number) scan(version).get("runGeneration")).longValue()).isEqualTo(currentGeneration);
        assertThat(controller.runs(ALICE, version.getFileId(), version.getVersionId(), "FULL")).hasSize(1);
    }

    @Test void deltaFromPartiallyExtractedSourceRemainsUndeterminedAfterSourceCoverageChanges() throws Exception {
        // FULL jobs may run in the same batch; only DELTA must be prevented from reaching the model.
        when(analyzer.analyze(any())).thenAnswer(call -> {
            AiAnalysisRequest request = call.getArgument(0);
            int count = request.text().codePointCount(0, request.text().length());
            return new AiAnalysisResult("1", request.requestId(), request.textSha256(), "COMPLETED", "UNICODE_CODE_POINT",
                    new AiCoverage(true, count, count, 1), MODEL, List.of(), null);
        });
        VersionInfo from = upload("partial-source-delta.txt");
        String changedText = TEXT + "추가된 연락처 " + PHONE + "\n";
        VersionInfo to = documents.onDocumentModified("alice", from.getFileId(), FileContent.ofText(changedText, "text/plain"));
        assertThat(versionText.getOrExtract(from.getVersionId(), FileContent.ofText(TEXT, "text/plain"))).isEqualTo(TEXT);
        assertThat(versionText.getOrExtract(to.getVersionId(), FileContent.ofText(changedText, "text/plain"))).isEqualTo(changedText);
        assertThat(filesVersions.updateTextComplete(from.getVersionId(), false)).isEqualTo(1);
        assertThat(filesVersions.selectTextComplete(to.getVersionId())).isTrue();

        // Real diff computation calls markCompleted, which snapshots both inputs' coverage in V19.
        for (int i = 0; i < 5 && "PENDING".equals(diffs.findByPair(from.getFileId(), from.getVersionId(), to.getVersionId()).get("status")); i++)
            diffWorker.runOnce(20);
        Map<String, Object> diff = diffs.findCompletedByToVersion(to.getVersionId());
        assertThat(diff).isNotNull();
        assertThat(jdbc.queryForObject("SELECT source_text_complete FROM version_diffs WHERE from_version_id=? AND to_version_id=?",
                Integer.class, from.getVersionId(), to.getVersionId())).isZero();
        Map<String, Object> delta = scans.findByVersionAndScope(to.getVersionId(), "DELTA");
        assertThat(delta).isNotNull();
        assertThat(delta.get("status")).isEqualTo("PENDING");

        // Later complete extraction cannot retroactively make this already-computed diff complete.
        filesVersions.updateTextComplete(from.getVersionId(), true);
        assertThat(filesVersions.selectTextComplete(from.getVersionId())).isTrue();
        for (int i = 0; i < 5 && "PENDING".equals(scans.findByVersionAndScope(to.getVersionId(), "DELTA").get("status")); i++)
            worker.runOnce(20);
        Map<String, Object> output = controller.getScan(ALICE, to.getFileId(), to.getVersionId(), "DELTA");
        assertThat(output).containsEntry("status", "COMPLETED").containsEntry("verdict", "UNDETERMINED")
                .containsEntry("decisionSource", "AI_UNAVAILABLE")
                .containsEntry("decisionPolicy", "AI_MODEL_UNAVAILABLE")
                .containsEntry("scope", "DELTA");
        assertThat(section(output, "ai")).containsEntry("status", "FAILED");
        assertThat((List<?>) output.get("findings")).isEmpty();
        String runId = output.get("engineRunId").toString();
        JsonNode saved = json.readTree(runs.find(runId).get("detailsJson").toString());
        assertThat(saved.path("ai").path("error").path("code").asText()).isEqualTo("INCOMPLETE_TEXT");
        assertThat(saved.path("verdict").asText()).isEqualTo("UNDETERMINED");
        assertThat(jdbc.queryForObject("SELECT source_text_complete FROM version_diffs WHERE from_version_id=? AND to_version_id=?",
                Integer.class, from.getVersionId(), to.getVersionId())).isZero();
        verify(analyzer, never()).analyze(argThat(request -> request != null && "DELTA".equals(request.scope())));
    }
}
