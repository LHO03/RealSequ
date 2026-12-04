package com.docversion.ai;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ModuleSettingsTest {
    @Test void inspectionFlagsAndPrimarySourceAreIndependentOfVersioning() {
        for (boolean dlp : new boolean[]{false, true}) {
            for (boolean ai : new boolean[]{false, true}) {
                for (boolean versioning : new boolean[]{false, true}) {
                    ModuleSettings settings = new ModuleSettings(dlp, ai, versioning);
                    assertEquals(dlp, settings.dlp());
                    assertEquals(ai, settings.ai());
                    assertEquals(versioning, settings.versioning());
                    assertEquals(dlp || ai, settings.inspectionEnabled());
                    assertEquals(ai ? "AI" : dlp ? "RULE" : "NOT_USED", settings.decisionSource());
                    assertEquals(Map.of("dlp", dlp, "ai", ai, "versioning", versioning), settings.modules());
                    assertThrows(UnsupportedOperationException.class, () -> settings.modules().put("ai", !ai));
                }
            }
        }
    }
}
