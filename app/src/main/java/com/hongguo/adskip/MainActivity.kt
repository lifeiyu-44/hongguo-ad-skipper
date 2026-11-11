package com.hongguo.adskip

import android.content.Intent
import android.os.Build
import android.media.projection.MediaProjectionManager
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch
import java.net.InetAddress

class MainActivity : AppCompatActivity() {

    // 重装/升级后「无障碍已开启但服务未生效」的自动重绑：每次打开界面最多尝试一次
    private var accessibilityFixTried = false

    // 广告拦截开关：系统 VPN 授权弹窗回来后继续开启
    private var switchAdBlock: MaterialSwitch? = null
    private var adBlockStatus: TextView? = null
    private var updatingAdBlockSwitch = false

    private val vpnConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                Prefs.setAdBlockEnabled(this, true)
                AdBlockVpnService.start(this)
                verifyAdBlockStarted()
            } else {
                Prefs.setAdBlockEnabled(this, false)
                setAdBlockSwitch(false)
                Toast.makeText(this, R.string.adblock_consent_denied, Toast.LENGTH_LONG).show()
            }
        }

    // Android 11 以下的屏幕截图授权（MediaProjection，授权一次即可常驻）
    private val captureAuthLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                // Android 10+ 系统强制要求：先启动 mediaProjection 前台服务，再建立捕捉
                try {
                    ContextCompat.startForegroundService(
                        this, Intent(this, CaptureService::class.java)
                    )
                } catch (_: Exception) {
                }
                val data = result.data!!
                val resultCode = result.resultCode
                Handler(Looper.getMainLooper()).postDelayed({
                    val ok = ScreenCapture.start(this, resultCode, data)
                    AdSkipService.appendLogExternal(
                        "屏幕截图授权结果: " +
                                if (ok) "成功，已就绪" else "失败：" + (ScreenCapture.lastError ?: "未知原因")
                    )
                    Toast.makeText(
                        this,
                        if (ok) {
                            getString(R.string.capture_auth_ok)
                        } else {
                            getString(
                                R.string.capture_start_fail_fmt,
                                ScreenCapture.lastError ?: "未知原因"
                            )
                        },
                        Toast.LENGTH_LONG
                    ).show()
                    refreshCaptureButton(findViewById(R.id.btnCaptureAuth))
                }, 500)
            } else {
                AdSkipService.appendLogExternal("屏幕截图授权被取消（未确认系统弹窗）")
                Toast.makeText(this, R.string.capture_auth_cancel, Toast.LENGTH_LONG).show()
                refreshCaptureButton(findViewById(R.id.btnCaptureAuth))
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // 从「发现新版本」通知栏点进来：直接开始下载安装
        if (intent?.getBooleanExtra("auto_update", false) == true) {
            UpdateChecker.downloadLatest(this)
        }

        val statusPill = findViewById<TextView>(R.id.statusPill)
        val stateText = findViewById<TextView>(R.id.stateText)
        val countText = findViewById<TextView>(R.id.countText)
        val btnAccessibility = findViewById<Button>(R.id.btnAccessibility)
        val btnOpenTarget = findViewById<Button>(R.id.btnOpenTarget)
        val btnTestSwipe = findViewById<Button>(R.id.btnTestSwipe)
        val btnResetTargets = findViewById<Button>(R.id.btnResetTargets)
        val switchAuto = findViewById<MaterialSwitch>(R.id.switchAuto)
        val switchFeedback = findViewById<MaterialSwitch>(R.id.switchFeedback)
        val switchVisualFallback = findViewById<MaterialSwitch>(R.id.switchVisualFallback)
        val editFeedbackUrl = findViewById<EditText>(R.id.editFeedbackUrl)
        val btnSaveFeedbackUrl = findViewById<Button>(R.id.btnSaveFeedbackUrl)
        val btnDiscover = findViewById<Button>(R.id.btnDiscover)
        val btnResetCloud = findViewById<Button>(R.id.btnResetCloud)
        val btnCaptureAuth = findViewById<Button>(R.id.btnCaptureAuth)
        val btnCheckUpdate = findViewById<Button>(R.id.btnCheckUpdate)
        btnCaptureAuth.setOnClickListener {
            if (ScreenCapture.isReady) {
                // 已授权：当场测试截图
                Toast.makeText(this, "正在测试截图…", Toast.LENGTH_SHORT).show()
                Thread {
                    val bmp = ScreenCapture.captureLatest()
                    val err = ScreenCapture.lastError
                    runOnUiThread {
                        if (bmp != null) {
                            bmp.recycle()
                            Toast.makeText(this, R.string.capture_test_ok, Toast.LENGTH_LONG).show()
                        } else {
                            Toast.makeText(
                                this,
                                getString(R.string.capture_test_fail_fmt, err ?: "未知原因"),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }.start()
            } else {
                launchCaptureAuth()
            }
        }
        refreshCaptureButton(btnCaptureAuth)

        // 不再自动弹引导窗：截图授权改为仅通过设置页按钮按需开启（消除启动弹窗骚扰）
        btnCheckUpdate.setOnClickListener { UpdateChecker.check(this, silent = false) }
        val delayBar = findViewById<SeekBar>(R.id.delayBar)
        val delayLabel = findViewById<TextView>(R.id.delayLabel)
        val fallbackBar = findViewById<SeekBar>(R.id.fallbackBar)
        val fallbackLabel = findViewById<TextView>(R.id.fallbackLabel)
        val targetsText = findViewById<TextView>(R.id.targetsText)
        val logView = findViewById<TextView>(R.id.logView)
        val btnClearLog = findViewById<Button>(R.id.btnClearLog)
        val btnShareLog = findViewById<Button>(R.id.btnShareLog)

        switchAuto.isChecked = Prefs.isAutoSwipeEnabled(this)
        switchAuto.setOnCheckedChangeListener { _, checked ->
            Prefs.setAutoSwipeEnabled(this, checked)
        }

        switchFeedback.isChecked = Prefs.isFeedbackButtonEnabled(this)
        switchFeedback.setOnCheckedChangeListener { _, checked ->
            Prefs.setFeedbackButtonEnabled(this, checked)
        }

        switchVisualFallback.isChecked = Prefs.isVisualAdFallbackEnabled(this)
        switchVisualFallback.setOnCheckedChangeListener { _, checked ->
            Prefs.setVisualAdFallbackEnabled(this, checked)
        }

        // ---- 广告请求拦截（本地 VPN + DNS 过滤）----
        val switchAdBlockView = findViewById<MaterialSwitch>(R.id.switchAdBlock)
        val adBlockStatusView = findViewById<TextView>(R.id.adBlockStatus)
        switchAdBlock = switchAdBlockView
        adBlockStatus = adBlockStatusView
        updatingAdBlockSwitch = true
        switchAdBlockView.isChecked = Prefs.isAdBlockEnabled(this)
        updatingAdBlockSwitch = false
        switchAdBlockView.setOnCheckedChangeListener { _, checked ->
            if (updatingAdBlockSwitch) return@setOnCheckedChangeListener
            if (checked) enableAdBlock() else disableAdBlock()
        }
        findViewById<Button>(R.id.btnAdBlockTest).setOnClickListener { testAdBlock() }
        findViewById<Button>(R.id.btnAdBlockDomains).setOnClickListener {
            showAdBlockDomainsDialog()
        }

        editFeedbackUrl.setText(Prefs.getFeedbackUrl(this))
        btnSaveFeedbackUrl.setOnClickListener {
            Prefs.setFeedbackUrl(this, editFeedbackUrl.text.toString().trim())
            Toast.makeText(this, R.string.toast_saved, Toast.LENGTH_SHORT).show()
        }
        btnResetCloud.setOnClickListener {
            Prefs.setFeedbackUrl(this, Prefs.DEFAULT_FEEDBACK_URL)
            editFeedbackUrl.setText(Prefs.DEFAULT_FEEDBACK_URL)
            Toast.makeText(this, R.string.reset_cloud_done, Toast.LENGTH_SHORT).show()
        }
        btnDiscover.setOnClickListener {
            btnDiscover.isEnabled = false
            Toast.makeText(this, R.string.discover_scanning, Toast.LENGTH_SHORT).show()
            LanDiscovery.discover { url ->
                btnDiscover.isEnabled = true
                if (url != null) {
                    Prefs.setFeedbackUrl(this, url)
                    editFeedbackUrl.setText(url)
                    Toast.makeText(
                        this,
                        getString(R.string.discover_found_fmt, url),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(this, R.string.discover_notfound, Toast.LENGTH_LONG).show()
                }
            }
        }

        // 一键截图上报缺陷：与红果内悬浮反馈点同一流程，界面里随时可触发
        findViewById<Button>(R.id.btnQuickReport).setOnClickListener {
            when {
                AdSkipService.requestFeedback() ->
                    Toast.makeText(this, R.string.quick_report_started, Toast.LENGTH_SHORT).show()
                AdSkipService.running.value != true ->
                    Toast.makeText(this, R.string.quick_report_no_service, Toast.LENGTH_LONG).show()
                else ->
                    Toast.makeText(this, R.string.quick_report_busy, Toast.LENGTH_SHORT).show()
            }
        }

        // Android 13+ 通知权限：用于「发现新版本」通知栏提醒（拒绝也不影响其他功能）
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2001)
        }

        // ---- 账号（可选）：注册/登录后反馈自动关联邮箱，不注册不影响使用 ----
        val editAccEmail = findViewById<EditText>(R.id.editAccEmail)
        val editAccPass = findViewById<EditText>(R.id.editAccPass)
        val editAccCode = findViewById<EditText>(R.id.editAccCode)
        val btnSendCode = findViewById<Button>(R.id.btnSendCode)
        val btnAccLogin = findViewById<Button>(R.id.btnAccLogin)
        val btnAccLogout = findViewById<Button>(R.id.btnAccLogout)
        val textAccStatus = findViewById<TextView>(R.id.textAccStatus)
        val boxAccForm = findViewById<LinearLayout>(R.id.boxAccForm)
        val boxServerSettings = findViewById<LinearLayout>(R.id.boxServerSettings)
        val cardLogs = findViewById<View>(R.id.cardLogs)

        /** 服务器地址设置与运行日志：仅管理员账号可见（普通用户/未登录完全隐藏） */
        fun applyRoleVisibility(isAdmin: Boolean) {
            boxServerSettings.visibility = if (isAdmin) View.VISIBLE else View.GONE
            cardLogs.visibility = if (isAdmin) View.VISIBLE else View.GONE
        }

        fun refreshAccountUi() {
            val email = Prefs.getAuthEmail(this)
            val isAdmin = Prefs.getAuthRole(this) == "admin"
            if (email.isNotBlank()) {
                textAccStatus.text = if (isAdmin) {
                    getString(R.string.account_logged_admin_fmt, email)
                } else {
                    getString(R.string.account_logged_fmt, email)
                }
                boxAccForm.visibility = View.GONE
                btnAccLogout.visibility = View.VISIBLE
            } else {
                textAccStatus.setText(R.string.account_hint)
                boxAccForm.visibility = View.VISIBLE
                btnAccLogout.visibility = View.GONE
            }
            applyRoleVisibility(isAdmin)
        }
        refreshAccountUi()

        // 已登录时后台刷新角色：服务端角色变更（如被提升为管理员）后下次打开即生效
        if (Prefs.getAuthToken(this).isNotBlank()) {
            Thread {
                val me = AccountApi.me(this)
                if (me != null) {
                    Prefs.setAuthRole(this, me.role)
                    runOnUiThread { refreshAccountUi() }
                }
            }.start()
        }

        // ---- 登录 / 注册：两种模式分开，各自独立的按钮与字段 ----
        val toggleAccMode = findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(R.id.toggleAccMode)
        fun isRegisterMode() = toggleAccMode.checkedButtonId == R.id.btnModeReg
        fun applyAccMode() {
            val reg = isRegisterMode()
            editAccCode.visibility = if (reg) View.VISIBLE else View.GONE
            btnSendCode.visibility = if (reg) View.VISIBLE else View.GONE
            btnAccLogin.text = getString(if (reg) R.string.account_mode_reg else R.string.account_mode_login)
        }
        toggleAccMode.addOnButtonCheckedListener { _, _, _ -> applyAccMode() }
        applyAccMode()

        btnSendCode.setOnClickListener {
            val email = editAccEmail.text.toString().trim()
            if (email.isBlank()) {
                Toast.makeText(this, R.string.account_need_email, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnSendCode.isEnabled = false
            Thread {
                val r = AccountApi.sendCode(this, email)
                runOnUiThread {
                    btnSendCode.isEnabled = true
                    if (r.ok) {
                        Toast.makeText(this, R.string.account_code_sent, Toast.LENGTH_LONG).show()
                    } else {
                        val hint = if (r.error == "smtp_not_configured") {
                            getString(R.string.account_smtp_missing_short)
                        } else r.error
                        Toast.makeText(this, getString(R.string.account_fail_fmt, hint), Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }

        btnAccLogin.setOnClickListener {
            val email = editAccEmail.text.toString().trim()
            val pass = editAccPass.text.toString()
            if (email.isBlank() || pass.isBlank()) {
                Toast.makeText(this, R.string.account_need_email_pass, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val registerMode = isRegisterMode()
            if (registerMode && editAccCode.text.toString().trim().isBlank()) {
                Toast.makeText(this, R.string.account_need_fill, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            btnAccLogin.isEnabled = false
            Thread {
                val result = if (registerMode) {
                    AccountApi.register(this, email, pass, editAccCode.text.toString().trim())
                } else {
                    AccountApi.login(this, email, pass)
                }
                runOnUiThread {
                    btnAccLogin.isEnabled = true
                    when {
                        result.ok && result.token != null -> {
                            Prefs.setAuth(this, email, result.token, result.role ?: "user")
                            refreshAccountUi()
                            Toast.makeText(
                                this,
                                if (registerMode) R.string.account_reg_ok else R.string.account_login_ok,
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        // 登录模式：账号不存在或密码错误
                        result.error == "invalid" ->
                            Toast.makeText(this, R.string.account_login_fail_hint, Toast.LENGTH_LONG).show()
                        // 注册模式：邮箱已被注册
                        result.error == "email_taken" ->
                            Toast.makeText(this, R.string.account_email_taken_hint, Toast.LENGTH_LONG).show()
                        result.error == "bad_code" -> {
                            // 输错后清空，提示只认最新一封邮件里的 6 位数字
                            editAccCode.setText("")
                            val msg = if (result.remaining in 1..99) {
                                getString(R.string.account_bad_code_fmt, result.remaining)
                            } else {
                                getString(R.string.account_bad_code)
                            }
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        }
                        result.error == "smtp_not_configured" ->
                            Toast.makeText(this, R.string.account_smtp_missing, Toast.LENGTH_LONG).show()
                        result.error == "disabled" ->
                            Toast.makeText(this, getString(R.string.account_fail_fmt, getString(R.string.account_disabled)), Toast.LENGTH_LONG).show()
                        else ->
                            Toast.makeText(this, getString(R.string.account_fail_fmt, result.error), Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }

        btnAccLogout.setOnClickListener {
            Prefs.clearAuth(this)
            refreshAccountUi()
            Toast.makeText(this, R.string.account_logout_ok, Toast.LENGTH_SHORT).show()
        }

        delayBar.progress = Prefs.getExtraDelayMs(this)
        delayLabel.text = getString(R.string.delay_value, Prefs.getExtraDelayMs(this))
        delayBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                delayLabel.text = getString(R.string.delay_value, snapDelay(value))
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}

            override fun onStopTrackingTouch(sb: SeekBar?) {
                val v = snapDelay(sb?.progress ?: 0)
                Prefs.setExtraDelayMs(this@MainActivity, v)
                delayLabel.text = getString(R.string.delay_value, v)
            }
        })

        fallbackBar.max = 27000 // 1s ~ 28s
        fallbackBar.progress = (Prefs.getFallbackWaitMs(this) - 1000).coerceIn(0, 27000)
        fallbackLabel.text = getString(R.string.fallback_value, Prefs.getFallbackWaitMs(this) / 1000)
        fallbackBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                fallbackLabel.text = getString(R.string.fallback_value, snapFallbackSec(value))
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}

            override fun onStopTrackingTouch(sb: SeekBar?) {
                val v = snapFallbackSec(sb?.progress ?: 0) * 1000
                Prefs.setFallbackWaitMs(this@MainActivity, v)
                fallbackLabel.text = getString(R.string.fallback_value, v / 1000)
            }
        })

        refreshTargetsText(targetsText)
        btnResetTargets.setOnClickListener {
            Prefs.setTargetPackages(this, Prefs.DEFAULT_TARGETS)
            refreshTargetsText(targetsText)
            Toast.makeText(this, R.string.targets_literal, Toast.LENGTH_SHORT).show()
        }

        btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        btnOpenTarget.setOnClickListener { openTargetApp() }
        btnTestSwipe.setOnClickListener {
            if (!AdSkipService.requestTestSwipe()) {
                Toast.makeText(this, R.string.toast_service_not_running, Toast.LENGTH_SHORT).show()
            }
        }
        btnClearLog.setOnClickListener { AdSkipService.clearLogs() }
        btnShareLog.setOnClickListener {
            val text = AdSkipService.logs.value.joinToString("\n")
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "红果广告跳过-运行日志")
                putExtra(Intent.EXTRA_TEXT, text.ifEmpty { "（暂无日志）" })
            }
            startActivity(Intent.createChooser(send, getString(R.string.btn_share_log)))
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    AdSkipService.running.collect { up ->
                        statusPill.text = getString(if (up) R.string.status_on else R.string.status_off)
                        statusPill.setBackgroundResource(
                            if (up) R.drawable.bg_pill_on else R.drawable.bg_pill_off
                        )
                        btnTestSwipe.isEnabled = up
                        btnAccessibility.text = getString(
                            if (up) R.string.btn_accessibility_on else R.string.btn_accessibility_off
                        )
                    }
                }
                launch {
                    AdSkipService.state.collect { st ->
                        when (st) {
                            AdSkipService.State.MONITORING -> stateText.setText(R.string.state_monitoring)
                            AdSkipService.State.AD_FALLBACK -> stateText.setText(R.string.state_fallback)
                            AdSkipService.State.IDLE -> stateText.setText(R.string.state_idle)
                            // 倒计时秒数由 countdownRemain 渲染
                            AdSkipService.State.AD_COUNTDOWN -> Unit
                        }
                    }
                }
                launch {
                    AdSkipService.countdownRemain.collect { remain ->
                        if (remain >= 0) {
                            stateText.text = getString(R.string.state_countdown_fmt, remain)
                        }
                    }
                }
                launch {
                    AdSkipService.skipCount.collect {
                        countText.text = getString(R.string.count_text, it)
                    }
                }
                launch {
                    AdSkipService.logs.collect { list ->
                        logView.text = list.takeLast(14).reversed().joinToString("\n")
                    }
                }
                launch { AdBlockState.running.collect { renderAdBlockStatus() } }
                launch { AdBlockState.blockedCount.collect { renderAdBlockStatus() } }
                launch { AdBlockState.recent.collect { renderAdBlockStatus() } }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshTargetsText(findViewById(R.id.targetsText))
        refreshCaptureButton(findViewById(R.id.btnCaptureAuth))
        checkAccessibilityAlive()
        // 广告拦截：从通知栏停止后同步开关；服务被系统回收则静默重启（已授权时）
        updatingAdBlockSwitch = true
        switchAdBlock?.isChecked = Prefs.isAdBlockEnabled(this)
        updatingAdBlockSwitch = false
        if (!AdBlockState.running.value) AdBlockState.load(this)
        renderAdBlockStatus()
        if (Prefs.isAdBlockEnabled(this) && !AdBlockState.running.value &&
            VpnService.prepare(this) == null
        ) {
            AdBlockVpnService.start(this)
        }
        // 静默检查更新：发现新版本时不再弹窗，只把按钮文案改为「发现新版本…（点此更新）」
        UpdateChecker.check(this, silent = true) { version ->
            findViewById<Button>(R.id.btnCheckUpdate).text =
                getString(R.string.update_available_fmt, version)
        }
    }

    /**
     * 重装/升级后的常见故障：无障碍设置里显示「已开启」，但系统没有把服务重新绑定，
     * 表现为一切识别停摆而用户毫无察觉。这里先尝试「组件开关」触发系统重连
     * （不少 ROM 升级后不会自动重绑），4 秒后复查，仍不生效则提示手动开关一次。
     */
    private fun checkAccessibilityAlive() {
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )?.contains(packageName) == true
        if (!enabled || AdSkipService.running.value) return
        if (accessibilityFixTried) return
        accessibilityFixTried = true
        AdSkipService.appendLogExternal("检测到无障碍已开启但服务未生效，尝试自动重绑…")
        val comp = android.content.ComponentName(this, AdSkipService::class.java)
        val pm = packageManager
        runCatching {
            pm.setComponentEnabledSetting(
                comp,
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                android.content.pm.PackageManager.DONT_KILL_APP
            )
            Handler(Looper.getMainLooper()).postDelayed({
                runCatching {
                    pm.setComponentEnabledSetting(
                        comp,
                        android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        android.content.pm.PackageManager.DONT_KILL_APP
                    )
                }
            }, 250L)
        }
        Handler(Looper.getMainLooper()).postDelayed({
            val stillEnabled = Settings.Secure.getString(
                contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )?.contains(packageName) == true
            if (stillEnabled && !AdSkipService.running.value) {
                AdSkipService.appendLogExternal("自动重绑未生效：请点「无障碍」按钮，把开关关掉再打开一次")
                Toast.makeText(this, R.string.a11y_rebind_failed_hint, Toast.LENGTH_LONG).show()
            }
        }, 5000L)
    }

    private fun launchCaptureAuth() {
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        captureAuthLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun refreshCaptureButton(btn: Button) {
        btn.visibility = View.VISIBLE
        if (!ScreenCapture.needed()) {
            // Android 11+：系统免授权截图，无需任何设置
            btn.text = getString(R.string.capture_not_needed)
            btn.isEnabled = false
            return
        }
        btn.isEnabled = true
        btn.text = getString(
            if (ScreenCapture.isReady) R.string.capture_ready_test else R.string.btn_capture_auth
        )
    }

    private fun snapDelay(value: Int): Int = (value / 50) * 50

    private fun snapFallbackSec(progress: Int): Int = ((progress + 1000) / 1000).coerceIn(1, 28)

    private fun refreshTargetsText(tv: TextView) {
        val names = Prefs.getTargetPackages(this).sorted().joinToString("、") { friendlyAppName(it) }
        tv.text = getString(R.string.targets_value, names)
    }

    /** 监测应用的友好名称（界面展示用；未知包名原样显示） */
    private fun friendlyAppName(pkg: String): String = when (pkg) {
        Prefs.DEFAULT_TARGET -> "红果短剧"
        Prefs.TARGET_MANJU -> "红果免费漫剧"
        else -> pkg
    }

    private fun openTargetApp() {
        // 优先红果短剧，其次红果免费漫剧；监测列表可能含历史遗留项，绝不能取"第一个"
        val targets = linkedSetOf(Prefs.DEFAULT_TARGET, Prefs.TARGET_MANJU).apply {
            addAll(Prefs.getTargetPackages(this@MainActivity))
        }
        for (pkg in targets) {
            if (launchPackage(pkg)) return
        }
        Toast.makeText(
            this,
            getString(R.string.toast_target_missing, Prefs.DEFAULT_TARGET),
            Toast.LENGTH_LONG
        ).show()
    }

    /**
     * 双保险拉起：
     * ① 标准入口（getLaunchIntentForPackage）；
     * ② 失败则用"显式包名直启"（不依赖包可见性查询，绕过部分新系统的限制）。
     */
    private fun launchPackage(pkg: String): Boolean {
        try {
            packageManager.getLaunchIntentForPackage(pkg)?.let {
                startActivity(it)
                return true
            }
        } catch (_: Exception) {
        }
        return try {
            startActivity(
                Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    // ------------------------------------------------------------ 广告请求拦截

    private fun setAdBlockSwitch(on: Boolean) {
        updatingAdBlockSwitch = true
        switchAdBlock?.isChecked = on
        updatingAdBlockSwitch = false
    }

    private fun renderAdBlockStatus() {
        val tv = adBlockStatus ?: return
        tv.text = when {
            !Prefs.isAdBlockEnabled(this) || !AdBlockState.running.value ->
                getString(R.string.adblock_status_off)
            AdBlockState.recent.value.isEmpty() ->
                getString(R.string.adblock_status_on_none)
            else -> getString(
                R.string.adblock_status_on_fmt,
                AdBlockState.blockedCount.value,
                AdBlockState.recent.value.first()
            )
        }
    }

    /** 打开开关：先申请系统 VPN 授权，授权通过后启动本地过滤服务 */
    private fun enableAdBlock() {
        val prep = try {
            VpnService.prepare(this)
        } catch (_: Exception) {
            null
        }
        if (prep != null) {
            try {
                vpnConsentLauncher.launch(prep)
            } catch (_: Exception) {
                Prefs.setAdBlockEnabled(this, false)
                setAdBlockSwitch(false)
                Toast.makeText(this, R.string.adblock_start_fail, Toast.LENGTH_LONG).show()
            }
        } else {
            Prefs.setAdBlockEnabled(this, true)
            AdBlockVpnService.start(this)
            AdBlockState.load(this)
            renderAdBlockStatus()
            verifyAdBlockStarted()
        }
    }

    private fun disableAdBlock() {
        Prefs.setAdBlockEnabled(this, false)
        AdBlockVpnService.stop(this)
        renderAdBlockStatus()
    }

    /** 启动后 3 秒自检：VPN 没建立成功（被其他 VPN 占用/系统拒绝）就把开关恢复 */
    private fun verifyAdBlockStarted() {
        Handler(Looper.getMainLooper()).postDelayed({
            if (!AdBlockState.running.value) {
                Prefs.setAdBlockEnabled(this, false)
                setAdBlockSwitch(false)
                renderAdBlockStatus()
                Toast.makeText(this, R.string.adblock_start_fail, Toast.LENGTH_LONG).show()
            } else {
                renderAdBlockStatus()
            }
        }, 3000)
    }

    /** 测试：广告域名应解析失败、内容域名应正常解析 */
    private fun testAdBlock() {
        if (!AdBlockState.running.value) {
            Toast.makeText(this, R.string.adblock_test_not_running, Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, R.string.adblock_test_running, Toast.LENGTH_SHORT).show()
        Thread {
            val probe = "probe-${System.currentTimeMillis()}.ad.zijieapi.com"
            val adBlocked = try {
                val addrs = InetAddress.getAllByName(probe)
                addrs.isEmpty() || addrs.all { it.isAnyLocalAddress }
            } catch (_: Exception) {
                true // NXDOMAIN 也说明拦截生效
            }
            val contentOk = try {
                val addrs = InetAddress.getAllByName("api.fqnovel.com")
                addrs.isNotEmpty() && addrs.none { it.isAnyLocalAddress }
            } catch (_: Exception) {
                false
            }
            runOnUiThread {
                val msg = when {
                    !adBlocked -> getString(R.string.adblock_test_fail, "广告域名仍可解析")
                    !contentOk -> getString(R.string.adblock_test_content_fail)
                    else -> getString(R.string.adblock_test_ok)
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    /** 自定义拦截名单 + 清零统计 */
    private fun showAdBlockDomainsDialog() {
        val density = resources.displayMetrics.density
        val et = EditText(this).apply {
            setText(Prefs.getCustomAdDomains(this@MainActivity).sorted().joinToString("\n"))
            hint = getString(R.string.adblock_domains_hint)
            minLines = 4
            maxLines = 10
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (20 * density).toInt(),
                (8 * density).toInt(),
                (20 * density).toInt(),
                0
            )
            addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.adblock_domains_title)
            .setMessage(
                getString(R.string.adblock_domains_builtin_fmt, AdDomains.BUILT_IN.size)
            )
            .setView(box)
            .setPositiveButton(R.string.btn_save) { _, _ ->
                val list = et.text.toString()
                    .split('\n', ',', '，', ';', '；')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()
                Prefs.setCustomAdDomains(this, list)
                AdBlockVpnService.reloadCustomDomains(this)
                Toast.makeText(this, R.string.toast_saved, Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton(R.string.adblock_reset_count) { _, _ ->
                AdBlockState.reset(this)
                renderAdBlockStatus()
                Toast.makeText(this, R.string.adblock_count_reset_done, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
