package com.adblive.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.adblive.app.util.AdbGuardManager
import com.adblive.app.util.SecureSettingsPermission
import com.adblive.app.util.ShieldStateFile
import com.adblive.app.util.ShellUtils
import com.adblive.app.util.SourceAllowlist
import com.adblive.app.util.XposedStatus

class MainActivity : AppCompatActivity() {

    private companion object {
        const val PREFS = "adblive_guard"
        const val KEY_BOOT_ENABLED = "boot_enabled"
    }

    private lateinit var tvRoot: TextView
    private lateinit var tvGuard: TextView
    private lateinit var tvAdb: TextView
    private lateinit var tvLog: TextView
    private lateinit var tvIp: TextView
    private lateinit var tvVersion: TextView
    private lateinit var swRoot: MaterialSwitch
    private lateinit var tvBoot: TextView
    private lateinit var tvShield: TextView
    private lateinit var swBoot: MaterialSwitch
    private lateinit var swShield: MaterialSwitch
    private lateinit var swGuard: MaterialSwitch
    private lateinit var swAdb: MaterialSwitch
    private lateinit var swAllow: MaterialSwitch
    private lateinit var tvAllow: TextView
    private lateinit var tvAllowStatus: TextView
    private lateinit var cardXposed: MaterialCardView
    private lateinit var cardRoot: MaterialCardView
    private lateinit var cardGuard: MaterialCardView
    private lateinit var cardAdb: MaterialCardView
    private lateinit var cardBoot: MaterialCardView
    private lateinit var cardAllow: MaterialCardView
    private lateinit var icShield: ImageView
    private lateinit var icRoot: ImageView
    private lateinit var icAdb: ImageView
    private lateinit var icGuard: ImageView
    private lateinit var icBoot: ImageView
    private lateinit var icAllow: ImageView
    private lateinit var btnAllowEdit: TextView
    private lateinit var tvAboutDesc: TextView
    private lateinit var tvAboutToggle: TextView
    private lateinit var progress: ProgressBar
    private lateinit var btnRefresh: ImageButton
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var toolbar: Toolbar

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var rootOk = false
    @Volatile private var legacyShieldSwept = false
    @Volatile private var xposedOk = false
    @Volatile private var shieldOn = false
    @Volatile private var guardOn = false
    @Volatile private var adbOn = false
    private var adbObserver: ContentObserver? = null
    private var refreshing = false
    @Volatile private var refreshQueued = false
    @Volatile private var ipText = ""
    @Volatile private var allowLeasePending = false
    @Volatile private var allowStatusCache: AdbGuardManager.AllowStatus? = null
    private var allowDialog: android.app.Dialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(false)

        tvRoot = findViewById(R.id.tvRoot)
        tvGuard = findViewById(R.id.tvGuard)
        tvAdb = findViewById(R.id.tvAdb)
        tvLog = findViewById(R.id.tvLog)
        tvIp = findViewById(R.id.tvIp)
        tvAboutDesc = findViewById(R.id.tvAboutDesc)
        tvAboutToggle = findViewById(R.id.tvAboutToggle)
        tvVersion = findViewById(R.id.tvVersion)
        swRoot = findViewById(R.id.swRoot)
        tvBoot = findViewById(R.id.tvBoot)
        tvShield = findViewById(R.id.tvXposed)
        swShield = findViewById(R.id.swShield)
        swBoot = findViewById(R.id.swBoot)
        swGuard = findViewById(R.id.swGuard)
        swAdb = findViewById(R.id.swAdb)
        swAllow = findViewById(R.id.swAllow)
        tvAllow = findViewById(R.id.tvAllow)
        tvAllowStatus = findViewById(R.id.tvAllowStatus)
        cardXposed = findViewById(R.id.cardXposed)
        cardRoot = findViewById(R.id.cardRoot)
        cardGuard = findViewById(R.id.cardGuard)
        cardAdb = findViewById(R.id.cardAdb)
        cardBoot = findViewById(R.id.cardBoot)
        cardAllow = findViewById(R.id.cardAllow)
        icShield = findViewById(R.id.icShield)
        icRoot = findViewById(R.id.icRoot)
        icAdb = findViewById(R.id.icAdb)
        icGuard = findViewById(R.id.icGuard)
        icBoot = findViewById(R.id.icBoot)
        icAllow = findViewById(R.id.icAllow)
        btnAllowEdit = findViewById(R.id.btnAllowEdit)
        progress = findViewById(R.id.progress)
        btnRefresh = findViewById(R.id.btnRefresh)
        swipeRefresh = findViewById(R.id.swipeRefresh)

        swGuard.setOnCheckedChangeListener { _, checked -> if (swGuard.isPressed) toggleGuard(checked) }
        swAdb.setOnCheckedChangeListener { _, checked -> if (swAdb.isPressed) toggleAdb(checked) }
        swShield.setOnCheckedChangeListener { _, checked -> if (swShield.isPressed) toggleShield(checked) }
        swBoot.setOnCheckedChangeListener { _, checked -> if (swBoot.isPressed) toggleBoot(checked) }
        swAllow.setOnCheckedChangeListener { _, checked -> if (swAllow.isPressed) toggleAllow(checked) }
        btnAllowEdit.setOnClickListener { onAllowEntryClick() }
        cardAllow.setOnClickListener { onAllowEntryClick() }
        btnRefresh.setOnClickListener { refresh() }
        swipeRefresh.setOnRefreshListener { refresh() }
        swipeRefresh.setColorSchemeColors(getColor(R.color.teal))
        tvIp.setOnClickListener { copyIp() }
        findViewById<View>(R.id.btnDevOptions).setOnClickListener { openDevOptions() }

        tvAboutToggle.setOnClickListener { toggleAbout() }

        cardRoot.setOnClickListener { onRootCardClick() }

        tvVersion.text = "ver " + BuildConfig.VERSION_NAME + " (code " + BuildConfig.VERSION_CODE + ")"
        appendLog("ADBLive started")
    }

    override fun onResume() {
        super.onResume()
        val uri = Settings.Global.getUriFor("adb_wifi_enabled")
        adbObserver = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) { refresh() }
        }.also { contentResolver.registerContentObserver(uri, false, it) }
        refresh()
        startRootPoller()
        maybeAutoEnableGuard()
    }

    override fun onPause() {
        super.onPause()
        adbObserver?.let { contentResolver.unregisterContentObserver(it) }
        adbObserver = null
        stopRootPoller()
    }

    override fun onDestroy() {
        allowDialog?.let { if (it.isShowing) it.dismiss() }
        allowDialog = null
        super.onDestroy()
    }

    @Volatile private var pollerRunning = false

    private fun startRootPoller() {
        if (pollerRunning) return
        pollerRunning = true
        val t = Thread {
            var last = rootOk
            while (pollerRunning) {
                val delay = if (last) 15000L else 3000L
                try {
                    Thread.sleep(delay)
                } catch (_: InterruptedException) { break }
                val now = try { ShellUtils.probeRoot() } catch (_: Exception) { last }
                if (now != last) {
                    last = now
                    if (now) maybeAutoEnableGuard()
                    runOnUiThread { refresh() }
                }
            }
        }
        t.isDaemon = true
        t.start()
    }

    private fun maybeAutoEnableGuard() {
        if (!AdbGuardManager.shouldAutoEnableGuard(this@MainActivity)) return
        Thread {
            try {
                if (!ShellUtils.probeRoot()) return@Thread
                if (AdbGuardManager.isGuardRunning()) {
                    // B5: guard already up, but refresh script file so upgraded versions take effect
                    val scriptCurrent = AdbGuardManager.isScriptVersionCurrent()
                    AdbGuardManager.refreshScript(this@MainActivity)
                    if (!scriptCurrent) {
                        val restarted = AdbGuardManager.restartGuard(this@MainActivity)
                        if (restarted) runOnUiThread {
                            appendLog("guard script updated, restarted")
                            refresh()
                        }
                    }
                    return@Thread
                }
                val ok = AdbGuardManager.deployAndStart(this@MainActivity)
                if (ok) AdbGuardManager.setGuardEnabled(this@MainActivity, true)
                if (ok) runOnUiThread {
                    appendLog("auto guard deployed & started")
                    refresh()
                }
            } catch (_: Exception) { }
        }.start()
    }

    private fun stopRootPoller() {
        pollerRunning = false
    }

    private fun appendLog(msg: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val cur = tvLog.text.toString()
        val next = if (cur.isBlank()) "[" + ts + "] " + msg
                   else cur + System.lineSeparator() + "[" + ts + "] " + msg
        val lines = next.split(System.lineSeparator())
        tvLog.text = if (lines.size > 8) lines.takeLast(8).joinToString(System.lineSeparator()) else next
    }

    private fun getLocalIp(): String {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val link = cm.getLinkProperties(cm.activeNetwork) ?: return ""
            link.linkAddresses.asSequence()
                .map { it.address }
                .filter { it is java.net.Inet4Address && !it.isLoopbackAddress }
                .map { it.hostAddress }
                .firstOrNull() ?: ""
        } catch (_: Exception) { "" }
    }

    private fun openDevOptions() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (_: Exception) {
            // 个别 ROM 没有该入口时退回系统设置
            try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) { }
        }
    }

    private fun copyIp() {
        if (ipText.isEmpty()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("ip", ipText))
        appendLog("IP copied: " + ipText)
    }

    private fun refresh() {
        if (refreshing) {
            refreshQueued = true
            return
        }
        refreshing = true
        btnRefresh.isEnabled = false
        progress.visibility = View.VISIBLE
        Thread {
            try {
                val ip = getLocalIp()
                val rootNow = ShellUtils.probeRoot()
                val xposedNow = XposedStatus.isActive(this)
                val guardDeployed = AdbGuardManager.isScriptDeployed()
                val guardRunning = AdbGuardManager.isGuardRunning()

                val rootChanged = rootNow != rootOk
                val adbWifiOut = if (rootNow) ShellUtils.executeSu("settings get global adb_wifi_enabled")
                                 else getSecureAdb()
                val adbPortOut = if (rootNow) ShellUtils.executeSu("getprop service.adb.tcp.port")
                                 else adbWifiOut
                val adbNow = wirelessAdbOn(adbPortOut, adbWifiOut, rootNow)

                rootOk = rootNow
                xposedOk = xposedNow
                if (rootNow && rootChanged) {
                    ShellUtils.executeSu("pm grant com.adblive.app android.permission.WRITE_SECURE_SETTINGS")
                }
                if (rootNow && !legacyShieldSwept) {
                    legacyShieldSwept = true
                    // 新设计盾状态只在 /data/system；清掉旧版本残留的盾文件
                    ShellUtils.executeSu(
                        "rm -f /data/local/tmp/adblive_shield_armed /data/local/tmp/adblive_shield_off " +
                        "/data/adb/adblive_shield_armed /data/adb/adblive_shield_off"
                    )
                    // 旧版本的 inotifyd 监视进程只删了 PID 文件没杀进程，会变僵尸
                    ShellUtils.executeSu("pkill -9 -f '[a]dblive_uninstalled'")
                }
                // 固定端口还在就必须让卸载清理器在位（没开被动守护时唯一的兜底）
                if (rootNow && adbPortOut.scalar() == "5555" && !guardRunning &&
                    !AdbGuardManager.isUninstallCleanerAlive()) {
                    AdbGuardManager.ensureUninstallCleaner(this)
                }
                val shieldActual = ShieldStateFile.exists()
                adbOn = adbNow
                guardOn = guardDeployed && guardRunning

                var allowStatus: AdbGuardManager.AllowStatus? = null
                if (rootNow) {
                    allowStatus = AdbGuardManager.readAllowStatus()
                    val file = AdbGuardManager.readAllowFile()
                    if (file != null) {
                        if (!file.exists) {
                            if (AdbGuardManager.isAllowEnabled(this@MainActivity) || AdbGuardManager.getAllowSources(this@MainActivity).isNotBlank()) {
                                // root 文件是唯一真源：文件不存在 = 没有生效配置，本地缓存一并清空
                                AdbGuardManager.saveAllowConfig(this@MainActivity, false, "")
                            }
                        } else if (file.content != AdbGuardManager.getAllowSources(this@MainActivity)) {
                            val synced = try {
                                SourceAllowlist.normalize(file.content).joinToString("\n")
                            } catch (_: Exception) { file.content.trim() }
                            AdbGuardManager.saveAllowConfig(this@MainActivity, true, synced)
                        }
                    }
                }
                allowStatusCache = allowStatus

                runOnUiThread {
                    ipText = ip
                    tvIp.text = ip.ifEmpty { "--" }

                    val bootPref = getPref(KEY_BOOT_ENABLED, true)
                    tvBoot.text = if (bootPref) getString(R.string.boot_active) else getString(R.string.boot_inactive)
                    swBoot.isChecked = bootPref
                    cardBoot.strokeColor = getColor(if (bootPref) R.color.card_border_on else R.color.card_border_off)
                    tintCircle(icBoot, bootPref)

                    tvAdb.text = if (adbOn) getString(R.string.adb_active) else getString(R.string.adb_inactive)
                    swAdb.isChecked = adbOn
                    cardAdb.strokeColor = getColor(if (adbOn) R.color.card_border_on else R.color.card_border_off)
                    tintCircle(icAdb, adbOn)

                    tvGuard.text = if (guardOn) getString(R.string.guard_active) else getString(R.string.guard_inactive)
                    swGuard.isChecked = guardOn
                    cardGuard.strokeColor = getColor(if (guardOn) R.color.card_border_on else R.color.card_border_off)
                    tintCircle(icGuard, guardOn)

                    val allowPref = AdbGuardManager.isAllowEnabled(this@MainActivity)
                    val allowSources = AdbGuardManager.getAllowSources(this@MainActivity)
                    val allowConfigured = allowSources.isNotBlank()
                    val allowActive = allowPref && allowConfigured && guardOn
                    val pending = allowStatus?.pending == true
                    allowLeasePending = pending
                    tvAllow.text = when {
                        allowActive && pending -> getString(R.string.allow_pending)
                        allowActive && allowStatus?.active == true -> getString(R.string.allow_active)
                        allowActive && allowStatus != null && !allowStatus.active -> getString(R.string.allow_failed)
                        allowActive -> getString(R.string.allow_unknown)
                        allowPref && allowConfigured -> getString(R.string.allow_need_guard)
                        else -> getString(R.string.allow_inactive)
                    }
                    swAllow.isChecked = allowPref && allowConfigured
                    val allowOnUi = allowActive && allowStatus?.active == true && !pending
                    cardAllow.strokeColor = getColor(if (allowOnUi) R.color.card_border_on else R.color.card_border_off)
                    tintCircle(icAllow, allowOnUi)
                    tvAllowStatus.visibility = if (allowActive) View.VISIBLE else View.GONE
                    tvAllowStatus.text = if (!allowActive) {
                        ""
                    } else {
                        when {
                            pending -> getString(R.string.allow_status_pending)
                            allowStatus == null -> getString(R.string.allow_status_unknown)
                            !allowStatus.active -> getString(R.string.allow_status_failed, allowReasonText(allowStatus.reason))
                            allowStatus.partial -> getString(R.string.allow_status_partial, allowStatus.v4Count, allowStatus.v6Count, allowReasonText(allowStatus.reason))
                            else -> getString(R.string.allow_status_active, allowStatus.v4Count, allowStatus.v6Count)
                        }
                    }
                    // Activity 重建/进程恢复后若仍有未确认租约，自动恢复最后确认区供用户保留或恢复
                    if (pending && allowDialog == null && !isFinishing && !isDestroyed) {
                        showAllowDialog(resumePending = true)
                    }

                    val shieldUi = shieldActual
                    val shieldActive = shieldUi && xposedOk
                    tvShield.text = if (shieldActive) getString(R.string.shield_active) else getString(R.string.shield_inactive)
                    swShield.isChecked = shieldActive
                    shieldOn = shieldActive
                    cardXposed.strokeColor = getColor(if (shieldActive) R.color.card_border_on else R.color.card_border_off)
                    tintCircle(icShield, shieldActive)

                    tvRoot.text = if (rootOk) getString(R.string.root_active) else getString(R.string.root_inactive)
                    swRoot.isChecked = rootOk
                    cardRoot.strokeColor = getColor(if (rootOk) R.color.card_border_on else R.color.card_border_off)
                    tintCircle(icRoot, rootOk)

                    if (rootChanged) {
                        appendLog("root " + (if (rootOk) "granted" else "lost"))
                    }
                    if (!rootOk && ShellUtils.suHidden()) {
                        appendLog("提示: su 被 KernelSU 隐藏，点 Root 卡片可一键重启解锁")
                    }
                    appendLog("guard: script=" + (if (guardDeployed) "ok" else "none") +
                              " run=" + (if (guardRunning) "yes" else "no"))
                }
            } catch (t: Throwable) {
                appendLog("refresh error: " + t.message)
            } finally {
                runOnUiThread {
                    refreshing = false
                    btnRefresh.isEnabled = true
                    progress.visibility = View.GONE
                    swipeRefresh.isRefreshing = false
                    if (refreshQueued) {
                        refreshQueued = false
                        refresh()
                    }
                }
            }
        }.start()
    }

    private fun onRootCardClick() {
        if (rootOk) {
            refresh()
            return
        }
        val hidden = ShellUtils.suHidden()
        if (!hidden) {
            val d = android.app.AlertDialog.Builder(this)
                .setTitle("Root 权限")
                .setMessage("未检测到 Root。请先在 KernelSU/Magisk 中授权本应用。")
                .setPositiveButton("知道了", null)
                .show()
            d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setTextColor(getColor(R.color.teal))
            d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setTypeface(android.graphics.Typeface.MONOSPACE)
            d.setCanceledOnTouchOutside(true)
            return
        }
        val dialog = android.app.Dialog(this)
        dialog.setContentView(R.layout.dialog_root_hint)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.findViewById<android.widget.TextView>(R.id.txtHint)?.text =
            "su 被 KernelSU 隐藏：本应用启动时未授权，内核会锁定隐藏状态，授权后也需重启一次进程才生效。\n\n" +
            "跨过这一次后，授权/撤销将全部实时自动检测，无需再手动刷新。\n\n" +
            "请先在 KernelSU 中授权本应用，然后点「重启应用」完成解锁（仅需一次）。"
        dialog.findViewById<android.widget.TextView>(R.id.btnCancel)?.setOnClickListener { dialog.dismiss() }
        dialog.findViewById<android.widget.TextView>(R.id.btnRestart)?.setOnClickListener {
            dialog.dismiss()
            restartApp()
        }
        dialog.show()
        val w = resources.displayMetrics.widthPixels
        dialog.window?.setLayout((w * 0.88).toInt(), android.view.WindowManager.LayoutParams.WRAP_CONTENT)
    }

    private fun restartApp() {
        try {
            val i = packageManager.getLaunchIntentForPackage(packageName)
            if (i == null) { Process.killProcess(Process.myPid()); return }
            i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE)
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.set(AlarmManager.RTC, System.currentTimeMillis() + 250, pi)
            finish()
            Process.killProcess(Process.myPid())
        } catch (e: Exception) {
            Process.killProcess(Process.myPid())
        }
    }

    private fun tintCircle(iv: ImageView, active: Boolean) {
        iv.setBackgroundResource(if (active) R.drawable.bg_icon_circle_on else R.drawable.bg_icon_circle_off)
        iv.setColorFilter(ContextCompat.getColor(this,
            if (active) R.color.on_teal_container else R.color.text_secondary))
    }

    // #12: add 500ms delay before deploy to let guard_stop propagate
    private fun toggleGuard(on: Boolean) {
        if (!rootOk) {
            appendLog("需要 Root 权限才能开关被动守护")
            showRootRequiredHint()
            swGuard.isChecked = !on
            return
        }
        AdbGuardManager.setGuardEnabled(this, on)
        Thread {
            if (!on) {
                AdbGuardManager.stopAndRemove(this)
                guardOn = false
                runOnUiThread { appendLog("guard stopped") }
                // #12: wait for old guard process to see guard_stop and exit
                Thread.sleep(500)
            }
            if (on) {
                val ok = AdbGuardManager.deployAndStart(this)
                guardOn = ok
                runOnUiThread { appendLog("guard " + (if (ok) "deployed & started" else "deploy failed")) }
            }
            runOnUiThread {
                tvGuard.text = if (guardOn) getString(R.string.guard_active) else getString(R.string.guard_inactive)
                swGuard.isChecked = guardOn
                cardGuard.strokeColor = getColor(if (guardOn) R.color.card_border_on else R.color.card_border_off)
                tintCircle(icGuard, guardOn)
                // 关闭守护会一并停止来源限制，立即刷新卡片状态
                refresh()
            }
        }.start()
    }

    private fun setPref(key: String, enabled: Boolean) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(key, enabled).apply()
    }

    private fun getPref(key: String, def: Boolean): Boolean {
        return getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(key, def)
    }

    private fun toggleBoot(on: Boolean) {
        setPref(KEY_BOOT_ENABLED, on)
        AdbGuardManager.writeBootEnabled(this, on)
        runOnUiThread {
            tvBoot.text = if (on) getString(R.string.boot_active) else getString(R.string.boot_inactive)
            swBoot.isChecked = on
            cardBoot.strokeColor = getColor(if (on) R.color.card_border_on else R.color.card_border_off)
            tintCircle(icBoot, on)
            appendLog("auto-start " + (if (on) "enabled" else "disabled"))
        }
    }

    private fun toggleAllow(on: Boolean) {
        if (!rootOk) {
            appendLog("需要 Root 权限才能设置来源限制")
            showRootRequiredHint()
            swAllow.isChecked = false
            return
        }
        if (on) {
            if (!guardOn) {
                appendLog("来源限制需要开启被动守护")
                swAllow.isChecked = false
                showHintDialog(getString(R.string.allow_label), getString(R.string.allow_need_guard))
                return
            }
            val sources = AdbGuardManager.getAllowSources(this)
            val list = if (sources.isBlank()) emptyList() else try {
                SourceAllowlist.normalize(sources)
            } catch (_: IllegalArgumentException) { emptyList() }
            if (list.isEmpty()) {
                // 列表为空或无效：先停在编辑区让用户填规则，保存并确认后才会启用
                swAllow.isChecked = false
                showAllowDialog()
            } else {
                // 已有保存的规则：保持开关点亮，直接应用并进入同一弹窗的最后确认区
                showAllowDialog(applyOnOpen = true)
            }
        } else {
            // 关闭 = 撤销并清空：防火墙规则与本地列表都清掉，不保留草稿
            AdbGuardManager.saveAllowConfig(this, false, "")
            allowLeasePending = false
            Thread {
                val ok = AdbGuardManager.clearAllowSources(AdbGuardManager.readCurrentPort())
                runOnUiThread {
                    appendLog(if (ok) "allowlist off" else "allowlist off failed")
                    refresh()
                }
            }.start()
        }
    }

    private fun onAllowEntryClick() {
        if (allowLeasePending) showAllowDialog(resumePending = true) else showAllowDialog()
    }

    private fun allowReasonText(reason: String): String = when (reason) {
        "no_bin" -> getString(R.string.allow_reason_no_bin)
        "no_chain" -> getString(R.string.allow_reason_no_chain)
        "no_valid" -> getString(R.string.allow_reason_no_valid)
        "no_jump" -> getString(R.string.allow_reason_no_jump)
        "no_rules" -> getString(R.string.allow_reason_no_rules)
        "partial" -> getString(R.string.allow_reason_partial)
        "empty" -> getString(R.string.allow_reason_empty)
        "off" -> getString(R.string.allow_reason_off)
        "adb_disabled" -> getString(R.string.allow_reason_adb_disabled)
        else -> reason.ifEmpty { getString(R.string.allow_reason_unknown) }
    }

    private fun showAllowDialog(applyOnOpen: Boolean = false, resumePending: Boolean = false) {
        val dialog = android.app.Dialog(this)
        dialog.setContentView(R.layout.dialog_allow_list)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        val dialogScroll = dialog.findViewById<android.widget.ScrollView>(R.id.svAllowDialogRoot)
        val tvTitle = dialog.findViewById<TextView>(R.id.tvAllowDialogTitle)
        val sectionEdit = dialog.findViewById<View>(R.id.sectionAllowEdit)
        val sectionSave = dialog.findViewById<View>(R.id.sectionAllowSave)
        val sectionConfirm = dialog.findViewById<View>(R.id.sectionAllowConfirm)
        val llRows = dialog.findViewById<android.widget.LinearLayout>(R.id.llAllowRows)
        val svList = dialog.findViewById<android.widget.ScrollView>(R.id.svAllowList)
        val tvEmpty = dialog.findViewById<TextView>(R.id.tvAllowEmpty)
        val input = dialog.findViewById<android.widget.EditText>(R.id.edtAllowInput)
        val btnAdd = dialog.findViewById<TextView>(R.id.btnAllowAddEntry)
        val btnClear = dialog.findViewById<TextView>(R.id.btnAllowClearList)
        val btnSave = dialog.findViewById<TextView>(R.id.btnSave)
        val tvCurrent = dialog.findViewById<TextView>(R.id.tvAllowCurrent)
        val btnAddCurrent = dialog.findViewById<TextView>(R.id.btnAllowAddCurrent)
        val tvLockout = dialog.findViewById<TextView>(R.id.tvAllowLockoutWarn)
        val tvConfirmStatus = dialog.findViewById<TextView>(R.id.tvAllowConfirmStatus)
        val tvRulesLabel = dialog.findViewById<TextView>(R.id.tvAllowConfirmRulesLabel)
        val svRules = dialog.findViewById<android.widget.ScrollView>(R.id.svAllowConfirmRules)
        val llRules = dialog.findViewById<android.widget.LinearLayout>(R.id.llAllowConfirmRules)
        val tvConfirmNote = dialog.findViewById<TextView>(R.id.tvAllowConfirmNote)
        val tvExcluded = dialog.findViewById<TextView>(R.id.tvAllowConfirmExcluded)
        val llConfirmButtons = dialog.findViewById<View>(R.id.llAllowConfirmButtons)
        val btnEditRules = dialog.findViewById<TextView>(R.id.btnAllowEditRules)
        val btnRollback = dialog.findViewById<TextView>(R.id.btnAllowRollback)
        val btnKeep = dialog.findViewById<TextView>(R.id.btnAllowKeep)
        var currentClients: List<String> = emptyList()
        val entries = ArrayList<String>()
        var confirming = false
        var expired = false
        var closeOnRollbackClick = false
        var saving = false
        var currentAlreadyHint = false
        val countdown = Handler(Looper.getMainLooper())
        val initial = AdbGuardManager.getAllowSources(this)
        if (initial.isNotBlank()) {
            try {
                entries.addAll(SourceAllowlist.normalize(initial))
            } catch (_: Exception) {
                initial.lineSequence().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.forEach { entries.add(it) }
            }
        }
        fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

        fun fitDialogHeight() {
            val sv = dialogScroll ?: return
            val content = sv.getChildAt(0) ?: return
            val dm = resources.displayMetrics
            val widthPx = dialog.window?.attributes?.width?.takeIf { it > 0 } ?: (dm.widthPixels * 0.9).toInt()
            // 按当前可见窗口（已扣除输入法/系统栏/分屏限制）封顶，而不是整屏高度，避免键盘或横屏时底部按钮被裁掉
            val visible = android.graphics.Rect()
            dialog.window?.decorView?.getWindowVisibleDisplayFrame(visible)
            val visibleH = if (visible.height() > 0) visible.height() else dm.heightPixels
            val maxH = (visibleH - dp(24)).coerceAtLeast(dp(160))
            content.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val target = minOf(content.measuredHeight, maxH)
            if (sv.layoutParams?.height != target) {
                sv.layoutParams = sv.layoutParams.apply { height = target }
            }
        }
        val layoutListener = android.view.ViewTreeObserver.OnGlobalLayoutListener { fitDialogHeight() }

        fun renderRules(list: List<String>) {
            llRules.removeAllViews()
            for (entry in list) {
                val row = layoutInflater.inflate(R.layout.item_allow_rule, llRules, false)
                row.findViewById<TextView>(R.id.tvAllowRuleTag)?.text = if (entry.contains(':')) "IPv6" else "IPv4"
                row.findViewById<TextView>(R.id.tvAllowRuleEntry)?.text = entry
                llRules.addView(row)
            }
            if (list.isEmpty()) {
                svRules.visibility = View.GONE
            } else {
                svRules.visibility = View.VISIBLE
                val visibleRows = minOf(list.size, 4)
                svRules.layoutParams = svRules.layoutParams.apply { height = dp(visibleRows * 44) }
            }
        }

        fun updateLockoutWarn() {
            val missing = if (confirming) emptyList() else currentClients.filterNot { SourceAllowlist.isCovered(entries, it) }
            if (missing.isEmpty()) {
                tvLockout.visibility = View.GONE
            } else {
                tvLockout.visibility = View.VISIBLE
                tvLockout.text = getString(R.string.allow_lockout_inline, missing.joinToString(", "))
            }
        }

        fun coversCurrent(entry: String): Boolean = currentClients.any { SourceAllowlist.isCovered(listOf(entry), it) }

        fun renderEntries() {
            llRows.removeAllViews()
            val firstCurrentRow = entries.indexOfFirst { coversCurrent(it) }
            for ((idx, entry) in entries.withIndex()) {
                val row = layoutInflater.inflate(R.layout.item_allow_source, llRows, false)
                row.findViewById<TextView>(R.id.tvAllowSourceEntry)?.text = entry
                val hint = row.findViewById<TextView>(R.id.tvAllowSourceHint)
                if (hint != null) {
                    if (coversCurrent(entry)) {
                        hint.visibility = View.VISIBLE
                        hint.text = getString(if (currentAlreadyHint && idx == firstCurrentRow) R.string.allow_current_already else R.string.allow_current_badge)
                    } else {
                        hint.visibility = View.GONE
                    }
                }
                row.findViewById<TextView>(R.id.btnAllowSourceRemove)?.setOnClickListener {
                    if (idx in entries.indices) {
                        entries.removeAt(idx)
                        currentAlreadyHint = false
                        renderEntries()
                    }
                }
                llRows.addView(row)
            }
            if (entries.isEmpty()) {
                tvEmpty?.visibility = View.VISIBLE
                svList?.visibility = View.GONE
            } else {
                tvEmpty?.visibility = View.GONE
                svList?.visibility = View.VISIBLE
                val visibleRows = minOf(entries.size, 4)
                svList?.layoutParams = svList.layoutParams.apply { height = dp(visibleRows * 50) }
            }
            updateLockoutWarn()
            dialogScroll?.post { fitDialogHeight() }
        }

        fun addEntries(text: String, quiet: Boolean = false): Boolean {
            if (text.isBlank()) return false
            val parsed = try {
                SourceAllowlist.normalize(text)
            } catch (e: IllegalArgumentException) {
                if (!quiet) input.error = getString(R.string.allow_dialog_invalid, e.message ?: "")
                return false
            }
            if (parsed.isEmpty()) return false
            var added = false
            for (item in parsed) {
                if (!entries.contains(item)) {
                    entries.add(item)
                    added = true
                }
            }
            if (!added) {
                if (!quiet) input.error = getString(R.string.allow_duplicate)
                return false
            }
            input.error = null
            currentAlreadyHint = false
            renderEntries()
            svList?.post { svList.fullScroll(View.FOCUS_DOWN) }
            return true
        }

        fun loadCurrentClients() {
            tvCurrent.text = getString(R.string.allow_current_loading)
            btnAddCurrent.visibility = View.GONE
            Thread {
                val list = if (rootOk) AdbGuardManager.getCurrentAdbClients() else emptyList()
                currentClients = list
                runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (list.isEmpty()) {
                        tvCurrent.text = getString(R.string.allow_current_none)
                        btnAddCurrent.visibility = View.GONE
                    } else {
                        tvCurrent.text = getString(R.string.allow_current_found, list.joinToString(", "))
                        btnAddCurrent.visibility = View.VISIBLE
                    }
                    renderEntries()
                }
            }.start()
        }

        fun doClear() {
            if (!rootOk) {
                appendLog("需要 Root 权限才能设置来源限制")
                showRootRequiredHint()
                return
            }
            dialog.dismiss()
            AdbGuardManager.saveAllowConfig(this, false, "")
            allowLeasePending = false
            Thread {
                val ok = AdbGuardManager.clearAllowSources(AdbGuardManager.readCurrentPort())
                runOnUiThread {
                    appendLog(if (ok) "allowlist cleared" else "allowlist clear failed")
                    refresh()
                }
            }.start()
        }

        fun setConfirmHeader(active: Boolean) {
            tvTitle.text = getString(if (active) R.string.allow_confirm_title_active else R.string.allow_confirm_title_inactive)
            tvTitle.setTextColor(getColor(if (active) R.color.teal else R.color.warning))
        }

        fun showStatus(st: AdbGuardManager.AllowStatus?) {
            if (st != null && st.active && st.partial) {
                setConfirmHeader(true)
                tvConfirmStatus.text = getString(R.string.allow_status_partial, st.v4Count, st.v6Count, allowReasonText(st.reason))
                tvConfirmStatus.setTextColor(getColor(R.color.warning))
            } else if (st != null && st.active) {
                setConfirmHeader(true)
                tvConfirmStatus.text = getString(R.string.allow_status_active, st.v4Count, st.v6Count)
                tvConfirmStatus.setTextColor(getColor(R.color.teal))
            } else {
                setConfirmHeader(false)
                tvConfirmStatus.text = getString(R.string.allow_status_failed, allowReasonText(st?.reason ?: ""))
                tvConfirmStatus.setTextColor(getColor(R.color.warning))
            }
        }

        fun watchRollback() {
            Thread {
                var cleared = false
                for (i in 0 until 20) {
                    if (!AdbGuardManager.isAllowPending()) {
                        cleared = true
                        break
                    }
                    try { Thread.sleep(700L) } catch (_: InterruptedException) { break }
                }
                if (!cleared) {
                    // 守护可能已停止/卡住：App 侧持锁兜底，仅在 pending 仍存在时恢复上一份或关闭
                    cleared = AdbGuardManager.rollbackAllowSources()
                }
                var restoredList: List<String> = emptyList()
                var restoredActive = false
                if (cleared) {
                    val f = AdbGuardManager.readAllowFile()
                    if (f != null && f.exists) {
                        restoredList = try {
                            SourceAllowlist.normalize(f.content)
                        } catch (_: Exception) {
                            emptyList()
                        }
                        restoredActive = restoredList.isNotEmpty()
                    }
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    refresh()
                    if (!dialog.isShowing) return@runOnUiThread
                    confirming = false
                    tvConfirmNote.visibility = View.GONE
                    tvExcluded.visibility = View.GONE
                    if (!cleared) {
                        dialog.setCancelable(true)
                        tvTitle.text = getString(R.string.allow_rollback_incomplete_title)
                        tvTitle.setTextColor(getColor(R.color.warning))
                        tvConfirmStatus.text = getString(R.string.allow_rollback_incomplete)
                        tvConfirmStatus.setTextColor(getColor(R.color.warning))
                        btnKeep.visibility = View.GONE
                        btnEditRules.visibility = View.GONE
                        btnRollback.text = getString(R.string.allow_close)
                        btnRollback.isEnabled = true
                        btnRollback.alpha = 1f
                        llConfirmButtons.visibility = View.VISIBLE
                        closeOnRollbackClick = true
                        appendLog("allowlist rollback failed")
                        dialogScroll?.post { fitDialogHeight() }
                        return@runOnUiThread
                    }
                    dialog.setCancelable(true)
                    tvTitle.text = getString(R.string.allow_rollback_done_title)
                    tvTitle.setTextColor(getColor(R.color.teal))
                    tvConfirmStatus.text = getString(if (restoredActive) R.string.allow_rollback_done_restored else R.string.allow_rollback_done_off)
                    tvConfirmStatus.setTextColor(getColor(R.color.teal))
                    if (restoredActive && restoredList.isNotEmpty()) {
                        tvRulesLabel.visibility = View.VISIBLE
                        tvRulesLabel.text = getString(R.string.allow_restored_rules_label)
                        renderRules(restoredList)
                    } else {
                        tvRulesLabel.visibility = View.GONE
                        svRules.visibility = View.GONE
                    }
                    llConfirmButtons.visibility = View.GONE
                    appendLog(if (restoredActive) "allowlist auto rolled back: previous restored" else "allowlist auto rolled back: disabled")
                    dialogScroll?.post { fitDialogHeight() }
                    countdown.postDelayed({ if (dialog.isShowing) dialog.dismiss() }, 3500L)
                }
            }.start()
        }

        fun startCountdown(startedMs: Long) {
            val elapsedSec = ((System.currentTimeMillis() - startedMs) / 1000L).toInt()
            var remaining = (AdbGuardManager.ALLOW_ROLLBACK_SECONDS - elapsedSec).coerceAtLeast(0)
            val tick = object : Runnable {
                override fun run() {
                    if (!dialog.isShowing || expired) return
                    if (remaining > 0) {
                        btnKeep.text = getString(R.string.allow_keep_countdown, remaining)
                        remaining -= 1
                        countdown.postDelayed(this, 1000L)
                    } else {
                        expired = true
                        btnKeep.text = getString(R.string.allow_keep_expired)
                        btnKeep.isEnabled = false
                        btnKeep.alpha = 0.45f
                        btnEditRules.isEnabled = false
                        btnEditRules.alpha = 0.45f
                        btnRollback.text = getString(R.string.allow_rolling_back)
                        btnRollback.isEnabled = false
                        btnRollback.alpha = 0.6f
                        tvConfirmStatus.text = getString(R.string.allow_confirm_expired_note)
                        tvConfirmStatus.setTextColor(getColor(R.color.warning))
                        countdown.removeCallbacks(this)
                        watchRollback()
                    }
                }
            }
            tick.run()
        }

        fun applyAndConfirm(list: List<String>) {
            if (!rootOk) {
                saving = false
                confirming = false
                appendLog("需要 Root 权限才能设置来源限制")
                showRootRequiredHint()
                refresh()
                return
            }
            val normalized = list.joinToString("\n")
            confirming = true
            expired = false
            closeOnRollbackClick = false
            saving = true
            dialog.setCancelable(false)
            sectionEdit.visibility = View.GONE
            sectionSave.visibility = View.GONE
            btnClear.visibility = View.GONE
            sectionConfirm.visibility = View.VISIBLE
            tvTitle.text = getString(R.string.allow_dialog_title)
            tvTitle.setTextColor(getColor(R.color.teal))
            tvConfirmStatus.text = getString(R.string.allow_apply_in_progress)
            tvConfirmStatus.setTextColor(getColor(R.color.text_secondary))
            renderRules(list)
            tvRulesLabel.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
            tvRulesLabel.text = getString(R.string.allow_confirm_rules_label)
            tvConfirmNote.visibility = View.VISIBLE
            tvConfirmNote.text = getString(R.string.allow_confirm_rules_note)
            tvExcluded.visibility = View.GONE
            llConfirmButtons.visibility = View.VISIBLE
            btnEditRules.visibility = View.VISIBLE
            btnKeep.visibility = View.VISIBLE
            btnEditRules.text = getString(R.string.allow_modify)
            btnRollback.text = getString(R.string.allow_rollback_now)
            btnKeep.text = getString(R.string.allow_keep_countdown, AdbGuardManager.ALLOW_ROLLBACK_SECONDS)
            btnKeep.isEnabled = false
            btnKeep.alpha = 0.45f
            btnRollback.isEnabled = false
            btnRollback.alpha = 0.45f
            btnEditRules.isEnabled = false
            btnEditRules.alpha = 0.45f
            dialogScroll?.post { fitDialogHeight() }

            Thread {
                val startedMs = System.currentTimeMillis()
                // 先持锁原子写入并建立 pending：这一步完成就具备完整的保留/回滚基础，立即放出按钮与倒计时
                val wrote = AdbGuardManager.writeAllowSourcesWithRollback(normalized)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (!wrote) {
                        confirming = false
                        saving = false
                        dialog.setCancelable(true)
                        sectionConfirm.visibility = View.GONE
                        sectionEdit.visibility = View.VISIBLE
                        sectionSave.visibility = View.VISIBLE
                        btnClear.visibility = View.VISIBLE
                        tvTitle.text = getString(R.string.allow_dialog_title)
                        dialog.dismiss()
                        refresh()
                        showHintDialog(getString(R.string.allow_save_failed_title), getString(R.string.allow_save_failed_message))
                        return@runOnUiThread
                    }
                    if (!confirming) return@runOnUiThread
                    AdbGuardManager.saveAllowConfig(this, true, normalized)
                    saving = false
                    btnKeep.isEnabled = true
                    btnKeep.alpha = 1f
                    btnRollback.isEnabled = true
                    btnRollback.alpha = 1f
                    btnEditRules.isEnabled = true
                    btnEditRules.alpha = 1f
                    startCountdown(startedMs)
                }
                if (wrote) {
                    // 状态与当前连接校验在按钮可用之后异步完成，不再阻塞倒计时
                    val latest = AdbGuardManager.getCurrentAdbClients()
                    val missing = latest.filterNot { SourceAllowlist.isCovered(list, it) }
                    val applied = AdbGuardManager.applyAllowNow()
                    val status = AdbGuardManager.readAllowStatus()
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        currentClients = latest
                        appendLog("allowlist saved (" + list.size + ") " + (if (applied) "applied" else "apply failed"))
                        refresh()
                        if (!confirming || !dialog.isShowing) return@runOnUiThread
                        if (missing.isNotEmpty()) {
                            tvExcluded.visibility = View.VISIBLE
                            tvExcluded.text = getString(R.string.allow_confirm_excluded_note, missing.joinToString(", "))
                        } else {
                            tvExcluded.visibility = View.GONE
                        }
                        showStatus(status)
                    }
                }
            }.start()
        }

        // Activity 重建/进程恢复：pending 租约仍在时恢复最后确认区，倒计时按 pending 起始时间计算
        fun resumeConfirm() {
            val now = System.currentTimeMillis()
            val startedMs = AdbGuardManager.readAllowPendingStart()
                ?: (now - AdbGuardManager.ALLOW_ROLLBACK_SECONDS * 1000L)
            val ruleList = entries.toList()
            confirming = true
            expired = false
            closeOnRollbackClick = false
            saving = false
            dialog.setCancelable(false)
            sectionEdit.visibility = View.GONE
            sectionSave.visibility = View.GONE
            btnClear.visibility = View.GONE
            sectionConfirm.visibility = View.VISIBLE
            renderRules(ruleList)
            tvRulesLabel.visibility = if (ruleList.isEmpty()) View.GONE else View.VISIBLE
            tvRulesLabel.text = getString(R.string.allow_confirm_rules_label)
            tvConfirmNote.visibility = View.VISIBLE
            tvConfirmNote.text = getString(R.string.allow_confirm_rules_note)
            tvExcluded.visibility = View.GONE
            llConfirmButtons.visibility = View.VISIBLE
            btnEditRules.visibility = View.VISIBLE
            btnKeep.visibility = View.VISIBLE
            btnEditRules.text = getString(R.string.allow_modify)
            btnRollback.text = getString(R.string.allow_rollback_now)
            btnKeep.text = getString(R.string.allow_keep_countdown, AdbGuardManager.ALLOW_ROLLBACK_SECONDS)
            btnKeep.isEnabled = true
            btnKeep.alpha = 1f
            btnRollback.isEnabled = true
            btnRollback.alpha = 1f
            btnEditRules.isEnabled = true
            btnEditRules.alpha = 1f
            val cached = allowStatusCache
            if (cached != null) {
                showStatus(cached)
            } else {
                setConfirmHeader(true)
                tvConfirmStatus.text = getString(R.string.allow_status_pending)
                tvConfirmStatus.setTextColor(getColor(R.color.warning))
            }
            dialogScroll?.post { fitDialogHeight() }
            Thread {
                val latest = if (rootOk) AdbGuardManager.getCurrentAdbClients() else emptyList()
                val missing = latest.filterNot { SourceAllowlist.isCovered(ruleList, it) }
                val st = AdbGuardManager.readAllowStatus()
                runOnUiThread {
                    if (isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                    currentClients = latest
                    if (st != null) allowStatusCache = st
                    if (!confirming) return@runOnUiThread
                    if (missing.isNotEmpty()) {
                        tvExcluded.visibility = View.VISIBLE
                        tvExcluded.text = getString(R.string.allow_confirm_excluded_note, missing.joinToString(", "))
                    } else {
                        tvExcluded.visibility = View.GONE
                    }
                    if (st != null) showStatus(st)
                }
            }.start()
            startCountdown(startedMs)
        }

        btnEditRules.setOnClickListener {
            if (expired || !confirming) return@setOnClickListener
            confirming = false
            saving = true
            countdown.removeCallbacksAndMessages(null)
            dialog.setCancelable(true)
            sectionConfirm.visibility = View.GONE
            sectionEdit.visibility = View.VISIBLE
            sectionSave.visibility = View.VISIBLE
            btnClear.visibility = View.VISIBLE
            tvTitle.text = getString(R.string.allow_dialog_title)
            tvTitle.setTextColor(getColor(R.color.teal))
            input.setText("")
            input.error = null
            renderEntries()
            loadCurrentClients()
            Thread {
                val ok = AdbGuardManager.rollbackAllowSources()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    saving = false
                    appendLog(if (ok) "allowlist rolled back" else "allowlist rollback failed")
                    refresh()
                    if (dialog.isShowing) renderEntries()
                }
            }.start()
        }
        btnRollback.setOnClickListener {
            if (closeOnRollbackClick) {
                dialog.dismiss()
                return@setOnClickListener
            }
            if (expired || !confirming) return@setOnClickListener
            confirming = false
            dialog.dismiss()
            Thread {
                val ok = AdbGuardManager.rollbackAllowSources()
                runOnUiThread {
                    appendLog(if (ok) "allowlist rolled back" else "allowlist rollback failed")
                    refresh()
                }
            }.start()
        }
        btnKeep.setOnClickListener {
            if (expired || !confirming) return@setOnClickListener
            confirming = false
            dialog.dismiss()
            Thread {
                val ok = AdbGuardManager.confirmAllowSources()
                runOnUiThread {
                    appendLog(if (ok) "allowlist kept" else "allowlist keep failed")
                    refresh()
                }
            }.start()
        }

        if (!applyOnOpen && !resumePending) loadCurrentClients()
        renderEntries()

        btnAddCurrent.setOnClickListener {
            if (currentClients.isEmpty()) return@setOnClickListener
            val missing = currentClients.filterNot { SourceAllowlist.isCovered(entries, it) }
            if (missing.isEmpty()) {
                input.error = null
                currentAlreadyHint = true
                renderEntries()
                val firstRow = entries.indexOfFirst { coversCurrent(it) }
                if (firstRow >= 0) {
                    val row = llRows.getChildAt(firstRow)
                    svList?.post { if (row != null) svList.smoothScrollTo(0, row.top) }
                }
                return@setOnClickListener
            }
            for (item in missing) {
                if (!entries.contains(item)) entries.add(item)
            }
            input.error = null
            currentAlreadyHint = false
            renderEntries()
            svList?.post { svList.fullScroll(View.FOCUS_DOWN) }
        }

        btnAdd.setOnClickListener {
            if (addEntries(input.text.toString())) {
                input.setText("")
                input.error = null
            }
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                if (addEntries(input.text.toString())) {
                    input.setText("")
                    input.error = null
                }
                true
            } else false
        }
        btnClear.setOnClickListener {
            entries.clear()
            input.setText("")
            input.error = null
            currentAlreadyHint = false
            renderEntries()
        }
        dialog.findViewById<TextView>(R.id.btnCancel)?.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener {
            if (saving || confirming) return@setOnClickListener
            saving = true
            val pendingText = input.text.toString().trim()
            if (pendingText.isNotEmpty() && !addEntries(pendingText)) {
                saving = false
                return@setOnClickListener
            }
            input.setText("")
            val list = entries.toList()
            if (list.isEmpty()) {
                doClear()
                return@setOnClickListener
            }
            // 保存即应用：白名单不存在“只存草稿”路径，写入后进入 60 秒保留确认（可靠回滚依赖被动守护）
            if (!guardOn) {
                saving = false
                appendLog("来源限制需要开启被动守护")
                showHintDialog(getString(R.string.allow_label), getString(R.string.allow_need_guard))
                return@setOnClickListener
            }
            if (!rootOk) {
                saving = false
                appendLog("需要 Root 权限才能设置来源限制")
                showRootRequiredHint()
                return@setOnClickListener
            }
            applyAndConfirm(list)
        }

        dialog.setOnDismissListener {
            countdown.removeCallbacksAndMessages(null)
            dialogScroll?.let { sv ->
                if (sv.viewTreeObserver.isAlive) sv.viewTreeObserver.removeOnGlobalLayoutListener(layoutListener)
            }
            if (allowDialog === dialog) allowDialog = null
        }
        dialog.show()
        allowDialog = dialog
        val w = (resources.displayMetrics.widthPixels * 0.9).toInt()
        dialog.window?.setLayout(w, android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        dialogScroll?.viewTreeObserver?.addOnGlobalLayoutListener(layoutListener)
        dialogScroll?.post { fitDialogHeight() }
        if (applyOnOpen) applyAndConfirm(entries.toList())
        else if (resumePending) resumeConfirm()
    }

    // #7: refresh shield state in-memory after arm/disarm
    private fun toggleShield(on: Boolean) {
        if (!xposedOk) {
            appendLog("需要 LSPosed 启用本模块才能激活主动守护")
            showLsposedHint()
            swShield.isChecked = !on
            return
        }
        Thread {
            val ok = if (on) ShieldStateFile.arm() else ShieldStateFile.disarm()
            val active = ShieldStateFile.exists() && xposedOk
            shieldOn = active
            runOnUiThread {
                appendLog(if (on) "active shield on" else "active shield off")
                if (!ok) appendLog("盾状态文件写入失败（可能无 Root），盾状态未真正切换")
                tvShield.text = if (active) getString(R.string.shield_active) else getString(R.string.shield_inactive)
                swShield.isChecked = active
                cardXposed.strokeColor = getColor(if (active) R.color.card_border_on else R.color.card_border_off)
                tintCircle(icShield, active)
            }
        }.start()
    }

    // #3: move setPref into Thread after shell command succeeds
    // S3: serialize toggles + discard superseded ones to avoid adbd race and UI flicker
    private val adbWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val adbToggleSeq = java.util.concurrent.atomic.AtomicInteger(0)

    private fun toggleAdb(on: Boolean) {
        val canSecure = SecureSettingsPermission.isGranted(this)
        if (!rootOk && !canSecure) {
            appendLog("需要 Root 权限才能开关无线 ADB")
            showRootRequiredHint()
            swAdb.isChecked = !on
            return
        }
        val seq = adbToggleSeq.incrementAndGet()
        adbWorker.execute {
            if (seq != adbToggleSeq.get()) return@execute
            val secure = SecureSettingsPermission.ensureGranted(applicationContext, rootOk)
            if (!secure) {
                runOnUiThread {
                    if (seq == adbToggleSeq.get()) {
                        appendLog("需要 WRITE_SECURE_SETTINGS 权限才能关闭最高意志开关")
                        showRootRequiredHint()
                        swAdb.isChecked = !on
                    }
                }
                return@execute
            }
            performToggle(on, seq, secure)
        }
    }

    private fun performToggle(on: Boolean, seq: Int, secure: Boolean) {
        if (on) {
            // User wants ADB on: clear intent file so guard resumes
            val intentWasPresent = rootOk && AdbGuardManager.isUserDisabledAdb()
            val intentCleared = !rootOk || AdbGuardManager.clearUserDisabledAdb()
            val secureOk = intentCleared && writeAdbWifiSetting(true, secure)
            if (!secureOk && rootOk) {
                if (intentWasPresent) AdbGuardManager.writeUserDisabledAdb()
                else AdbGuardManager.clearUserDisabledAdb()
            }
            if (secureOk && rootOk) {
                ShellUtils.executeSu("setprop service.adb.tcp.port 5555")
                ShellUtils.executeSu("stop adbd && start adbd")
                // 固定端口已被设置：确保卸载清理器在位（没开被动守护时的兜底）
                AdbGuardManager.ensureUninstallCleaner(this)
            }
            runOnUiThread { appendLog(if (secureOk) "adb enabling on port 5555" else "adb enable failed (no permission)") }
        } else {
            // User wants ADB off: write intent file so guard won't restore
            val intentWasPresent = rootOk && AdbGuardManager.isUserDisabledAdb()
            val intentWritten = !rootOk || AdbGuardManager.writeUserDisabledAdb()
            // 必须用本应用自己的 uid 写：盾 armed 时只放行本应用，root/su 写入会被盾拦
            val secureOk = intentWritten && writeAdbWifiSetting(false, secure)
            if (!secureOk && rootOk) {
                if (intentWasPresent) AdbGuardManager.writeUserDisabledAdb()
                else AdbGuardManager.clearUserDisabledAdb()
            }
            if (secureOk && rootOk) {
                ShellUtils.executeSu("setprop service.adb.tcp.port 0")
                // adbd 只在启动时读端口属性，不重启的话 5555 监听仍然在（"假关闭"）
                ShellUtils.executeSu("stop adbd && start adbd")
                // 固定端口已释放，清理器不再需要（保持零残留）
                AdbGuardManager.removeUninstallCleaner()
            }
            runOnUiThread { appendLog(if (secureOk) "adb disabled" else "adb disable failed (no permission)") }
        }
        Thread.sleep(1000)
        if (seq != adbToggleSeq.get()) return
        val adbW = if (rootOk) ShellUtils.executeSu("settings get global adb_wifi_enabled")
                   else getSecureAdb()
        val adbR = if (rootOk) ShellUtils.executeSu("getprop service.adb.tcp.port")
                   else adbW
        val ip = getLocalIp()
        adbOn = wirelessAdbOn(adbR, adbW, rootOk)
        runOnUiThread {
            ipText = ip
            tvIp.text = ip.ifEmpty { "--" }
            tvAdb.text = if (adbOn) getString(R.string.adb_active) else getString(R.string.adb_inactive)
            swAdb.isChecked = adbOn
            cardAdb.strokeColor = getColor(if (adbOn) R.color.card_border_on else R.color.card_border_off)
            tintCircle(icAdb, adbOn)
            appendLog("adb port now " + (adbR.scalar().ifEmpty { "0" }))
        }
    }

    /** 有 root 时必须端口=5555 且 wifi 开关=1；无 root 时只看 wifi 开关。 */
    private fun wirelessAdbOn(portOut: ShellUtils.Result, wifiOut: ShellUtils.Result, hasRoot: Boolean): Boolean {
        val wifiOn = wifiOut.isSuccess() && wifiOut.scalar() == "1"
        if (!hasRoot) return wifiOn
        return portOut.isSuccess() && portOut.scalar() == "5555" && wifiOn
    }

    private fun showRootRequiredHint() {
        showHintDialog("需要 Root 权限",
            "请在 KernelSU/Magisk 中授权本应用后再操作。\n\n有 Root 后无线 ADB 开关、被动守护等全部功能即可正常使用。")
    }

    private fun showLsposedHint() {
        showHintDialog("需要 LSPosed",
            "主动守护依赖 Xposed 拦截，需要在 LSPosed 中启用本模块。\n\n作用域勾选 system + com.android.settings（自身应用自动注入），启用后重启生效。")
    }

    private fun showHintDialog(title: String, message: String) {
        val dialog = android.app.Dialog(this)
        dialog.setContentView(R.layout.dialog_hint)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.findViewById<android.widget.TextView>(R.id.txtTitle)?.text = title
        dialog.findViewById<android.widget.TextView>(R.id.txtHint)?.text = message
        dialog.findViewById<android.widget.TextView>(R.id.btnOk)?.setOnClickListener { dialog.dismiss() }
        dialog.show()
        val w = resources.displayMetrics.widthPixels
        dialog.window?.setLayout((w * 0.88).toInt(), android.view.WindowManager.LayoutParams.WRAP_CONTENT)
    }

    private fun putSecureAdb(on: Boolean): Boolean {
        return try {
            Settings.Global.putString(contentResolver, "adb_wifi_enabled", if (on) "1" else "0")
        } catch (_: Exception) { false }
    }

    /** 只用自己的 uid 写；最高意志关闭时不能退回会被主动盾拦截的 su。 */
    private fun writeAdbWifiSetting(on: Boolean, secure: Boolean): Boolean {
        return secure && putSecureAdb(on)
    }

    private fun getSecureAdb(): ShellUtils.Result {
        val v = try { Settings.Global.getString(contentResolver, "adb_wifi_enabled") } catch (_: Exception) { null }
        return if (v != null) ShellUtils.Result(0, v) else ShellUtils.Result(-1, "")
    }

    private fun toggleAbout() {
        if (tvAboutDesc.visibility == View.VISIBLE) {
            tvAboutDesc.visibility = View.GONE
            tvAboutToggle.text = getString(R.string.about_expand)
        } else {
            tvAboutDesc.visibility = View.VISIBLE
            tvAboutToggle.text = getString(R.string.about_collapse)
        }
    }
}
