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
        for (HandlerEntry<?> entry : entries) {
            dispatch(event, entry.handler);
        }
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
        if (eventType == null || handler == null) return Subscription.EMPTY;
        HandlerEntry<E> entry = new HandlerEntry<>(handler, priority);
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

    private <E> void dispatch(E event, EventHandler<?> rawHandler) {
        long started = android.os.SystemClock.elapsedRealtime();
        try {
            @SuppressWarnings("unchecked")
            EventHandler<E> handler = (EventHandler<E>) rawHandler;
            handler.handleEvent(event);
        } catch (Throwable e) {
            logHandlerError(event.getClass(), rawHandler, e);
        } finally {
            reportSlowHandler(event.getClass(), rawHandler, started);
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
    private void reportSlowHandler(Class<?> eventType, EventHandler<?> handler, long started) {
        try {
            long elapsed = android.os.SystemClock.elapsedRealtime() - started;
            if (elapsed < SLOW_HANDLER_MS) return;
            long now = android.os.SystemClock.elapsedRealtime();
            Long previous = slowHandlerLogs.get(eventType);
            if (previous != null && now - previous < 10_000L) return;
            slowHandlerLogs.put(eventType, now);
            StringBuilder detail = new StringBuilder(192);
            detail.append(" 事件处理偏慢: ").append(eventType.getSimpleName())
                    .append(" handler=").append(handler.getClass().getSimpleName())
                    .append(" name=").append(handler.getClass().getName())
                    .append(" super=").append(handler.getClass().getSuperclass() == null
                            ? "-" : handler.getClass().getSuperclass().getSimpleName())
                    .append(" 耗时=").append(elapsed).append("ms");
            Class<?>[] interfaces = handler.getClass().getInterfaces();
            if (interfaces != null && interfaces.length > 0) {
                detail.append(" impl=");
                for (int i = 0; i < interfaces.length; i++) {
                    if (i > 0) detail.append(',');
                    detail.append(interfaces[i].getSimpleName());
                }
            }
            h.Hchat.utils.HLog.e(TAG + detail);
        } catch (Throwable ignored) {
            // 诊断不得影响事件派发。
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

        HandlerEntry(EventHandler<E> handler, int priority) {
            this.handler = handler;
            this.priority = priority;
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
