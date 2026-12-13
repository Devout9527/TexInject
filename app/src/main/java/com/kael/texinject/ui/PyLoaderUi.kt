/*
 * Copyright (C) 2026 Devout9527
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This file is part of TexInject.
 * TexInject is free software: you can redistribute it and/or modify it under the
 * terms of the GNU Affero General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * TexInject is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License along
 * with TexInject. If not, see <https://www.gnu.org/licenses/>.
 */
package com.kael.texinject.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.kael.texinject.mcp.McpLoaderSource
import com.kael.texinject.ui.UiTheme
import com.kael.texinject.paths.BuildPaths
import com.kael.texinject.nativecore.NativeCore
import com.kael.texinject.nativecore.NativeLibLoader
import java.io.File

/**
 * 脚本加载器面板。顶部左右切换两类脚本：
 *  - 左「py」 ：pack_netease/scripts/ 下的 .py，点击即在游戏 Python(__main__)里直接执行。
 *  - 右「mcp」：pack_netease/scripts/ 或 scripts/mcp/ 下的 .mcp，点击用内置加载器注册并加载
 *              （load_mcp 逻辑来自 全局加载mcp和py.py，内嵌于 McpLoaderSource）。
 */
object PyLoaderUi {

    /** 统一的 native Python 执行入口。 */
    private fun execPy(code: String): Boolean {
        if (!com.kael.texinject.nativecore.NativeCompat.pythonAllowed) {
            com.kael.texinject.TexInjectHookInit.logExternal(
                "[TexInject/Py] 跳过 native 脚本：" + com.kael.texinject.nativecore.NativeCompat.why() +
                    "，地址表未补全（执行会 SIGSEGV）"
            )
            return false
        }
        return NativeCore.runPythonSource(code)
    }

    fun buildView(activity: Activity): View {
        val ctx = activity.applicationContext
        val density = activity.resources.displayMetrics.density
        fun d(v: Float) = (v * density + .5f).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 顶部左右切换：左 py / 右 mcp
        var showMcp = false

        val pyChip = TextView(activity).apply {
            text = "py"
            gravity = Gravity.CENTER
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, 0, 0, 0)
            isClickable = true
        }
        val mcpChip = TextView(activity).apply {
            text = "mcp"
            gravity = Gravity.CENTER
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, 0, 0, 0)
            isClickable = true
        }
        val switchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(UiTheme.glassWhite)
                cornerRadius = d(10f).toFloat()
                setStroke(d(1f), UiTheme.glassWhiteBorder)
            }
            setPadding(d(3f), d(3f), d(3f), d(3f))
        }
        switchRow.addView(pyChip, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        switchRow.addView(mcpChip, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { leftMargin = d(3f) })
        // switchRow 不单独成行，稍后与「刷新」并排（见 headRow）

        // 说明
        val hint = TextView(activity).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#A9A9A9"))
            setPadding(0, 0, 0, d(8f))
        }

        // 状态行 + 刷新
        val status = TextView(activity).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#8899A6"))
            setPadding(0, 0, 0, d(6f))
        }
        val refresh = mkButton(activity, "刷新列表", density)
        // py / mcp 胶囊 + 刷新 放同一行（仿音乐页的 推荐/最近播放）
        val headRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headRow.addView(switchRow, LinearLayout.LayoutParams(0, d(34f), 1f))
        headRow.addView(refresh, LinearLayout.LayoutParams(d(64f), d(34f)).apply { leftMargin = d(6f) })
        root.addView(headRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = d(4f) })

        status.setPadding(0, d(2f), 0, d(6f))
        root.addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // 列表：放进 ScrollView 并吃掉剩余高度，否则内容多了根本滑不动
        val listHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val listScroll = android.widget.ScrollView(activity).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            addView(listHost, android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        root.addView(listScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        fun updateChips() {
            fun style(chip: TextView, selected: Boolean) {
                chip.setTextColor(if (selected) Color.WHITE else UiTheme.glassWhiteText)
                chip.background = GradientDrawable().apply {
                    setColor(if (selected) UiTheme.cbHighlight else Color.TRANSPARENT)
                    cornerRadius = d(8f).toFloat()
                }
            }
            style(pyChip, !showMcp)
            style(mcpChip, showMcp)
            hint.text = if (showMcp)
                "把 .mcp 放到 pack_netease/scripts/ 或 scripts/mcp/\n点击即用内置加载器注册并加载"
            else
                "把 .py 放到 pack_netease/scripts/\n点击即在游戏 Python 里执行（可 import 网易 Mod API）"
        }

        fun addEmpty(msg: String) {
            listHost.addView(TextView(activity).apply {
                text = msg
                textSize = 12f
                setTextColor(Color.parseColor("#777777"))
                setPadding(0, d(6f), 0, d(6f))
            })
        }

        fun reload() {
            listHost.removeAllViews()
            val dir = BuildPaths.scriptsDir(ctx)
            status.text = "目录：${dir.absolutePath}"
            if (!showMcp) {
                val pyFiles = dir.listFiles { f -> f.isFile && f.name.endsWith(".py", ignoreCase = true) }
                    ?.sortedBy { it.name.lowercase() } ?: emptyList()
                if (pyFiles.isEmpty()) {
                    addEmpty("（没有 .py）")
                } else {
                    for (f in pyFiles) {
                        val card = mkButton(activity, "▶ ${f.name}", density)
                        card.setOnClickListener { runScript(activity, f, status) }
                        listHost.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = d(6f) })
                    }
                }
            } else {
                val mcpMap = LinkedHashMap<String, Pair<File, String>>()
                // MCP 独立目录（与 icon 同级）：pack_netease/mcp
                scanMcp(com.kael.texinject.paths.BuildPaths.mcpDir(ctx), "", mcpMap, 0)
                // 兼容旧位置
                scanMcp(dir, "", mcpMap, 0)
                scanMcp(File(dir, "mcp"), "", mcpMap, 0)
                val mcpFiles = mcpMap.values.sortedBy { it.second.lowercase() }

                // 一键关闭所有 MCP：反注册所有 system + 清模块；同时把快捷键收起来
                val stopAllBtn = mkButton(activity, "■ 一键关闭所有 MCP", density)
                stopAllBtn.setOnClickListener {
                    status.text = "正在关闭所有 MCP …"
                    Thread({
                        val ok = try { stopAllMcp() } catch (e: Throwable) { false }
                        activity.runOnUiThread {
                            status.text = if (ok) "已关闭所有 MCP" else "关闭失败（看 logcat）"
                            Toast.makeText(activity.applicationContext, if (ok) "已关闭所有 MCP" else "关闭失败", Toast.LENGTH_SHORT).show()
                            HotkeyStore.activeMcp = null
                            HotkeyLayer.rebuild(activity)
                        }
                    }, "mcp-stop-all").start()
                }
                listHost.addView(stopAllBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = d(6f) })

                // ── 开发者模式才出现的第二个入口 ──────────────────────────
                //
                // 平时 McpBridge 靠「引擎注册表 / 注册名 / sys.modules」四条路径
                // 事后去找系统对象；这一条是**加载时直接拿**：load_mcp 拿到 system
                // 的那一刻就写进 __texinject_system，后面直接用。
                //
                // 只在开发者模式显示：它只在我们自己的 load_mcp 加载时有效，
                // 游戏自己加载的 MCP 没有这个变量，得回退到查找路径。
                com.kael.texinject.ui.compose.DevMode.ensure(activity)
                if (com.kael.texinject.ui.compose.DevMode.enabled) {
                    val cacheBtn = mkButton(
                        activity,
                        if (McpBridge.useCachedSystem)
                            "◉ 加载时缓存的系统（开）"
                        else
                            "○ 加载时缓存的系统（关）",
                        density
                    )
                    cacheBtn.setOnClickListener {
                        McpBridge.useCachedSystem = !McpBridge.useCachedSystem
                        status.text = if (McpBridge.useCachedSystem)
                            "已开启：优先用 load_mcp 时缓存的系统实例"
                        else
                            "已关闭：回退到四条查找路径"
                        reload()
                    }
                    listHost.addView(cacheBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = d(6f) })

                    val probeBtn = mkButton(activity, "? 探测当前取到的是哪个系统", density)
                    probeBtn.setOnClickListener {
                        status.text = "探测中 …"
                        Thread({
                            val r = try { McpBridge.probe(activity) } catch (e: Throwable) {
                                "探测失败：" + (e.message ?: e.javaClass.simpleName)
                            }
                            activity.runOnUiThread { status.text = r }
                        }, "mcp-probe").start()
                    }
                    listHost.addView(probeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = d(10f) })
                } else {
                    listHost.addView(Button(activity).apply { visibility = View.GONE }, LinearLayout.LayoutParams(0, 0))
                }

                if (mcpFiles.isEmpty()) {
                    addEmpty("（没有 .mcp，放到 scripts/ 或 scripts/mcp/，可放子目录）")
                } else {
                    for ((f, label) in mcpFiles) {
                        val card = mkButton(activity, "▸ $label", density)
                        card.setOnClickListener { runMcp(activity, f, status) }
                        listHost.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = d(6f) })
                    }
                }
            }
        }

        pyChip.setOnClickListener { showMcp = false; updateChips(); reload() }
        mcpChip.setOnClickListener { showMcp = true; updateChips(); reload() }
        refresh.setOnClickListener { reload() }

        updateChips()

        // 后台加载原生库（首次）
        Thread({
            val loaded = NativeLibLoader.load(BuildPaths::class.java)
            activity.runOnUiThread {
                if (!loaded) {
                    // 真正的失败原因在 lastLoadError 里，不显示出来就只能靠猜
                    val reason = NativeLibLoader.getLastLoadError()?.let {
                        it.javaClass.simpleName + ": " + (it.message ?: "")
                    } ?: "预览模式，或模块 ClassLoader 拿不到 libtexinject.so"
                    status.text = "原生库加载失败：$reason"
                    Toast.makeText(ctx, "原生库加载失败：$reason", Toast.LENGTH_LONG).show()
                }
                reload()
            }
        }, "py-loader-init").start()

        reload()
        return root
    }

    /**
     * 递归扫描 .mcp。out 的 key = 绝对路径，value = (文件, 相对 base 的标签)。
     * 标签让二级目录自动带前缀，例如 scripts/mcp/combat/a.mcp -> "combat/a.mcp"。
     */
    private fun scanMcp(base: File, rel: String, out: MutableMap<String, Pair<File, String>>, depth: Int) {
        if (depth > 4) return
        val children = base.listFiles() ?: return
        for (f in children) {
            val r = if (rel.isEmpty()) f.name else "$rel/${f.name}"
            if (f.isFile && f.name.endsWith(".mcp", ignoreCase = true)) {
                out[f.absolutePath] = f to r
            } else if (f.isDirectory && !f.name.startsWith(".")) {
                scanMcp(f, r, out, depth + 1)
            }
        }
    }

    private fun runScript(activity: Activity, file: File, status: TextView) {
        status.text = "执行中：${file.name} …"
        // 3.10.5：native 里用私有 CPython 编成游戏 opcode 表的字节码，再交给游戏自己的
        // marshal / PyEval_EvalCode，在 Player tick 上执行；3.9 落回原来的 PyRun_StringFlags。
        // 文件名和目录由 native 直接读，不在这里拼 Python 源码。
        Thread({
            val ok = try {
                NativeCore.runPythonFile(file.absolutePath)
            } catch (e: Throwable) {
                activity.runOnUiThread { status.text = "异常：${e.message}" }
                false
            }
            activity.runOnUiThread {
                status.text = if (ok) "✓ 执行完成：${file.name}" else "✗ 执行失败：${file.name}（看 logcat: TexInjectPy）"
                if (ok) Toast.makeText(activity.applicationContext, "已执行：${file.name}", Toast.LENGTH_SHORT).show()
            }
        }, "py-run").start()
    }

    /** 关闭所有 MCP：复用 McpLoaderSource 里已有的反注册能力。 */
    private fun stopAllMcp(): Boolean {
        val snippet = McpLoaderSource.CODE + "\n" +
            "def _z1yr_stop_all():\n" +
            "    _n = 0\n" +
            "    try:\n" +
            "        _sr = _get_client_system_register()\n" +
            "    except Exception:\n" +
            "        _sr = None\n" +
            "    if _sr is not None:\n" +
            "        for _a in ('systemInstances', 'newSystemInstances'):\n" +
            "            _r = getattr(_sr, _a, None)\n" +
            "            if not _r:\n" +
            "                continue\n" +
            "            for _k in list(_r.keys()):\n" +
            "                try:\n" +
            "                    _ns, _, _sn = _k.partition(':')\n" +
            "                    _unregister_system(_ns, _sn)\n" +
            "                    _n += 1\n" +
            "                except Exception:\n" +
            "                    pass\n" +
            "    for _nm in [x for x in list(sys.modules)\n" +
            "                if x.startswith('z1yrScripts') or x.startswith('mcp_')\n" +
            "                or x.startswith('_mcp_')]:\n" +
            "        try:\n" +
            "            del sys.modules[_nm]\n" +
            "        except Exception:\n" +
            "            pass\n" +
            "    try:\n" +
            "        import gc\n" +
            "        gc.collect()\n" +
            "    except Exception:\n" +
            "        pass\n" +
            "    return _n\n" +
            "try:\n" +
            "    _safe_notify_message('\u00a7a[TexInject] \u5df2\u5173\u95ed\u6240\u6709 MCP')\n" +
            "except Exception:\n" +
            "    pass\n" +
            "_z1yr_stop_all()\n"
        return execPy(snippet)
    }

    private fun runMcp(activity: Activity, file: File, status: TextView) {
        status.text = "提交中：${file.name} …"
        Thread({
            // MCP 注册(add_mod_mcp / RegisterSystem)必须在**游戏线程**跑：
            // 用游戏 timer 把 load_mcp 排到游戏线程执行（拿不到就同步跑兜底）。
            // 结果用游戏内左下角提示显示。
            // 优先用 **z1yr 自己**的 mcp_loader.load_mcp，而不是内嵌的那份：
            //   1. 它才是这版脚本认的加载器（内嵌那份是别人脚本，版本可能对不上）
            //   2. 它把实例收进 mcp_loader._LOADED[名]['instances']，
            //      McpBridge 的 _get_sys() 能直接读，不用事后猜系统名
            //   3. 会跑 _trigger_post_load_events（UIInitFinished 之类）
            //
            // z1yr 的加载器不可用或返回错误时，退回内嵌加载器兜底。
            // 内嵌那份重命名成 _ti_load_mcp，避免两套 load_mcp 互相覆盖。
            val fallback = McpLoaderSource.CODE
                .replace("def load_mcp(raw_path):", "def _ti_load_mcp(raw_path):")
            val snippet = fallback + "\n" +
                "def _ti_do_load():\n" +
                "    _r = None\n" +
                "    try:\n" +
                "        from z1yrScripts.api import mcp_loader as _ml\n" +
                "        _r = _ml.load_mcp(" + pythonStr(file.absolutePath) + ")\n" +
                "        print('[TexInject] mcp via z1yr loader: ' + str(_r))\n" +
                "    except Exception as _e:\n" +
                "        print('[TexInject] z1yr loader unavailable: ' + str(_e))\n" +
                "        _r = None\n" +
                "    _bad = _r is None or (isinstance(_r, (str, unicode)) and _r.startswith(u'\\u00a7c'))\n" +
                "    if _bad:\n" +
                "        try:\n" +
                "            _r2 = _ti_load_mcp(" + pythonStr(file.absolutePath) + ")\n" +
                "            if _r2:\n" +
                "                _r = _r2\n" +
                "            print('[TexInject] mcp via builtin loader: ' + str(_r))\n" +
                "        except Exception as _e2:\n" +
                "            print('[TexInject] builtin loader failed: ' + str(_e2))\n" +
                "    return _r\n" +
                "\n" +
                "def _ti_run():\n" +
                "    _r = None\n" +
                "    try:\n" +
                "        _r = _ti_do_load()\n" +
                "    except Exception:\n" +
                "        _r = None\n" +
                "    try:\n" +
                "        _notify(_r if _r else u'\\u00a7cMCP \\u52a0\\u8f7d\\u5931\\u8d25')\n" +
                "    except Exception:\n" +
                "        pass\n" +
                "    return _r\n" +
                "\n" +
                "try:\n" +
                "    _ti_gc = clientApi.GetEngineCompFactory().CreateGame(clientApi.GetLevelId())\n" +
                "    _ti_gc.AddTimer(0.05, _ti_run)\n" +
                "except Exception:\n" +
                "    _ti_run()\n"
            val ok = try {
                execPy(snippet)
            } catch (e: Throwable) {
                activity.runOnUiThread { status.text = "异常：${e.message}" }
                false
            }
            activity.runOnUiThread {
                status.text = if (ok) "已提交加载：${file.name}（结果看游戏内提示）"
                else "✗ 提交失败：${file.name}（看 logcat: TexInjectNative）"
                if (ok) {
                    Toast.makeText(activity.applicationContext, "已提交 MCP：${file.name}", Toast.LENGTH_SHORT).show()
                    // 快捷键/胶囊跟着这个 MCP 走：加载后才显示
                    HotkeyStore.activeMcp = file
                    HotkeyLayer.rebuild(activity)
                }
            }
        }, "mcp-run").start()
    }

    // 生成 Python 字符串字面量（单引号，转义反斜杠和引号）
    private fun pythonStr(s: String): String {
        val esc = s.replace("\\", "\\\\").replace("'", "\\'")
        return "'" + esc + "'"
    }

    private fun mkButton(activity: Activity, text: String, density: Float): Button = Button(activity).apply {
        this.text = text
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(UiTheme.glassWhiteText)
        val p = (density * 14f + .5f).toInt()
        val q = (density * 10f + .5f).toInt()
        setPadding(p, q, p, q)
        background = GradientDrawable().apply {
            setColor(UiTheme.glassWhite)
            cornerRadius = (10f * density)
            setStroke((1f * density).toInt(), UiTheme.glassWhiteBorder)
        }
    }
}