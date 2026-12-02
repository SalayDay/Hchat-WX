package h.Hchat.hooks.core

import h.Hchat.event.Events
import h.Hchat.hooks.items.settings.SettingsFeature
import h.Hchat.hooks.items.conversationgroup.ConversationGroupHomeProjection
import h.Hchat.preferences.TermsGate
import h.Hchat.utils.HLog
import h.Hchat.utils.SelfFrameRegistry
import java.util.Collections

/**
 * 功能模块调度器。
 */
class FeatureManager {
    private val features = ArrayList<Feature>()
    private val installedFeatures = ArrayList<Feature>()

    fun register(feature: Feature?): FeatureManager {
        if (feature != null) {
            features.add(feature)
        }
        return this
    }

    fun features(): List<Feature> = Collections.unmodifiableList(features)

    fun installedFeatures(): List<Feature> = Collections.unmodifiableList(installedFeatures)

    fun installAll(context: FeatureContext) {
        val termsAccepted = TermsGate.isAccepted(context.configStore())
        val globalConfig = runCatching { context.configStore().getGlobalPrefs().all }
            .onFailure { HLog.e("$TAG 全局配置读取失败", it) }.getOrNull()
        val startupFeatures = features.filter { termsAccepted || it.featureId() == SettingsFeature.ID }
        val enabledFeatures = startupFeatures.filter { feature ->
            FeatureStartupPolicy.isInfrastructure(feature.featureId()) ||
                (globalConfig != null && runCatching { FeatureStartupPolicy.enabled(feature, context, globalConfig) }
                    .onFailure { HLog.e("$TAG 开关读取失败，跳过 ${safeName(feature)}", it) }
                    .getOrDefault(false))
        }

        // Settings descriptors are metadata and remain available when a feature is disabled;
        // registration itself does not instantiate or initialize its runtime.
        for (feature in startupFeatures) {
            if (!termsAccepted && feature.featureId() != SettingsFeature.ID) continue
            try {
                feature.settingsProviders().forEach(context.uiRegistry()::registerProvider)
            } catch (e: Throwable) {
                HLog.e("$TAG 设置元数据注册失败: ${safeName(feature)}", e)
            }
        }
        val initializedIds = HashSet<String>()
        for (feature in enabledFeatures) {
            val displayName = safeName(feature)
            try {
                feature.onInit(context)
                initializedIds.add(feature.featureId())
                SelfFrameRegistry.register(feature.javaClass)
            } catch (e: Throwable) {
                HLog.e("$TAG onInit 失败: $displayName, error=$e", e)
            }
        }
        for (feature in enabledFeatures) {
            if (feature.featureId() !in initializedIds) continue
            val displayName = safeName(feature)
            try {
                feature.install(context)
                installedFeatures.add(feature)
                try {
                    context.eventBus().post(Events.FeatureInstalled(displayName))
                } catch (_: Throwable) {
                }
            } catch (e: Throwable) {
                HLog.e("$TAG 功能安装失败: $displayName, error=$e", e)
            }
        }
        DexInstallScheduler.markDexBridgeReady()
    }

    fun notifyConfigChanged(context: FeatureContext, featureId: String?, key: String?) {
        for (feature in installedFeatures) {
            if (featureId != null && featureId != feature.featureId()) continue
            try {
                feature.onConfigChanged(context, key)
            } catch (e: Throwable) {
                HLog.e("$TAG onConfigChanged 异常: ${safeName(feature)}, error=$e", e)
            }
        }
    }

    fun destroyAll(context: FeatureContext) {
        DexInstallScheduler.cancelAll()
        // 先使旧安装租约失效，不等待后台定位，也不允许销毁后重新挂钩。
        HookRegistry.get().unhookAll()
        for (i in installedFeatures.size - 1 downTo 0) {
            val feature = installedFeatures[i]
            try {
                feature.onDestroy(context)
            } catch (e: Throwable) {
                HLog.e("$TAG onDestroy 异常: ${safeName(feature)}, error=$e", e)
            }
        }
        installedFeatures.clear()
        // 首页投影由聊天分组与标签栏共享，只在全量卸载后复位。
        ConversationGroupHomeProjection.resetAfterUnhookAll()
    }

    private fun safeName(feature: Feature): String {
        return try {
            val name = feature.name()
            if (name.isEmpty()) feature.javaClass.name else name
        } catch (_: Throwable) {
            feature.javaClass.name
        }
    }

    companion object {
        private const val TAG = "[Hchat:FeatureManager]"
    }
}
