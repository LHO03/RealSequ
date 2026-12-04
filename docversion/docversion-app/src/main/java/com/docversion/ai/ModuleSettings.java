package com.docversion.ai;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.util.Map;

/** Business modules are selected at startup; changing a browser control cannot enable them. */
@Component
public class ModuleSettings {
    private final boolean dlp, ai, versioning;
    public ModuleSettings(@Value("${docversion.modules.dlp:true}") boolean dlp,
                          @Value("${docversion.modules.ai:true}") boolean ai,
                          @Value("${docversion.modules.versioning:true}") boolean versioning) {
        this.dlp=dlp; this.ai=ai; this.versioning=versioning;
    }
    public boolean dlp() { return dlp; }
    public boolean ai() { return ai; }
    public boolean versioning() { return versioning; }
    public boolean inspectionEnabled() { return dlp || ai; }
    public String decisionSource() { return ai ? "AI" : dlp ? "RULE" : "NOT_USED"; }
    public Map<String,Boolean> modules() { return Map.of("dlp",dlp,"ai",ai,"versioning",versioning); }
}
