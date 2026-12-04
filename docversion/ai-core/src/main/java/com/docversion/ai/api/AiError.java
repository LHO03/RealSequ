package com.docversion.ai.api;

/** Safe diagnostic only. Remote error messages are not reflected by the HTTP adapter. */
public record AiError(String code, String message) { }
