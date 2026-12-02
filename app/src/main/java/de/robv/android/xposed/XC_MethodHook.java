package de.robv.android.xposed;

import java.lang.reflect.Member;

/** Legacy script callback types. */
public class XC_MethodHook {
    public static class MethodHookParam {
        public Member method;
        public Object thisObject;
        public Object[] args;
        private Object result;
        private Throwable throwable;
        private boolean resultSet;

        public Object getResult() { return result; }
        public void setResult(Object value) { result = value; resultSet = true; }
        public boolean hasResult() { return resultSet; }
        public void seedResult(Object value) { result = value; resultSet = false; }
        public boolean hasThrowable() { return throwable != null; }
        public Throwable getThrowable() { return throwable; }
        public void setThrowable(Throwable value) { throwable = value; }
        public void seedThrowable(Throwable value) { throwable = value; }
    }

    public void beforeHookedMethod(MethodHookParam param) throws Throwable { }
    public void afterHookedMethod(MethodHookParam param) throws Throwable { }

    public static final class Unhook {
        private final Member method;
        private final XC_MethodHook callback;
        private final Runnable unhookAction;

        public Unhook(Member method, XC_MethodHook callback, Runnable unhookAction) {
            this.method = method;
            this.callback = callback;
            this.unhookAction = unhookAction;
        }

        public Member getHookedMethod() { return method; }
        public XC_MethodHook getCallback() { return callback; }
        public void unhook() { unhookAction.run(); }
    }
}
