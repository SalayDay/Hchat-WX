package h.Hchat.hooks.api.message;

import android.text.TextUtils;

import h.Hchat.hooks.api.model.WeChatParsedMessage;
import h.Hchat.hooks.api.model.WeChatMessage;
import h.Hchat.utils.KavaReflector;
import h.Hchat.utils.XmlValueReader;

import java.lang.reflect.Field;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;

/**
 * 微信消息解析 API。
 *
 * <p>本类处在 AddMsg 热路径上：每收到一条消息，{@link #parseAddMsg} 会对同一个 AddMsg
 * 类按字段名读数次到十几次。因此这里做了三处只影响开销、不影响结果的收敛：
 *
 * <ul>
 *   <li>字段解析结果按「运行时类 + 字段名」缓存，缺失也缓存（缺失同样是稳定结果），
 *       不再每条消息 {@code findFieldRecursive} 一遍继承链；</li>
 *   <li>XML 片段正则在 {@link XmlValueReader} 里按 tag 复用，不再每条消息 compile；</li>
 *   <li>红包关键字判断不再对整串做 {@code toLowerCase()} 拷贝，改用大小写不敏感匹配。</li>
 * </ul>
 */
public final class WeChatMessageParseApi {
    /** 字段缺失的占位符：ConcurrentHashMap 不能存 null，又不能每次重查继承链。 */
    private static final Object MISSING = new Object();

    // Instance lifetime follows the host API / ClassLoader. Avoid ClassValue (Android API 34).
    private final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>> fieldCache = new ConcurrentHashMap<>();
    private static final String[] CONTENT_FIELDS = {"h", "m", "i"};
    private static final String[] SOURCE_FIELDS = {"j", "k", "l", "n", "s", "t"};

    static final class AddMsgSnapshot {
        final String content, from, to, source;
        final int type;
        final long time, serverId;
        AddMsgSnapshot(String content, String from, String to, String source, int type, long time, long serverId) {
            this.content = content;
            this.from = from;
            this.to = to;
            this.source = source;
            this.type = type;
            this.time = time;
            this.serverId = serverId;
        }
    }

    public boolean isAvailable() {
        return true;
    }

    public WeChatParsedMessage parseAddMsg(Object addMsg, String selfWxId) {
        return parseSnapshot(snapshot(addMsg), selfWxId);
    }

    AddMsgSnapshot snapshot(Object addMsg) {
        if (addMsg == null) return null;
        String content = findAddMsgContent(addMsg);
        if (TextUtils.isEmpty(content)) return null;
        int type = readObjFieldInt(addMsg, "g");
        if (type <= 0) type = readObjFieldInt(addMsg, "i");
        return new AddMsgSnapshot(content, readObjFieldString(addMsg, "e"), readObjFieldString(addMsg, "f"),
                sourceField(addMsg), type, resolveCreateTimeSeconds(addMsg), resolveMsgSvrId(addMsg));
    }

    WeChatParsedMessage parseSnapshot(AddMsgSnapshot msg, String selfWxId) {
        if (msg == null) return null;
        String content = msg.content;
        String xml = extractXml(content);
        String from = normalizeUsername(msg.from);
        String to = normalizeUsername(msg.to);
        String talker = resolveTalker(from, to, selfWxId);
        if (TextUtils.isEmpty(talker) || isInvalidUsername(talker)) return null;
        String sender = resolveSender(content, xml, from, talker);
        if (isInvalidUsername(sender)) return null;
        String nativeUrl = getXmlParamByTag(xml, "nativeurl");
        if (TextUtils.isEmpty(nativeUrl) && xml != content) nativeUrl = getXmlParamByTag(content, "nativeurl");
        String exclusiveRecvUser = getXmlParamByTag(xml, "exclusive_recv_username");
        String msgSource = resolveMsgSource(msg.source, content, xml);
        boolean group = isGroupTalker(talker);
        boolean redPacket = containsRedPacketMarker(content);
        int type = msg.type > 0 ? msg.type : WeChatMessage.inferType(content);
        long createTime = msg.time;
        long msgSvrId = msg.serverId;
        return new WeChatParsedMessage(
                content, xml, from, to, sender, talker, nativeUrl, exclusiveRecvUser,
                group, redPacket, type, createTime, msgSvrId, msgSource, selfWxId);
    }

    public String extractXml(String content) {
        if (TextUtils.isEmpty(content)) return "";
        int index = content.indexOf(":\n");
        if (index > 0 && content.indexOf("<") > index) return content.substring(index + 2);
        return content;
    }

    public String getXmlParamByTag(String xml, String tag) {
        return XmlValueReader.getTagValue(xml, tag);
    }

    public String getNativeUrlParam(String url, String key) {
        if (TextUtils.isEmpty(url) || TextUtils.isEmpty(key)) return "";
        try {
            String prefix = key + "=";
            int start = url.indexOf('?');
            start = start >= 0 ? start + 1 : 0;
            while (start < url.length()) {
                int end = url.indexOf('&', start);
                if (end < 0) end = url.length();
                if (url.startsWith(prefix, start)) return url.substring(start + prefix.length(), end);
                start = end + 1;
            }
        } catch (Throwable ignored) {}
        return "";
    }

    public boolean isGroupTalker(String talker) {
        return !TextUtils.isEmpty(talker)
                && (talker.endsWith("@chatroom")
                || talker.endsWith("@im.chatroom")
                || talker.endsWith("@openim"));
    }

    public boolean containsRedPacketMarker(String text) {
        if (TextUtils.isEmpty(text)) return false;
        if (containsIgnoreCase(text, "receivehongbao")
                || containsIgnoreCase(text, "wxhb_personalreceive")
                || containsIgnoreCase(text, "/hongbao/")) {
            return true;
        }
        String nativeUrl = getXmlParamByTag(text, "nativeurl");
        if (containsIgnoreCase(nativeUrl, "receivehongbao")
                || containsIgnoreCase(nativeUrl, "wxhb")
                || containsIgnoreCase(nativeUrl, "hongbao")) {
            return true;
        }
        return "2001".equals(getXmlParamByTag(text, "type"));
    }

    public String normalizeUsername(String value) {
        if (TextUtils.isEmpty(value)) return "";
        String v = value.trim();
        while (v.endsWith("]") || v.endsWith(")") || v.endsWith("，")
                || v.endsWith(",") || v.endsWith(";") || v.endsWith("；")) {
            v = v.substring(0, v.length() - 1).trim();
        }
        int newline = v.indexOf('\n');
        if (newline > 0) v = v.substring(0, newline).trim();
        return v;
    }

    public boolean isLikelyAddMsgClass(Class<?> clazz) {
        if (clazz == null || clazz.isPrimitive() || clazz.isArray()) return false;
        if (clazz == String.class || Number.class.isAssignableFrom(clazz) || clazz == Boolean.class) {
            return false;
        }
        return hasField(clazz, "e") && hasField(clazz, "f")
                && (hasField(clazz, "h") || hasField(clazz, "m"))
                && (hasField(clazz, "g") || hasField(clazz, "i"));
    }

    public String findAddMsgContent(Object addMsg) {
        for (String fieldName : CONTENT_FIELDS) {
            String value = readTextContainerString(addMsg, fieldName);
            if (!TextUtils.isEmpty(value)) return value;
        }
        return "";
    }

    private String resolveTalker(String from, String to, String selfWxId) {
        String talker = from;
        if (isGroupTalker(to)) {
            talker = to;
        } else if (isGroupTalker(from)) {
            talker = from;
        } else if (!TextUtils.isEmpty(selfWxId) && selfWxId.equals(from) && !TextUtils.isEmpty(to)) {
            talker = to;
        }
        if (TextUtils.isEmpty(talker)) talker = to;
        return normalizeUsername(talker);
    }

    private String resolveSender(String content, String xml, String from, String talker) {
        String sender = "";
        if (isGroupTalker(talker) && !TextUtils.isEmpty(content)) {
            int prefixEnd = content.indexOf(":\n");
            if (prefixEnd > 0) sender = content.substring(0, prefixEnd);
        }
        if (TextUtils.isEmpty(sender) && !isGroupTalker(from)) sender = from;
        if (TextUtils.isEmpty(sender)) sender = getXmlParamByTag(xml, "fromusername");
        if (TextUtils.isEmpty(sender)) sender = from;
        return normalizeUsername(sender);
    }

    private boolean isInvalidUsername(String value) {
        if (TextUtils.isEmpty(value)) return true;
        return "false".equalsIgnoreCase(value)
                || "true".equalsIgnoreCase(value)
                || "0".equals(value)
                || "1".equals(value);
    }

    private long resolveCreateTimeSeconds(Object addMsg) {
        long value = chooseUnixSeconds(readObjFieldLong(addMsg, "o"), readObjFieldLong(addMsg, "q"));
        return value > 0 ? value : 0L;
    }

    private long resolveMsgSvrId(Object addMsg) {
        long valueR = readObjFieldLong(addMsg, "r");
        long valueU = readObjFieldLong(addMsg, "u");
        if (valueR > 100000L) return valueR;
        if (valueU > 100000L) return valueU;
        if (valueR > 0L) return valueR;
        return Math.max(valueU, 0L);
    }

    private String resolveMsgSource(String fieldSource, String content, String xml) {
        String fromXml = getXmlSection(xml, "msgsource");
        if (TextUtils.isEmpty(fromXml) && xml != content) fromXml = getXmlSection(content, "msgsource");
        if (!TextUtils.isEmpty(fromXml)) return "<msgsource>" + fromXml + "</msgsource>";
        return normalizeMsgSource(fieldSource);
    }

    private String sourceField(Object addMsg) {
        String source = readTextContainerString(addMsg, "p");
        if (!TextUtils.isEmpty(source)) return source;
        source = readTextContainerString(addMsg, "q");
        if (!TextUtils.isEmpty(source) && source.contains("msgsource")) return source;
        for (String fieldName : SOURCE_FIELDS) {
            String value = readTextContainerString(addMsg, fieldName);
            if (!TextUtils.isEmpty(value) && value.contains("msgsource")) return value;
        }
        return "";
    }

    private String normalizeMsgSource(String value) {
        if (TextUtils.isEmpty(value)) return "";
        String trimmed = value.trim();
        if (trimmed.contains("<msgsource")) return trimmed;
        if (trimmed.contains("<atuserlist")) return "<msgsource>" + trimmed + "</msgsource>";
        if (trimmed.contains("atuserlist")
                || trimmed.contains("notify@all")
                || trimmed.contains("announcement@all")) {
            return "<msgsource><atuserlist>" + trimmed + "</atuserlist></msgsource>";
        }
        return trimmed;
    }

    private String getXmlSection(String xml, String tag) {
        if (TextUtils.isEmpty(xml) || TextUtils.isEmpty(tag) || xml.indexOf('<') < 0) return "";
        try {
            Matcher section = XmlValueReader.sectionPattern(tag).matcher(xml);
            if (section.find()) return section.group(1);
        } catch (Throwable ignored) {}
        return "";
    }

    private long chooseUnixSeconds(long first, long second) {
        if (isUnixSeconds(first)) return first;
        if (isUnixSeconds(second)) return second;
        return 0L;
    }

    private boolean isUnixSeconds(long value) {
        return value >= 946656000L && value <= 4102444800L;
    }

    /**
     * 取「运行时类 + 字段名」对应的 Field 或 {@link #MISSING}。
     *
     * <p>只在首次遇到该组合时走 {@link KavaReflector#findFieldRecursive}；
     * 解析失败（含异常）同样写入 MISSING，避免坏类被每条消息重试。
     */
    private Object fieldFor(Class<?> clazz, String fieldName) {
        if (clazz == null || TextUtils.isEmpty(fieldName)) return MISSING;
        ConcurrentHashMap<String, Object> cache = fieldCache.computeIfAbsent(clazz, ignored -> new ConcurrentHashMap<>());
        Object cached = cache.get(fieldName);
        if (cached != null) return cached;
        Object resolved = resolveField(clazz, fieldName);
        Object previous = cache.putIfAbsent(fieldName, resolved);
        return previous != null ? previous : resolved;
    }

    private static Object resolveField(Class<?> clazz, String fieldName) {
        try {
            Field field = KavaReflector.findFieldRecursive(clazz, fieldName);
            if (field != null) {
                field.setAccessible(true);
                return field;
            }
        } catch (Throwable ignored) {}
        return MISSING;
    }

    private Object readObjField(Object obj, String fieldName) {
        if (obj == null || TextUtils.isEmpty(fieldName)) return null;
        Object cached = fieldFor(obj.getClass(), fieldName);
        if (!(cached instanceof Field)) return null;
        try {
            return ((Field) cached).get(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private String readObjFieldString(Object obj, String fieldName) {
        Object value = readObjField(obj, fieldName);
        if (value == null || value instanceof Boolean || value instanceof Number) return "";
        if (value instanceof CharSequence) return String.valueOf(value);
        Object inner = readObjField(value, "d");
        return inner != null ? String.valueOf(inner) : String.valueOf(value);
    }

    private String readTextContainerString(Object obj, String fieldName) {
        Object value = readObjField(obj, fieldName);
        if (value == null || value instanceof Boolean || value instanceof Number) return "";
        if (value instanceof CharSequence) return String.valueOf(value);
        Object inner = readObjField(value, "d");
        return inner instanceof CharSequence ? String.valueOf(inner) : "";
    }

    private int readObjFieldInt(Object obj, String fieldName) {
        long value = readObjFieldLong(obj, fieldName);
        if (value > Integer.MAX_VALUE || value < Integer.MIN_VALUE) return 0;
        return (int) value;
    }

    private long readObjFieldLong(Object obj, String fieldName) {
        Object value = readObjField(obj, fieldName);
        if (value instanceof Number) return ((Number) value).longValue();
        if (value == null) return 0L;
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private boolean hasField(Class<?> clazz, String name) {
        return fieldFor(clazz, name) instanceof Field;
    }

    /**
     * 大小写不敏感的包含判断，替代 {@code text.toLowerCase().contains(...)}：
     * 不复制整串，语义等价（needle 全为 ASCII 小写字面量）。
     */
    private static boolean containsIgnoreCase(String text, String lowerCaseNeedle) {
        if (text == null || lowerCaseNeedle == null) return false;
        int length = lowerCaseNeedle.length();
        if (length == 0) return true;
        char first = lowerCaseNeedle.charAt(0);
        char firstUpper = Character.toUpperCase(first);
        int limit = text.length() - length;
        for (int i = 0; i <= limit; i++) {
            char c = text.charAt(i);
            if ((c == first || c == firstUpper) && text.regionMatches(true, i, lowerCaseNeedle, 0, length)) return true;
        }
        return false;
    }
}
