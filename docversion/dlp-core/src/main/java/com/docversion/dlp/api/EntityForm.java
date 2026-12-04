package com.docversion.dlp.api;

/** Whether an entity is completely visible in the extracted source text. */
public enum EntityForm {
    FULL,
    MASKED,
    INVALID_CANDIDATE
}
