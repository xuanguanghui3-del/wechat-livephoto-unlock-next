package me.livephoto.assist

import android.app.Activity
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/**
 * 实况照片点开 / 切换查看时自动播放一次（不循环），支持可选「自动播放时默认静音」。
 *
 * 静音会话状态机（当 ModulePrefs.enableAutoPlayMute == true）：
 * - 每次进入实况浏览会话默认 sessionUnmuted = false：点开及反复左右切换均保持静音；
 * - 只有用户手动点击实况按钮后，才将 sessionUnmuted 置为 true：当次立即有声播放，
 *   且本次浏览内继续左右切换其他实况图也全部有声播放（点一次全部激活）；
 * - 退出浏览回到聊天/朋友圈/相册列表页时，自动重置 sessionUnmuted = false。
 *
 * 纯本地 UI 播放触发，不联网、不写文件。
 */
internal object LivePhotoAutoPlay {

    private const val TAG = "LivePhotoUnlock"
    private const val CLS_SNS_LIVE_VIEW =
        "com.tencent.mm.plugin.sns.ui.improve.view.flexible.FlexibleLivePhotoView"
    private const val CLS_CLASSIC_PREVIEW_PLAYER = "com.tencent.mm.player.b"
    private const val CLS_CLASSIC_LIVE_CLICK = "nc1.t"
    private const val CLS_PICKER_LIVE_CLICK = "v14.v"
    private const val CLS_TP_PLAYER = "com.tencent.thumbplayer.tplayer.TPPlayer"

    internal const val DEFAULT_CHAT_LIVE_LAYER = "aw5.m0"
    internal const val DEFAULT_HISTORY_LIVE_LAYER = "sq5.e2"
    internal const val DEFAULT_PICKER_PREVIEW_LIVE_LAYER = "v14.y"

    private const val VISIBLE_PLAY_THRESHOLD = 0.65f
    private const val MAX_VISIBILITY_POLLS = 45

    private class GalleryLayerState {
        var selected: Boolean = false
        var triggeredInCurrentSelect: Boolean = false
        var waitingForResource: Boolean = false
        var polling: Boolean = false
        var token: Int = 0
        var pendingTask: Runnable? = null
        var pendingViewRef: WeakReference<View>? = null
    }

    private fun findViewFieldInHierarchy(cls: Class<*>): Field? {
        var cur: Class<*>? = cls.superclass
        while (cur != null && cur != Any::class.java) {
            cur.declaredFields.firstOrNull { it.type == View::class.java }?.let { f ->
                f.isAccessible = true
                return f
            }
            cur = cur.superclass
        }
        return null
    }

    private fun computeVisibleRatio(view: View): Float {
        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0) return -1f
        if (!view.isAttachedToWindow) return 0f
        val visibleRect = Rect()
        if (!view.getGlobalVisibleRect(visibleRect)) return 0f
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val viewRect = Rect(loc[0], loc[1], loc[0] + w, loc[1] + h)
        val intersect = Rect()
        if (!intersect.setIntersect(viewRect, visibleRect)) return 0f
        return (intersect.width().toFloat() * intersect.height().toFloat()) / (w.toFloat() * h.toFloat())
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingTasks = WeakHashMap<Any, Runnable>()

    /** 标记当前线程是否正在执行本模块的自动播放调用（用于区分自动播放 vs 用户手动点击） */
    private val tlInAutoPlay = ThreadLocal<Boolean>()

    /** 本次实况浏览会话是否已由用户手动点击实况按钮激活声音 */
    @Volatile private var sessionUnmuted = false

    /** 当前是否处于实况预览会话中（避免干扰普通视频播放器） */
    @Volatile private var inLiveSession = false

    /** 记录曾被本模块静音过的 TPPlayer 实例，便于用户在播放任意阶段手动点击时立刻恢复有声 */
    private val autoMutedPlayers: MutableSet<Any> =
        Collections.newSetFromMap(WeakHashMap())

    @Volatile private var tpSetOutputMuteMethod: java.lang.reflect.Method? = null
    private val tlInMuteForce = ThreadLocal<Boolean>()

    /** 退出预览回到列表/聊天主界面时重置本次浏览的激活状态 */
    fun onActivityResumed(activity: Activity) {
        val name = activity.javaClass.name
        if (name.endsWith(".LauncherUI") ||
            name.endsWith(".ChattingUI") ||
            name.endsWith(".SnsTimeLineUI") ||
            name.endsWith(".ImproveSnsTimelineUI") ||
            name.endsWith(".SnsUserUI") ||
            name.endsWith(".AlbumPreviewUI") ||
            name.endsWith(".LocalMediaPickerUI") ||
            name.endsWith(".MsgHistoryGalleryUI")
        ) {
            sessionUnmuted = false
            inLiveSession = false
        }
    }

    private inline fun runAsAutoPlay(block: () -> Unit) {
        inLiveSession = true
        tlInAutoPlay.set(true)
        try {
            block()
        } finally {
            tlInAutoPlay.remove()
        }
    }

    private fun forceMute(player: Any, mute: Boolean) {
        val m = tpSetOutputMuteMethod ?: return
        tlInMuteForce.set(true)
        try {
            m.invoke(player, mute)
        } finally {
            tlInMuteForce.remove()
        }
    }

    /** 任何播放阶段手动点击实况按钮：立刻激活本次会话声音，并马上对正在静音播放的播放器解除静音 */
    private fun onManualLiveActivated() {
        inLiveSession = true
        sessionUnmuted = true
        val snapshot = synchronized(autoMutedPlayers) {
            val list = autoMutedPlayers.toList()
            autoMutedPlayers.clear()
            list
        }
        for (p in snapshot) {
            runCatching { forceMute(p, false) }
        }
    }

    fun registerHooks(
        module: XposedModule,
        loader: ClassLoader,
        chatLayerClass: String = DEFAULT_CHAT_LIVE_LAYER,
        historyLayerClass: String = DEFAULT_HISTORY_LIVE_LAYER,
        pickerLayerClass: String = DEFAULT_PICKER_PREVIEW_LIVE_LAYER
    ): String {
        if (!ModulePrefs.enableAutoPlay) {
            return "autoPlay=disabled"
        }
        val snsOk = hookSnsAutoPlay(module, loader)
        val chatOk = hookMediaGalleryLayer(module, loader, chatLayerClass, "E0")
        val historyOk = hookMediaGalleryLayer(module, loader, historyLayerClass, "F0")
        val pickerOk = hookPickerPreviewLayer(module, loader, pickerLayerClass)
        val classicOk = hookClassicPreviewPlayer(module, loader)
        val muteOk = hookAutoPlayMute(module, loader)
        return "autoPlay(sns=$snsOk,chat=$chatOk,hist=$historyOk,picker=$pickerOk,album=$classicOk,muteHook=$muteOk)"
    }

    private fun hookSnsAutoPlay(module: XposedModule, loader: ClassLoader): Boolean {
        return runCatching {
            val cls = Class.forName(CLS_SNS_LIVE_VIEW, false, loader)
            val fieldReady = cls.getDeclaredField("B").apply { isAccessible = true }
            val fieldState = cls.getDeclaredField("w").apply { isAccessible = true }
            val methodPrepare = cls.getDeclaredMethod("o").apply { isAccessible = true }
            val methodLog = cls.getDeclaredMethod("l", String::class.java).apply { isAccessible = true }
            val methodPlay = cls.getDeclaredMethod(
                "n",
                cls,
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Any::class.java
            ).apply { isAccessible = true }

            module.hook(methodPrepare)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .intercept { chain ->
                    val self = chain.getThisObject()
                    // 先置 B=true 再进原方法，避免本地已缓存图片在 proceed() 期间瞬间回调 pp4.n 时读到 B=false 漏播
                    if (self != null) {
                        inLiveSession = true
                        runCatching { fieldReady.setBoolean(self, true) }
                    }
                    val res = chain.proceed()
                    // 兜底：若重复点开已缓存图时状态已处于 DOWNLOAD_BIG_IMAGE_SUC 且尚未消费 B，post 触发一次播放
                    val view = self as? View
                    view?.post {
                        runCatching {
                            val stateName = (fieldState.get(view) as? Enum<*>)?.name
                            if (stateName == "DOWNLOAD_BIG_IMAGE_SUC" && fieldReady.getBoolean(view)) {
                                runAsAutoPlay {
                                    methodPlay.invoke(null, view, true, 0, null)
                                }
                            }
                        }
                    }
                    res
                }

            module.hook(methodLog)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .intercept { chain ->
                    val res = chain.proceed()
                    val msg = chain.getArgs().firstOrNull() as? String
                    if (msg == "updateWhenScrollSelect") {
                        val view = chain.getThisObject() as? View
                        view?.post {
                            runCatching {
                                inLiveSession = true
                                fieldReady.setBoolean(view, true)
                                val stateName = (fieldState.get(view) as? Enum<*>)?.name
                                if (stateName == "DOWNLOAD_BIG_IMAGE_SUC") {
                                    runAsAutoPlay {
                                        methodPlay.invoke(null, view, true, 0, null)
                                    }
                                }
                            }
                        }
                    }
                    res
                }

            // 直接 hook FlexibleLivePhotoView.m()（onClickToPlay），精准识别朋友圈手动点击实况按钮
            runCatching {
                val methodOnClickToPlay = cls.getDeclaredMethod("m").apply { isAccessible = true }
                module.hook(methodOnClickToPlay)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .intercept { chain ->
                        onManualLiveActivated()
                        chain.proceed()
                    }
            }

            true
        }.getOrElse {
            module.log(Log.WARN, TAG, "sns auto-play hook skipped: ${it.message}")
            false
        }
    }

    private fun hookMediaGalleryLayer(
        module: XposedModule,
        loader: ClassLoader,
        className: String,
        startPlayMethodName: String
    ): Boolean {
        return runCatching {
            val cls = Class.forName(className, false, loader)
            val methodOnPageSelected = cls.getDeclaredMethod("S").apply { isAccessible = true }
            val methodStartPlay = runCatching {
                cls.getDeclaredMethod(startPlayMethodName)
            }.getOrNull()?.apply { isAccessible = true } ?: return false
            val rootViewField = findViewFieldInHierarchy(cls)
            val fieldDelayPlay = runCatching { cls.getDeclaredField("A") }
                .getOrNull()
                ?.takeIf { it.type == Boolean::class.javaPrimitiveType }
                ?.apply { isAccessible = true }
            val methodOnBind = cls.declaredMethods.firstOrNull {
                it.name == "F" && it.parameterTypes.size == 1 && !it.parameterTypes[0].isPrimitive
            }?.apply { isAccessible = true }
            val methodOnStateChanged = cls.declaredMethods.firstOrNull {
                it.name == "x" && it.parameterTypes.size == 2 && it.parameterTypes[0].isEnum
            }?.apply { isAccessible = true }

            val layerStates = WeakHashMap<Any, GalleryLayerState>()
            var lastSelectedRef: WeakReference<Any>? = null

            fun cancelLayerPoll(st: GalleryLayerState) {
                st.token++
                st.polling = false
                val r = st.pendingTask
                val v = st.pendingViewRef?.get()
                st.pendingTask = null
                st.pendingViewRef = null
                if (r != null) {
                    mainHandler.removeCallbacks(r)
                    v?.removeCallbacks(r)
                }
            }

            fun deactivateLayer(target: Any, clearDelayField: Boolean) {
                synchronized(layerStates) {
                    layerStates[target]?.let { st ->
                        cancelLayerPoll(st)
                        st.selected = false
                        st.triggeredInCurrentSelect = false
                        st.waitingForResource = false
                    }
                }
                if (clearDelayField) {
                    fieldDelayPlay?.let { runCatching { it.setBoolean(target, false) } }
                }
            }

            fun schedulePlayWhenVisible(self: Any, st: GalleryLayerState, attempt: Int = 0) {
                val rootView = rootViewField?.let { runCatching { it.get(self) as? View }.getOrNull() }
                val pageView = (rootView?.parent as? View) ?: rootView
                val myToken = synchronized(layerStates) {
                    cancelLayerPoll(st)
                    if (!st.selected || st.triggeredInCurrentSelect) return
                    st.polling = true
                    st.token
                }
                val task = Runnable {
                    val active = synchronized(layerStates) {
                        st.selected && st.token == myToken && !st.triggeredInCurrentSelect
                    }
                    if (!active) return@Runnable

                    val rv = rootViewField?.let { runCatching { it.get(self) as? View }.getOrNull() }
                    val pv = (rv?.parent as? View) ?: rv
                    if (pv != null) {
                        val ratio = computeVisibleRatio(pv)
                        if (ratio < VISIBLE_PLAY_THRESHOLD) {
                            if (attempt < MAX_VISIBILITY_POLLS) {
                                schedulePlayWhenVisible(self, st, attempt + 1)
                                return@Runnable
                            } else if (ratio <= 0.5f) {
                                synchronized(layerStates) {
                                    if (st.token == myToken) {
                                        st.polling = false
                                        st.pendingTask = null
                                        st.pendingViewRef = null
                                    }
                                }
                                return@Runnable
                            }
                        }
                    }

                    val proceed = synchronized(layerStates) {
                        if (st.token != myToken || !st.selected || st.triggeredInCurrentSelect) {
                            false
                        } else {
                            st.polling = false
                            st.pendingTask = null
                            st.pendingViewRef = null
                            true
                        }
                    }
                    if (!proceed) return@Runnable

                    runCatching {
                        runAsAutoPlay {
                            methodStartPlay.invoke(self)
                        }
                    }
                    val delayed = fieldDelayPlay?.let { runCatching { it.getBoolean(self) }.getOrNull() }
                    synchronized(layerStates) {
                        if (st.selected) {
                            if (delayed == true) {
                                st.waitingForResource = true
                                st.triggeredInCurrentSelect = false
                            } else {
                                st.waitingForResource = false
                                st.triggeredInCurrentSelect = true
                            }
                        }
                    }
                }
                val stored = synchronized(layerStates) {
                    if (st.token != myToken || !st.selected || st.triggeredInCurrentSelect) {
                        false
                    } else {
                        st.pendingTask = task
                        st.pendingViewRef = pageView?.let { WeakReference(it) }
                        true
                    }
                }
                if (!stored) return
                if (attempt == 0) {
                    mainHandler.post(task)
                } else if (pageView != null && pageView.isAttachedToWindow) {
                    pageView.postOnAnimation(task)
                } else {
                    mainHandler.postDelayed(task, 16L)
                }
            }

            module.hook(methodOnPageSelected)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .intercept { chain ->
                    val res = chain.proceed()
                    val self = chain.getThisObject()
                    if (self != null) {
                        inLiveSession = true
                        var prevToDeactivate: Any? = null
                        val stToSchedule: GalleryLayerState? = synchronized(layerStates) {
                            val prev = lastSelectedRef?.get()
                            if (prev != null && prev !== self) {
                                prevToDeactivate = prev
                                layerStates[prev]?.let { prevSt ->
                                    cancelLayerPoll(prevSt)
                                    prevSt.selected = false
                                    prevSt.triggeredInCurrentSelect = false
                                    prevSt.waitingForResource = false
                                }
                            }
                            lastSelectedRef = WeakReference(self)
                            val st = layerStates.getOrPut(self) { GalleryLayerState() }
                            st.selected = true
                            if (!st.triggeredInCurrentSelect && !st.polling && !st.waitingForResource) {
                                st
                            } else {
                                null
                            }
                        }
                        if (prevToDeactivate != null) {
                            fieldDelayPlay?.let { runCatching { it.setBoolean(prevToDeactivate, false) } }
                        }
                        if (stToSchedule != null) {
                            schedulePlayWhenVisible(self, stToSchedule, 0)
                        }
                    }
                    res
                }

            // 仅用户手动点击实况按钮触发的 startPlay 才激活本次会话声音（排除 DOWNLOAD_SUCCESS 自动回调）
            module.hook(methodStartPlay)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .intercept { chain ->
                    if (tlInAutoPlay.get() != true && isManualClickOnStack()) {
                        onManualLiveActivated()
                    }
                    chain.proceed()
                }

            // 仅 hook 当前实况图层自身声明的 l()（页面滑走时取消待播任务），绝不向上 hook 基类 xr3.h.recycle() 影响普通图片/视频图层
            runCatching {
                val m = cls.getDeclaredMethod("l").apply { isAccessible = true }
                module.hook(m)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .intercept { chain ->
                        chain.getThisObject()?.let { self ->
                            deactivateLayer(self, clearDelayField = true)
                            synchronized(layerStates) {
                                if (lastSelectedRef?.get() === self) lastSelectedRef = null
                            }
                        }
                        chain.proceed()
                    }
            }

            if (methodOnBind != null) {
                runCatching {
                    module.hook(methodOnBind)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .intercept { chain ->
                            val res = chain.proceed()
                            chain.getThisObject()?.let { self ->
                                synchronized(layerStates) {
                                    layerStates[self]?.let { st ->
                                        cancelLayerPoll(st)
                                        st.triggeredInCurrentSelect = false
                                        st.waitingForResource = false
                                    }
                                }
                            }
                            res
                        }
                }
            }

            if (methodOnStateChanged != null) {
                runCatching {
                    module.hook(methodOnStateChanged)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .intercept { chain ->
                            val self = chain.getThisObject()
                            val stateName = (chain.getArgs().firstOrNull() as? Enum<*>)?.name
                            if (self != null && stateName == "DOWNLOAD_SUCCESS") {
                                val isSelected = synchronized(layerStates) { layerStates[self]?.selected == true }
                                if (!isSelected) {
                                    fieldDelayPlay?.let { runCatching { it.setBoolean(self, false) } }
                                }
                            }
                            val res = chain.proceed()
                            if (self != null) {
                                if (stateName == "DOWNLOAD_SUCCESS") {
                                    synchronized(layerStates) {
                                        layerStates[self]?.let { st ->
                                            if (st.selected && st.waitingForResource) {
                                                st.waitingForResource = false
                                                st.triggeredInCurrentSelect = true
                                            }
                                        }
                                    }
                                } else if (stateName == "ALREADY_DOWNLOADED" || stateName == "TRANSLATED") {
                                    val delayed = fieldDelayPlay?.let { runCatching { it.getBoolean(self) }.getOrNull() } == true
                                    val triggerSt = synchronized(layerStates) {
                                        val st = layerStates[self]
                                        if (st != null && st.selected && !st.triggeredInCurrentSelect && (delayed || st.waitingForResource)) {
                                            st.waitingForResource = false
                                            st
                                        } else {
                                            null
                                        }
                                    }
                                    if (triggerSt != null) {
                                        fieldDelayPlay?.let { runCatching { it.setBoolean(self, false) } }
                                        schedulePlayWhenVisible(self, triggerSt, 0)
                                    }
                                }
                            }
                            res
                        }
                }
            }

            true
        }.getOrElse {
            module.log(Log.WARN, TAG, "chat auto-play ($className) hook skipped: ${it.message}")
            false
        }
    }

    /**
     * 新版聊天相册预览（LocalMediaPreviewUI -> v14.y / LocalMediaPreviewLivePhotoFeature$LivePhotoLayer）
     */
    private fun hookPickerPreviewLayer(
        module: XposedModule,
        loader: ClassLoader,
        className: String
    ): Boolean {
        return runCatching {
            val cls = Class.forName(className, false, loader)
            val methodOnActive = cls.getDeclaredMethod("o").apply { isAccessible = true }
            val methodTryPlay = cls.getDeclaredMethod("h").apply { isAccessible = true }
            val fieldPendingPlay = cls.getDeclaredField("u").apply { isAccessible = true }
            val fieldActive = cls.getDeclaredField("t").apply { isAccessible = true }

            module.hook(methodOnActive)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .intercept { chain ->
                    val res = chain.proceed()
                    val self = chain.getThisObject()
                    if (self != null) {
                        inLiveSession = true
                        cancelPending(self)
                        val task = Runnable {
                            synchronized(pendingTasks) { pendingTasks.remove(self) }
                            runCatching {
                                if (fieldActive.getBoolean(self)) {
                                    runAsAutoPlay {
                                        fieldPendingPlay.setBoolean(self, true)
                                        methodTryPlay.invoke(self)
                                    }
                                }
                            }
                        }
                        synchronized(pendingTasks) { pendingTasks[self] = task }
                        mainHandler.post(task)
                    }
                    res
                }

            // 新版相册预览手动点击实况按钮（v14.v.onClick）
            runCatching {
                val clickCls = Class.forName(CLS_PICKER_LIVE_CLICK, false, loader)
                val onClick = clickCls.getDeclaredMethod("onClick", View::class.java)
                module.hook(onClick)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .intercept { chain ->
                        onManualLiveActivated()
                        chain.proceed()
                    }
            }

            for (cancelName in arrayOf("m", "a")) {
                runCatching {
                    val m = cls.getDeclaredMethod(cancelName).apply { isAccessible = true }
                    module.hook(m)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .intercept { chain ->
                            chain.getThisObject()?.let { cancelPending(it) }
                            chain.proceed()
                        }
                }
            }

            true
        }.getOrElse {
            module.log(Log.WARN, TAG, "picker preview auto-play hook skipped: ${it.message}")
            false
        }
    }

    /**
     * 旧版相册预览（朋友圈发动态 ImagePreviewUI -> com.tencent.mm.player.b / MMLivePhotoLocalPlayerView）
     */
    private fun hookClassicPreviewPlayer(module: XposedModule, loader: ClassLoader): Boolean {
        return runCatching {
            val cls = Class.forName(CLS_CLASSIC_PREVIEW_PLAYER, false, loader)
            val methodPrepare = cls.getDeclaredMethod("g").apply { isAccessible = true }
            val methodPlay = cls.getDeclaredMethod("f").apply { isAccessible = true }
            val methodIsPlaying = cls.getDeclaredMethod("c").apply { isAccessible = true }
            val fieldReleased = runCatching {
                cls.getDeclaredField("e").apply { isAccessible = true }
            }.getOrNull()

            module.hook(methodPrepare)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .intercept { chain ->
                    val res = chain.proceed()
                    val self = chain.getThisObject()
                    if (self != null) {
                        inLiveSession = true
                        cancelPending(self)
                        val task = Runnable {
                            synchronized(pendingTasks) { pendingTasks.remove(self) }
                            runCatching {
                                val released = fieldReleased?.getBoolean(self) == true
                                val attached = (self as? View)?.isAttachedToWindow ?: true
                                val playing = methodIsPlaying.invoke(self) as? Boolean == true
                                if (!released && attached && !playing) {
                                    runAsAutoPlay {
                                        methodPlay.invoke(self)
                                    }
                                }
                            }
                        }
                        synchronized(pendingTasks) { pendingTasks[self] = task }
                        mainHandler.post(task)
                    }
                    res
                }

            // 旧版相册预览手动点击实况按钮（nc1.t.onClick）
            runCatching {
                val clickCls = Class.forName(CLS_CLASSIC_LIVE_CLICK, false, loader)
                val onClick = clickCls.getDeclaredMethod("onClick", View::class.java)
                module.hook(onClick)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .intercept { chain ->
                        onManualLiveActivated()
                        chain.proceed()
                    }
            }

            for (cancelName in arrayOf("e", "h")) {
                runCatching {
                    val m = cls.getDeclaredMethod(cancelName).apply { isAccessible = true }
                    module.hook(m)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .intercept { chain ->
                            chain.getThisObject()?.let { cancelPending(it) }
                            chain.proceed()
                        }
                }
            }

            true
        }.getOrElse {
            module.log(Log.WARN, TAG, "classic album preview auto-play hook skipped: ${it.message}")
            false
        }
    }

    /**
     * 自动播放默认静音（会话级状态机）：
     * - 同时拦截 TPPlayer.start() 与 TPPlayer.setOutputMute(boolean)，仅作用于实况图播放器（绝不干扰普通视频）；
     * - 非实况会话期间前置短路，不抓栈、零额外开销；
     * - 开启静音开关且 sessionUnmuted == false 时，不仅在 start() 时强制静音，也会拦截微信后续
     *   在 onPrepared / 复用切页时主动调用的 setOutputMute(false)，确保反复左右切换始终保持静音；
     * - 一旦用户在任何播放阶段手动点击一次实况按钮（sessionUnmuted == true），立刻对当前播放器解除静音，
     *   且后续切页全部恢复 setOutputMute(false)。
     */
    private fun hookAutoPlayMute(module: XposedModule, loader: ClassLoader): Boolean {
        return runCatching {
            val cls = Class.forName(CLS_TP_PLAYER, false, loader)
            val methodStart = cls.getDeclaredMethod("start")
            val methodSetMute = cls.getDeclaredMethod("setOutputMute", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            tpSetOutputMuteMethod = methodSetMute

            module.hook(methodSetMute)
                .setPriority(XposedInterface.PRIORITY_HIGHEST)
                .intercept { chain ->
                    if (tlInMuteForce.get() != true && inLiveSession && !sessionUnmuted) {
                        val self = chain.getThisObject()
                        val reqMute = chain.getArgs().firstOrNull() as? Boolean ?: false
                        if (self != null && !reqMute && ModulePrefs.enableAutoPlayMute && isLivePlayerContext()) {
                            synchronized(autoMutedPlayers) { autoMutedPlayers.add(self) }
                            return@intercept chain.proceed(arrayOf(true))
                        }
                    }
                    chain.proceed()
                }

            module.hook(methodStart)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .intercept { chain ->
                    val self = chain.getThisObject()
                    if (self != null) {
                        val wasMutedByUs = synchronized(autoMutedPlayers) {
                            autoMutedPlayers.contains(self)
                        }
                        if ((wasMutedByUs || (inLiveSession && ModulePrefs.enableAutoPlayMute)) && isLivePlayerContext()) {
                            runCatching {
                                if (ModulePrefs.enableAutoPlayMute && !sessionUnmuted) {
                                    forceMute(self, true)
                                    synchronized(autoMutedPlayers) { autoMutedPlayers.add(self) }
                                } else {
                                    synchronized(autoMutedPlayers) { autoMutedPlayers.remove(self) }
                                    if (wasMutedByUs || sessionUnmuted) {
                                        forceMute(self, false)
                                    }
                                }
                            }
                        }
                    }
                    chain.proceed()
                }
            true
        }.getOrElse {
            module.log(Log.WARN, TAG, "auto-play mute hook skipped: ${it.message}")
            false
        }
    }

    private fun isLivePlayerContext(): Boolean {
        val stack = Throwable().stackTrace
        val limit = minOf(stack.size, 20)
        var hitLive = false
        for (i in 1 until limit) {
            val clsName = stack[i].className
            if (clsName.startsWith("com.tencent.mm.ui.chatting.gallery.bi") ||
                clsName.startsWith("ps5.") ||
                clsName.startsWith("rs3.") ||
                clsName.startsWith("vv5.") ||
                clsName.startsWith("com.tencent.mm.plugin.fav.ui.")
            ) {
                return false
            }
            if (clsName.startsWith("nc1.") ||
                clsName.startsWith("com.tencent.mm.player.") ||
                clsName.startsWith("cs3.") ||
                clsName.startsWith("t24.") ||
                clsName.startsWith("v14.") ||
                clsName.contains("LivePhoto")
            ) {
                hitLive = true
            }
        }
        return hitLive || inLiveSession
    }

    private fun isManualClickOnStack(): Boolean {
        val stack = Throwable().stackTrace
        val limit = minOf(stack.size, 18)
        for (i in 1 until limit) {
            if (stack[i].methodName == "onClick") return true
        }
        return false
    }

    private fun cancelPending(target: Any) {
        val prev = synchronized(pendingTasks) { pendingTasks.remove(target) }
        if (prev != null) {
            mainHandler.removeCallbacks(prev)
        }
    }
}
