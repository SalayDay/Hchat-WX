package h.Hchat.hooks.items.script.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import de.robv.android.xposed.XC_MethodHook;
import org.junit.Test;

/**
 * 旧脚本 API 兼容层里 {@link XC_MethodHook.MethodHookParam} 的语义回归。
 *
 * <p>这个类只服务于历史插件脚本；模块自身 Hook 一律走 API 102 的 interceptor。
 * 这里锁定的是「脚本看到的行为」：setResult 覆盖、setThrowable 只记录不注入。
 */
public class LegacyHookParamTest {

    private static XC_MethodHook.MethodHookParam param() {
        XC_MethodHook.MethodHookParam param = new XC_MethodHook.MethodHookParam();
        param.thisObject = "host";
        param.args = new Object[] {"a", 1};
        return param;
    }

    @Test
    public void seedResultIsNotTreatedAsScriptOverride() {
        XC_MethodHook.MethodHookParam param = param();
        param.seedResult("host-result");
        assertEquals("host-result", param.getResult());
        // 宿主返回值不算“脚本改过”，否则 hookAfter 会误判为覆盖。
        assertFalse(param.hasResult());
    }

    @Test
    public void setResultIsTreatedAsScriptOverride() {
        XC_MethodHook.MethodHookParam param = param();
        param.seedResult("host-result");
        param.setResult("script-result");
        assertTrue(param.hasResult());
        assertEquals("script-result", param.getResult());
    }

    @Test
    public void setResultAcceptsNullAsExplicitOverride() {
        XC_MethodHook.MethodHookParam param = param();
        param.seedResult("host-result");
        param.setResult(null);
        assertTrue(param.hasResult());
        assertNull(param.getResult());
    }

    @Test
    public void hostThrowableIsObservable() {
        XC_MethodHook.MethodHookParam param = param();
        RuntimeException failure = new RuntimeException("boom");
        param.seedThrowable(failure);
        assertTrue(param.hasThrowable());
        assertSame(failure, param.getThrowable());
    }

    @Test
    public void scriptSetThrowableIsRecordedButDistinguishable() {
        XC_MethodHook.MethodHookParam param = param();
        // 脚本主动注入：只记录，兼容层不会真的抛进宿主（API 102 不支持）。
        param.setThrowable(new IllegalStateException("script"));
        assertTrue(param.hasThrowable());
        assertEquals("script", param.getThrowable().getMessage());
    }

    @Test
    public void argsAreReadableAndMutable() {
        XC_MethodHook.MethodHookParam param = param();
        assertEquals(2, param.args.length);
        param.args[0] = "changed";
        assertEquals("changed", param.args[0]);
    }

    @Test
    public void methodFieldIsAssignable() throws Exception {
        XC_MethodHook.MethodHookParam param = param();
        param.method = LegacyHookParamTest.class.getDeclaredMethod("sample");
        assertEquals("sample", param.method.getName());
    }

    public static void sample() {
    }
}
