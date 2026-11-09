package com.hongguo.adskip

import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity

/**
 * 一键反馈的描述输入页（对话框样式，提交/取消后自动回到红果）。
 * 截图与识别快照已在后台抓取缓存，这里只负责收集使用人的文字描述：
 * 点快捷短语直接填入（不打字也能提交），可组合多个、可再手动补充，留空提交同样有效。
 */
class FeedbackInputActivity : AppCompatActivity() {

    private var handled = false // 已提交或已取消，防 onDestroy 重复兜底丢弃

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // pending 已被服务端超时清理（页面被系统残留重开等极端情况）：直接退出
        if (!AdSkipService.hasPendingFeedback()) {
            handled = true
            finish()
            return
        }
        setContentView(R.layout.activity_feedback_input)

        val edit = findViewById<EditText>(R.id.editFeedbackNote)
        // 快捷短语：点击即追加进输入框，可组合多个
        val chips = listOf(
            R.id.chipNoSkip to R.string.feedback_chip_no_skip,
            R.id.chipWrongSwipe to R.string.feedback_chip_wrong_swipe,
            R.id.chipAccSwipe to R.string.feedback_chip_acc_swipe,
            R.id.chipStuck to R.string.feedback_chip_stuck,
        )
        for ((id, textId) in chips) {
            findViewById<Button>(id).setOnClickListener { b ->
                val cur = edit.text?.toString() ?: ""
                val add = getString(textId)
                edit.setText(if (cur.isBlank()) add else "$cur $add")
                edit.setSelection(edit.text.length)
            }
        }

        findViewById<Button>(R.id.btnFeedbackSubmit).setOnClickListener {
            handled = true
            AdSkipService.submitPendingFeedback(edit.text?.toString() ?: "")
            finish()
        }
        findViewById<Button>(R.id.btnFeedbackCancel).setOnClickListener { cancelAndFinish() }

        // 系统返回手势/返回键同样视为取消本次反馈
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = cancelAndFinish()
        })
    }

    private fun cancelAndFinish() {
        handled = true
        AdSkipService.discardPendingFeedback()
        finish()
    }

    override fun onDestroy() {
        // 兜底：页面被直接销毁且用户既没提交也没取消 → 丢弃暂存截图。
        // isFinishing=false（旋转等配置变更重建）不丢弃，回来还能继续填。
        if (!handled && isFinishing) AdSkipService.discardPendingFeedback()
        super.onDestroy()
    }
}
