package com.docversion.dlp;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Selects real text from the new version around each changed diff location.
 * Hunk context is validated but does not determine the requested padding.
 */
public final class DeltaWindows {
    private static final Pattern HUNK = Pattern.compile("@@ -(\\d+),(\\d+) \\+(\\d+),(\\d+) @@");
    private static final String NO_NEWLINE = "\\ No newline at end of file";

    private DeltaWindows() {
    }

    /** Actual changed new-version lines; deletion-only edits use their surviving neighbors. */
    public record ChangedRange(int startLine, int endLine, int startUtf16, int endUtf16,
                               int startCodePoint, int endCodePoint) {
    }

    /** Lines are one-based and inclusive; UTF-16 and code point ends are exclusive. */
    public record Window(int startLine, int endLine, int startUtf16, int endUtf16,
                         int startCodePoint, int endCodePoint, String text,
                         List<ChangedRange> changedRanges) {
        public Window {
            changedRanges = List.copyOf(changedRanges);
        }

        /** Kept for callers that construct windows directly. */
        public Window(int startLine, int endLine, int startUtf16, int endUtf16,
                      int startCodePoint, int endCodePoint, String text) {
            this(startLine, endLine, startUtf16, endUtf16,
                    startCodePoint, endCodePoint, text, List.of());
        }
    }

    /**
     * Parses a generated unified diff against the actual new-version text. Each
     * returned slice retains the source's exact line endings. A deletion-only
     * change is anchored to the surviving lines on either side of the gap.
     * Invalid or incomplete input throws rather than producing a safe-looking
     * empty scan.
     */
    public static List<Window> fromUnifiedDiff(String unifiedDiff, String newText, int contextLines) {
        if (unifiedDiff == null || unifiedDiff.isEmpty() || !unifiedDiff.endsWith("\n")) {
            throw new IllegalArgumentException("unified diff가 비어 있거나 끝나지 않았습니다");
        }
        if (newText == null || newText.isEmpty()) {
            throw new IllegalArgumentException("새 버전의 텍스트가 비어 있습니다");
        }
        if (contextLines < 1) {
            throw new IllegalArgumentException("문맥 줄 수는 1 이상이어야 합니다");
        }

        List<SourceLine> sourceLines = splitLines(newText);
        String[] diffLines = unifiedDiff.split("\n", -1);
        int limit = diffLines.length - 1; // generated diff ends in one LF
        List<LineRange> changed = new ArrayList<>();
        int previousOldEnd = 0;
        int previousNewEnd = 0;
        int index = 0;
        int hunks = 0;

        while (index < limit) {
            if (NO_NEWLINE.equals(diffLines[index])) {
                if (index != limit - 1 || hunks == 0) {
                    throw new IllegalArgumentException("개행 표시 위치가 올바르지 않습니다");
                }
                index++;
                break;
            }
            Matcher header = HUNK.matcher(diffLines[index]);
            if (!header.matches()) {
                throw new IllegalArgumentException("잘못된 diff 구간 머리글: " + (index + 1));
            }
            int oldStart = number(header, 1);
            int oldCount = number(header, 2);
            int newStart = number(header, 3);
            int newCount = number(header, 4);
            if ((oldCount > 0 && oldStart == 0) || (newCount > 0 && newStart == 0)
                    || (long) oldStart + oldCount > Integer.MAX_VALUE
                    || (long) newStart + newCount > Integer.MAX_VALUE
                    || (long) newStart + newCount - 1 > sourceLines.size()
                    || (long) newStart > sourceLines.size() + 1L
                    || oldStart < previousOldEnd || newStart < previousNewEnd) {
                throw new IllegalArgumentException("diff 구간의 줄 범위가 맞지 않습니다");
            }
            int oldCursor = oldStart;
            int newCursor = newStart;
            int changesInHunk = 0;
            index++;

            while (index < limit && !diffLines[index].startsWith("@@ ")
                    && !NO_NEWLINE.equals(diffLines[index])) {
                String entry = diffLines[index];
                if (entry.isEmpty()) {
                    throw new IllegalArgumentException("접두 기호가 없는 diff 줄입니다");
                }
                char prefix = entry.charAt(0);
                if (prefix == ' ') {
                    verifyNewLine(newText, sourceLines, newCursor, entry);
                    oldCursor++;
                    newCursor++;
                    index++;
                } else if (prefix == '+' || prefix == '-') {
                    int deletionBoundary = newCursor;
                    int firstAdded = Integer.MAX_VALUE;
                    int lastAdded = -1;
                    while (index < limit) {
                        entry = diffLines[index];
                        if (entry.isEmpty() || (entry.charAt(0) != '+' && entry.charAt(0) != '-')) {
                            break;
                        }
                        if (entry.charAt(0) == '+') {
                            verifyNewLine(newText, sourceLines, newCursor, entry);
                            firstAdded = Math.min(firstAdded, newCursor);
                            lastAdded = newCursor;
                            newCursor++;
                        } else {
                            oldCursor++;
                        }
                        index++;
                    }
                    if (lastAdded >= 0) {
                        changed.add(new LineRange(firstAdded, lastAdded));
                    } else {
                        int before = clamp(deletionBoundary - 1, sourceLines.size());
                        int after = clamp(deletionBoundary, sourceLines.size());
                        changed.add(new LineRange(Math.min(before, after), Math.max(before, after)));
                    }
                    changesInHunk++;
                } else {
                    throw new IllegalArgumentException("알 수 없는 diff 줄 접두 기호입니다");
                }
            }
            if (changesInHunk == 0 || (long) oldCursor - oldStart != oldCount
                    || (long) newCursor - newStart != newCount) {
                throw new IllegalArgumentException("diff 구간의 실제 줄 수가 머리글과 다릅니다");
            }
            previousOldEnd = oldCursor;
            previousNewEnd = newCursor;
            hunks++;
        }
        if (hunks == 0 || changed.isEmpty() || index != limit) {
            throw new IllegalArgumentException("검사할 변경 위치가 없습니다");
        }

        List<LineRange> changedMerged = mergeRanges(changed);
        List<LineRange> padded = changedMerged.stream()
                .map(range -> new LineRange(
                        (int) Math.max(1L, (long) range.start() - contextLines),
                        (int) Math.min(sourceLines.size(), (long) range.end() + contextLines)))
                .toList();
        List<LineRange> merged = mergeRanges(padded);

        List<Window> windows = new ArrayList<>(merged.size());
        int changedIndex = 0;
        for (LineRange range : merged) {
            SourceLine first = sourceLines.get(range.start() - 1);
            SourceLine last = sourceLines.get(range.end() - 1);
            List<ChangedRange> changedInWindow = new ArrayList<>();
            while (changedIndex < changedMerged.size()
                    && changedMerged.get(changedIndex).start() <= range.end()) {
                LineRange actual = changedMerged.get(changedIndex++);
                if (actual.start() < range.start() || actual.end() > range.end()) {
                    throw new IllegalArgumentException("변경 줄이 검사 창 밖에 있습니다");
                }
                SourceLine actualFirst = sourceLines.get(actual.start() - 1);
                SourceLine actualLast = sourceLines.get(actual.end() - 1);
                changedInWindow.add(new ChangedRange(actual.start(), actual.end(),
                        actualFirst.startUtf16(), actualLast.endUtf16(),
                        actualFirst.startCodePoint(), actualLast.endCodePoint()));
            }
            windows.add(new Window(range.start(), range.end(), first.startUtf16(), last.endUtf16(),
                    first.startCodePoint(), last.endCodePoint(),
                    newText.substring(first.startUtf16(), last.endUtf16()), changedInWindow));
        }
        if (changedIndex != changedMerged.size()) {
            throw new IllegalArgumentException("일부 변경 줄의 검사 창이 없습니다");
        }
        return List.copyOf(windows);
    }

    private static List<LineRange> mergeRanges(List<LineRange> ranges) {
        List<LineRange> sorted = ranges.stream()
                .sorted(Comparator.comparingInt(LineRange::start).thenComparingInt(LineRange::end))
                .toList();
        List<LineRange> merged = new ArrayList<>();
        for (LineRange range : sorted) {
            if (!merged.isEmpty() && (long) range.start() <= (long) merged.get(merged.size() - 1).end() + 1) {
                LineRange last = merged.remove(merged.size() - 1);
                merged.add(new LineRange(last.start(), Math.max(last.end(), range.end())));
            } else {
                merged.add(range);
            }
        }
        return List.copyOf(merged);
    }

    private static int number(Matcher header, int group) {
        try {
            return Integer.parseInt(header.group(group));
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("diff 줄 번호가 범위를 넘었습니다", invalid);
        }
    }

    private static int clamp(int line, int lineCount) {
        return Math.max(1, Math.min(lineCount, line));
    }

    private static void verifyNewLine(String text, List<SourceLine> lines, int lineNumber, String entry) {
        if (lineNumber < 1 || lineNumber > lines.size()) {
            throw new IllegalArgumentException("diff의 새 버전 줄이 본문 밖에 있습니다");
        }
        SourceLine line = lines.get(lineNumber - 1);
        int length = entry.length() - 1;
        if (length != line.contentEndUtf16() - line.startUtf16()
                || !text.regionMatches(line.startUtf16(), entry, 1, length)) {
            throw new IllegalArgumentException("diff 줄이 새 버전 본문과 일치하지 않습니다");
        }
    }

    private static List<SourceLine> splitLines(String text) {
        List<SourceLine> result = new ArrayList<>();
        int index = 0;
        int codePoints = 0;
        while (index < text.length()) {
            int start = index;
            int startCodePoint = codePoints;
            while (index < text.length() && text.charAt(index) != '\r' && text.charAt(index) != '\n') {
                index++;
            }
            int contentEnd = index;
            codePoints += text.codePointCount(start, contentEnd);
            if (index < text.length()) {
                if (text.charAt(index) == '\r' && index + 1 < text.length()
                        && text.charAt(index + 1) == '\n') {
                    index += 2;
                    codePoints += 2;
                } else {
                    index++;
                    codePoints++;
                }
            }
            result.add(new SourceLine(start, contentEnd, index, startCodePoint, codePoints));
        }
        return result;
    }

    private record SourceLine(int startUtf16, int contentEndUtf16, int endUtf16,
                              int startCodePoint, int endCodePoint) {
    }

    private record LineRange(int start, int end) {
    }
}
