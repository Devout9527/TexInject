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
package com.kael.texinject

import android.app.Activity
import android.view.KeyEvent

/**
 * 把 Android 的按键事件转发给 z1yr 脚本的快捷键系统。
 *
 * 为什么要这个：
 *
 *   z1yr 的 `keyevents.handle_key_event` 开头是
 *
 *       if args.get('screenName', '') != 'hud_screen':
 *           return
 *
 *   而引擎实际传的是 `hud.hud_screen` —— z1yr 自己的注释写着
 *   「注册 common.base_screen 之后屏名是 hud.hud_screen」。
 *   两边对不上，于是所有按键都在第一行被 return，快捷键整套失效。
 *
 *   改脚本不合适（用户更新脚本就没了），所以在模块侧补：
 *   本模块本来就有 dispatchKeyEvent 的 hook（见 TexInjectHookInit），
 *   这里把按键拼成 args，用**正确的 screenName** 递回去。
 *
 * 系统名：
 *
 *   z1yr 的系统名是随机的（registration.build_system_name 每次启动换一个），
 *   不能写死，按四条路径找，见 _z1sys()。
 *
 * 开关：
 *
 *   文件 /data/local/tmp/texinject_z1yr_keys 存在才生效。
 *   默认关，没装 z1yr 的机器上不白费 CPU。
 */
object Z1yrKeyBridge {

    private const val TAG = "TexInject/Z1yrKeys"

    private fun enabled(): Boolean =
        java.io.File("/data/local/tmp/texinject_z1yr_keys").exists()

    /**
     * Android KeyEvent → 游戏内 keycode 字符串。
     *
     * z1yr 用的是 ASCII/扫描码（W=87、A=65、Space=32、ESC=27），
     * 不是 Android 的 KEYCODE_*。只映射常用的，其余忽略。
     */
    private fun gameKey(ev: KeyEvent): String? = when (ev.keyCode) {
        KeyEvent.KEYCODE_A -> "65"
        KeyEvent.KEYCODE_B -> "66"
        KeyEvent.KEYCODE_C -> "67"
        KeyEvent.KEYCODE_D -> "68"
        KeyEvent.KEYCODE_E -> "69"
        KeyEvent.KEYCODE_F -> "70"
        KeyEvent.KEYCODE_G -> "71"
        KeyEvent.KEYCODE_H -> "72"
        KeyEvent.KEYCODE_I -> "73"
        KeyEvent.KEYCODE_J -> "74"
        KeyEvent.KEYCODE_K -> "75"
        KeyEvent.KEYCODE_L -> "76"
        KeyEvent.KEYCODE_M -> "77"
        KeyEvent.KEYCODE_N -> "78"
        KeyEvent.KEYCODE_O -> "79"
        KeyEvent.KEYCODE_P -> "80"
        KeyEvent.KEYCODE_Q -> "81"
        KeyEvent.KEYCODE_R -> "82"
        KeyEvent.KEYCODE_S -> "83"
        KeyEvent.KEYCODE_T -> "84"
        KeyEvent.KEYCODE_U -> "85"
        KeyEvent.KEYCODE_V -> "86"
        KeyEvent.KEYCODE_W -> "87"
        KeyEvent.KEYCODE_X -> "88"
        KeyEvent.KEYCODE_Y -> "89"
        KeyEvent.KEYCODE_Z -> "90"
        KeyEvent.KEYCODE_0 -> "48"
        KeyEvent.KEYCODE_1 -> "49"
        KeyEvent.KEYCODE_2 -> "50"
        KeyEvent.KEYCODE_3 -> "51"
        KeyEvent.KEYCODE_4 -> "52"
        KeyEvent.KEYCODE_5 -> "53"
        KeyEvent.KEYCODE_6 -> "54"
        KeyEvent.KEYCODE_7 -> "55"
        KeyEvent.KEYCODE_8 -> "56"
        KeyEvent.KEYCODE_9 -> "57"
        KeyEvent.KEYCODE_SPACE -> "32"
        KeyEvent.KEYCODE_SHIFT_LEFT -> "16"
        KeyEvent.KEYCODE_SHIFT_RIGHT -> "16"
        KeyEvent.KEYCODE_CTRL_LEFT -> "17"
        KeyEvent.KEYCODE_CTRL_RIGHT -> "17"
        KeyEvent.KEYCODE_TAB -> "9"
        KeyEvent.KEYCODE_ENTER -> "13"
        KeyEvent.KEYCODE_ESCAPE -> "27"
        KeyEvent.KEYCODE_BACK -> "27"
        KeyEvent.KEYCODE_DPAD_UP -> "38"
        KeyEvent.KEYCODE_DPAD_DOWN -> "40"
        KeyEvent.KEYCODE_DPAD_LEFT -> "37"
        KeyEvent.KEYCODE_DPAD_RIGHT -> "39"
        KeyEvent.KEYCODE_F1 -> "112"
        KeyEvent.KEYCODE_F2 -> "113"
        KeyEvent.KEYCODE_F3 -> "114"
        KeyEvent.KEYCODE_F4 -> "115"
        KeyEvent.KEYCODE_F5 -> "116"
        KeyEvent.KEYCODE_NUMPAD_0 -> "96"
        KeyEvent.KEYCODE_NUMPAD_1 -> "97"
        KeyEvent.KEYCODE_NUMPAD_2 -> "98"
        KeyEvent.KEYCODE_NUMPAD_3 -> "99"
        KeyEvent.KEYCODE_NUMPAD_4 -> "100"
        else -> null
    }

    /**
     * 转发一次按键。
     *
     * @param down 按下 true / 抬起 false
     * @return true = 已转发（调用方自行决定吞不吞，这里不吞）
     */
    fun dispatch(activity: Activity, ev: KeyEvent, down: Boolean): Boolean {
        if (!enabled()) return false
        val key = gameKey(ev) ?: return false
        if (isTyping(activity)) return false

        val py = buildPython(key, down)
        Thread({
            runCatching { com.kael.texinject.nativecore.NativeCore.runPythonSource(py) }
                .onFailure {
                    com.kael.texinject.log.TxLog.w(TAG, "转发失败 key=$key: ${it.message}")
                }
        }, "z1yr-key").start()
        return true
    }

    private fun isTyping(activity: Activity): Boolean = try {
        val imm = activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
            as android.view.inputmethod.InputMethodManager
        imm.isAcceptingText
    } catch (t: Throwable) {
        false
    }

    /**
     * 生成调 z1yr handle_key_event 的 Python。
     *
     * 1. 系统名按四条路径找（随机名不能写死）
     * 2. screenName 传 hud.hud_screen，绕开脚本里写错的判断
     * 3. 整段包 try：z1yr 没装/没加载时静默失败
     */
    private fun buildPython(key: String, down: Boolean): String = buildString {
        append("import mod.client.extraClientApi as _api\n")

        // ── 找 z1yr 系统对象 ─────────────────────────────────────
        //
        // 系统名是**随机**的（新版 registration.build_system_name 每次启动换一个），
        // 固定名一个都命中不了。跟 McpBridge._get_sys() 用同一套顺序：
        //
        //   1. 引擎内部系统注册表 common.system.systemRegister.client
        //      → systemInstances / newSystemInstances（键 'namespace:name'）
        //      这是 z1yr 自己的 mcp_loader 用的招，随机名也装在里面
        //   2. z1yr 记录的随机名 registration.last_registration()
        //   3. 几个固定名（旧版 / 注册失败回退名）
        //   4. sys.modules 兜底
        append("def _z1ok(_o):\n")
        append("    try:\n")
        append("        return _o is not None")
        append(" and getattr(_o, '_manager', None) is not None\n")
        append("    except Exception:\n")
        append("        return False\n")

        append("def _z1sys():\n")
        // 1. 引擎注册表
        append("    try:\n")
        append("        from common.system.systemRegister import client as _sr\n")
        append("    except Exception:\n")
        append("        try:\n")
        append("            import common.system.systemRegister as _m\n")
        append("            _sr = getattr(_m, 'client', None)\n")
        append("        except Exception:\n")
        append("            _sr = None\n")
        append("    if _sr is not None:\n")
        append("        for _dn in ('systemInstances', 'newSystemInstances'):\n")
        append("            _d = getattr(_sr, _dn, None)\n")
        append("            if not _d:\n")
        append("                continue\n")
        append("            try:\n")
        append("                for _k, _v in list(_d.items()):\n")
        append("                    if not str(_k).startswith('z1yr'):\n")
        append("                        continue\n")
        append("                    if _z1ok(_v):\n")
        append("                        return _v\n")
        append("            except Exception:\n")
        append("                pass\n")
        // 2. 自己记的随机名
        append("    try:\n")
        append("        from z1yrScripts.api import registration as _rg\n")
        append("        _info = _rg.last_registration() or {}\n")
        append("        _nm = _info.get('name') or ''\n")
        append("        _ns = _info.get('namespace') or 'z1yr'\n")
        append("        if _nm:\n")
        append("            _s = _api.GetSystem(_ns, _nm)\n")
        append("            if _z1ok(_s):\n")
        append("                return _s\n")
        append("    except Exception:\n")
        append("        pass\n")
        // 3. 固定名
        append("    for _ns, _nm in [('z1yr','Z1yrClientSystem'),"
               + "('z1yr','Z1yrSystem'),('z1yr','Z1yrClient'),"
               + "('z1yrServer','Z1yrClientSystem')]:\n")
        append("        try:\n")
        append("            _s = _api.GetSystem(_ns, _nm)\n")
        append("            if _z1ok(_s):\n")
        append("                return _s\n")
        append("        except Exception:\n")
        append("            pass\n")
        // 4. sys.modules
        append("    try:\n")
        append("        import sys as _sm\n")
        append("        for _mn in list(_sm.modules.keys()):\n")
        append("            _mo = _sm.modules.get(_mn)\n")
        append("            if _mo is None:\n")
        append("                continue\n")
        append("            try:\n")
        append("                for _an in dir(_mo):\n")
        append("                    if 'System' not in _an:\n")
        append("                        continue\n")
        append("                    _ob = getattr(_mo, _an, None)\n")
        append("                    _mg = getattr(_ob, '_manager', None)\n")
        append("                    if _mg is not None and hasattr(_mg, 'get_all'):\n")
        append("                        return _ob\n")
        append("            except Exception:\n")
        append("                continue\n")
        append("    except Exception:\n")
        append("        pass\n")
        append("    return None\n")

        // ── 调用 ─────────────────────────────────────────────────
        append("try:\n")
        append("    from z1yrScripts.api import keyevents as _ke\n")
        append("    _sys = _z1sys()\n")
        append("    if _sys is not None:\n")
        append("        _ke.handle_key_event(_sys, {'key': ")
        append(q(key))
        append(", 'isDown': ")
        append(q(if (down) "1" else "0"))
        // 引擎实际传 hud.hud_screen，脚本里比的是 hud_screen —— 这里补对
        append(", 'screenName': 'hud.hud_screen'})\n")
        append("except Exception:\n")
        append("    pass\n")
    }

    private fun q(s: String): String =
        "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"
}
