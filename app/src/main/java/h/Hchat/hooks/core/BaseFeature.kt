package h.Hchat.hooks.core

import h.Hchat.event.EventBus
import h.Hchat.event.EventHandler
import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector

/**
 * 功能模块基类。
 */
abstract class BaseFeature : Feature {
    private val subscriptions = ArrayList<EventBus.Subscription>()
    private val trackedSubscriptions = ArrayList<Any>()
    private val registeredProviderIds = ArrayList<String>()
    private var context: FeatureContext? = null

    @Throws(Throwable::class)
    final override fun onInit(context: FeatureContext) {
        this.context = context
        onFeatureInit(context)
    }

    @Throws(Throwable::class)
    final override fun install(context: FeatureContext) {
        this.context = context
        onFeatureInstall(context)
    }

    final override fun onDestroy(context: FeatureContext) {
        try {
            onFeatureDestroy(context)
        } catch (e: Throwable) {
            logError("onDestroy异常", e)
        }
        for (subscription in subscriptions) {
            try {
                context.eventBus().unsubscribe(subscription)
            } catch (_: Throwable) {
            }
        }
        subscriptions.clear()
        for (subscription in trackedSubscriptions) {
            try {
                KavaReflector.invoke(
                    KavaReflector.findMethod(subscription.javaClass, "unsubscribe"),
                    subscription
                )
            } catch (_: Throwable) {
            }
        }
        trackedSubscriptions.clear()
        for (featureId in registeredProviderIds) {
            try {
                context.uiRegistry().unregisterProvider(featureId)
            } catch (_: Throwable) {
            }
        }
        registeredProviderIds.clear()
    }

    @Throws(Throwable::class)
    protected open fun onFeatureInit(context: FeatureContext) {
    }

    @Throws(Throwable::class)
    protected abstract fun onFeatureInstall(context: FeatureContext)

    protected open fun onFeatureDestroy(context: FeatureContext) {
    }

    protected fun context(): FeatureContext? = context

    protected fun registerSettingsProvider(provider: FeatureSettingsProvider?) {
        val currentContext = context ?: return
        if (provider == null) return
        currentContext.uiRegistry().registerProvider(provider)
        registeredProviderIds.add(provider.featureId())
    }

    protected fun <E> subscribe(
        eventType: Class<E>,
        handler: EventHandler<E>
    ): EventBus.Subscription {
        return subscribe(eventType, handler, 0)
    }

    protected fun <E> subscribe(
        eventType: Class<E>,
        handler: EventHandler<E>,
        priority: Int
    ): EventBus.Subscription {
        val currentContext = context ?: return EventBus.Subscription.empty()
        // 带上 featureId 作为归属标签：release 混淆后类名不可读，慢 handler 日志
        // 只有靠这个标签才能定位到具体功能。
        val subscription = currentContext.eventBus()
            .subscribe(eventType, handler, priority, featureId())
        subscriptions.add(subscription)
        return subscription
    }

    protected fun <T : Any> trackSubscription(subscription: T?): T? {
        if (subscription != null) {
            trackedSubscriptions.add(subscription)
        }
        return subscription
    }

    protected fun globalBoolean(key: String, defValue: Boolean): Boolean {
        return context?.configStore()?.getGlobalBoolean(key, defValue) ?: defValue
    }

    protected fun featureBoolean(key: String, defValue: Boolean): Boolean {
        return context?.configStore()?.getBoolean(featureId(), key, defValue) ?: defValue
    }

    protected fun featureInt(key: String, defValue: Int): Int {
        return context?.configStore()?.getInt(featureId(), key, defValue) ?: defValue
    }

    protected fun featureString(key: String, defValue: String): String {
        return context?.configStore()?.getString(featureId(), key, defValue) ?: defValue
    }

    protected fun logError(message: String, throwable: Throwable?) {
        HLog.e(
            "[Hchat:${featureId()}] $message" +
                (throwable?.let { ": ${it.message}" } ?: ""),
            throwable
        )
    }

    /**
     * 记录"功能挂上了没"这类每次启动只输出一次的关键信息。
     *
     * 走 `HLog.boot` 而不是 `logError`：功能安装在启动期完成，而用户通常过几秒
     * 才在设置页打开日志采集。普通日志此时 `captureEnabled == false` 会被直接丢弃，
     * 只剩 LSPosed 那一路；而 boot 会先暂存在 [HLog] 的启动缓冲里，采集一开启就补写。
     *
     * 这也解释了「开了采集但看不到任何功能日志」的现象。
     */
    protected fun logBoot(message: String) {
        HLog.boot("[Hchat:${featureId()}] $message")
    }
}
