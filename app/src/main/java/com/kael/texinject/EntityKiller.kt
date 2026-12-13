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

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * EntityKiller：清理官方资源对自定义材质包的覆盖。
 *
 * 网易官方资源包里带着武器模型（sword / jian）、护甲、attachables、
 * 渲染控制器、UI 文件等等。这些文件会盖住玩家自己材质包里的同名资源，
 * 表现为「换了材质但刀还是原版」。EntityKiller 按正则匹配路径，
 * 把命中的文件从注入目标包里删掉，让自定义材质生效。
 *
 * 规则名和语义保持 SiyoX 的原样，不做翻译：
 *
 *   SIYOX_ENTITY_KILLER_ENABLE          总开关
 *   SIYOX_ENTITY_KILLER_ENABLE_CUSTOM   是否合并自定义规则
 *   SIYOX_ENTITY_KILLER_PATTERNS        自定义规则（正则，匹配资源包内相对路径）
 *
 * 删除前一律先备份到 <files>/TexInject/Backup/entitykiller/<目标包名>/，
 * 并同步 folder_md5.json：游戏拿它做完整性校验，删了文件不改表会被当成坏包。
 */
object EntityKiller {

    private const val TAG = "TexInject/EntityKiller"

    /** 总开关（对应 SIYOX_ENTITY_KILLER_ENABLE）。 */
    const val ENABLE = true

    /** 是否合并自定义规则（对应 SIYOX_ENTITY_KILLER_ENABLE_CUSTOM）。 */
    const val ENABLE_CUSTOM = true

    /**
     * 自定义清理规则（对应 SIYOX_ENTITY_KILLER_PATTERNS）。
     *
     * 原样照抄，一个不改：这些是正则片段。
     */
    val PATTERNS: List<String> = listOf(
        ".*sword.*",
        ".*jian.*",
        ".*model.*",
        ".*animations.*",
        ".*player.*",
        ".*animation_controllers.*",
        ".*player.entity.*",
        ".*chatExtensionMainScreenMsgNew.*",
        ".*netease_chat_screen_extension.*",
        ".*neteaseVoiceTrans.*",
        ".*speakSectionUI.*",
        ".*gameChatMainUI.*",
        ".*gameChatPlayerInfoTipsUI.*",
        ".*player.render_controllers.*",
        ".*scoreboards.*",
        ".*pause_screen.*",
        ".*entity.*",
        ".*fancy.*",
        ".*sad.*",
        ".*terrain.*",
        ".*settings_common.*",
    )

    /** 一次清理的结果。 */
    data class Result(
        val ok: Boolean,
        val removed: Int,
        val failed: Int,
        val summary: String,
    )

    // ---------------------------------------------------------------- 规则

    /** 编译成 Regex；任何一条编译不过就跳过那条，不让整个功能挂掉。 */
    private fun compiled(patterns: List<String>): List<Regex> =
        patterns.mapNotNull { p ->
            runCatching { Regex(p) }
                .onFailure { Log.w(TAG, "规则编译失败，跳过：$p（${it.message}）") }
                .getOrNull()
        }

    /** 当前生效的规则集：ENABLE 与 ENABLE_CUSTOM 都为真时用 PATTERNS。 */
    fun activePatterns(): List<String> =
        if (ENABLE && ENABLE_CUSTOM) PATTERNS else emptyList()

    /** 路径是否命中规则（对整条相对路径做任意位置匹配）。 */
    private fun matches(path: String, rules: List<Regex>): Boolean =
        rules.any { it.containsMatchIn(path) }

    // ---------------------------------------------------------------- 执行

    /**
     * 对注入目标包执行清理。
     *
     * @param target  注入目标包目录
     * @param md5File 目标包的 folder_md5.json
     * @param md5Map  内存里的 md5 表（会被就地修改，内部负责写回）
     * @param sep     md5 表里用的路径分隔符（'/' 或 '\\'）
     * @param dryRun  只统计不删
     */
    fun kill(
        context: Context,
        target: File,
        md5File: File,
        md5Map: MutableMap<String, String>,
        sep: Char = '/',
        dryRun: Boolean = false,
    ): Result {
        if (!ENABLE) return Result(true, 0, 0, "EntityKiller 未启用")
        val patterns = activePatterns()
        if (patterns.isEmpty()) return Result(true, 0, 0, "没有生效的规则")
        val rules = compiled(patterns)
        if (rules.isEmpty()) return Result(false, 0, 0, "所有规则都编译失败")

        val bk = backupDir(context, target.name)
        var removed = 0
        var failed = 0
        val hit = ArrayList<String>()

        val files = target.walkTopDown()
            .onEnter { it.name != "TexInject" }
            .filter { it.isFile }
            .toList()

        for (f in files) {
            val rel = f.relativeTo(target).invariantSeparatorsPath
            if (!matches(rel, rules)) continue
            hit += rel
            if (dryRun) {
                removed++
                continue
            }
            // 先备份再删：删了还原不回来就麻烦
            val backedUp = try {
                val dst = File(bk, rel)
                dst.parentFile?.mkdirs()
                if (!dst.isFile) f.copyTo(dst, overwrite = false)
                dst.isFile && dst.length() == f.length()
            } catch (t: Throwable) {
                Log.w(TAG, "备份失败 $rel: ${t.message}")
                false
            }
            if (!backedUp) {
                failed++
                continue
            }
            val deleted = runCatching { f.delete() }.getOrDefault(false)
            if (deleted) {
                removed++
                // 同步 md5 表：游戏按它做完整性校验
                md5Map.remove(if (sep == '\\') rel.replace('/', '\\') else rel)
            } else {
                failed++
            }
        }

        if (removed > 0 && !dryRun) {
            runCatching { writeMd5(md5File, md5Map) }
                .onFailure { Log.w(TAG, "写 folder_md5.json 失败: ${it.message}") }
        }

        for (h in hit.take(40)) Log.i(TAG, "命中 $h")
        if (hit.size > 40) Log.i(TAG, "…… 另有 ${hit.size - 40} 个未列出")

        val summary = buildString {
            append(if (dryRun) "预检：" else "清理完成：")
            append("命中 ${hit.size} 个，删除 $removed 个")
            if (failed > 0) append("，失败 $failed 个")
        }
        Log.i(TAG, summary)
        return Result(failed == 0, removed, failed, summary)
    }

    /** 只统计会删掉什么，不动文件。 */
    fun preview(target: File): List<String> {
        val rules = compiled(activePatterns())
        if (rules.isEmpty()) return emptyList()
        return target.walkTopDown()
            .onEnter { it.name != "TexInject" }
            .filter { it.isFile }
            .map { it.relativeTo(target).invariantSeparatorsPath }
            .filter { matches(it, rules) }
            .toList()
    }

    /** 全部还原：把备份拷回目标包，并重建 folder_md5.json 里对应条目。 */
    fun restore(context: Context, target: File): Result {
        val bk = backupDir(context, target.name)
        if (!bk.isDirectory) return Result(false, 0, 0, "没有备份，无需还原")
        var n = 0
        var failed = 0
        val restored = ArrayList<File>()
        bk.walkTopDown().filter { it.isFile }.forEach { f ->
            val rel = f.relativeTo(bk).invariantSeparatorsPath
            val dst = File(target, rel)
            try {
                dst.parentFile?.mkdirs()
                f.copyTo(dst, overwrite = true)
                restored += dst
                n++
            } catch (t: Throwable) {
                failed++
                Log.w(TAG, "还原失败 $rel: ${t.message}")
            }
        }
        val md5File = File(target, "folder_md5.json")
        if (md5File.isFile && restored.isNotEmpty()) {
            runCatching {
                val map = readMd5(md5File)
                val sep = md5Separator(map)
                for (dst in restored) {
                    val rel = dst.relativeTo(target).invariantSeparatorsPath
                    map[if (sep == '\\') rel.replace('/', '\\') else rel] = md5FileOf(dst)
                }
                writeMd5(md5File, map)
            }.onFailure { Log.w(TAG, "还原后写 md5 失败: ${it.message}") }
        }
        if (n > 0) runCatching { bk.deleteRecursively() }
        return Result(
            failed == 0, n, failed,
            "已还原 $n 个文件" + if (failed > 0) "，失败 $failed" else ""
        )
    }

    /**
     * 面板按钮用：自己找目标包、自己读 md5 表、跑一次清理。
     * 注入时是自动调 [kill]，这里是手动补刀。
     */
    fun runOnTarget(context: Context): String {
        val target = PackInjector.findTarget()?.dir
            ?: return "未找到资源包目录（3.9 / 3.10 都不存在）"
        val md5File = File(target, "folder_md5.json")
        val map = readMd5(md5File)
        val sep = md5Separator(map)
        val r = kill(context, target, md5File, map, sep)
        return r.summary + "（" + target.name + "）"
    }

    /** 备份里有没有东西。 */
    fun hasBackup(context: Context, target: File): Boolean {
        val bk = backupDir(context, target.name)
        return bk.isDirectory && bk.walkTopDown().any { it.isFile }
    }

    // ---------------------------------------------------------------- 工具

    private fun backupDir(context: Context, targetName: String): File =
        File(context.filesDir, "TexInject/Backup/entitykiller/$targetName")

    /**
     * md5 表用的分隔符。
     *
     * 老包（3.9）里路径可能写成 `models\entity\x.json`，新包是 `/`。
     * 反斜杠在 Kotlin 里要写 4 个才表示一个，这里用 chr(92) 生成，免得数不清。
     */
    private fun md5Separator(map: Map<String, String>): Char {
        val bs = 92.toChar()
        val first = map.keys.firstOrNull() ?: return '/'
        return if (first.indexOf(bs) >= 0) bs else '/'
    }

    private fun readMd5(f: File): MutableMap<String, String> {
        val out = mutableMapOf<String, String>()
        runCatching {
            val obj = JSONObject(f.readText())
            obj.keys().forEach { k -> out[k] = obj.optString(k) }
        }
        return out
    }

    private fun writeMd5(f: File, map: Map<String, String>) {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        val tmp = File(f.parentFile, f.name + ".ek.tmp")
        tmp.writeText(obj.toString())
        if (!tmp.renameTo(f)) {
            tmp.copyTo(f, overwrite = true)
            tmp.delete()
        }
    }

    private fun md5FileOf(f: File): String {
        if (!f.isFile) return ""
        val md = MessageDigest.getInstance("MD5")
        f.inputStream().use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val r = ins.read(buf)
                if (r < 0) break
                md.update(buf, 0, r)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}