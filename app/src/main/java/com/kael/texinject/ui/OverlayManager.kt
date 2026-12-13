/*
 * Copyright (C) 2026 Devout9527
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This file is part of TexInject.
 */
package com.kael.texinject.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.PopupWindow
import android.widget.Toast

/**
 * 游戏内悬浮层管理器。
 *
 * 【旧做法】把 OverlayLayout 直接加进游戏 Activity 的 decorView：
 *   好处是同窗口、触摸天然穿透；
 *   坏处是和游戏共用同一个 SurfaceFlinger 图层，无法单独做「防录屏」。
 *
 * 【现做法】把 OverlayLayout 放进一个独立的 PopupWindow：
 *   1. 独享一个图层 -> 可以用 SurfaceControl.setFlags(0x40|0x80) 单独跳过截屏/录屏，
 *      游戏画面（另一个图层）照常保留。
 *   2. 全屏窗口会吞掉所有触摸，所以用 ViewTreeObserver 的
 *      OnComputeInternalInsetsListener 声明「只有可见子视图所在区域可触摸」，
 *      其余区域的触摸回落到下层游戏窗口。
 *   3. PopupWindow 挂在 decorView 上，不需要 SYSTEM_ALERT_WINDOW 权限。
 */
object OverlayManager {
    private const val TAG = "TEXINJECT_OVERLAY"
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var activeOverlay: android.view.View? = null

    @Volatile
    private var activePopup: PopupWindow? = null

    fun attach(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        // 临时排查开关：adb shell touch /data/local/tmp/texinject_no_overlay
        // 存在该文件时完全不挂悬浮层，用来判断闪退是否由独立窗口引起。
        if (java.io.File("/data/local/tmp/texinject_no_overlay").exists()) {
            logx("[TexInject] overlay skipped (flag /data/local/tmp/texinject_no_overlay)")
            return
        }
        mainHandler.post {
            try {
                if (activePopup != null) return@post

                // 分段诊断：/data/local/tmp/texinject_stage 里写数字 N，只执行到第 N 步。
                // 闪退时看最后一条 "[TexInject/Step] n"（没有对应 "n done"）就锁定是哪一步。
                val limit = stageLimit()
                fun stage(id: Int, name: String, block: () -> Unit) {
                    if (id > limit) {
                        logx("[TexInject/Step] $id $name SKIPPED(limit=$limit)")
                        return
                    }
                    logx("[TexInject/Step] $id $name")
                    try {
                        block()
                        logx("[TexInject/Step] $id done")
                    } catch (t: Throwable) {
                        logx("[TexInject/Step] $id FAILED: ${t.javaClass.simpleName}: ${t.message}")
                    }
                }

                // ---- 1. Compose 版面板（唯一内容）----
                var created: com.kael.texinject.ui.compose.ComposeHostView? = null
                stage(1, "create ComposeHostView(panel)") {
                    val ov = com.kael.texinject.ui.compose.ComposeHostView(activity) {
                        com.kael.texinject.ui.compose.PanelOverlay(activity, false)
                    }
                    ov.tag = TAG
                    // 可触摸区域 = 面板区域 ∪ 所有外部挂进来的 View（播放条/快捷键层）的屏幕矩形。
                    // 之前只给了面板区域，导致播放条点不动、拖不动（触摸全落到游戏里）。
                    ov.touchRegionProvider = { touchRegion(ov) }
                    created = ov
                }
                val overlay = created
                if (overlay == null) {
                    logx("[TexInject] attach aborted: ComposeHostView not created (stage=$limit)")
                    return@post
                }

                // ---- 2~5. 外层控件 ----
                stage(2, "NowPlayingBar") { NowPlayingBar.attach(activity, overlay) }
                stage(3, "NativeBall") {
                    com.kael.texinject.ui.NativeBall.attach(activity, overlay) {
                        com.kael.texinject.ui.PanelBridge.toggle?.invoke()
                    }
                }
                stage(4, "HotkeyLayer(MCP->native python)") { HotkeyLayer.attach(activity, overlay) }
                stage(5, "FeatureHotkeys") { FeatureHotkeys.init(activity) }

                // ---- 6. 独立全屏窗口 ----
                stage(6, "show PopupWindow") {
                    val pw = PopupWindow(
                        overlay,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        false
                    )
                    pw.isTouchable = true
                    pw.isFocusable = false          // 不抢焦点，游戏照跑
                    // FLAG_NOT_FOCUSABLE 会让窗口内控件拿不到输入焦点。
                    // INPUT_METHOD_NEEDED 会额外加 FLAG_ALT_FOCUSABLE_IM，
                    // 让输入法仍能弹出（原生 EditText 靠这个才有机会出键盘）。
                    pw.inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
                    pw.isOutsideTouchable = false
                    pw.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                    pw.isClippingEnabled = false
                    pw.showAtLocation(
                        activity.window.decorView,
                        Gravity.TOP or Gravity.START, 0, 0
                    )
                    // 让 POPUP 窗口也带上 NOT_TOUCH_MODAL，配合 touchableRegion 做到穿透
                    PopupFlags.enableTouchPassthrough(pw)

                    activeOverlay = overlay
                    activePopup = pw
                }

                // ---- 7. 防录屏打图层标记 ----
                stage(7, "AntiRecord") {
                    AntiRecord.remember(activity)
                    AntiRecord.refreshOverlay()
                }

                logx(
                    "[TexInject] overlay mounted (independent window) to ${activity.javaClass.name}, " +
                        "passthrough=${overlay.passthroughOk}"
                )
                com.kael.texinject.log.TxLog.i("Window",
                    "悬浮窗挂上：overlay=${overlay.width}x${overlay.height} " +
                        "穿透=${overlay.passthroughOk}")
            } catch (e: Throwable) {
                logx("[TexInject] attach failed: ${e.message}")
                // 直接告诉用户日志写到哪了，别让他去猜
                try {
                    val base = activity.getExternalFilesDir(null)
                    if (base != null) {
                        Toast.makeText(
                            activity,
                            "挂载失败：${e.message}\n日志见\n${base}/pack_netease/logs/",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** /data/local/tmp/texinject_stage 里的步数上限；文件不存在 = 全跑。 */
    private fun stageLimit(): Int {
        return try {
            val f = java.io.File("/data/local/tmp/texinject_stage")
            if (!f.exists()) Int.MAX_VALUE
            else f.readText().trim().toIntOrNull() ?: Int.MAX_VALUE
        } catch (_: Throwable) {
            Int.MAX_VALUE
        }
    }

    private fun logx(msg: String) {
        try {
            com.kael.texinject.TexInjectHookInit.logExternal(msg)
        } catch (_: Throwable) {
        }
    }

    /** 上次记进日志的触摸区，用来去重（尺寸没变就不重复打）。 */
    private var lastLoggedRegion: android.graphics.Rect? = null
    private var lastLoggedOverlayW = -1
    private var lastLoggedOverlayH = -1

    /** 计算可触摸区域（屏幕坐标）。只算真正可见的子 View，避免整屏吞掉游戏触摸。 */
    private fun touchRegion(overlay: com.kael.texinject.ui.compose.ComposeHostView): android.graphics.Rect? {
        val out = android.graphics.Rect()
        var any = false
        com.kael.texinject.ui.compose.PanelTouchState.region?.let {
            if (!it.isEmpty) {
                out.set(it)
                any = true
            }
        }
        // 递归收集：全屏「承载层」（HotkeyLayer / WebsiteFloatingWindow 的容器）
        // 不能整块算进触摸区，否则整屏都被挡住、下面点不动。
        // 对这类层只取它内部真正可见的子 View。
        // 判定「承载层」的基准尺寸。overlay 早期是 0x0（还没 layout），
        // 直接拿它比较会让 v.width >= 0 恒真，把所有东西都当承载层递归下去；
        // 而 overlay 有尺寸后又会把「比 overlay 略小」的容器当成普通 View 整块吞进来。
        // 统一用【真实屏幕尺寸】当基准，两个问题都没了。
        val metrics = overlay.resources.displayMetrics
        val baseW = maxOf(overlay.width, metrics.widthPixels)
        val baseH = maxOf(overlay.height, metrics.heightPixels)

        fun walk(v: android.view.View, o: android.graphics.Rect): Boolean {
            if (v.visibility != android.view.View.VISIBLE) return false
            if (v.width <= 0 || v.height <= 0) return false
            if (v is androidx.compose.ui.platform.ComposeView) return false
            // 占屏幕 95% 以上就算「承载层」：它自己的矩形没有意义，
            // 有意义的是它内部那些真正的小控件。
            val fullscreen = v.width >= baseW * 0.95f && v.height >= baseH * 0.95f
            if (fullscreen) {
                var got = false
                if (v is android.view.ViewGroup) {
                    for (i in 0 until v.childCount) {
                        if (walk(v.getChildAt(i), o)) got = true
                    }
                }
                return got
            }
            val r = android.graphics.Rect()
            if (!v.getGlobalVisibleRect(r) || r.isEmpty) return false
            o.union(r)
            return true
        }
        // 诊断：把每个顶层子 View 的尺寸/位置打出来，一次就看得出是谁在撑大触摸区。
        // 只在尺寸变化时打，不刷屏。
        if (overlay.width != lastLoggedOverlayW || overlay.height != lastLoggedOverlayH) {
            lastLoggedOverlayW = overlay.width
            lastLoggedOverlayH = overlay.height
            val sb = StringBuilder("overlay=${overlay.width}x${overlay.height} 子View:")
            for (i in 0 until overlay.childCount) {
                val c = overlay.getChildAt(i)
                val r = android.graphics.Rect()
                val vis = c.getGlobalVisibleRect(r)
                sb.append("\n   [").append(i).append("] ").append(c.javaClass.simpleName)
                    .append(" ").append(c.width).append('x').append(c.height)
                    .append(" vis=").append(if (vis) "[${r.left},${r.top},${r.right},${r.bottom}]" else "none")
                    .append(" alpha=").append(c.alpha)
            }
            com.kael.texinject.log.TxLog.i("Touch", sb.toString())
        }
        for (i in 0 until overlay.childCount) {
            if (walk(overlay.getChildAt(i), out)) any = true
        }
        // 触摸区只在【尺寸变化时】记一条，不是每次布局都打 ——
        // 面板每次布局都会重算，逐条写会把日志刷爆。
        val result = if (any) out else null
        if (result != lastLoggedRegion) {
            lastLoggedRegion = result?.let { android.graphics.Rect(it) }
            com.kael.texinject.log.TxLog.i(
                "Touch",
                "触摸区更新 = " + (result?.let { "[${it.left},${it.top},${it.right},${it.bottom}]" } ?: "(空，全部穿透)")
            )
        }
        return result
    }

    fun detach(activity: Activity) {
        mainHandler.post {
            try {
                activePopup?.dismiss()
            } catch (_: Throwable) {
            }
            activePopup = null
            activeOverlay = null
        }
    }

    /** 当前悬浮层 View（供防录屏打图层标记用）。 */
    fun overlayView(): android.view.View? = activeOverlay

    /** 设置里切换防录屏后调用，立即重打标记。 */
    fun refreshAntiRecord() {
        mainHandler.post { AntiRecord.refreshOverlay() }
    }

    /**
     * 强制窗口重算一次可触摸区域。
     *
     * 触摸区靠 ViewTreeObserver.OnComputeInternalInsetsListener 计算，
     * 只有系统走一次 traversal 才会回调。悬浮球被拖动 / 横竖屏切换后坐标变了，
     * 但没人触发 traversal —— region 就停在旧坐标，球看得见却点不到（点击穿透给游戏）。
     */
    fun refreshTouchRegion() {
        mainHandler.post {
            try {
                activePopup?.contentView?.let {
                    it.requestLayout()
                    it.invalidate()
                }
            } catch (_: Throwable) {
            }
        }
    }
    /** PopupWindow 内部标志位操作（无公开 API，走反射）。 */
    internal object PopupFlags {
        /** 加上 FLAG_NOT_TOUCH_MODAL，使窗口外的触摸交给下层。 */
        fun enableTouchPassthrough(pw: PopupWindow) {
            try {
                val f = PopupWindow::class.java.getDeclaredField("mWindowLayoutParams")
                f.isAccessible = true
                val lp = f.get(pw) as? android.view.WindowManager.LayoutParams ?: return
                lp.flags = lp.flags or android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                pw.update()
            } catch (_: Throwable) {
            }
        }
    }
}
