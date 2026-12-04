package com.docversion.ai.api;

/** Text is unmodified; hashes use UTF-8, offsets in responses use Unicode code points. */
public record AiAnalysisRequest(String schemaVersion, String requestId, String contentId,
                                String textSha256, String text, String scope) {
    public static final String SCHEMA_VERSION = "1";

    /** Do not accidentally log the request's sensitive text via record.toString(). */
    @Override public String toString() {
        return "AiAnalysisRequest[schemaVersion=" + schemaVersion + ", text=<redacted>]";
    }
}
