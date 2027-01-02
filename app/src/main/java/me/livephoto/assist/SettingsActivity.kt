package me.livephoto.assist

import android.app.Activity
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper

/**
 * 极简模块设置页（通过 LSPosed 管理器模块卡片右上角设置图标进入）。
 *
 * 仅使用 Android 原生控件 + libxposed RemotePreferences，零第三方 UI 库依赖，
 * 不联网、不向微信数据目录写入任何文件。
 */
class SettingsActivity : Activity() {

    private data class ToggleBinding(
        val key: String,
        val defaultValue: Boolean,
        val toggle: Switch,
        val row: LinearLayout
    )

    private var remotePrefs: SharedPreferences? = null
    private lateinit var statusView: TextView
    private val bindings = mutableListOf<ToggleBinding>()
    private var muteBinding: ToggleBinding? = null
    private var isUpdatingUi = false

    private val serviceListener = object : XposedServiceHelper.OnServiceListener {
        override fun onServiceBind(service: XposedService) {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val prefs = runCatching { service.getRemotePreferences(ModulePrefs.PREFS_NAME) }.getOrNull()
                remotePrefs = prefs
                if (prefs != null) {
                    statusView.text = "LSPosed 服务已连接（${service.frameworkName} ${service.frameworkVersion}）"
                    statusView.setTextColor(Color.parseColor("#1B873F"))
                    applyPrefsToUi(prefs, enabled = true)
                } else {
                    statusView.text = "无法获取 RemotePreferences，请确认 LSPosed 版本支持 API 102"
                    statusView.setTextColor(Color.parseColor("#C26D00"))
                    applyPrefsToUi(null, enabled = false)
                }
            }
        }

        override fun onServiceDied(service: XposedService) {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                remotePrefs = null
                statusView.text = "LSPosed 服务已断开，请重新打开设置页"
                statusView.setTextColor(Color.parseColor("#C26D00"))
                applyPrefsToUi(null, enabled = false)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val bgColor = if (dark) Color.parseColor("#121316") else Color.parseColor("#F5F6F8")
        val cardColor = if (dark) Color.parseColor("#1E2025") else Color.WHITE
        val titleColor = if (dark) Color.parseColor("#F1F3F5") else Color.parseColor("#1A1C1E")
        val subColor = if (dark) Color.parseColor("#A0A6B1") else Color.parseColor("#636A73")
        val dividerColor = if (dark) Color.parseColor("#2B2F36") else Color.parseColor("#EAECEF")
        val accentColor = if (dark) Color.parseColor("#7AB7FF") else Color.parseColor("#1A73E8")

        window.statusBarColor = bgColor
        window.navigationBarColor = bgColor
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.setSystemBarsAppearance(
                if (dark) 0 else android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            )
        }

        val root = ScrollView(this).apply {
            setBackgroundColor(bgColor)
            isFillViewport = true
            fitsSystemWindows = true
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(28))
        }
        root.addView(container, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 顶部标题与版本
        val verName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        }.getOrDefault("")

        container.addView(TextView(this).apply {
            text = "LivePhotoUnlock Next"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(titleColor)
        })
        container.addView(TextView(this).apply {
            text = "版本 $verName · 微信实况与 Pixel 视频兼容模块"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(subColor)
            setPadding(0, dp(4), 0, dp(12))
        })

        // 服务状态条
        statusView = TextView(this).apply {
            text = "正在连接 LSPosed 服务…（如未连接，请先在 LSPosed 中启用本模块）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Color.parseColor("#C26D00"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(cardColor)
                cornerRadius = dp(12).toFloat()
            }
        }
        container.addView(statusView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(16) })

        // 分组 1：实况体验增强
        addSectionTitle(container, "实况体验增强", accentColor)
        val liveCard = createCard(cardColor)
        addToggleRow(
            liveCard,
            key = ModulePrefs.KEY_LIVE_BADGE,
            defaultValue = true,
            title = "缩略图「实况」角标",
            subtitle = "朋友圈单/多图、好友/群聊气泡、聊天「图片与视频」历史宫格直接显示实况角标",
            titleColor = titleColor,
            subColor = subColor,
            dividerColor = dividerColor,
            withDivider = true
        )
        addToggleRow(
            liveCard,
            key = ModulePrefs.KEY_AUTO_PLAY,
            defaultValue = true,
            title = "点开实况图自动播放一次",
            subtitle = "朋友圈、聊天、历史画廊及新/旧相册预览点开或切页时自动播放一次（不循环）",
            titleColor = titleColor,
            subColor = subColor,
            dividerColor = dividerColor,
            withDivider = true
        )
        muteBinding = addToggleRow(
            liveCard,
            key = ModulePrefs.KEY_AUTO_PLAY_MUTE,
            defaultValue = false,
            title = "自动播放时默认静音",
            subtitle = "点开及反复左右切换均静音；手动点击一次实况按钮后，本次浏览切换其他实况图全部有声",
            titleColor = titleColor,
            subColor = subColor,
            dividerColor = dividerColor,
            withDivider = true
        )
        addToggleRow(
            liveCard,
            key = ModulePrefs.KEY_RELAX_DURATION,
            defaultValue = true,
            title = "放宽实况时长限制",
            subtitle = "放宽朋友圈与聊天实况本地 4 秒上限至 10 秒（最终受微信服务端限制）",
            titleColor = titleColor,
            subColor = subColor,
            dividerColor = dividerColor,
            withDivider = false
        )
        container.addView(liveCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(16) })

        // 分组 2：Pixel / Android 17 视频兼容
        addSectionTitle(container, "Pixel / Android 17 视频兼容", accentColor)
        val videoCard = createCard(cardColor)
        addToggleRow(
            videoCard,
            key = ModulePrefs.KEY_PIXEL_COLOR_FIX,
            defaultValue = true,
            title = "Pixel 视频播放发白修复",
            subtitle = "禁用 sifeng 8-bit 锐化、注入 SDR 色调映射，并为普通视频播放器启用 SurfaceView",
            titleColor = titleColor,
            subColor = subColor,
            dividerColor = dividerColor,
            withDivider = true
        )
        addToggleRow(
            videoCard,
            key = ModulePrefs.KEY_A17_SEND_FIX,
            defaultValue = true,
            title = "Android 17 发视频卡死修复",
            subtitle = "跳过软编离屏纹理无消费 dummy Surface 的无效 swapBuffers，解决红感叹号 / -206 超时",
            titleColor = titleColor,
            subColor = subColor,
            dividerColor = dividerColor,
            withDivider = false
        )
        container.addView(videoCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(18) })

        // 底部说明
        container.addView(TextView(this).apply {
            text = "提示：修改开关后请强停并重启微信以生效（“自动播放时默认静音”在自动播放开启时可即时生效）。\n核心实况收发、相册快检与 Google 相册标准 XMP 导出始终开启；本模块不联网、不向微信目录写入额外文件。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(subColor)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(4), 0, dp(4), 0)
        })

        setContentView(root)
        applyPrefsToUi(null, enabled = false)
        XposedServiceHelper.registerListener(serviceListener)
    }

    private fun addSectionTitle(parent: LinearLayout, text: String, color: Int) {
        parent.addView(TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(color)
            setPadding(dp(4), 0, dp(4), dp(8))
        })
    }

    private fun createCard(cardColor: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(cardColor)
                cornerRadius = dp(14).toFloat()
            }
        }
    }

    private fun addToggleRow(
        card: LinearLayout,
        key: String,
        defaultValue: Boolean,
        title: String,
        subtitle: String,
        titleColor: Int,
        subColor: Int,
        dividerColor: Int,
        withDivider: Boolean
    ): ToggleBinding {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(14), dp(14))
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        textCol.addView(TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(titleColor)
        })
        textCol.addView(TextView(this).apply {
            text = subtitle
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(subColor)
            setPadding(0, dp(3), dp(10), 0)
        })
        row.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val sw = Switch(this).apply {
            isChecked = defaultValue
            setOnCheckedChangeListener { _, isChecked ->
                if (isUpdatingUi) return@setOnCheckedChangeListener
                remotePrefs?.edit()?.putBoolean(key, isChecked)?.apply()
                if (key == ModulePrefs.KEY_AUTO_PLAY) {
                    updateMuteRowState(autoPlayEnabled = isChecked, serviceReady = remotePrefs != null)
                }
            }
        }
        row.addView(sw)
        row.setOnClickListener {
            if (sw.isEnabled) sw.toggle()
        }
        card.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        if (withDivider) {
            card.addView(View(this).apply {
                setBackgroundColor(dividerColor)
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
            })
        }

        val binding = ToggleBinding(key, defaultValue, sw, row)
        bindings.add(binding)
        return binding
    }

    private fun applyPrefsToUi(prefs: SharedPreferences?, enabled: Boolean) {
        isUpdatingUi = true
        var autoPlayVal = true
        for (b in bindings) {
            val value = prefs?.getBoolean(b.key, b.defaultValue) ?: b.defaultValue
            b.toggle.isChecked = value
            b.toggle.isEnabled = enabled
            b.row.alpha = if (enabled) 1f else 0.55f
            if (b.key == ModulePrefs.KEY_AUTO_PLAY) {
                autoPlayVal = value
            }
        }
        updateMuteRowState(autoPlayEnabled = autoPlayVal, serviceReady = enabled)
        isUpdatingUi = false
    }

    private fun updateMuteRowState(autoPlayEnabled: Boolean, serviceReady: Boolean) {
        val mb = muteBinding ?: return
        val active = serviceReady && autoPlayEnabled
        mb.toggle.isEnabled = active
        mb.row.alpha = if (active) 1f else 0.45f
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
