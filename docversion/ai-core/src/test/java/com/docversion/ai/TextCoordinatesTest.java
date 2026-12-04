package com.docversion.ai;

import com.docversion.ai.api.AiAnalysisRequest;
import com.docversion.ai.text.TextCoordinates;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TextCoordinatesTest {
    @Test void positionsRoundTripWithoutChangingText() {
        String text = "한😀e\u0301\r\n010-1234-5678";
        int length = text.codePointCount(0, text.length());
        int[] boundaries = TextCoordinates.codePointToUtf16Offsets(text);
        assertEquals(length + 1, boundaries.length);
        for (int point = 0; point <= length; point++) {
            int utf16 = TextCoordinates.codePointToUtf16(text, point);
            assertEquals(utf16, boundaries[point]);
            assertEquals(point, TextCoordinates.utf16ToCodePoint(text, utf16));
        }
        assertEquals(3, TextCoordinates.codePointToUtf16(text, 2));
        assertThrows(IllegalArgumentException.class, () -> TextCoordinates.utf16ToCodePoint(text, 2));
        assertEquals("😀e\u0301", TextCoordinates.substringByCodePoints(text, 1, 4));
        assertNotEquals(TextCoordinates.sha256("é"), TextCoordinates.sha256("e\u0301"));
    }

    @Test void malformedUnicodeAndBoundsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> TextCoordinates.sha256("\uD83D"));
        assertThrows(IllegalArgumentException.class, () -> TextCoordinates.sha256("\uDE00"));
        assertThrows(IllegalArgumentException.class, () -> TextCoordinates.codePointToUtf16("a", 2));
        assertThrows(IllegalArgumentException.class, () -> TextCoordinates.codePointToUtf16("a", -1));
        assertThrows(IllegalArgumentException.class, () -> TextCoordinates.utf16ToCodePoint("a", 2));
        assertThrows(IllegalArgumentException.class, () -> TextCoordinates.substringByCodePoints("a", 1, 0));
        assertEquals(0, TextCoordinates.codePointToUtf16("", 0));
        assertArrayEquals(new int[]{0}, TextCoordinates.codePointToUtf16Offsets(""));
    }

    @Test void maskingNeverExposesShortValuesOrSurrogateFragments() {
        assertEquals("***", TextCoordinates.maskedValue("😀1", 0, 1));
        assertEquals("***", TextCoordinates.maskedValue("😀1", 1, 2));
        assertThrows(IllegalArgumentException.class, () -> TextCoordinates.maskedValue("a", 0, 0));
        assertThrows(IllegalArgumentException.class, () -> TextCoordinates.maskedValue("a", 0, 2));
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", TextCoordinates.sha256(""));
        assertFalse(new AiAnalysisRequest("1", "r", "c", "h", "sensitive-value", "FULL")
                .toString().contains("sensitive-value"));
    }
}
