package com.docversion.ai.api;

/** Half-open [start,end) Unicode code-point span; never contains the matched sensitive value. */
public record AiFinding(String type, int start, int end, double confidence) { }
