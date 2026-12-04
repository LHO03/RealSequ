package com.docversion.web;

import com.docversion.ai.DlpPolicyEngine;
import com.docversion.ai.InspectionCoordinator;
import com.docversion.ai.ModuleSettings;
import com.docversion.ai.http.RemoteAiAnalyzer;
import com.docversion.mapper.InspectionRunMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class AiControllerModulesTest {
    private final RemoteAiAnalyzer analyzer = mock(RemoteAiAnalyzer.class);
    private final InspectionCoordinator coordinator = mock(InspectionCoordinator.class);

    private AiController controller(boolean dlp) {
        when(coordinator.policyMode()).thenReturn("ENFORCE");
        return new AiController(new ModuleSettings(dlp, true, true), analyzer, coordinator,
                mock(InspectionRunMapper.class), new ObjectMapper());
    }

    @Test void contextModelUsesAiAndRulesWithShadowPolicyEvenWhenEnforceConfigured() {
        when(analyzer.health()).thenReturn(Map.of("status", "UP",
                "model", Map.of("modelId", "google-bert/bert-base-multilingual-cased")));
        Map<String,Object> modules = controller(true).modules();
        assertEquals("AI_AND_RULE", modules.get("decisionMode"));
        assertEquals(InspectionCoordinator.CONTEXT_POLICY, modules.get("decisionPolicy"));
        assertEquals("SHADOW", modules.get("policyMode"));
    }

    @Test void contextModelWithoutDlpReportsAiOnlyMode() {
        when(analyzer.health()).thenReturn(Map.of("status", "UP",
                "model", Map.of("modelId", "google-bert/bert-base-multilingual-cased")));
        Map<String,Object> modules = controller(false).modules();
        assertEquals("AI_CONTEXT_ONLY", modules.get("decisionMode"));
        assertEquals(InspectionCoordinator.CONTEXT_POLICY, modules.get("decisionPolicy"));
        assertEquals("SHADOW", modules.get("policyMode"));
    }

    @Test void legacyModelKeepsConfiguredEnforcement() {
        when(analyzer.health()).thenReturn(Map.of("status", "UP",
                "model", Map.of("modelId", "kakaobank/kf-deberta-base")));
        Map<String,Object> modules = controller(true).modules();
        assertEquals("DLP_POLICY", modules.get("decisionMode"));
        assertEquals(DlpPolicyEngine.VERSION, modules.get("decisionPolicy"));
        assertEquals("ENFORCE", modules.get("policyMode"));
    }

    @Test void downServiceHasNeutralModeAndPolicy() {
        when(analyzer.health()).thenThrow(new IllegalStateException("unavailable"));
        Map<String,Object> modules = controller(true).modules();
        assertEquals("AI_UNAVAILABLE", modules.get("decisionMode"));
        assertEquals("AI_MODEL_UNAVAILABLE", modules.get("decisionPolicy"));
        assertEquals("SHADOW", modules.get("policyMode"));
        assertEquals("DOWN", ((Map<?,?>) modules.get("aiService")).get("status"));
    }

    @Test void unknownOrMissingModelIdentityHasNeutralModeAndPolicy() {
        AiController controller = controller(true);
        for (Map<String,Object> health : java.util.List.of(
                Map.<String,Object>of("status", "UP", "model", Map.of("modelId", "unknown/model")),
                Map.<String,Object>of("status", "STARTING"))) {
            when(analyzer.health()).thenReturn(health);
            Map<String,Object> modules = controller.modules();
            assertEquals("AI_UNAVAILABLE", modules.get("decisionMode"));
            assertEquals("AI_MODEL_UNAVAILABLE", modules.get("decisionPolicy"));
            assertEquals("SHADOW", modules.get("policyMode"));
        }
    }
}
