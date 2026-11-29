package h.Hchat.hooks.items.chatpriority

import android.app.Activity
import android.app.Dialog
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/**
 * 会话优先级的底部滑出面板。
 *
 * 纯代码构建，不使用 EditText/软键盘；深浅色各自一套配色。
 * 交互约定：
 * - 快捷胶囊（最高 1 / 高 3 / 低 7 / 默认 0）点一下立即保存并关闭；
 * - 滑块 0~10 拖动时实时更新头部大号数字，点「应用」保存并关闭。
 */
internal object ChatPrioritySheet {
    private const val GREEN = 0xFF07C160.toInt()
    private const val CORNER_DP = 20f

    fun show(
        activity: Activity,
        displayName: String,
        currentLevel: Int,
        onPick: (Int) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        // 先建 Dialog：胶囊和「应用」按钮的回调里都要 dismiss 它。
        val dialog = Dialog(activity)
        val night = (activity.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val colors = if (night) Colors.dark() else Colors.light()

        val sheet = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20f), dp(activity, 18f), dp(activity, 20f), dp(activity, 20f))
            background = GradientDrawable().apply {
                setColor(colors.surface)
                cornerRadii = floatArrayOf(
                    dp(activity, CORNER_DP).toFloat(), dp(activity, CORNER_DP).toFloat(),
                    dp(activity, CORNER_DP).toFloat(), dp(activity, CORNER_DP).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }

        // 头部：左侧标题 + 当前会话名，右侧大号当前值 + 说明
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titles = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titles.addView(text(activity, "会话优先级", 17f, colors.primary, bold = true))
        titles.addView(text(activity, displayName, 13f, colors.secondary).apply {
            setPadding(0, dp(activity, 4f), 0, 0)
        })
        header.addView(titles)

        val valueBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val valueText = text(
            activity,
            ChatPriorityPolicy.levelLabel(currentLevel),
            if (ChatPriorityPolicy.effectiveLevel(currentLevel) == 0) 22f else 32f,
            GREEN,
            bold = true
        )
        valueBox.addView(valueText)
        valueBox.addView(text(activity, "数值越小越靠前（1 最高，0 恢复默认）", 11f, colors.secondary).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(activity, 2f), 0, 0)
        })
        header.addView(valueBox)
        sheet.addView(header)

        // 快捷档位：一行四个胶囊
        val chips = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(activity, 16f), 0, 0)
        }
        val quick = listOf("最高(1)" to 1, "高(3)" to 3, "低(7)" to 7, "默认(0)" to 0)
        quick.forEachIndexed { index, (label, level) ->
            val chip = text(activity, label, 14f, if (level == 0) colors.secondary else GREEN).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(activity, 9f), 0, dp(activity, 9f))
                background = pill(activity, colors.chip)
                isClickable = true
                setOnClickListener { finish(dialog, level, onPick) }
            }
            chips.addView(chip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (index != quick.lastIndex) rightMargin = dp(activity, 8f)
            })
        }
        sheet.addView(chips)

        // 精细滑块：0~10 + 应用
        val sliderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 14f), 0, 0)
        }
        val seek = SeekBar(activity).apply {
            max = ChatPriorityStore.MAX_LEVEL
            progress = ChatPriorityPolicy.effectiveLevel(currentLevel)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    valueText.text = ChatPriorityPolicy.levelLabel(progress)
                    valueText.setTextSize(
                        TypedValue.COMPLEX_UNIT_SP,
                        if (progress == 0) 22f else 32f
                    )
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            })
        }
        sliderRow.addView(seek)
        val apply = text(activity, "应用", 14f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(activity, 18f), dp(activity, 8f), dp(activity, 18f), dp(activity, 8f))
            background = pill(activity, GREEN)
            isClickable = true
            setOnClickListener { finish(dialog, seek.progress, onPick) }
        }
        sliderRow.addView(apply)
        sheet.addView(sliderRow)

        // 底部留白，避免贴手势条
        sheet.addView(View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(activity, 10f)
            )
        })

        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(sheet)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.let { window ->
            window.setBackgroundDrawableResource(android.R.color.transparent)
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            window.setGravity(Gravity.BOTTOM)
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setDimAmount(0.4f)
        }
        runCatching { dialog.show() }
    }

    private fun finish(dialog: Dialog, level: Int, onPick: (Int) -> Unit) {
        runCatching { dialog.dismiss() }
        onPick(ChatPriorityPolicy.effectiveLevel(level))
    }

    private fun text(
        activity: Activity,
        value: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false
    ): TextView = TextView(activity).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun pill(activity: Activity, color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(activity, 18f).toFloat()
    }

    private fun dp(activity: Activity, value: Float): Int =
        (value * activity.resources.displayMetrics.density + 0.5f).toInt()

    private data class Colors(
        val surface: Int,
        val primary: Int,
        val secondary: Int,
        val chip: Int
    ) {
        companion object {
            fun dark() = Colors(0xFF2B2B2B.toInt(), 0xFFEDEDED.toInt(), 0xFF9A9A9A.toInt(), 0xFF3A3A3A.toInt())
            fun light() = Colors(0xFFFFFFFF.toInt(), 0xFF1A1A1A.toInt(), 0xFF7F7F7F.toInt(), 0xFFF2F2F2.toInt())
        }
    }
}
