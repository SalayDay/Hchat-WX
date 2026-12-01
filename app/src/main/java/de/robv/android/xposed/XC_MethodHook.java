package de.robv.android.xposed;

/**
 * 仅供**旧脚本插件**兼容使用的占位类型。
 *
 * <p>模块自身已迁移到 LibXposed API 102，模块代码不使用这个类；它存在的唯一原因是
 * 旧插件脚本里写了 {@code (XC_MethodHook.MethodHookParam) value} 这样的强转和类型声明，
 * 如果没有这个类名，BeanShell 会在解析阶段就报 "undefined variable or class name"。
 *
 * <p>这里的字段与方法只是把 API 102 的拦截链包装成旧脚本熟悉的样子，语义由
 * {@code ScriptLegacyHookCompat} 负责。
 */
public class XC_MethodHook {

    /** 旧脚本看到的回调参数对象。 */
    public static class MethodHookParam {
        /** 被拦截的成员（方法或构造器）。 */
        public java.lang.reflect.Member method;

        /** 当前调用的 this，静态成员为 null。 */
        public Object thisObject;

        /** 参数数组，可读可改；改过之后会在放行原方法时生效。 */
        public Object[] args;

        private Object result;
        private boolean resultSet;
        private Throwable throwable;

        public Object getResult() {
            return result;
        }

        /** 覆盖返回值。旧 Xposed 里 before/after 都能用。 */
        public void setResult(Object value) {
            this.result = value;
            this.resultSet = true;
        }

        /** 内部使用：脚本是否显式设置过返回值。 */
        public boolean hasResult() {
            return resultSet;
        }

        /** 内部使用：宿主返回原生值但不视为脚本已设置。 */
        public void seedResult(Object value) {
            this.result = value;
            this.resultSet = false;
        }

        public boolean hasThrowable() {
            return throwable != null;
        }

        public Throwable getThrowable() {
            return throwable;
        }

        /**
         * 旧 Xposed 允许主动注入异常。
         *
         * <p>API 102 原生模型不支持主动注入（只允许把宿主异常原样回抛），所以这里只记录，
         * 不会真的注入；{@code ScriptLegacyHookCompat} 会在第一次调用时写一条提示日志。
         */
        public void setThrowable(Throwable value) {
            this.throwable = value;
        }

        /** 内部使用：记录宿主抛出的原始异常。 */
        public void seedThrowable(Throwable value) {
            this.throwable = value;
        }
    }
}