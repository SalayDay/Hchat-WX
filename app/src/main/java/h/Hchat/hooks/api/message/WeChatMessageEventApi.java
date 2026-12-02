package h.Hchat.hooks.api.message;

import android.text.TextUtils;

import h.Hchat.dexkit.DexFinder;
import h.Hchat.event.EventBus;
import h.Hchat.event.EventHandler;
import h.Hchat.event.Events;
import h.Hchat.hooks.api.contact.WeChatAccountApi;
import h.Hchat.hooks.api.model.WeChatParsedMessage;
import h.Hchat.hooks.core.HookRegistry;
import h.Hchat.utils.KavaReflector;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;

/**
 * 微信消息事件 API。
 */
public final class WeChatMessageEventApi {
    public interface Logger {
        void log(String message);
    }

    private final DexFinder dexFinder;
    private final WeChatAccountApi accountApi;
    private final WeChatMessageParseApi parseApi;
    private final EventBus eventBus;
    private final Logger logger;
    private volatile boolean hooked;
    private volatile boolean patHooked;
    private final ConcurrentHashMap<String, Long> recentPatEvents = new ConcurrentHashMap<>();

    private static final java.util.concurrent.atomic.AtomicLong EVENT_DROPPED =
            new java.util.concurrent.atomic.AtomicLong();
    private static final int EVENT_QUEUE_CAPACITY = 512;
    private static final LinkedBlockingQueue<Runnable> EVENT_QUEUE =
            new LinkedBlockingQueue<>(EVENT_QUEUE_CAPACITY);
    private static final ThreadPoolExecutor EVENT_EXECUTOR = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, EVENT_QUEUE,
            runnable -> {
                Thread thread = new Thread(runnable, "Hchat-EventDispatch");
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY);
                return thread;
            },
            (runnable, executor) -> {
                // 队列满时丢弃并计数：宁可漏一次事件，也不把微信消息线程拖死。
                EVENT_DROPPED.incrementAndGet();
            });

    public WeChatMessageEventApi(DexFinder dexFinder,
                                 WeChatAccountApi accountApi,
                                 WeChatMessageParseApi parseApi,
                                 EventBus eventBus,
                                 Logger logger) {
        this.dexFinder = dexFinder;
        this.accountApi = accountApi;
        this.parseApi = parseApi;
        this.eventBus = eventBus;
        this.logger = logger;
    }

    public boolean isAvailable() {
        return dexFinder != null && dexFinder.addMsgClasses != null
                && !dexFinder.addMsgClasses.isEmpty()
                && parseApi != null && eventBus != null;
    }

    public void installAddMsgHook() {
        if (!isAvailable()) return;
        if (hooked) {
            installPatMsgHook();
            return;
        }
        int count = 0;
        for (Class<?> clazz : dexFinder.addMsgClasses) {
            for (Method method : KavaReflector.declaredMethods(clazz)) {
                Class<?>[] parameterTypes = method.getParameterTypes();
                if (parameterTypes == null || parameterTypes.length == 0) continue;
                final List<Integer> addMsgArgIndexes = new ArrayList<>();
                for (int i = 0; i < parameterTypes.length; i++) {
                    if (parseApi.isLikelyAddMsgClass(parameterTypes[i])) addMsgArgIndexes.add(i);
                }
                if (addMsgArgIndexes.isEmpty()) continue;
                HookRegistry.get().hook(method, new AddMessageHooker(this, addMsgArgIndexes));
                count++;
            }
        }
        hooked = count > 0;
        log("AddMsg事件Hook: " + count);
        installPatMsgHook();
    }

    public EventBus.Subscription subscribeMessage(EventHandler<Events.MessageReceived> handler) {
        return subscribeMessage(handler, "message.api");
    }

    /**
     * 带归属标签的订阅：慢 handler 日志靠这个标签定位，R8 之后类名不可读。
     */
    public EventBus.Subscription subscribeMessage(
            EventHandler<Events.MessageReceived> handler, String owner) {
        return eventBus != null ? eventBus.subscribe(Events.MessageReceived.class, handler, 0, owner)
                : null;
    }

    public EventBus.Subscription subscribeRedPacket(EventHandler<Events.RedPacketDetected> handler) {
        return subscribeRedPacket(handler, "message.api");
    }

    public EventBus.Subscription subscribeRedPacket(
            EventHandler<Events.RedPacketDetected> handler, String owner) {
        return eventBus != null ? eventBus.subscribe(Events.RedPacketDetected.class, handler, 0, owner)
                : null;
    }

    public EventBus.Subscription subscribePat(EventHandler<Events.PatDetected> handler) {
        return subscribePat(handler, "message.api");
    }

    public EventBus.Subscription subscribePat(
            EventHandler<Events.PatDetected> handler, String owner) {
        return eventBus != null ? eventBus.subscribe(Events.PatDetected.class, handler, 0, owner)
                : null;
    }

    public void unsubscribe(EventBus.Subscription subscription) {
        if (eventBus != null) eventBus.unsubscribe(subscription);
    }

    private void dispatchAddMsg(Object addMsg) {
        final WeChatMessageParseApi.AddMsgSnapshot snapshot = parseApi.snapshot(addMsg);
        if (snapshot == null) return;
        final String account = accountApi != null ? accountApi.cachedSelfWxId() : "";
        EVENT_EXECUTOR.execute(() -> {
            try {
                String self = account;
                if (self.isEmpty() && accountApi != null) self = accountApi.selfWxId();
                WeChatParsedMessage msg = parseApi.parseSnapshot(snapshot, self);
                if (msg == null) return;
                eventBus.post(new Events.MessageReceived(msg.xml, msg.sender, msg.talker, msg.content,
                        String.valueOf(msg.type), msg.createTimeSeconds, msg.msgSvrId, msg.msgSource, msg.selfWxId));
                if (msg.redPacketMessage) eventBus.post(new Events.RedPacketDetected("WeChatMessageEventApi",
                        msg.xml, msg.sender, msg.talker, msg.nativeUrl, msg.exclusiveRecvUser));
            } catch (Throwable error) {
                log("派发消息事件失败: " + error.getMessage());
            }
        });
    }

    private void installPatMsgHook() {
        if (patHooked || dexFinder == null || dexFinder.patDisplayTemplateMethod == null
                || eventBus == null) {
            return;
        }
        HookRegistry.get().hook(dexFinder.patDisplayTemplateMethod, new PatMessageHooker(this));
        patHooked = true;
        log("拍一拍事件Hook: " + dexFinder.patDisplayTemplateMethod.getDeclaringClass().getName()
                + "#" + dexFinder.patDisplayTemplateMethod.getName());
    }

    private void dispatchPatMsg(Object patMsg, Object talkerArg) {
        try {
            if (patMsg == null) return;
            String fromUser = readFieldString(patMsg, "d");
            String pattedUser = readFieldString(patMsg, "e");
            String template = readFieldString(patMsg, "f");
            long createTime = readPatCreateTime(patMsg);
            long svrId = readPatSvrId(patMsg);
            if (TextUtils.isEmpty(fromUser) || TextUtils.isEmpty(pattedUser)) return;
            if (!isRecentPat(createTime)) return;
            String key = fromUser + ":" + pattedUser + ":" + svrId + ":" + createTime + ":" + template;
            long now = System.currentTimeMillis();
            Long previous = recentPatEvents.put(key, now);
            if (previous != null && now - previous < 300000L) return;
            cleanupPatEvents(now);
            String talker = talkerArg instanceof String ? (String) talkerArg : "";
            eventBus.post(new Events.PatDetected(
                    fromUser,
                    pattedUser,
                    template,
                    talker,
                    createTime,
                    svrId));
        } catch (Throwable e) {
            log("派发拍一拍事件失败: " + e.getMessage());
        }
    }

    private long readPatCreateTime(Object patMsg) {
        if (hasField(patMsg.getClass(), "g")) return readFieldLong(patMsg, "g");
        return readFieldLong(patMsg, "i");
    }

    private long readPatSvrId(Object patMsg) {
        if (hasField(patMsg.getClass(), "g")) return readFieldLong(patMsg, "i");
        return readFieldLong(patMsg, "n");
    }

    private boolean isRecentPat(long createTime) {
        if (createTime <= 0L) return true;
        long millis = createTime > 100000000000L ? createTime : createTime * 1000L;
        return Math.abs(System.currentTimeMillis() - millis) <= 300000L;
    }

    private String readFieldString(Object obj, String field) {
        Object value = KavaReflector.readField(obj, field);
        return value != null ? String.valueOf(value) : "";
    }

    private long readFieldLong(Object obj, String field) {
        Object value = KavaReflector.readField(obj, field);
        if (value instanceof Number) return ((Number) value).longValue();
        if (value == null) return 0L;
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private boolean hasField(Class<?> clazz, String name) {
        return KavaReflector.findFieldRecursive(clazz, name) != null;
    }

    private void cleanupPatEvents(long now) {
        if (recentPatEvents.size() < 128) return;
        recentPatEvents.entrySet().removeIf(entry -> now - entry.getValue() > 300000L);
    }

    private void log(String message) {
        if (logger != null) logger.log("[WeChatMessageEventApi] " + message);
    }

    private static final class AddMessageHooker implements XposedInterface.Hooker {
        private final WeChatMessageEventApi owner;
        private final List<Integer> indexes;
        private AddMessageHooker(WeChatMessageEventApi owner, List<Integer> indexes) {
            this.owner = owner; this.indexes = new ArrayList<>(indexes);
        }
        @Override
        public Object intercept(XposedInterface.Chain chain) throws Throwable {
            Object result = chain.proceed();
            try {
                for (int i = 0; i < indexes.size(); i++) owner.dispatchAddMsg(chain.getArg(indexes.get(i)));
            } catch (Throwable ignored) {
                // A failed module snapshot must not change the result of a completed host operation.
            }
            return result;
        }
    }

    private static final class PatMessageHooker implements XposedInterface.Hooker {
        private final WeChatMessageEventApi owner;
        private PatMessageHooker(WeChatMessageEventApi owner) { this.owner = owner; }
        @Override
        public Object intercept(XposedInterface.Chain chain) throws Throwable {
            List<Object> args = chain.getArgs();
            if (!args.isEmpty()) owner.dispatchPatMsg(args.get(0), args.size() > 1 ? args.get(1) : null);
            return chain.proceed();
        }
    }

}
