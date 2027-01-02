package me.livephoto.assist

import android.content.SharedPreferences
import io.github.libxposed.api.XposedModule

/**
 * 模块远程偏好设置（基于 libxposed API 102 RemotePreferences）。
 *
 * - 设置页通过 XposedService 写入模块自己的远程偏好，微信进程只读，不向微信目录写入任何文件；
 * - 若 RemotePreferences 暂不可用，所有开关均自动回退到安全默认值（与 v2.16.1 行为完全一致）。
 */
internal object ModulePrefs {

    const val PREFS_NAME = "livephoto_next_prefs"

    const val KEY_LIVE_BADGE = "enable_live_badge"
    const val KEY_AUTO_PLAY = "enable_auto_play"
    const val KEY_AUTO_PLAY_MUTE = "enable_auto_play_mute"
    const val KEY_PIXEL_COLOR_FIX = "enable_pixel_color_fix"
    const val KEY_A17_SEND_FIX = "enable_a17_send_fix"
    const val KEY_RELAX_DURATION = "enable_relax_live_duration"

    @Volatile private var remotePrefs: SharedPreferences? = null

    fun init(module: XposedModule) {
        remotePrefs = runCatching { module.getRemotePreferences(PREFS_NAME) }.getOrNull()
    }

    val enableLiveBadge: Boolean
        get() = readBool(KEY_LIVE_BADGE, true)

    val enableAutoPlay: Boolean
        get() = readBool(KEY_AUTO_PLAY, true)

    val enableAutoPlayMute: Boolean
        get() = readBool(KEY_AUTO_PLAY_MUTE, false)

    val enablePixelColorFix: Boolean
        get() = readBool(KEY_PIXEL_COLOR_FIX, true)

    val enableA17SendFix: Boolean
        get() = readBool(KEY_A17_SEND_FIX, true)

    val enableRelaxLiveDuration: Boolean
        get() = readBool(KEY_RELAX_DURATION, true)

    private fun readBool(key: String, def: Boolean): Boolean {
        val sp = remotePrefs ?: return def
        return runCatching { sp.getBoolean(key, def) }.getOrDefault(def)
    }

    fun summary(): String =
        "prefs(badge=$enableLiveBadge,autoPlay=$enableAutoPlay,mute=$enableAutoPlayMute,pixelColor=$enablePixelColorFix,a17Send=$enableA17SendFix,relaxDur=$enableRelaxLiveDuration)"
}
