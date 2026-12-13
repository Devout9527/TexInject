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

/**
 * 皮肤槽位替换。
 *
 * 游戏里每个皮肤就是一个 item_id，靠四样东西拼出来：
 *
 *   <files>/games/com.netease/storge/stream/resource_management/skin_records/<item_id>.json
 *       记录：name（皮肤名，JSON 里是 \uXXXX 转义，JSONObject 会自动还原）、slogan、
 *       rarity、is_pack、second_type、path、mod_version…
 *   <files>/games/com.netease/skin_packs/<path>
 *       资源：path 写的是相对的（只是文件名），指向这个目录下的文件
 *   <files>/games/com.netease/storge/stream/users/<uid>/skin.txt
 *       当前穿戴的 item_id（纯文本）
 *   <files>/games/com.netease/storge/stream/users/<uid>/custom_packs_md5_info
 *       Python pickle 字典 {绝对路径: sha1}，名叫 md5 其实是 sha1，不参与校验
 *
 * 皮肤分两类，区别全在记录里：
 *
 *   4D 皮肤   is_pack=true   second_type=18   path=<id>.zip   mod_version=2.x  rarity=30/40
 *   照片皮肤  is_pack=false  second_type=16   path=<id>.png   mod_version=1.x  rarity=0
 *
 * 换肤原理（实测）：游戏完全按 item_id 去 skin_packs 取 path 指定的文件，
 * 包内 manifest 的 uuid、geometry 名、记录里的 sha1 都不参与校验。
 * 所以「同名同类」换肤只要把源文件字节覆盖到槽位文件上就行。
 *
 * 跨类型（照片 ← 4D）不能只换文件：游戏是看 path 后缀决定按 png 还是 zip 解析的，
 * 光把 zip 数据塞进 .png 大概率解析失败。所以走「改彻底」路线：
 *   1. 备份 <id>.json 和原资源文件
 *   2. 把源 zip 复制成 <id>.zip
 *   3. 改记录：is_pack=true、second_type=18、path=<id>.zip、mod_version 跟源一致
 *   4. 原 .png 留着不动（path 已经不指向它）
 *
 * 一切覆盖动作都先备份，备份失败就整个放弃，保证「还原」永远能回到最初的状态。
 */
object SkinStore {

    private const val TAG = "TexInject/Skin"


    /** 一个皮肤。 */
    data class Skin(
        val id: String,
        val name: String,
        val slogan: String,
        val rarity: Int,
        val vip: Boolean,
        /** 记录里的 path，通常就是 <id>.zip 或 <id>.png。 */
        val path: String,
        val isPack: Boolean,
        val secondType: Int,
        val modVersion: String,
        /** 资源文件字节数；文件不存在为 0。 */
        val size: Long,
        val hasBackup: Boolean,
    ) {
        /** 4D 皮肤（zip）。 */
        // 只看 is_pack：second_type 不可靠（同一条照片记录实测有 13 和 16 两种）
        val is4D: Boolean get() = isPack || path.endsWith(".zip", true)
        /** 照片皮肤（单张 png）。 */
        val isShadow: Boolean get() = !is4D
        /** 资源文件在不在。 */
        val usable: Boolean get() = size > 0
        /** 列表里显示的类别短标签。 */
        val kind: String get() = if (is4D) "4D" else "照片"
    }

    /** 一次操作的结果。 */
    data class Result(val ok: Boolean, val summary: String)

    // ---------------------------------------------------------------- 路径

    fun recordsDir(c: Context): File =
        File(c.filesDir, "games/com.netease/storge/stream/resource_management/skin_records")

    fun packsDir(c: Context): File = File(c.filesDir, "games/com.netease/skin_packs")

    fun usersDir(c: Context): File = File(c.filesDir, "games/com.netease/storge/stream/users")

    /** 备份根目录，每个槽位一个子目录：<id>/record.json、<id>/resource.* */
    fun backupDir(c: Context): File =
        File(c.filesDir, "TexInject/Backup/skin").apply { mkdirs() }

    fun slotBackupDir(c: Context, id: String): File =
        File(backupDir(c), id)

    fun recordFile(c: Context, id: String): File = File(recordsDir(c), "$id.json")

    /** 资源文件；[path] 为空时退回 <id>.zip。 */
    fun resourceFile(c: Context, path: String, id: String = ""): File {
        val name = path.ifEmpty { if (id.isNotEmpty()) "$id.zip" else "" }
        return File(packsDir(c), name)
    }

    /** 这个槽位有没有做过备份。 */
    fun hasBackup(c: Context, id: String): Boolean =
        File(slotBackupDir(c, id), "record.json").isFile

    // ---------------------------------------------------------------- 读取

    /** 读出所有皮肤记录。单条读失败就跳过，不抛。 */
    fun list(c: Context): List<Skin> {
        val jsons = recordsDir(c).listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?: return emptyList()
        val out = ArrayList<Skin>(jsons.size)
        for (j in jsons) {
            val id = j.name.removeSuffix(".json")
            val obj = try {
                JSONObject(j.readText())
            } catch (t: Throwable) {
                Log.w(TAG, "读不出 $id: ${t.message}")
                continue
            }
            val path = obj.optString("path").ifEmpty { "$id.zip" }
            val f = resourceFile(c, path, id)
            // optString 已经把 \uXXXX 还原成中文，不用自己解码
            out += Skin(
                id = id,
                name = obj.optString("name").ifEmpty { id },
                slogan = obj.optString("slogan"),
                rarity = obj.optInt("rarity", 0),
                vip = obj.optBoolean("vip_only", false),
                path = path,
                isPack = obj.optBoolean("is_pack", false),
                secondType = obj.optInt("second_type", 0),
                modVersion = obj.optString("mod_version"),
                size = if (f.isFile) f.length() else 0L,
                hasBackup = hasBackup(c, id),
            )
        }
        return out.sortedWith(
            compareByDescending<Skin> { it.rarity }
                .thenByDescending { it.is4D }
                .thenBy { it.name }
        )
    }

    /** users/ 下所有真实 uid，排除 None（未登录目录）。 */
    fun uids(c: Context): List<String> =
        usersDir(c).listFiles { f -> f.isDirectory }
            ?.map { it.name }
            ?.filter { it.matches(Regex("[0-9]+")) }
            ?.sorted()
            ?: emptyList()

    /** 指定 uid 的 skin.txt 里的 item_id；没登录过/空文件返回空串。 */
    fun skinOf(c: Context, uid: String): String {
        if (uid.isEmpty()) return ""
        val txt = File(usersDir(c), "$uid/skin.txt")
        if (!txt.isFile) return ""
        return try {
            txt.readText().trim()
        } catch (t: Throwable) {
            ""
        }
    }

    /** 最近登录过的 uid：skin.txt 最新的排前面。 */
    fun recentUid(c: Context): String {
        var best = ""
        var bestTime = 0L
        for (uid in uids(c)) {
            val txt = File(usersDir(c), "$uid/skin.txt")
            if (!txt.isFile) continue
            if (txt.lastModified() >= bestTime) {
                best = uid
                bestTime = txt.lastModified()
            }
        }
        return best
    }

    /** 当前穿戴的 item_id。多个用户目录时取 skin.txt 最新的；找不到返回空串。 */
    fun equipped(c: Context, known: List<Skin> = list(c)): String {
        val ids = known.map { it.id }.toHashSet()
        var best = ""
        var bestTime = 0L
        val dirs = usersDir(c).listFiles { f -> f.isDirectory } ?: return ""
        for (u in dirs) {
            val txt = File(u, "skin.txt")
            if (!txt.isFile) continue
            val id = try {
                txt.readText().trim()
            } catch (t: Throwable) {
                continue
            }
            if (id in ids && txt.lastModified() >= bestTime) {
                best = id
                bestTime = txt.lastModified()
            }
        }
        return best
    }

    /** 从 custom_packs_md5_info 里抠出用过的皮肤 id（zip 和 png 都算）。 */
    fun recentIds(c: Context): List<String> {
        val dirs = usersDir(c).listFiles { f -> f.isDirectory } ?: return emptyList()
        val out = LinkedHashSet<String>()
        val re = Regex("([0-9]{6,})\\.(zip|png)")
        for (u in dirs) {
            val f = File(u, "custom_packs_md5_info")
            if (!f.isFile) continue
            val text = try {
                f.readText()
            } catch (t: Throwable) {
                continue
            }
            re.findAll(text).forEach { m -> out += m.groupValues[1] }
        }
        return out.toList()
    }

    // ---------------------------------------------------------------- 替换

    /**
     * 用 [sourceId] 的外观覆盖 [targetId] 槽位。
     *
     * 分两条路：
     *   同类（4D→4D、照片→照片）：只覆盖资源文件，记录不动。
     *   跨类（照片←4D，或 4D←照片）：资源文件换成源文件内容 + 改记录三个字段。
     *
     * 顺序严格「先备份、再覆盖」：备份失败直接返回，不产生半成品状态。
     */
    fun swap(c: Context, targetId: String, sourceId: String): Result {
        if (targetId == sourceId) return Result(false, "两个是同一个皮肤")
        val all = list(c)
        val t = all.firstOrNull { it.id == targetId } ?: return Result(false, "找不到 $targetId 的记录")
        val s = all.firstOrNull { it.id == sourceId } ?: return Result(false, "找不到 $sourceId 的记录")
        if (!t.usable) return Result(false, "槽位缺少资源文件：${t.path}")
        if (!s.usable) return Result(false, "来源缺少资源文件：${s.path}")

        val tRes = resourceFile(c, t.path, t.id)
        val sRes = resourceFile(c, s.path, s.id)

        // 资源后缀跟来源走：照片(zip) 槽位用 4D(png) 来源时 <id>.png -> <id>.zip
        val newExt = sRes.extension
        val newResName = if (tRes.extension.equals(newExt, true)) {
            tRes.name                       // 同类：原地覆盖，文件名不变
        } else {
            "$targetId.$newExt"             // 跨类：换成来源的后缀
        }

        // 1. 备份（记录 + 资源），已有备份就保留最早那份
        ensureBackup(c, t) ?: return Result(false, "备份失败，未改动")

        // 2. 覆盖资源
        try {
            sRes.copyTo(File(packsDir(c), newResName), overwrite = true)
        } catch (e: Throwable) {
            Log.e(TAG, "覆盖失败 $targetId: ${e.message}")
            runCatching { restore(c, targetId) }
            return Result(false, "覆盖失败：" + (e.message ?: e.javaClass.simpleName))
        }

        // 3. 记录：用槽位自己那份，只改 path 和 is_pack
        //
        // 名字、标语、稀有度这些还是槽位的（要的就是「穿着 A 的名字」），
        // 只有「这是不是个包」和「文件叫什么」跟着来源变：
        //   照片 -> 4D：path .png → .zip，is_pack false → true
        //   4D -> 照片：反过来
        // second_type / is_slim 一律不动 —— 实测乱改会让游戏不认这条记录。
        val crossKind = t.is4D != s.is4D
        if (crossKind) {
            val ok = try {
                val obj = JSONObject(recordFile(c, t.id).readText())
                obj.put("path", newResName)
                obj.put("is_pack", s.is4D)
                recordFile(c, t.id).writeText(obj.toString(2))
                true
            } catch (e: Throwable) {
                Log.e(TAG, "改记录失败 $targetId: ${e.message}")
                false
            }
            if (!ok) {
                runCatching { restore(c, targetId) }
                return Result(false, "改记录失败，已回滚")
            }
        }

        // 4. 旧资源收拾干净：换后缀后原来那个文件不再被 path 引用，留着只是垃圾，
        //    备份里已经有它，直接删。
        if (tRes.name != newResName) {
            runCatching { tRes.delete() }
        }

        // 5. 顺手同步 sha1（不参与校验，改了更干净）
        runCatching { syncHashes(c, File(packsDir(c), newResName)) }

        Log.i(
            TAG,
            "换肤 $targetId(${t.kind}) <- $sourceId(${s.kind}) → $newResName" +
                if (crossKind) " [跨类，已改 is_pack/path]" else ""
        )
        return Result(
            true,
            "已替换：${t.name} ← ${s.name}" +
                if (crossKind) "（${t.kind} → ${s.kind}）" else ""
        )
    }

    /** 把 [targetId] 还原成备份的原始状态（记录 + 资源一起）。 */
    fun restore(c: Context, targetId: String): Result {
        val dir = slotBackupDir(c, targetId)
        val bakRecord = File(dir, "record.json")
        if (!bakRecord.isFile) return Result(false, "没有备份，无需还原")
        val name = nameOf(c, targetId)
        return try {
            // 资源优先按备份记录里的 path 还原
            val bakObj = JSONObject(bakRecord.readText())
            val bakPath = bakObj.optString("path").ifEmpty { "$targetId.zip" }
            val bakRes = dir.listFiles()?.firstOrNull {
                it.isFile && it.name.startsWith("resource.")
            }
            if (bakRes != null) {
                bakRes.copyTo(File(packsDir(c), bakPath), overwrite = true)
            }
            // 换肤时改成别的后缀留下的文件（照片→4D 会多出 <id>.zip）一并删掉
            packsDir(c).listFiles { f -> f.isFile && f.name.startsWith("$targetId.") }
                ?.filter { it.name != bakPath }
                ?.forEach { runCatching { it.delete() } }
            bakRecord.copyTo(recordFile(c, targetId), overwrite = true)
            runCatching { syncHashes(c, File(packsDir(c), bakPath)) }
            Log.i(TAG, "还原皮肤 $targetId")
            Result(true, "已还原：$name")
        } catch (e: Throwable) {
            Result(false, "还原失败：" + (e.message ?: e.javaClass.simpleName))
        }
    }

    /** 全部还原。 */
    fun restoreAll(c: Context): Result {
        val dirs = backupDir(c).listFiles { f -> f.isDirectory } ?: return Result(false, "没有备份")
        var n = 0
        for (d in dirs) {
            if (restore(c, d.name).ok) n++
        }
        return Result(n > 0, if (n > 0) "已还原 $n 个皮肤" else "一个都没还原成功")
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 备份槽位的原始状态到 `<backup>/<id>/`：record.json + resource.<扩展名>。
     * 已经备份过就直接返回（保证备份永远是最初那份）。失败返回 null。
     */
    private fun ensureBackup(c: Context, t: Skin): File? {
        val dir = slotBackupDir(c, t.id)
        val bakRecord = File(dir, "record.json")
        if (bakRecord.isFile) return dir
        return try {
            dir.mkdirs()
            val rec = recordFile(c, t.id)
            val res = resourceFile(c, t.path, t.id)
            rec.copyTo(bakRecord, overwrite = true)
            res.copyTo(File(dir, "resource." + res.extension), overwrite = true)
            // 校验：两边大小必须一致，否则视为备份失败
            val bakRes = File(dir, "resource." + res.extension)
            if (bakRecord.length() != rec.length() || bakRes.length() != res.length()) {
                dir.deleteRecursively()
                Log.e(TAG, "备份校验失败 ${t.id}")
                null
            } else {
                dir
            }
        } catch (e: Throwable) {
            Log.e(TAG, "备份失败 ${t.id}: ${e.message}")
            dir.deleteRecursively()
            null
        }
    }

    private fun nameOf(c: Context, id: String): String = try {
        JSONObject(recordFile(c, id).readText()).optString("name", id)
    } catch (t: Throwable) {
        id
    }

    /**
     * 更新 custom_packs_md5_info 中指向 [file] 的 sha1。
     *
     * 该文件是 Python pickle 协议 0，`(dp0` … `s` `.` 的明文结构，
     * 路径和 sha1 交替出现。不做完整 pickle 解析，直接替换该文件名后面
     * 第一个 40 位十六进制串，其余字节原样保留。多个用户目录都改一遍。
     */
    private fun syncHashes(c: Context, file: File) {
        val sha1 = sha1Of(file) ?: return
        val users = usersDir(c).listFiles { f -> f.isDirectory } ?: return
        val re = Regex("[0-9a-f]{40}")
        for (u in users) {
            val f = File(u, "custom_packs_md5_info")
            if (!f.isFile) continue
            val text = try {
                f.readText()
            } catch (t: Throwable) {
                continue
            }
            val at = text.indexOf(file.name).takeIf { it >= 0 } ?: continue
            val m = re.find(text, at) ?: continue
            val fixed = text.substring(0, m.range.first) + sha1 + text.substring(m.range.last + 1)
            if (fixed == text) continue
            try {
                f.writeText(fixed)
            } catch (t: Throwable) {
                Log.w(TAG, "同步 ${f.name} 失败: ${t.message}")
            }
        }
    }

    private fun sha1Of(f: File): String? = try {
        val md = java.security.MessageDigest.getInstance("SHA-1")
        f.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    } catch (t: Throwable) {
        Log.w(TAG, "算 sha1 失败: ${t.message}")
        null
    }
}
