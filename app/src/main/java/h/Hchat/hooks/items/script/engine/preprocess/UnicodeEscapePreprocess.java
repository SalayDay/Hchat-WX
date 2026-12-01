package h.Hchat.hooks.items.script.engine.preprocess;

/**
 * 把字符串/字符字面量里的 Unicode 转义序列转成真实字符。
 *
 * <p>Java 编译器在词法分析**之前**就处理了 Unicode 转义，所以用四位十六进制写法表示的
 * emoji（例如彩虹图标由两个代理项组成）在 javac 眼里就是两个真实字符。BeanShell 的解析器
 * 没有这一步，遇到这种写法会直接报 {@code EvalError: invalid unicode escape}——插件里用
 * 这种方式写 emoji 的很多（例如「日历」插件的天气图标），表现为整个插件加载失败。
 *
 * <p>这里在预处理阶段把字面量内的转义序列换成真实字符，语义与 javac 一致；注释、转义反斜杠
 * （连续两个反斜杠再跟 u）保持原样，不误改。
 *
 * <p>注意：本文件里的注释不能用单个反斜杠紧接 u 的写法描述该转义，否则 javac 会把它当成
 * 真转义去解析并报 “非法的 Unicode 逃逸”。所以注释统一用“反斜杠 + u”描述。
 */
public final class UnicodeEscapePreprocess {
    /** 需要识别的转义前缀：反斜杠 + u。 */
    private static final String ESCAPE_PREFIX = "\\u";

    private UnicodeEscapePreprocess() {
    }

    public static String rewrite(String source) {
        if (source == null || source.indexOf(ESCAPE_PREFIX) < 0) return source;

        final int len = source.length();
        StringBuilder out = new StringBuilder(len + 16);
        int i = 0;
        while (i < len) {
            char ch = source.charAt(i);

            if (ch == '/' && i + 1 < len) {
                char next = source.charAt(i + 1);
                if (next == '/') {
                    int end = i + 2;
                    while (end < len) {
                        char c = source.charAt(end);
                        if (c == '\n' || c == '\r') break;
                        end++;
                    }
                    out.append(source, i, end);
                    i = end;
                    continue;
                }
                if (next == '*') {
                    int end = source.indexOf("*/", i + 2);
                    if (end < 0) {
                        out.append(source, i, len);
                        break;
                    }
                    out.append(source, i, end + 2);
                    i = end + 2;
                    continue;
                }
            }

            if (ch == '"' || ch == '\'') {
                int end = findLiteralEnd(source, i + 1, ch);
                out.append(ch);
                appendLiteral(source, i + 1, end, out);
                if (end < len) {
                    out.append(source.charAt(end));
                    i = end + 1;
                } else {
                    i = len;
                }
                continue;
            }

            out.append(ch);
            i++;
        }
        return out.toString();
    }

    /** 返回字面量结束引号的下标；未闭合则返回 {@code len}。 */
    private static int findLiteralEnd(String source, int from, char quote) {
        final int len = source.length();
        int i = from;
        while (i < len) {
            char c = source.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == quote) return i;
            if (c == '\n' || c == '\r') return len;
            i++;
        }
        return len;
    }

    /** 逐字符复制字面量内容，把四位十六进制转义转成真实字符。 */
    private static void appendLiteral(String source, int from, int to, StringBuilder out) {
        int i = from;
        while (i < to) {
            char c = source.charAt(i);
            if (c == '\\' && i + 1 < to) {
                // Java 允许重复写 u（反斜杠后多个 u 再接四位十六进制），这里一并识别。
                int hexStart = i + 1;
                while (hexStart < to && source.charAt(hexStart) == 'u') hexStart++;
                if (hexStart > i + 1 && hexStart + 4 <= to) {
                    int value = parseHex4(source, hexStart);
                    if (value >= 0) {
                        out.append((char) value);
                        i = hexStart + 4;
                        continue;
                    }
                }
                // 其余转义对原样保留（含转义反斜杠再接 u 的写法）。
                out.append(c).append(source.charAt(i + 1));
                i += 2;
                continue;
            }
            out.append(c);
            i++;
        }
    }

    private static int parseHex4(String source, int start) {
        int value = 0;
        for (int offset = 0; offset < 4; offset++) {
            char c = source.charAt(start + offset);
            int digit;
            if (c >= '0' && c <= '9') {
                digit = c - '0';
            } else if (c >= 'a' && c <= 'f') {
                digit = c - 'a' + 10;
            } else if (c >= 'A' && c <= 'F') {
                digit = c - 'A' + 10;
            } else {
                return -1;
            }
            value = (value << 4) | digit;
        }
        return value;
    }
}