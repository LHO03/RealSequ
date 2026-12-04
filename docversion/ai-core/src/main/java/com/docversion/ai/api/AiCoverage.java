package com.docversion.ai.api;

/** Character counts are Unicode code points, not Java UTF-16 code units or tokenizer tokens. */
public record AiCoverage(boolean complete, int processedCharacters, int totalCharacters, int windows) { }
