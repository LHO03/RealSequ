package com.docversion.ai.api;

/** Exact model/tokenizer/checkpoint provenance reported by the analysis service. */
public record AiModelInfo(String modelId, String revision, String checkpointSha256,
                          double threshold, String tokenizerVersion) { }
