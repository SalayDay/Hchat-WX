package h.Hchat.hooks.items.script.legacy;

/** Standalone-safe marker set only after the framework reports a target host package. */
public final class LegacyHostProcessState {
    private static volatile ClassLoader hostClassLoader;

    private LegacyHostProcessState() {}

    static void bind(ClassLoader loader) {
        hostClassLoader = loader;
    }

    static void clear() {
        hostClassLoader = null;
    }

    public static boolean isWeChatHostProcess() {
        return hostClassLoader != null;
    }

    public static ClassLoader hostClassLoader() {
        return hostClassLoader;
    }
}
