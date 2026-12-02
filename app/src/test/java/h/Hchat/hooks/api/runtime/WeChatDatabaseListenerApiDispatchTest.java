package h.Hchat.hooks.api.runtime;

import h.Hchat.hooks.api.model.DatabaseChange;

import org.junit.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 数据库变更派发回归：容量、FIFO、以及「非 message 表也要投递」。
 *
 * <p>全部事件都从真正的入口 {@code dispatchIfSuccessful} 走一遍，因此能覆盖
 * 之前把 rconversation / rcontact / chatroom 整体吞掉的那段表名门禁。
 * 只用到 JVM 与 android.jar 的类型解析，不调用任何 Android 方法。
 */
public class WeChatDatabaseListenerApiDispatchTest {

    private static Method gateMethod() throws Exception {
        Method gate = WeChatDatabaseListenerApi.class.getDeclaredMethod(
                "dispatchIfSuccessful", String.class, Method.class, Object[].class, Object.class);
        gate.setAccessible(true);
        return gate;
    }

    private static Method anyMutationMethod() throws Exception {
        return DatabaseChange.class.getDeclaredMethod("isInsert");
    }

    private static void dispatch(
            WeChatDatabaseListenerApi api,
            Method gate,
            Method mutation,
            String operation,
            Object[] args,
            long result
    ) throws Exception {
        try {
            gate.invoke(api, operation, mutation, args, result);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
        }
    }

    private static void insert(WeChatDatabaseListenerApi api, Method gate, Method mutation, String table, long rowId)
            throws Exception {
        dispatch(api, gate, mutation, DatabaseChange.INSERT, new Object[] {table}, rowId);
    }

    @Test
    public void queueIsBoundedAndRejectsNewestWhenFull() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        WeChatDatabaseListenerApi api = new WeChatDatabaseListenerApi(null, message -> { });
        api.subscribe(change -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        Method gate = gateMethod();
        Method mutation = anyMutationMethod();
        try {
            for (int i = 0; i < 4000; i++) {
                insert(api, gate, mutation, "message", i + 1L);
            }
            WeChatDatabaseListenerApi.DispatchStats stats = api.dispatchStats();
            assertTrue("队列不得超过容量: " + stats.queued + "/" + stats.capacity,
                    stats.queued <= stats.capacity);
            assertTrue("超过容量后必须记录丢弃: dropped=" + stats.dropped, stats.dropped > 0);
            assertTrue("健康标记应反映丢弃: healthy=" + stats.healthy(), !stats.healthy());
        } finally {
            release.countDown();
        }
    }

    @Test
    public void keepsFifoOrderOfAcceptedEvents() throws Exception {
        int total = 40;
        CountDownLatch done = new CountDownLatch(total);
        List<Long> received = Collections.synchronizedList(new ArrayList<Long>());
        WeChatDatabaseListenerApi api = new WeChatDatabaseListenerApi(null, message -> { });
        api.subscribe(change -> {
            received.add(change.result);
            done.countDown();
        });
        Method gate = gateMethod();
        Method mutation = anyMutationMethod();
        for (int i = 1; i <= total; i++) {
            insert(api, gate, mutation, "message", i);
        }
        assertTrue("40 条事件应在 5s 内派发完", done.await(5, TimeUnit.SECONDS));
        assertEquals("不得丢失事件", total, received.size());
        for (int i = 0; i < total; i++) {
            assertEquals("必须严格 FIFO", (long) (i + 1), received.get(i).longValue());
        }
    }

    /**
     * 监听方不止关心 message：rconversation / rcontact / chatroom 的观察者必须继续收到事件。
     * 这里刻意走 {@code dispatchIfSuccessful}，覆盖掉「message-only 早退」那处回归。
     */
    @Test
    public void deliversNonMessageTablesThroughDispatchGate() throws Exception {
        CountDownLatch done = new CountDownLatch(3);
        List<String> tables = Collections.synchronizedList(new ArrayList<String>());
        WeChatDatabaseListenerApi api = new WeChatDatabaseListenerApi(null, message -> { });
        api.subscribe(change -> {
            tables.add(change.table);
            done.countDown();
        });
        Method gate = gateMethod();
        Method mutation = anyMutationMethod();
        dispatch(api, gate, mutation, DatabaseChange.UPDATE,
                new Object[] {"rconversation", null, "id=?", new String[] {"1"}}, 1L);
        dispatch(api, gate, mutation, DatabaseChange.UPDATE,
                new Object[] {"rcontact", null, "id=?", new String[] {"2"}}, 1L);
        dispatch(api, gate, mutation, DatabaseChange.UPDATE,
                new Object[] {"chatroom", null, "id=?", new String[] {"3"}}, 1L);

        assertTrue("非消息表事件必须经门禁投递", done.await(5, TimeUnit.SECONDS));
        assertTrue("缺少 rconversation: " + tables, tables.contains("rconversation"));
        assertTrue("缺少 rcontact: " + tables, tables.contains("rcontact"));
        assertTrue("缺少 chatroom: " + tables, tables.contains("chatroom"));
        assertEquals("三条都应送达: " + tables, 3, tables.size());
    }
}
