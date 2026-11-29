package h.Hchat.utils;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;

import static org.junit.Assert.*;

/** 纯 Java 合成记录回归，不依赖 Android、磁盘或真实业务日志。 */
public class LogCaptureExcerptTest {
    private static final String HEADER = "[日志摘录 excerpt]\n";
    private static final String OMITTED_HEADER = "[日志摘录 excerpt；较早内容已省略]\n";
    private static final String TRUNCATED = "[本条前部已截短]";

    @Test public void emptyRecordsReturnEmpty() {
        assertEquals("", LogCaptureExcerpt.format(Collections.emptyList(), 30, 5000));
        assertEquals("", LogCaptureExcerpt.format(Arrays.asList("", null, ""), 30, 5000));
    }

    @Test public void singleRecordIsExplicitlyAnExcerpt() {
        assertEquals(HEADER + "sample-latest",
                LogCaptureExcerpt.format(Collections.singletonList("sample-latest"), 30, 5000));
    }

    @Test public void normalRecordsKeepInputOrderAndEmbeddedNewlines() {
        List<String> lines = new LinkedList<>(Arrays.asList(
                "z-synthetic-first", "a-synthetic-second\n  detail", "synthetic-third"));
        List<String> original = new ArrayList<>(lines);
        assertEquals(HEADER + "z-synthetic-first\na-synthetic-second\n  detail\nsynthetic-third",
                LogCaptureExcerpt.format(lines, 3, 5000));
        assertEquals(original, lines);
    }

    @Test public void lineLimitKeepsTheNewestTailDespiteManyLargeOldRecords() {
        List<String> lines = new ArrayList<>();
        String largeOldRecord = repeat("synthetic-old-", 1000);
        for (int i = 0; i < 2000; i++) lines.add(largeOldRecord);
        lines.add("recent-a");
        lines.add("recent-b");
        assertEquals(OMITTED_HEADER + "recent-a\nrecent-b",
                LogCaptureExcerpt.format(lines, 2, 5000));
    }

    @Test public void characterLimitKeepsCompleteNewestRecords() {
        int budget = OMITTED_HEADER.length() + "middle\nnewest".length();
        String result = LogCaptureExcerpt.format(
                Arrays.asList(repeat("old-", 100), "middle", "newest"), 30, budget);
        assertEquals(OMITTED_HEADER + "middle\nnewest", result);
        assertEquals(budget, result.length());
        // 换成较长的省略说明后，继续从较早端腾出预算。
        int narrowerBudget = OMITTED_HEADER.length() + "newest".length();
        assertEquals(OMITTED_HEADER + "newest", LogCaptureExcerpt.format(
                Arrays.asList("old", "middle", "newest"), 30, narrowerBudget));
    }

    @Test public void exactFitIncludesMarkersAndSeparatorsWithoutFalseOmission() {
        String expected = HEADER + "alpha\nbeta";
        assertEquals(expected, LogCaptureExcerpt.format(
                Arrays.asList("alpha", "beta"), 2, expected.length()));
    }

    @Test public void oversizedNewestRecordHasAnExplicitTruncationMarkerAndItsTail() {
        String newest = repeat("synthetic-prefix-", 10000) + "newest-tail";
        int budget = OMITTED_HEADER.length() + TRUNCATED.length() + "newest-tail".length();
        String result = LogCaptureExcerpt.format(Collections.singletonList(newest), 30, budget);
        assertEquals(OMITTED_HEADER + TRUNCATED + "newest-tail", result);
        assertEquals(budget, result.length());
    }

    @Test public void utf16BudgetNeverSplitsAnEmojiSurrogatePair() {
        String newest = repeat("x", 80) + "\uD83D\uDE00Z";
        String[] tails = {"Z", "Z", "\uD83D\uDE00Z", "x\uD83D\uDE00Z"};
        for (int tailBudget = 1; tailBudget <= tails.length; tailBudget++) {
            int budget = OMITTED_HEADER.length() + TRUNCATED.length() + tailBudget;
            String result = LogCaptureExcerpt.format(Collections.singletonList(newest), 30, budget);
            assertEquals(OMITTED_HEADER + TRUNCATED + tails[tailBudget - 1], result);
            assertTrue(result.length() <= budget);
            assertPairedSurrogates(result);
        }
    }

    @Test public void tinyBudgetsReturnEmptyUntilAMarkedCompleteCodePointFits() {
        String newest = repeat("prefix", 50) + "\uD83D\uDE00";
        int overhead = OMITTED_HEADER.length() + TRUNCATED.length();
        for (int budget = 1; budget <= overhead + 1; budget++) {
            assertEquals("budget=" + budget, "", LogCaptureExcerpt.format(
                    Collections.singletonList(newest), 1, budget));
        }
        String result = LogCaptureExcerpt.format(Collections.singletonList(newest), 1, overhead + 2);
        assertEquals(OMITTED_HEADER + TRUNCATED + "\uD83D\uDE00", result);
        assertEquals(overhead + 2, result.length());
        assertPairedSurrogates(result);
    }

    @Test public void maxLinesOneKeepsOnlyTheNewestWithoutAllocatingTheWholeCharLimit() {
        assertEquals(OMITTED_HEADER + "latest", LogCaptureExcerpt.format(
                Arrays.asList("old", "middle", "latest"), 1, Integer.MAX_VALUE));
    }

    @Test public void nullListIsRejectedWhileNullAndEmptyEntriesAreSkipped() {
        try {
            LogCaptureExcerpt.format(null, 30, 5000);
            fail("A null list must be rejected");
        } catch (NullPointerException expected) {
            assertNotNull(expected.getMessage());
        }
        List<String> lines = new LinkedList<>(Arrays.asList(
                null, "", "older", null, "", "newest", "", null));
        assertEquals(HEADER + "older\nnewest", LogCaptureExcerpt.format(lines, 2, 5000));
        assertEquals(HEADER + " \t", LogCaptureExcerpt.format(
                Collections.singletonList(" \t"), 1, 5000));
    }

    @Test public void nonPositiveLimitsAreRejectedEvenForEmptyInput() {
        int[][] invalid = {{0, 5000}, {-1, 5000}, {30, 0}, {30, -1},
                {Integer.MIN_VALUE, 5000}, {30, Integer.MIN_VALUE}, {0, 0}};
        for (int[] limits : invalid) {
            try {
                LogCaptureExcerpt.format(Collections.emptyList(), limits[0], limits[1]);
                fail("Non-positive limits must be rejected");
            } catch (IllegalArgumentException expected) {
                assertNotNull(expected.getMessage());
            }
        }
    }

    private static String repeat(String text, int count) {
        StringBuilder result = new StringBuilder(text.length() * count);
        for (int i = 0; i < count; i++) result.append(text);
        return result.toString();
    }

    private static void assertPairedSurrogates(String text) {
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (Character.isHighSurrogate(current)) {
                assertTrue(i + 1 < text.length());
                assertTrue(Character.isLowSurrogate(text.charAt(++i)));
            } else {
                assertFalse(Character.isLowSurrogate(current));
            }
        }
    }
}
