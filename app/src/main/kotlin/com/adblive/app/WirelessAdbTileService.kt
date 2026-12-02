package com.adblive.app

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.adblive.app.util.AdbGuardManager
import com.adblive.app.util.SecureSettingsPermission
import com.adblive.app.util.ShellUtils
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** 下拉快捷磁贴：开关无线 ADB（端口固定 5555）。 */
class WirelessAdbTileService : TileService() {

    private enum class AdbState {
        ON,
        OFF,
        INCONSISTENT,
        UNKNOWN,
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    /** onStartListening 节流：系统每次下拉/磁贴可见都会回调，避免短时间内重复起 su。 */
    @Volatile private var lastListenMs = 0L

    override fun onStartListening() {
        super.onStartListening()
        val now = System.currentTimeMillis()
        if (now - lastListenMs < LISTEN_THROTTLE_MS) return
        lastListenMs = now
        worker.execute { updateTileState() }
    }

    override fun onClick() {
        super.onClick()
        setTileUnavailable()
        val sequence = toggleSequence.incrementAndGet()
        worker.execute {
            if (sequence != toggleSequence.get()) return@execute
            toggleAdb(sequence)
            // 尝试收起下拉控制中心（原生无官方 API，部分 ROM 会拦截，不保证生效）
            runCatching { sendBroadcast(Intent("android.intent.action.CLOSE_SYSTEM_DIALOGS")) }
        }
    }

    private fun toggleAdb(sequence: Int) {
        val root = ShellUtils.probeRoot()
        val secure = SecureSettingsPermission.ensureGranted(applicationContext, root)
        if (!secure) {
            publishState(AdbState.UNKNOWN)
            return
        }

        val current = readAdbState(root, secure)
        if (current == AdbState.UNKNOWN) {
            publishState(current)
            return
        }
        val targetOn = current != AdbState.ON
        if (!applyAdbState(targetOn, root, secure)) {
            if (sequence != toggleSequence.get()) return
            publishState(readAdbState(root, secure))
            return
        }

        Thread.sleep(READBACK_DELAY_MS)
        if (sequence != toggleSequence.get()) return
        publishState(readAdbState(root, secure))
    }

    private fun applyAdbState(targetOn: Boolean, root: Boolean, secure: Boolean): Boolean {
        var intentWasPresent = false
        if (root) {
            intentWasPresent = AdbGuardManager.isUserDisabledAdb()
            val intentChanged = if (targetOn) {
                AdbGuardManager.clearUserDisabledAdb()
            } else {
                AdbGuardManager.writeUserDisabledAdb()
            }
            if (!intentChanged) return false
        }

        if (!writeWifiSetting(targetOn, root, secure)) {
            if (root) restoreIntent(intentWasPresent)
            return false
        }

        if (root) {
            val port = if (targetOn) "5555" else "0"
            val restart = ShellUtils.executeSu(
                "setprop service.adb.tcp.port " + port + " && stop adbd && start adbd"
            )
            if (!restart.isSuccess()) {
                restoreIntent(intentWasPresent)
                writeWifiSetting(!targetOn, root, secure)
                val previousPort = if (targetOn) "0" else "5555"
                ShellUtils.executeSu(
                    "setprop service.adb.tcp.port " + previousPort + " && stop adbd && start adbd"
                )
                return false
            }
            if (targetOn) {
                AdbGuardManager.ensureUninstallCleaner(applicationContext)
            } else {
                AdbGuardManager.removeUninstallCleaner()
            }
        }
        return true
    }

    private fun restoreIntent(intentWasPresent: Boolean) {
        if (intentWasPresent) {
            AdbGuardManager.writeUserDisabledAdb()
        } else {
            AdbGuardManager.clearUserDisabledAdb()
        }
    }

    private fun writeWifiSetting(targetOn: Boolean, root: Boolean, secure: Boolean): Boolean {
        val value = if (targetOn) "1" else "0"
        writeSecureAdb(targetOn)
        if (wifiMatches(targetOn, secure)) return true
        if (!root || !targetOn || !secure) return false
        ShellUtils.executeSu("settings put global adb_wifi_enabled " + value)
        return wifiMatches(targetOn, secure)
    }

    private fun wifiMatches(targetOn: Boolean, secure: Boolean): Boolean {
        val result = if (secure) {
            readSecureAdb()
        } else {
            ShellUtils.executeSu("settings get global adb_wifi_enabled")
        }
        val expected = if (targetOn) "1" else "0"
        return result.isSuccess() && result.scalar() == expected
    }

    private fun readAdbState(root: Boolean, hasPermission: Boolean): AdbState {
        if (!root && !hasPermission) return AdbState.UNKNOWN

        var wifi: String?
        var port: String? = null

        if (hasPermission) {
            // 有 secure 权限：wifi 走自己 uid 读，不起 su；root 时端口再单独读一次
            val wifiResult = readSecureAdb()
            if (!wifiResult.isSuccess()) return AdbState.UNKNOWN
            wifi = wifiResult.scalar()
            if (!root) {
                return when (wifi) {
                    "1" -> AdbState.ON
                    "0" -> AdbState.OFF
                    else -> AdbState.INCONSISTENT
                }
            }
            val portResult = ShellUtils.executeSu("getprop service.adb.tcp.port")
            if (!portResult.isSuccess()) return AdbState.UNKNOWN
            port = portResult.scalar()
        } else {
            // 无 secure 权限：wifi 开关和端口合并到同一条 su 里读取，避免起两个 su 进程
            val merged = ShellUtils.executeSu(
                "settings get global adb_wifi_enabled; getprop service.adb.tcp.port"
            )
            if (!merged.isSuccess()) return AdbState.UNKNOWN
            val lines = merged.output.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("libc:", ignoreCase = true) &&
                        !it.contains("Access denied finding property", ignoreCase = true) }
                .toList()
            wifi = lines.getOrNull(0)?.split(Regex("\\s+"))?.lastOrNull()
            port = lines.getOrNull(1)?.split(Regex("\\s+"))?.lastOrNull()
            if (!root) {
                return when (wifi) {
                    "1" -> AdbState.ON
                    "0" -> AdbState.OFF
                    else -> AdbState.INCONSISTENT
                }
            }
        }

        return when {
            wifi == "1" && port == "5555" -> AdbState.ON
            wifi == "0" && port == "0" -> AdbState.OFF
            else -> AdbState.INCONSISTENT
        }
    }

    private fun updateTileState() {
        val root = ShellUtils.probeRoot()
        val secure = SecureSettingsPermission.ensureGranted(applicationContext, root)
        val state = if (root || secure) readAdbState(root, secure) else AdbState.UNKNOWN
        publishState(state)
    }

    private fun publishState(state: AdbState) {
        mainHandler.post {
            val tile = qsTile ?: return@post
            tile.state = when (state) {
                AdbState.ON -> Tile.STATE_ACTIVE
                AdbState.OFF -> Tile.STATE_INACTIVE
                AdbState.INCONSISTENT,
                AdbState.UNKNOWN,
                -> Tile.STATE_UNAVAILABLE
            }
            tile.updateTile()
        }
    }

    private fun setTileUnavailable() {
        publishState(AdbState.UNKNOWN)
    }

    private fun writeSecureAdb(on: Boolean): Boolean {
        return try {
            Settings.Global.putString(
                applicationContext.contentResolver,
                "adb_wifi_enabled",
                if (on) "1" else "0"
            )
        } catch (_: Exception) {
            false
        }
    }

    private fun readSecureAdb(): ShellUtils.Result {
        val value = try {
            Settings.Global.getString(applicationContext.contentResolver, "adb_wifi_enabled")
        } catch (_: Exception) {
            null
        }
        return if (value != null) ShellUtils.Result(0, value) else ShellUtils.Result(-1, "")
    }

    private companion object {
        const val READBACK_DELAY_MS = 1_000L
        const val LISTEN_THROTTLE_MS = 2_000L
        val worker = Executors.newSingleThreadExecutor()
        val toggleSequence = AtomicInteger(0)
    }
}
