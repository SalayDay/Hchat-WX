package h.Hchat.utils;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.ListIterator;
import java.util.Objects;

/** 仅格式化最近日志摘录，不读取磁盘或改变全文采集语义。 */
public final class LogCaptureExcerpt {
    private static final String HEADER = "[日志摘录 excerpt]\n";
    private static final String OMITTED_HEADER = "[日志摘录 excerpt；较早内容已省略]\n";
    private static final String TRUNCATED = "[本条前部已截短]";

    private LogCaptureExcerpt() {}

    /**
     * 按输入顺序返回最新尾部，最多含 maxLines 条非空原记录（多行字符串仍算一条）。
     * null/空字符串条目跳过，空输入返回空；不排序、不改写原记录或输入列表。
     * maxChars 按 UTF-16 String.length() 计算，包含标记和记录间的换行。
     * 优先保留最新完整记录；仅最新单条仍放不下时，带截短标记保留其尾部，
     * 不拆开已有的 Unicode 代理对。预算不足以容纳完整标记和至少一个完整码点时返回空。
     * 只保留有界尾部引用并拼接最终输出，不拼接全部历史 payload；输入应为稳定快照。
     *
     * @throws NullPointerException lines 为 null
     * @throws IllegalArgumentException maxLines 或 maxChars 小于等于 0
     */
    public static String format(List<String> lines, int maxLines, int maxChars) {
        Objects.requireNonNull(lines, "lines");
        if (maxLines <= 0 || maxChars <= 0) {
            throw new IllegalArgumentException("maxLines and maxChars must be positive");
        }
        if (maxChars <= HEADER.length()) return "";

        int contentBudget = maxChars - HEADER.length();
        Deque<String> selected = new ArrayDeque<>();
        int contentChars = 0;
        boolean omitted = false;
        ListIterator<String> iterator = lines.listIterator(lines.size());
        while (iterator.hasPrevious()) {
            String line = iterator.previous();
            if (line == null || line.isEmpty()) continue;
            if (selected.isEmpty()) {
                selected.addFirst(line);
                contentChars = line.length();
                if (contentChars > contentBudget) {
                    omitted = true;
                    break;
                }
            } else {
                if (selected.size() == maxLines
                        || line.length() > contentBudget - contentChars - 1) {
                    omitted = true;
                    break;
                }
                selected.addFirst(line);
                contentChars += 1 + line.length();
            }
        }
        if (selected.isEmpty()) return "";

        String header = omitted ? OMITTED_HEADER : HEADER;
        int remaining = maxChars - header.length();
        if (remaining <= 0) return "";
        // 省略说明也占预算；只从所选尾部的较早端移除，最新记录始终优先。
        while (selected.size() > 1 && contentChars > remaining) {
            contentChars -= selected.removeFirst().length() + 1;
        }
        String newest = selected.getLast();
        if (newest.length() > remaining) {
            int tailBudget = remaining - TRUNCATED.length();
            if (tailBudget <= 0) return "";
            int start = newest.length() - tailBudget;
            if (start > 0 && Character.isLowSurrogate(newest.charAt(start))
                    && Character.isHighSurrogate(newest.charAt(start - 1))) {
                start++;
            }
            if (start == newest.length()) return "";
            StringBuilder result = new StringBuilder(maxChars);
            result.append(header).append(TRUNCATED).append(newest, start, newest.length());
            return result.toString();
        }

        StringBuilder result = new StringBuilder(header.length() + contentChars);
        result.append(header);
        boolean first = true;
        for (String line : selected) {
            if (!first) result.append('\n');
            result.append(line);
            first = false;
        }
        return result.toString();
    }
}
