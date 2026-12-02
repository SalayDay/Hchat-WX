package h.Hchat.utils;

import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 轻量 XML 取值工具。
 *
 * <p>热路径（每条 AddMsg）会反复取 {@code nativeurl} / {@code type} / {@code fromusername}
 * 这类固定 tag。正则本身是常量结构，没必要每条消息重新 {@code Pattern.compile}：
 * 这里按 tag 缓存编译结果，并对缓存做上限保护——tag 也可能来自脚本插件，不能无限增长。
 * 超出上限时仍然返回本次编译的 Pattern（不缓存），语义与未命中时完全一致。
 */
public final class XmlValueReader {
    private static final Pattern PARTS = Pattern.compile("<!\\[CDATA\\[(.*?)\\]\\]>|([^<]+)", Pattern.DOTALL);
    private static final Pattern ENTITIES = Pattern.compile("&(?:amp|lt|gt|quot|apos|#[0-9]+|#x[0-9a-fA-F]+);");

    /** 缓存上限：固定 tag 只有十来个，留足余量即可，避免任意 tag 撑爆内存。 */
    private static final int MAX_CACHED_PATTERNS = 48;

    private static final ConcurrentHashMap<String, Pattern> VALUE_PATTERNS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Pattern> SECTION_PATTERNS = new ConcurrentHashMap<>();

    private XmlValueReader() {}

    /** 取 {@code <tag>…</tag>} 的值时使用的 Pattern；按 tag 复用。 */
    public static Pattern valuePattern(String tag) {
        Pattern cached = VALUE_PATTERNS.get(tag);
        if (cached != null) return cached;
        String name = Pattern.quote(tag);
        // 闭合标签以 < 为边界，占有量词避免长文本及多片段的逐字符递归回溯。
        Pattern created = Pattern.compile("<!\\[CDATA\\[.*?\\]\\]>|<!--.*?-->|<" + name
                + ">((?:<!\\[CDATA\\[.*?\\]\\]>|[^<])*+)</" + name + ">", Pattern.DOTALL);
        if (VALUE_PATTERNS.size() < MAX_CACHED_PATTERNS) {
            Pattern previous = VALUE_PATTERNS.putIfAbsent(tag, created);
            if (previous != null) return previous;
        }
        return created;
    }

    /**
     * 取 {@code <tag ...>…</tag>} 的内部片段时使用的 Pattern；按 tag 复用。
     *
     * <p>保留调用方原先「tag 原样插入」的行为（不做 {@link Pattern#quote}），
     * 以免改变既有匹配语义。
     */
    public static Pattern sectionPattern(String tag) {
        Pattern cached = SECTION_PATTERNS.get(tag);
        if (cached != null) return cached;
        Pattern created = Pattern.compile("<" + tag + "\\b[^>]*>(.*?)</" + tag + ">",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
        if (SECTION_PATTERNS.size() < MAX_CACHED_PATTERNS) {
            Pattern previous = SECTION_PATTERNS.putIfAbsent(tag, created);
            if (previous != null) return previous;
        }
        return created;
    }

    public static String getTagValue(String xml, String tag) {
        if (xml == null || xml.isEmpty() || tag == null || tag.isEmpty()) return "";
        Matcher element = valuePattern(tag).matcher(xml);
        while (element.find()) {
            if (element.group(1) == null) continue;
            Matcher parts = PARTS.matcher(element.group(1));
            StringBuilder value = new StringBuilder();
            while (parts.find()) value.append(parts.group(1) != null
                    ? parts.group(1) : decodeEntities(parts.group(2)));
            return value.toString();
        }
        return "";
    }

    private static String decodeEntities(String text) {
        Matcher entity = ENTITIES.matcher(text);
        StringBuffer result = new StringBuffer();
        while (entity.find()) {
            String token = entity.group();
            String value = token;
            switch (token) {
                case "&amp;": value = "&"; break;
                case "&lt;": value = "<"; break;
                case "&gt;": value = ">"; break;
                case "&quot;": value = "\""; break;
                case "&apos;": value = "'"; break;
                default:
                    try {
                        boolean hex = token.startsWith("&#x");
                        int code = Integer.parseInt(token.substring(hex ? 3 : 2, token.length() - 1), hex ? 16 : 10);
                        if (code == 9 || code == 10 || code == 13
                                || code >= 0x20 && code <= 0xD7FF
                                || code >= 0xE000 && code <= 0xFFFD
                                || code >= 0x10000 && code <= 0x10FFFF) {
                            value = new String(Character.toChars(code));
                        }
                    } catch (IllegalArgumentException ignored) {}
            }
            entity.appendReplacement(result, Matcher.quoteReplacement(value));
        }
        entity.appendTail(result);
        return result.toString();
    }
}
