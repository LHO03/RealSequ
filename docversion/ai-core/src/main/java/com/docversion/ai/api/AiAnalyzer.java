package com.docversion.ai.api;

/** Independent text analysis. Operational failures produce a FAILED result, never a safe verdict. */
public interface AiAnalyzer {
    AiAnalysisResult analyze(AiAnalysisRequest request);
}
