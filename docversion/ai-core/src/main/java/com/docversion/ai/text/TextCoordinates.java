package com.docversion.ai.text;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** Pure functions shared by adapters and masking code; no normalization or trimming is performed. */
public final class TextCoordinates {
    private TextCoordinates() { }

    public static void requireWellFormedUnicode(String text) {
        Objects.requireNonNull(text, "text");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i)))
                    throw new IllegalArgumentException("Text contains an unpaired surrogate");
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException("Text contains an unpaired surrogate");
            }
        }
    }

    public static String sha256(String text) {
        requireWellFormedUnicode(text);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static int codePointToUtf16(String text, int offset) {
        requireWellFormedUnicode(text);
        int count = text.codePointCount(0, text.length());
        if (offset < 0 || offset > count) throw new IllegalArgumentException("Code-point offset out of range");
        return text.offsetByCodePoints(0, offset);
    }

    /** Build once when converting many findings, avoiding a whole-text scan for every span. */
    public static int[] codePointToUtf16Offsets(String text) {
        requireWellFormedUnicode(text);
        int[] boundaries = new int[text.codePointCount(0, text.length()) + 1];
        int point = 0;
        for (int offset = 0; offset < text.length();) {
            boundaries[point++] = offset;
            offset += Character.charCount(text.codePointAt(offset));
        }
        boundaries[point] = text.length();
        return boundaries;
    }

    public static int utf16ToCodePoint(String text, int offset) {
        requireWellFormedUnicode(text);
        if (offset < 0 || offset > text.length()) throw new IllegalArgumentException("UTF-16 offset out of range");
        if (offset > 0 && offset < text.length()
                && Character.isHighSurrogate(text.charAt(offset - 1))
                && Character.isLowSurrogate(text.charAt(offset)))
            throw new IllegalArgumentException("UTF-16 offset splits a surrogate pair");
        return text.codePointCount(0, offset);
    }

    public static String substringByCodePoints(String text, int start, int end) {
        if (end < start) throw new IllegalArgumentException("Reversed span");
        return text.substring(codePointToUtf16(text, start), codePointToUtf16(text, end));
    }

    /** Completely hide a nonempty span, including short values that partial masking could disclose. */
    public static String maskedValue(String text, int start, int end) {
        if (end <= start) throw new IllegalArgumentException("Empty or reversed span");
        codePointToUtf16(text, start);
        codePointToUtf16(text, end);
        return "***";
    }
}
