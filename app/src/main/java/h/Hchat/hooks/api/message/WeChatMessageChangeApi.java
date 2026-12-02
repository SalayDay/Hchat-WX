package h.Hchat.hooks.api.message;

import android.content.ContentValues;
import android.text.TextUtils;

import h.Hchat.hooks.api.contact.WeChatAccountApi;
import h.Hchat.hooks.api.model.DatabaseChange;
import h.Hchat.hooks.api.model.WeChatMessage;
import h.Hchat.hooks.api.runtime.WeChatDatabaseListenerApi;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * message 表变更监听 API。
 */
public final class WeChatMessageChangeApi {
    public interface Logger {
        void log(String message);
    }

    public interface Listener {
        void onMessageChanged(MessageChange change);
    }

    public static final class MessageChange {
        public final DatabaseChange databaseChange;
        public final WeChatMessage message;

        private MessageChange(DatabaseChange databaseChange, WeChatMessage message) {
            this.databaseChange = databaseChange;
            this.message = message;
        }

        public String operation() {
            return databaseChange != null ? databaseChange.operation : "";
        }

        public boolean isInsert() {
            return databaseChange != null && databaseChange.isInsert();
        }

        public boolean isUpdate() {
            return databaseChange != null && databaseChange.isUpdate();
        }

        public boolean isDelete() {
            return databaseChange != null && databaseChange.isDelete();
        }
    }

    public final class Subscription {
        private final Listener listener;
        private volatile boolean active = true;

        private Subscription(Listener listener) {
            this.listener = listener;
        }

        public void unsubscribe() {
            if (!active) return;
            active = false;
            listeners.remove(listener);
        }

        public boolean isActive() {
            return active;
        }
    }

    /**
     * 判断 INSERT 快照是否足以直接建消息的列集。
     *
     * 这里不包含 msgSource：{@code WeChatMessageStoreApi} 的查询投影里没有这一列，
     * 若把它当成必备列，会把本来带着 msgSource 的完整快照逼去读库，
     * 反而丢掉 msgSource。其余列与查询投影一致。
     */
    private static final String[] STORED_COLUMNS = {
            "msgSvrId", "type", "status", "isSend", "createTime", "talker",
            "content", "imgPath", "reserved", "transContent", "flag"
    };

    private final WeChatDatabaseListenerApi databaseListenerApi;
    private final WeChatMessageStoreApi messageStoreApi;
    private final WeChatAccountApi accountApi;
    private final Logger logger;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private volatile boolean installed;

    public WeChatMessageChangeApi(WeChatDatabaseListenerApi databaseListenerApi,
                                  WeChatMessageStoreApi messageStoreApi,
                                  Logger logger) {
        this(databaseListenerApi, messageStoreApi, null, logger);
    }

    public WeChatMessageChangeApi(WeChatDatabaseListenerApi databaseListenerApi,
                                  WeChatMessageStoreApi messageStoreApi,
                                  WeChatAccountApi accountApi,
                                  Logger logger) {
        this.databaseListenerApi = databaseListenerApi;
        this.messageStoreApi = messageStoreApi;
        this.accountApi = accountApi;
        this.logger = logger;
    }

    public boolean isAvailable() {
        return databaseListenerApi != null && databaseListenerApi.isAvailable();
    }

    public boolean isInstalled() {
        return installed;
    }

    public Subscription subscribe(Listener listener) {
        if (listener == null) return null;
        listeners.addIfAbsent(listener);
        return new Subscription(listener);
    }

    public void unsubscribe(Listener listener) {
        if (listener != null) listeners.remove(listener);
    }

    public synchronized void install() {
        if (installed || databaseListenerApi == null) return;
        databaseListenerApi.install();
        if (!databaseListenerApi.isOperational()) {
            log("消息变更监听未就绪: databaseHooks="
                    + databaseListenerApi.hookedMethodCount()
                    + " wrapperHooks="
                    + databaseListenerApi.hookedWrapperMutationMethodCount()
                    + " wrapperInserts="
                    + databaseListenerApi.hookedWrapperInsertMethodCount());
            return;
        }
        databaseListenerApi.subscribe(this::onDatabaseChanged);
        installed = true;
        log("消息变更监听已安装");
    }

    private void onDatabaseChanged(DatabaseChange change) {
        if (change == null || !isMessageTable(change.table)) return;
        // 没有订阅者时不解析消息对象：避免白跑一次数据库查询。
        if (listeners.isEmpty()) return;
        WeChatMessage message = resolveMessage(change);
        MessageChange event = new MessageChange(change, message);
        for (Listener listener : listeners) {
            try {
                listener.onMessageChanged(event);
            } catch (Throwable e) {
                log("消息变更回调失败: " + e.getMessage());
            }
        }
    }

    private boolean isMessageTable(String table) {
        if (TextUtils.isEmpty(table)) return false;
        String lower = table.toLowerCase(java.util.Locale.US);
        return "message".equals(lower)
                || lower.startsWith("message_")
                || lower.endsWith("_message");
    }

    /**
     * INSERT 的 ContentValues 往往只带「应用显式写入」的列：
     * 列缺失、库默认值、列名别名都会让直接构造的消息丢字段
     * （例如 isSend/createTime 为 0，消息方向、时间全错）。
     *
     * 因此只有「核心字段全部命中」时才直接用快照；否则回去读库。
     * 读库也失败时才退化为快照构造，保证事件本身不丢。
     */
    private WeChatMessage resolveMessage(DatabaseChange change) {
        long msgId = resolveMsgId(change);
        ContentValues values = change.values;
        if (msgId > 0 && messageStoreApi != null) {
            if (values != null && hasCoreStoredFields(values)) {
                return messageFromValues(values, msgId);
            }
            WeChatMessage stored = messageStoreApi.getMessageById(msgId);
            if (stored != null) return stored;
        }
        return values != null ? messageFromValues(values, msgId) : null;
    }

    /** 直接从 ContentValues 建消息时，必须存在的核心列。 */
    private static boolean hasCoreStoredFields(ContentValues values) {
        // 与 WeChatMessage 实体字段一一对应：缺任何一列都说明这是
        // 部分行或库会补默认值，必须回去读库。
        for (String column : STORED_COLUMNS) {
            if (!values.containsKey(column)) return false;
        }
        return true;
    }

    private WeChatMessage messageFromValues(ContentValues values, long msgId) {
        return new WeChatMessage(
                msgId,
                longValue(values, "msgSvrId"),
                intValue(values, "type"),
                intValue(values, "status"),
                intValue(values, "isSend"),
                longValue(values, "createTime"),
                str(values, "talker"),
                str(values, "content"),
                str(values, "imgPath"),
                str(values, "reserved"),
                str(values, "transContent"),
                intValue(values, "flag"),
                str(values, "msgSource"),
                selfWxId());
    }

    private String selfWxId() {
        return accountApi != null ? accountApi.selfWxId() : "";
    }

    private long resolveMsgId(DatabaseChange change) {
        if (change == null) return 0L;
        long msgId = longValue(change.values, "msgId");
        if (msgId > 0) return msgId;
        msgId = longValue(change.values, "msgid");
        if (msgId > 0) return msgId;
        msgId = longValue(change.values, "_id");
        if (msgId > 0) return msgId;
        msgId = longValue(change.values, "rowid");
        if (msgId > 0) return msgId;
        if (change.isInsert() && change.result > 0) return change.result;
        return msgIdFromWhere(change.whereClause, change.whereArgs);
    }

    private long msgIdFromWhere(String whereClause, String[] whereArgs) {
        if (TextUtils.isEmpty(whereClause) || whereArgs == null || whereArgs.length == 0) return 0L;
        if (!containsAsciiIgnoreCase(whereClause, "msgid")) return 0L;
        for (String arg : whereArgs) {
            if (TextUtils.isEmpty(arg)) continue;
            try {
                long value = Long.parseLong(arg);
                if (value > 0) return value;
            } catch (Throwable ignored) {}
        }
        return 0L;
    }

    private static boolean containsAsciiIgnoreCase(String source, String needle) {
        if (source == null || needle == null || needle.isEmpty() || source.length() < needle.length()) return false;
        int limit = source.length() - needle.length();
        for (int i = 0; i <= limit; i++) {
            boolean match = true;
            for (int j = 0; j < needle.length(); j++) {
                char actual = source.charAt(i + j);
                char wanted = needle.charAt(j);
                if (actual == wanted) continue;
                if (actual >= 'A' && actual <= 'Z') actual = (char) (actual + 32);
                if (actual != wanted) { match = false; break; }
            }
            if (match) return true;
        }
        return false;
    }

    private static String str(ContentValues values, String key) {
        if (values == null || TextUtils.isEmpty(key) || !values.containsKey(key)) return "";
        Object value = values.get(key);
        return value != null ? String.valueOf(value) : "";
    }

    private static int intValue(ContentValues values, String key) {
        Long value = longBox(values, key);
        return value != null ? value.intValue() : 0;
    }

    private static long longValue(ContentValues values, String key) {
        Long value = longBox(values, key);
        return value != null ? value : 0L;
    }

    private static Long longBox(ContentValues values, String key) {
        if (values == null || TextUtils.isEmpty(key) || !values.containsKey(key)) return null;
        try {
            return values.getAsLong(key);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void log(String message) {
        if (logger != null) logger.log("[WeChatMessageChangeApi] " + message);
    }
}
