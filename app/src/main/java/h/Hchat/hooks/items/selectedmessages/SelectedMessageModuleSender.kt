package h.Hchat.hooks.items.selectedmessages

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.model.WeChatMessage
import h.Hchat.hooks.core.FeatureContext
import java.io.File
import java.util.ArrayDeque
import java.util.UUID

class SelectedMessageModuleSender(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val batches = ArrayDeque<SendBatch>()
    private var activeBatch: SendBatch? = null
    private var activeToken = ""
    private var activeRetransmitTargets = emptyList<String>()
    private var timeoutRunnable: Runnable? = null

    fun enqueue(
        snapshots: List<SelectedMessageSnapshot>,
        targetIds: List<String>,
        targetIntervalSeconds: Int = 0,
        itemIntervalSeconds: Int = 0,
        onComplete: ((success: Int, total: Int, canceled: Boolean) -> Unit)? = null
    ): SelectedMessageSendHandle? {
        return enqueueInternal(
            snapshots,
            targetIds,
            targetIntervalSeconds,
            itemIntervalSeconds,
            onComplete
        )
    }

    fun enqueueMassSend(
        snapshots: List<SelectedMessageSnapshot>,
        targetIds: List<String>,
        targetIntervalSeconds: Int = 0,
        itemIntervalSeconds: Int = 0,
        onComplete: ((success: Int, total: Int, canceled: Boolean) -> Unit)? = null
    ): SelectedMessageSendHandle? {
        return enqueueInternal(
            snapshots,
            targetIds,
            targetIntervalSeconds,
            itemIntervalSeconds,
            onComplete
        )
    }

    private fun enqueueInternal(
        snapshots: List<SelectedMessageSnapshot>,
        targetIds: List<String>,
        targetIntervalSeconds: Int,
        itemIntervalSeconds: Int,
        onComplete: ((success: Int, total: Int, canceled: Boolean) -> Unit)?
    ): SelectedMessageSendHandle? {
        if (snapshots.isEmpty()) return null
        val messages = snapshots.filter { it.retransmit != null || it.voicePath.isNotBlank() }
        val targets = targetIds.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (messages.size != snapshots.size || targets.isEmpty()) return null
        val globalIntervalSeconds = SelectedMessagesSettings.sendIntervalSeconds(context.hostContext())
        val targetDelayMillis = maxOf(
            ForwardSendPolicy.MIN_SEND_INTERVAL_MS,
            maxOf(targetIntervalSeconds, globalIntervalSeconds).coerceIn(0, 3600) * 1000L
        )
        val itemDelayMillis = maxOf(
            NEXT_MESSAGE_DELAY_MS,
            maxOf(itemIntervalSeconds, globalIntervalSeconds).coerceIn(0, 3600) * 1000L
        )
        val batch = SendBatch(
            UUID.randomUUID().toString(),
            messages,
            targets,
            onComplete,
            targetDelayMillis = targetDelayMillis,
            itemDelayMillis = itemDelayMillis
        )
        main.post {
            batches.addLast(batch)
            if (activeBatch == null) startNextBatch()
        }
        return SelectedMessageSendHandle { cancel(batch.id) }
    }

    fun handleRetransmitDone(activity: Activity): Boolean {
        val token = activity.intent?.getStringExtra(EXTRA_TOKEN).orEmpty()
        if (token.isBlank() || token != activeToken) return false
        val batch = activeBatch ?: return false
        timeoutRunnable?.let(main::removeCallbacks)
        timeoutRunnable = null
        val completedTargets = activeRetransmitTargets
        batch.success += completedTargets.size
        advanceTargets(batch, completedTargets.size, ForwardSendPolicy.RETRANSMIT_BATCH_INTERVAL_MS)
        val result = Intent().apply {
            putStringArrayListExtra("SendMsgUsernames", ArrayList(completedTargets))
            putExtra("sendResult", 0)
        }
        activity.setResult(Activity.RESULT_OK, result)
        activity.finish()
        return true
    }

    private fun startNextBatch() {
        if (activeBatch != null) return
        activeBatch = batches.pollFirst()
        val batch = activeBatch ?: return
        batch.total = batch.snapshots.size * batch.targets.size
        sendCurrent(batch)
    }

    private fun sendCurrent(batch: SendBatch) {
        if (activeBatch !== batch) return
        if (batch.index >= batch.snapshots.size) {
            val callback = batch.onComplete
            val success = batch.success
            val total = batch.total
            activeBatch = null
            activeToken = ""
            callback?.invoke(success, total, false)
            startNextBatch()
            return
        }
        val snapshot = batch.snapshots[batch.index]
        val directPlan = directPlan(batch, snapshot)
        if (directPlan != null) {
            if (batch.pathLoggedIndex != batch.index) {
                batch.pathLoggedIndex = batch.index
                logger(
                    "群发发送路径: type=${directPlan.type} 走模块直发",
                    null
                )
            }
            sendDirectTarget(batch, snapshot, directPlan)
            return
        }
        val payload = snapshot.retransmit
        if (payload == null) {
            // 没有任何可用的重发载荷：明确报错，避免“点了转发但什么都没发生”。
            logger(
                "群发发送跳过: type=${snapshot.type and 0xffff} msgId=${snapshot.msgId} 缺少重发载荷",
                null
            )
            completeCurrentMessage(batch)
            return
        }
        if (batch.pathLoggedIndex != batch.index) {
            batch.pathLoggedIndex = batch.index
            logger(
                "群发发送路径: type=${snapshot.type and 0xffff} 走微信原生重发 retrType=${payload.retrType}",
                null
            )
        }
        if (batch.targetIndex >= batch.targets.size) {
            completeCurrentMessage(batch)
            return
        }
        // MsgRetransmitUI treats Select_Conv_User as one talker and does not
        // split comma-separated values. Keep the native fallback single-target
        // so group-expanded recipients are sent one by one.
        val retransmitTargets = listOf(batch.targets[batch.targetIndex])
        val token = UUID.randomUUID().toString()
        activeToken = token
        activeRetransmitTargets = retransmitTargets
        val activity = WeChatApis.currentActivity()?.currentActivity() as? Activity
        val launchContext = activity ?: context.hostContext()
        val intent = Intent().apply {
            setClassName(context.hostContext().packageName, MSG_RETRANSMIT_UI)
            if (activity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("Retr_MsgQuickShare", true)
            putExtra("Select_Conv_User", retransmitTargets.single())
            putExtra("custom_send_text", "")
            // 上一版曾试图“不传 Retr_Msg_Type”，但 MsgRetransmitUI 用
            // getIntExtra("Retr_Msg_Type", -1) 读取，缺省即 -1，会直接落到
            // “unknown type” 分支并 finish，反而彻底不发。因此必须显式传值。
            // AppMsg（type=49）用微信原生的 AppMsg 重发类型 20，其余沿用载荷值。
            putExtra("Retr_Msg_Type", if (isAppMsg(snapshot)) RETR_TYPE_APP_MSG else payload.retrType)
            putExtra("Retr_Msg_Id", payload.msgId)
            putExtra("Retr_MsgTalker", payload.sourceTalker)
            putExtra("Retr_Msg_content", payload.content)
            putExtra("Retr_File_Name", payload.fileName)
            putExtra("Edit_Mode_Sigle_Msg", true)
            putExtra("Retr_MsgFromScene", payload.msgFromScene)
            putExtra("Retr_show_success_tips", false)
            putExtra("Retr_go_to_chattingUI", false)
            putExtra("Retr_start_where_you_are", true)
            putExtra("scene_from", 17)
            putExtra(EXTRA_TOKEN, token)
            if (payload.length > 0) putExtra("Retr_length", payload.length)
        }
        runCatching { launchContext.startActivity(intent) }
            .onSuccess {
                timeoutRunnable = Runnable { handleTimeout(token) }.also {
                    main.postDelayed(it, SEND_TIMEOUT_MS)
                }
            }
            .onFailure {
                logger("群发助手启动微信重发失败", it)
                advanceTargets(
                    batch,
                    retransmitTargets.size,
                    ForwardSendPolicy.RETRANSMIT_BATCH_INTERVAL_MS
                )
            }
    }

    private fun handleTimeout(token: String) {
        if (token != activeToken) return
        logger("群发助手等待微信重发完成超时", null)
        (WeChatApis.currentActivity()?.currentActivity() as? Activity)
            ?.takeIf { it.intent?.getStringExtra(EXTRA_TOKEN) == token }
            ?.finish()
        val completedCount = activeRetransmitTargets.size
        activeBatch?.let {
            advanceTargets(it, completedCount, ForwardSendPolicy.RETRANSMIT_BATCH_INTERVAL_MS)
        }
    }

    private fun directPlan(batch: SendBatch, snapshot: SelectedMessageSnapshot): DirectSendPlan? {
        if (batch.preparedSnapshotIndex == batch.index) return batch.directPlan
        val type = snapshot.type and 0xffff
        val payload = snapshot.retransmit
        val messageApi = WeChatApis.message().sender() ?: WeChatApis.messages()
        val mediaApi = WeChatApis.media()
        val videoPath = if (type == 43 || type == 62) resolveVideoPath(snapshot) else ""
        val source = when (type) {
            34 -> snapshot.voicePath
            43, 62 -> videoPath
            47 -> emojiSource(snapshot)
            else -> ""
        }
        val canHandle = when (type) {
            1, 42, 48 -> messageApi != null && !payload?.content.isNullOrBlank()
            // type=49（AppMsg：小程序卡片、公众号文章、引用、聊天记录等）必须走微信原生重发通道。
            // 模块自己拼 XML 直发时缺少小程序所需的 weappinfo/appinfo 等字段，
            // 微信侧会判失败并静默丢弃 —— 表现就是「文字能转发、小程序转发没反应」。
            49 -> false
            34, 43, 47, 62 -> mediaApi != null && source.isNotBlank() &&
                (type == 47 || File(source).isFile)
            else -> false
        }
        batch.preparedSnapshotIndex = batch.index
        batch.directPlan = if (canHandle) DirectSendPlan(type, source) else null
        return batch.directPlan
    }

    private fun sendDirectTarget(
        batch: SendBatch,
        snapshot: SelectedMessageSnapshot,
        plan: DirectSendPlan
    ) {
        if (batch.targetIndex >= batch.targets.size) {
            completeCurrentMessage(batch)
            return
        }
        val target = batch.targets[batch.targetIndex]
        val sent = runCatching {
            val messageApi = WeChatApis.message().sender() ?: WeChatApis.messages()
            val mediaApi = WeChatApis.media()
            val content = snapshot.retransmit?.content.orEmpty()
            when (plan.type) {
                1 -> messageApi?.sendText(target, content) == true
                34 -> mediaApi?.voices()?.send(target, plan.source, snapshot.voiceDurationMillis) == true
                42 -> messageApi?.sendRaw(target, content, 42) == true
                43, 62 -> mediaApi?.videos()?.send(target, plan.source) == true
                47 -> mediaApi?.sendEmoji(target, plan.source) == true
                48 -> messageApi?.sendRaw(target, content, 48) == true
                49 -> messageApi?.sendXml(target, content) == true
                else -> false
            }
        }.onFailure {
            logger("群发助手模块发送失败: target=$target type=${plan.type}", it)
        }.getOrDefault(false)
        if (sent) batch.success++
        advanceTargets(batch, 1, ForwardSendPolicy.MIN_SEND_INTERVAL_MS)
    }

    /** AppMsg（type=49）：必须交给微信自己的转发配置表，不能指定 Retr_Msg_Type。 */
    private fun isAppMsg(snapshot: SelectedMessageSnapshot): Boolean =
        (snapshot.type and 0xffff) == 49

    private fun resolveVideoPath(snapshot: SelectedMessageSnapshot): String {
        val candidates = listOf(snapshot.retransmit?.fileName.orEmpty(), snapshot.imagePath)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        candidates.firstOrNull { File(it).isFile }?.let { return File(it).absolutePath }
        val videos = WeChatApis.media()?.videos() ?: return ""
        return candidates.firstNotNullOfOrNull { token ->
            videos.resolvePathToken(token).takeIf { it.isNotBlank() }
        }.orEmpty()
    }

    private fun emojiSource(snapshot: SelectedMessageSnapshot): String {
        val payload = snapshot.retransmit
        val fileName = payload?.fileName.orEmpty().trim()
        if (File(fileName).isFile || fileName.matches(Regex("[0-9a-fA-F]{32}"))) return fileName
        val content = payload?.content.orEmpty().ifBlank { snapshot.content }
        return WeChatMessage.xmlAttr(content, "md5")
            .ifBlank { WeChatMessage.xmlTag(content, "md5") }
    }

    private fun completeCurrentMessage(batch: SendBatch) {
        activeToken = ""
        activeRetransmitTargets = emptyList()
        timeoutRunnable?.let(main::removeCallbacks)
        timeoutRunnable = null
        batch.index++
        batch.targetIndex = 0
        batch.preparedSnapshotIndex = -1
        batch.directPlan = null
        batch.pathLoggedIndex = -1
        if (batch.index >= batch.snapshots.size) {
            main.post { sendCurrent(batch) }
        } else {
            main.postDelayed({ sendCurrent(batch) }, batch.itemDelayMillis)
        }
    }

    private fun advanceTargets(batch: SendBatch, count: Int, delayMillis: Long) {
        activeToken = ""
        activeRetransmitTargets = emptyList()
        timeoutRunnable?.let(main::removeCallbacks)
        timeoutRunnable = null
        batch.targetIndex = (batch.targetIndex + count).coerceAtMost(batch.targets.size)
        if (batch.targetIndex >= batch.targets.size) {
            completeCurrentMessage(batch)
        } else {
            main.postDelayed({ sendCurrent(batch) }, maxOf(delayMillis, batch.targetDelayMillis))
        }
    }

    private fun cancel(batchId: String) {
        main.post {
            val active = activeBatch
            if (active?.id == batchId) {
                val token = activeToken
                timeoutRunnable?.let(main::removeCallbacks)
                timeoutRunnable = null
                activeToken = ""
                activeRetransmitTargets = emptyList()
                (WeChatApis.currentActivity()?.currentActivity() as? Activity)
                    ?.takeIf { it.intent?.getStringExtra(EXTRA_TOKEN) == token }
                    ?.finish()
                activeBatch = null
                active.onComplete?.invoke(active.success, active.total, true)
                startNextBatch()
                return@post
            }
            val iterator = batches.iterator()
            while (iterator.hasNext()) {
                val pending = iterator.next()
                if (pending.id != batchId) continue
                iterator.remove()
                pending.onComplete?.invoke(0, pending.snapshots.size * pending.targets.size, true)
                break
            }
        }
    }

    fun shutdown() {
        main.post {
            val active = activeBatch
            val token = activeToken
            timeoutRunnable?.let(main::removeCallbacks)
            timeoutRunnable = null
            activeToken = ""
            activeRetransmitTargets = emptyList()
            (WeChatApis.currentActivity()?.currentActivity() as? Activity)
                ?.takeIf { it.intent?.getStringExtra(EXTRA_TOKEN) == token }
                ?.finish()
            activeBatch = null
            active?.onComplete?.invoke(active.success, active.total, true)
            while (batches.isNotEmpty()) {
                val pending = batches.removeFirst()
                pending.onComplete?.invoke(0, pending.snapshots.size * pending.targets.size, true)
            }
        }
    }

    private data class SendBatch(
        val id: String,
        val snapshots: List<SelectedMessageSnapshot>,
        val targets: List<String>,
        val onComplete: ((Int, Int, Boolean) -> Unit)?,
        var index: Int = 0,
        var targetIndex: Int = 0,
        var success: Int = 0,
        var total: Int = 0,
        var preparedSnapshotIndex: Int = -1,
        var directPlan: DirectSendPlan? = null,
        var pathLoggedIndex: Int = -1,
        val targetDelayMillis: Long,
        val itemDelayMillis: Long
    )

    private data class DirectSendPlan(
        val type: Int,
        val source: String
    )

    companion object {
        const val MSG_RETRANSMIT_UI = "com.tencent.mm.ui.transmit.MsgRetransmitUI"
        const val EXTRA_TOKEN = "hchat_selected_message_send_token"

        /**
         * 8.0.80 AppMsg 重发类型。
         *
         * 原生转发 AppMsg 的入口（`ao5/s2`、`ao5/e1`、`viewitems/y`）都传
         * `Retr_Msg_Type = 0x14 / 0x25`（20/37），`MsgRetransmitUI` 据此走
         * AppMsg 的 `E7(r, z)` 发送分支。模块之前用载荷里的 2（文本兜底值），
         * 小程序卡片会被送进文本分支，微信侧直接丢弃。
         */
        const val RETR_TYPE_APP_MSG = 20

        private const val SEND_TIMEOUT_MS = 120_000L
        private const val NEXT_MESSAGE_DELAY_MS = 350L
    }
}
