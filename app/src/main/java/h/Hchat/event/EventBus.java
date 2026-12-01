package h.Hchat.event;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 轻量级事件总线。
 * 支持按事件类型订阅/取消，线程安全，支持优先级。
 * 事件默认在发布者线程同步回调，不做线程切换（Xposed 环境下保持可预测性）。
 */
public final class EventBus {

    private static final String TAG = "[Hchat:EventBus]";

    private static final EventBus INSTANCE = new EventBus();

    // eventType -> handlers，按优先级降序排列
    private final ConcurrentHashMap<Class<?>, CopyOnWriteArrayList<HandlerEntry<?>>> handlers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Class<?>, Object> stickyEvents = new ConcurrentHashMap<>();
    /** 事件类型 → 上次慢处理日志时间，用于 10 秒去重。 */
    private final ConcurrentHashMap<Class<?>, Long> slowHandlerLogs = new ConcurrentHashMap<>();
    /** 单个 handler 超过该耗时即记录，说明它可能拖慢微信的消息线程。 */
    private static final long SLOW_HANDLER_MS = 16L;

    /** 异步派发线程：单线程保序，避免与订阅者产生并发问题。 */
    private static final java.util.concurrent.ExecutorService ASYNC_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "Hchat-EventBus");
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY);
                return thread;
            });

    private EventBus() {}

    public static EventBus get() {
        return INSTANCE;
    }

    // ============ 发布 ============

    /** 发布事件，同步回调所有订阅者。 */
    public <E> void post(E event) {
        if (event == null) return;
        Class<?> eventClass = event.getClass();
        if (isStickyEvent(eventClass)) {
            stickyEvents.put(eventClass, event);
        }
        List<HandlerEntry<?>> entries = handlers.get(eventClass);
        if (entries == null || entries.isEmpty()) return;
        if (isAsyncEvent(eventClass)) {
            // DexReady 的订阅者会各自做 DexKit 定位/预加载，实测单个 handler 可占 200ms+。
            // 它在启动期由后台线程投递，同步执行会直接拖慢启动与消息接收，因此改为异步。
            final List<HandlerEntry<?>> snapshot = new java.util.ArrayList<>(entries);
            final E payload = event;
            boolean submitted;
            try {
                ASYNC_EXECUTOR.execute(() -> {
                    for (HandlerEntry<?> entry : snapshot) {
                        dispatch(payload, entry);
                    }
                });
                submitted = true;
            } catch (Throwable ignored) {
                submitted = false;
            }
            if (submitted) return;
        }
        for (HandlerEntry<?> entry : entries) {
            dispatch(event, entry);
        }
    }

    /** 需要异步派发的事件类型（启动期重活）。 */
    private boolean isAsyncEvent(Class<?> eventType) {
        return eventType == Events.DexReady.class;
    }

    // ============ 订阅 ============

    /**
     * 订阅事件，默认优先级 0。
     * @return Subscription，用于后续取消订阅
     */
    public <E> Subscription subscribe(Class<E> eventType, EventHandler<E> handler) {
        return subscribe(eventType, handler, 0);
    }

    /**
     * 订阅事件，带优先级。优先级越高越先执行。
     * @return Subscription，用于后续取消订阅
     */
    public <E> Subscription subscribe(Class<E> eventType, EventHandler<E> handler, int priority) {
        return subscribe(eventType, handler, priority, "");
    }

    /**
     * 订阅事件，并登记一个**可读的归属标签**（通常是 featureId）。
     *
     * 慢 handler 日志需要能直接看出是谁：release 经 R8 后类名、lambda 类名、捕获字段类型
     * 全是混淆的（曾出现 `owner=z46` 这种无法定位的输出）。订阅时由调用方给出标签，
     * 诊断就不依赖混淆名了。
     */
    public <E> Subscription subscribe(
            Class<E> eventType,
            EventHandler<E> handler,
            int priority,
            String owner
    ) {
        if (eventType == null || handler == null) return Subscription.EMPTY;
        HandlerEntry<E> entry = new HandlerEntry<>(handler, priority, owner);
        CopyOnWriteArrayList<HandlerEntry<?>> list =
                handlers.computeIfAbsent(eventType, k -> new CopyOnWriteArrayList<>());
        // 按优先级降序插入
        int insertIndex = 0;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).priority >= priority) {
                insertIndex = i + 1;
            }
        }
        if (insertIndex >= list.size()) {
            list.add(entry);
        } else {
            list.add(insertIndex, entry);
        }
        dispatchStickyIfReady(eventType, handler);
        return new Subscription(eventType, handler);
    }

    /**
     * 取消指定订阅。
     */
    public void unsubscribe(Subscription subscription) {
        if (subscription == null || subscription == Subscription.EMPTY) return;
        List<HandlerEntry<?>> entries = handlers.get(subscription.eventType);
        if (entries == null) return;
        entries.removeIf(e -> e.handler == subscription.handler);
    }

    /**
     * 取消某个类的所有订阅（用于 Feature 销毁时批量清理）。
     */
    public void unsubscribeAll(Class<?> ownerClass) {
        if (ownerClass == null) return;
        for (CopyOnWriteArrayList<HandlerEntry<?>> entries : handlers.values()) {
            entries.removeIf(e -> ownerClass.isInstance(e.handler));
        }
    }

    /**
     * 清除所有订阅（慎用，仅用于测试或模块卸载）。
     */
    public void clearAll() {
        handlers.clear();
        stickyEvents.clear();
    }

    private boolean isStickyEvent(Class<?> eventType) {
        return eventType == Events.DexReady.class;
    }

    private <E> void dispatchStickyIfReady(Class<E> eventType, EventHandler<E> handler) {
        Object event = stickyEvents.get(eventType);
        if (event == null) return;
        try {
            handler.handleEvent(eventType.cast(event));
        } catch (Throwable e) {
            logHandlerError(eventType, handler, e);
        }
    }

    private <E> void dispatch(E event, HandlerEntry<?> entry) {
        long started = android.os.SystemClock.elapsedRealtime();
        EventHandler<?> rawHandler = entry.handler;
        try {
            @SuppressWarnings("unchecked")
            EventHandler<E> handler = (EventHandler<E>) rawHandler;
            handler.handleEvent(event);
        } catch (Throwable e) {
            logHandlerError(event.getClass(), rawHandler, e);
        } finally {
            reportSlowHandler(event.getClass(), entry, started);
        }
    }

    /**
     * 订阅者在消息线程里同步执行，一旦某个 handler 卡住，微信收消息就会被拖慢。
     * 这里只在超过阈值时记录 handler 类名与耗时（10 秒去重），用于定位真实瓶颈。
     *
     * 注意：release 走 R8 之后类名是混淆的，单看 simpleName 无法定位（曾出现反查 mapping
     * 时对不上号的情况）。因此这里同时输出完整类名、父类名和实现的接口；lambda 的接口
     * 通常是订阅接口本身（如 EventHandler），配合事件类型就能缩小到具体功能。
     */
    private void reportSlowHandler(Class<?> eventType, HandlerEntry<?> entry, long started) {
        try {
            long elapsed = android.os.SystemClock.elapsedRealtime() - started;
            if (elapsed < SLOW_HANDLER_MS) return;
            long now = android.os.SystemClock.elapsedRealtime();
            Long previous = slowHandlerLogs.get(eventType);
            if (previous != null && now - previous < 10_000L) return;
            slowHandlerLogs.put(eventType, now);
            EventHandler<?> handler = entry.handler;
            StringBuilder detail = new StringBuilder(192);
            detail.append(" 事件处理偏慢: ").append(eventType.getSimpleName())
                    // 优先用订阅时登记的标签：R8 之后类名/字段类型都会被混淆，
                    // 只有调用方给的标签（featureId）稳定可读。
                    .append(" owner=").append(entry.owner.isEmpty() ? "unknown" : entry.owner)
                    .append(" handler=").append(handler.getClass().getName())
                    .append(" 耗时=").append(elapsed).append("ms");
            if (entry.owner.isEmpty()) {
                // 没登记标签时才退回混淆名与捕获字段，至少留一点线索。
                Class<?>[] interfaces = handler.getClass().getInterfaces();
                if (interfaces != null && interfaces.length > 0) {
                    detail.append(" impl=");
                    for (int i = 0; i < interfaces.length; i++) {
                        if (i > 0) detail.append(',');
                        detail.append(interfaces[i].getSimpleName());
                    }
                }
                detail.append(" captured=").append(describeCapturedOwner(handler));
            }
            h.Hchat.utils.HLog.e(TAG + detail);
        } catch (Throwable ignored) {
            // 诊断不得影响事件派发。
        }
    }

    /** 读取 lambda 捕获字段，拼出“持有者类型”摘要；读不到时返回 "-"。 */
    private String describeCapturedOwner(Object handler) {
        try {
            Class<?> clazz = handler.getClass();
            java.lang.reflect.Field[] fields = clazz.getDeclaredFields();
            if (fields == null || fields.length == 0) return "-";
            StringBuilder owners = new StringBuilder();
            int used = 0;
            for (java.lang.reflect.Field field : fields) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                if (used >= 3) break;
                Class<?> type = field.getType();
                if (type.isPrimitive() || type == String.class) continue;
                if (used > 0) owners.append(',');
                owners.append(type.getSimpleName());
                used++;
            }
            return used == 0 ? "-" : owners.toString();
        } catch (Throwable ignored) {
            return "-";
        }
    }

    private void logHandlerError(Class<?> eventType, EventHandler<?> handler, Throwable e) {
        h.Hchat.utils.HLog.e(TAG + " 处理事件异常: " + eventType.getSimpleName()
                + ", handler=" + handler.getClass().getSimpleName()
                + ", error=" + e.getMessage(), e);
    }

    // ============ 内部结构 ============

    private static final class HandlerEntry<E> {
        final EventHandler<E> handler;
        final int priority;
        /** 可读归属标签（通常是 featureId）；空串表示调用方没登记。 */
        final String owner;

        HandlerEntry(EventHandler<E> handler, int priority, String owner) {
            this.handler = handler;
            this.priority = priority;
            this.owner = owner == null ? "" : owner;
        }
    }

    /**
     * 订阅凭证，用于取消订阅。
     */
    public static final class Subscription {
        static final Subscription EMPTY = new Subscription(null, null);
        final Class<?> eventType;
        final EventHandler<?> handler;

        Subscription(Class<?> eventType, EventHandler<?> handler) {
            this.eventType = eventType;
            this.handler = handler;
        }

        public static Subscription empty() {
            return EMPTY;
        }
    }
}
