package com.docversion.ai.api;

import java.util.List;

/** Confidence is a model output, not a rule score or checksum verification flag. */
public record AiAnalysisResult(String schemaVersion, String requestId, String textSha256,
                               String status, String coordinateSystem, AiCoverage coverage,
                               AiModelInfo model, List<AiFinding> findings, AiError error) {
    public static final String COORDINATE_SYSTEM = "UNICODE_CODE_POINT";
    public AiAnalysisResult {
        if (findings != null) findings = List.copyOf(findings);
    }
}
