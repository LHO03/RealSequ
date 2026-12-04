package com.docversion.dlp;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeltaWindowsTest {
    @Test
    void replacementIncludesUnchangedNeighbors() {
        String newer = "A\nB\nC\nD2\nE\nF\nG\n";
        String unified = diff("@@ -1,7 +1,7 @@", " A", " B", " C", "-D", "+D2", " E", " F", " G");

        List<DeltaWindows.Window> windows = DeltaWindows.fromUnifiedDiff(unified, newer, 1);

        assertThat(windows).hasSize(1);
        assertThat(windows.get(0).startLine()).isEqualTo(3);
        assertThat(windows.get(0).endLine()).isEqualTo(5);
        assertThat(windows.get(0).text()).isEqualTo("C\nD2\nE\n");
        assertThat(windows.get(0).changedRanges()).singleElement().satisfies(change -> {
            assertThat(change.startLine()).isEqualTo(4);
            assertThat(change.endLine()).isEqualTo(4);
            assertThat(change.startUtf16()).isEqualTo(newer.indexOf("D2"));
            assertThat(change.endUtf16()).isEqualTo(newer.indexOf("E"));
        });
        assertThat(newer.substring(windows.get(0).startUtf16(), windows.get(0).endUtf16()))
                .isEqualTo(windows.get(0).text());
    }

    @Test
    void crlfAndEmojiPreserveExactTextAndCoordinateSystems() {
        String newer = "가\r\n😀\r\n비밀\r\n끝";
        String unified = diff("@@ -1,3 +1,4 @@", " 가", " 😀", "+비밀", " 끝");

        DeltaWindows.Window window = DeltaWindows.fromUnifiedDiff(unified, newer, 1).get(0);

        assertThat(window.startLine()).isEqualTo(2);
        assertThat(window.endLine()).isEqualTo(4);
        assertThat(window.text()).isEqualTo("😀\r\n비밀\r\n끝");
        assertThat(window.startUtf16()).isEqualTo(3);
        assertThat(window.startCodePoint()).isEqualTo(3);
        assertThat(window.endUtf16()).isEqualTo(newer.length());
        assertThat(window.endCodePoint()).isEqualTo(newer.codePointCount(0, newer.length()));
        assertThat(window.changedRanges()).singleElement().satisfies(change -> {
            assertThat(change.startLine()).isEqualTo(3);
            assertThat(change.endLine()).isEqualTo(3);
            assertThat(change.startUtf16()).isEqualTo(7);
            assertThat(change.endUtf16()).isEqualTo(11);
            assertThat(change.startCodePoint()).isEqualTo(6);
            assertThat(change.endCodePoint()).isEqualTo(10);
        });
    }

    @Test
    void deletionOnlyScansBothSurvivingSides() {
        String newer = "A\nB\nC\nD\nF\nG\nH\nI\n";
        String unified = diff("@@ -2,7 +2,6 @@", " B", " C", " D", "-E", " F", " G", " H");

        DeltaWindows.Window window = DeltaWindows.fromUnifiedDiff(unified, newer, 1).get(0);

        assertThat(window.startLine()).isEqualTo(3);
        assertThat(window.endLine()).isEqualTo(6);
        assertThat(window.text()).isEqualTo("C\nD\nF\nG\n");
        assertThat(window.changedRanges()).singleElement().satisfies(change -> {
            assertThat(change.startLine()).isEqualTo(4);
            assertThat(change.endLine()).isEqualTo(5);
            assertThat(change.startUtf16()).isEqualTo(newer.indexOf("D"));
            assertThat(change.endUtf16()).isEqualTo(newer.indexOf("G"));
        });
    }

    @Test
    void whitespaceOnlyAddedLineStillProducesWindow() {
        String newer = "A\n \nB\n";
        String unified = diff("@@ -1,2 +1,3 @@", " A", "+ ", " B");

        DeltaWindows.Window window = DeltaWindows.fromUnifiedDiff(unified, newer, 1).get(0);

        assertThat(window.startLine()).isEqualTo(1);
        assertThat(window.endLine()).isEqualTo(3);
        assertThat(window.text()).isEqualTo("A\n \nB\n");
    }

    @Test
    void distantChangesRemainSeparateWindows() {
        String newer = numberedLines(20, 3, "changed-3", 17, "changed-17");
        String unified = diff(
                "@@ -1,6 +1,6 @@", " line-1", " line-2", "-line-3", "+changed-3",
                " line-4", " line-5", " line-6",
                "@@ -14,7 +14,7 @@", " line-14", " line-15", " line-16", "-line-17",
                "+changed-17", " line-18", " line-19", " line-20");

        List<DeltaWindows.Window> windows = DeltaWindows.fromUnifiedDiff(unified, newer, 1);

        assertThat(windows).hasSize(2);
        assertThat(windows.get(0).startLine()).isEqualTo(2);
        assertThat(windows.get(0).endLine()).isEqualTo(4);
        assertThat(windows.get(0).text()).isEqualTo("line-2\nchanged-3\nline-4\n");
        assertThat(windows.get(1).startLine()).isEqualTo(16);
        assertThat(windows.get(1).endLine()).isEqualTo(18);
        assertThat(windows.get(1).text()).isEqualTo("line-16\nchanged-17\nline-18\n");
        assertThat(windows.get(0).changedRanges()).singleElement()
                .satisfies(change -> assertThat(change.startLine()).isEqualTo(3));
        assertThat(windows.get(1).changedRanges()).singleElement()
                .satisfies(change -> assertThat(change.startLine()).isEqualTo(17));
    }

    @Test
    void touchingPaddedWindowsAreMergedWithoutDuplicatingText() {
        String newer = numberedLines(10, 4, "changed-4", 8, "changed-8");
        String unified = diff("@@ -1,10 +1,10 @@",
                " line-1", " line-2", " line-3", "-line-4", "+changed-4",
                " line-5", " line-6", " line-7", "-line-8", "+changed-8", " line-9", " line-10");

        List<DeltaWindows.Window> windows = DeltaWindows.fromUnifiedDiff(unified, newer, 2);

        assertThat(windows).hasSize(1);
        assertThat(windows.get(0).startLine()).isEqualTo(2);
        assertThat(windows.get(0).endLine()).isEqualTo(10);
        assertThat(windows.get(0).text()).isEqualTo(newer.substring("line-1\n".length()));
        assertThat(windows.get(0).changedRanges()).extracting(DeltaWindows.ChangedRange::startLine)
                .containsExactly(4, 8);
    }

    @Test
    void touchingChangedRangesMergeEvenWhenProducedBySeparateEditBlocks() {
        String newer = "A\nB\nD\nE\n";
        String unified = diff("@@ -1,4 +1,4 @@", " A", " B", "-C", " D", "+E");

        DeltaWindows.Window window = DeltaWindows.fromUnifiedDiff(unified, newer, 1).get(0);

        assertThat(window.changedRanges()).singleElement().satisfies(change -> {
            assertThat(change.startLine()).isEqualTo(2);
            assertThat(change.endLine()).isEqualTo(4);
            assertThat(change.startUtf16()).isEqualTo(newer.indexOf("B"));
            assertThat(change.endUtf16()).isEqualTo(newer.length());
        });
    }

    @Test
    void insertionAtFirstLineClampsToDocumentStart() {
        String newer = "X\nA\nB\nC\nD\nE\nF\nG\nH\n";
        String unified = diff("@@ -1,3 +1,4 @@", "+X", " A", " B", " C");

        DeltaWindows.Window window = DeltaWindows.fromUnifiedDiff(unified, newer, 2).get(0);

        assertThat(window.startLine()).isEqualTo(1);
        assertThat(window.endLine()).isEqualTo(3);
        assertThat(window.startUtf16()).isZero();
        assertThat(window.text()).isEqualTo("X\nA\nB\n");
    }

    @Test
    void lastLineWithoutTrailingNewlineKeepsOriginalEnding() {
        String newer = "A\nB\nC\nD\nE\nF\nG\nH\nI\nZ";
        String unified = diff("@@ -7,4 +7,4 @@", " G", " H", " I", "-J", "+Z",
                "\\ No newline at end of file");

        DeltaWindows.Window window = DeltaWindows.fromUnifiedDiff(unified, newer, 2).get(0);

        assertThat(window.startLine()).isEqualTo(8);
        assertThat(window.endLine()).isEqualTo(10);
        assertThat(window.endUtf16()).isEqualTo(newer.length());
        assertThat(window.text()).isEqualTo("H\nI\nZ");
    }

    @Test
    void threePlusSignsCanBeAnActualAddedLine() {
        DeltaWindows.Window window = DeltaWindows.fromUnifiedDiff(
                diff("@@ -0,0 +1,1 @@", "+++secret"), "++secret\n", 1).get(0);

        assertThat(window.text()).isEqualTo("++secret\n");
    }

    @Test
    void rejectsEmptyTextMalformedDiffAndMismatchedNewLines() {
        assertThatThrownBy(() -> DeltaWindows.fromUnifiedDiff(diff("@@ -1,1 +1,1 @@", "-A", "+B"), "", 3))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DeltaWindows.fromUnifiedDiff(diff("not a hunk"), "B\n", 3))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DeltaWindows.fromUnifiedDiff(diff("@@ -1,1 +1,2 @@", "-A", "+B"), "B\n", 3))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DeltaWindows.fromUnifiedDiff(diff("@@ -1,1 +1,1 @@", "-A", "+wrong"), "B\n", 3))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DeltaWindows.fromUnifiedDiff(diff("@@ -1,1 +1,1 @@", "-A", "+B"), "B\n", 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static String diff(String... lines) {
        return String.join("\n", lines) + "\n";
    }

    private static String numberedLines(int count, int firstChanged, String firstValue,
                                        int secondChanged, String secondValue) {
        return IntStream.rangeClosed(1, count)
                .mapToObj(number -> number == firstChanged ? firstValue
                        : number == secondChanged ? secondValue : "line-" + number)
                .reduce("", (joined, line) -> joined + line + "\n");
    }
}
