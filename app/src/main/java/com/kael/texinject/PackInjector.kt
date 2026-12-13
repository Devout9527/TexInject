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
import android.system.Os
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * 材质注入（纯 Kotlin，不依赖任何内置 so）。
 *
 * 两个版本的落点：
 *
 *   3.9 ：<files>/games/com.netease/resource_packs/<...>_0_0_2
 *          —— 内置补丁包（包内打包的是 textures/sfxs 等）
 *   3.10：<files>/../netease_client_packs/pack_<md5>
 *          —— 原版资源整包（manifest.json 里 name = vanilla_netease_*，
 *             含 textures / models / shaders / effects，约 140 MB）
 *
 * 注入方式（两边一致）：
 *   1. 把 .mcpack/.zip 解开，覆盖到目标包目录；
 *   2. 覆盖前把原文件备份到 <files>/TexInject/Backup/<包名>/；
 *   3. 同步更新目标包里的 folder_md5.json（游戏用它做资源完整性校验，
 *      改了 png 却不改 md5 会被当成损坏包直接忽略）。
 *
 * 不碰目标包根的 manifest.json / pack_manifest.json：那是包的身份证
 * （uuid/名字/版本），改了游戏会当成另一个包，反而加载不到。
 */
object PackInjector {

    /** 3.10 的客户端包目录（与 files 同级）。 */
    private const val DIR_310 = "netease_client_packs"

    /** 3.9 的资源包目录（相对 files）。 */
    private const val DIR_39 = "games/com.netease/resource_packs"

    /** 备份根目录（相对 files）。 */
    private const val BACKUP_ROOT = "TexInject/Backup"

    private const val IDX = "_inject_index.json"

    /** 追加式日志：每行 `b<TAB>路径`（已快照）或 `a<TAB>路径`（注入新增）。崩溃也不丢。 */
    private const val IDX_JOURNAL = "_inject_index.jsonl"

    // ---- 内置资产（打包在 APK 的 assets/vanilla_pack/ 下）----
    // 用途：目标包目录整个不存在时，用它恢复出一个合法的可加载包。
    // 没有这些的话游戏读到空目录 / 半拉子包会直接报错。

    /** 官方原版 manifest.json（vanilla_netease_091c8e4a），逐字节与游戏下载的一致。 */
    private const val ASSET_MANIFEST = "vanilla_pack/manifest.json"

    /** 内置材质包（zip 字节流），缺包时铺进目标目录当包内容。 */
    private const val ASSET_PACK = "vanilla_pack/builtin.mcpack"

    /** 实测的 3.10 正式版资源包目录（pack_<md5>）；不存在时才按分数兜底选。 */
    private const val PREFERRED_310 = "pack_440399675dfa1db44a7a4be4147bc5c0"

    /** 小于这个体积的条目整块读入内存做 md5 比对；更大的走流式。1 MB 足够覆盖绝大多数材质文件。 */
    private const val MAX_IN_MEMORY = 1L * 1024 * 1024

    /** MD5 与写盘的缓冲区大小。1 MB 比默认 64 KB 少一个数量级的 syscall。 */
    private const val BUF_SIZE = 1 shl 20

    /** 材质包里的资源根目录；用来判断"外面是否真的多套了一层"。 */
    private val RES_ROOTS = setOf(
        "textures", "texts", "sounds", "models", "shaders", "effects", "font",
        "particles", "renderer", "ui", "entity", "attachables", "blocks", "items",
        "animations", "animation_controllers", "materials", "fogs", "player", "splashes"
    )

    data class Result(val ok: Boolean, val summary: String, val lines: List<String>)

    /** 找到的注入目标。kind = "3.10" / "3.9"。 */
    data class Target(val dir: File, val kind: String)

    // ------------------------------------------------------------------ 定位

    /**
     * 找注入目标。
     *
     * 先看游戏版本号（3.10 起资源包搬到 netease_client_packs），
     * 版本号拿不到、或对应目录不存在时再用目录探测兜底，两边都不冲突。
     */
    fun findTarget(): Target? {
        val files = GamePaths.filesDir
        val root = files.parentFile ?: files

        val v310 = find310(File(root, DIR_310))
        val v39 = find39(File(files, DIR_39))

        return when (versionPrefers310()) {
            true -> v310 ?: v39
            false -> v39 ?: v310
            null -> v310 ?: v39
        }
    }

    /**
     * 找注入目标；一个都找不到时就地建一个。
     *
     * 3.10 起资源包在 `netease_client_packs/pack_<md5>`，这个目录由游戏首次进服时
     * 下载资源才生成。全新安装、清过数据、或者只是刚更新完还没进游戏的机器上，
     * `netease_client_packs` 可能整个不存在 —— 此时如果直接返回 null，
     * 用户放好的材质包永远注入不进去。
     *
     * 所以这里按 [findTarget] 同样的优先级挑槽位，挑不到就新建：
     *   3.10 → 优先 PREFERRED_310 槽位，否则按版本号造一个稳定的槽位名
     *   3.9  → 新建一个带 FirstPatch 的目录（find39 只认名字含 FirstPatch 的）
     *
     * 只建目录，不写文件：manifest.json 由 [ensureManifest] 按需补。
     */
    fun findOrCreateTarget(): Target? {
        findTarget()?.let { return it }
        return runCatching { createTarget() }.getOrNull()
    }

    private fun createTarget(): Target? {
        val files = GamePaths.filesDir
        val root = files.parentFile ?: files
        val prefer310 = versionPrefers310() != false

        if (prefer310) {
            val dir310 = File(root, DIR_310)
            if (!dir310.isDirectory && !dir310.mkdirs()) return null
            // 能走到这里说明 find310() 没挑出合格包（score 全 <= 0）。
            // 但目录里可能躺着**下载了一半的空壳** pack_xxx —— 复用它会把材质注入进
            // 一个 uuid 是游戏随机生成、内容残缺的目录，游戏照样不会加载。
            // 所以只在「有 score>0 的真包」时才复用，否则一律用官方槽位名。
            val usable = dir310.listFiles { f -> f.isDirectory }
                ?.filter { it.name.startsWith("pack_") && score(it) > 0 }
                ?.maxByOrNull { it.lastModified() }
            val dir = usable ?: File(dir310, PREFERRED_310).also { it.mkdirs() }
            if (!dir.isDirectory) return null
            return Target(dir, "3.10")
        }

        val dir39 = File(files, DIR_39)
        if (!dir39.isDirectory && !dir39.mkdirs()) return null
        val usable = dir39.listFiles { f -> f.isDirectory && f.name.contains("FirstPatch", true) }
            ?.filter { score(it) > 0 }
            ?.maxByOrNull { it.lastModified() }
        val dir = usable ?: File(dir39, GamePaths.FIRSTPATCH_FOLDER).also { it.mkdirs() }
        if (!dir.isDirectory) return null
        return Target(dir, "3.9")
    }

    /**
     * 保证目标包有身份证。
     *
     * manifest.json（3.9 里可能叫 pack_manifest.json）是包的 uuid / 名字 / 版本，
     * 缺失的话游戏根本不会把这个目录当成资源包。
     *
     * 只有**两份都缺**时才补，来源只有一个：APK assets 里那份官方原版
     * （与游戏自己下载的逐字节一致，连字段顺序和空格都不差）。
     * 不在这里内联字面量 —— 两份数据迟早会改歪一处。
     *
     * 任何已存在的文件都不动 —— 包身份（uuid / name）一变，游戏就当成另一个包，
     * 反而加载不到。
     *
     * @return 本次是否新建了 manifest
     */
    private fun ensureManifest(dir: File, context: Context): Boolean {
        val manifest = File(dir, "manifest.json")
        val packManifest = File(dir, "pack_manifest.json")
        if (manifest.isFile || packManifest.isFile) return false

        val bytes = readAsset(context, ASSET_MANIFEST) ?: return false
        return runCatching {
            writeAtomic(manifest, bytes)
            true
        }.getOrDefault(false)
    }

    /** 从 APK assets 里读一个文件；不存在或读失败返回 null。 */
    private fun readAsset(context: Context, name: String): ByteArray? = runCatching {
        context.assets.open(name).use { it.readBytes() }
    }.getOrNull()

    /**
     * 用内置资源包把目标目录铺满。
     *
     * 场景：目标 `pack_<md5>` 目录整个不存在（全新安装 / 清过数据 / 刚更新还没进游戏）。
     * 这时如果只建个空目录，游戏去读 `folder_md5.json` 和 `textures/` 会直接报错，
     * 因为一个"有 manifest 但没内容"的包比没有包更糟。
     *
     * 所以这里把 assets 里的内置包解开铺进去，形成一个自洽的最小可用包：
     *   manifest.json（官方原版 uuid）+ 全部内容文件 + 现场算出的 folder_md5.json
     *
     * 实现上直接流式读 assets 里的 zip，**不落临时文件** —— assets 本身就是 zip，
     * 解压走 ZipInputStream 就够，省掉一次 1.2 MB 写盘 + 一次读盘。
     *
     * @return 铺进去的文件数；0 表示没铺（目标已有内容 / assets 缺失）
     */
    private fun seedFromAssets(context: Context, dir: File): Int {
        // 已经有内容就不动，避免覆盖用户/游戏自己的东西
        if (File(dir, "textures").isDirectory) return 0

        var n = 0
        runCatching {
            val root = dir.canonicalPath + File.separator
            java.util.zip.ZipInputStream(
                java.io.BufferedInputStream(context.assets.open(ASSET_PACK), BUF_SIZE)
            ).use { zis ->
                val buf = ByteArray(BUF_SIZE)
                while (true) {
                    val e = zis.nextEntry ?: break
                    if (e.isDirectory) { zis.closeEntry(); continue }
                    val name = e.name.replace('\\', '/')
                    // 包身份文件一律不铺：manifest 由 ensureManifest 单独处理，
                    // folder_md5 最后统一重算，绝不照抄材质包自带的那份。
                    if (name == "manifest.json" || name == "pack_manifest.json" ||
                        name == "folder_md5.json"
                    ) { zis.closeEntry(); continue }
                    val dst = File(dir, name)
                    // 防目录穿越：落点必须在 dir 之内
                    if (!dst.canonicalPath.startsWith(root)) { zis.closeEntry(); continue }
                    writeAtomicStream(dst) { out ->
                        while (true) {
                            val r = zis.read(buf)
                            if (r < 0) break
                            out.write(buf, 0, r)
                        }
                    }
                    n++
                    zis.closeEntry()
                }
            }
        }
        return n
    }

    /**
     * 把整个包目录的 folder_md5.json 现场重算。
     *
     * 为什么必须全量重算而不是"改一条补一条"：
     *   游戏按 folder_md5.json 校验资源完整性，表里缺条目 = 文件被当成多余，
     *   表里有条目但文件不在 = 包被判损坏。两种都会让整个包被忽略。
     *   注入完之后目录里的文件集合已经和原来不同（新增了 attachables/、textures/items/
     *   等等），只追加几条的话表就不自洽了。
     *
     * 规则：
     *   - 键 = 相对目标目录的路径，分隔符跟随原表（原表用 \\ 就继续用 \\）
     *   - 值 = 文件内容的 MD5（小写十六进制）
     *   - 跳过 folder_md5.json 和 manifest.json / pack_manifest.json 自身
     *   - 跳过所有 .ti_ 开头的中间文件（.ti_tmp / .ti_seed 等），它们绝不该进表
     *   - 目录不参与
     *   - 输出顺序按路径字典序，方便 diff
     *
     * @param failed 收集读不了的文件；非空说明表会缺条目，调用方必须报出来
     */
    private fun rebuildMd5Map(
        dir: File,
        sep: Char,
        failed: MutableList<String>? = null
    ): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        val skip = setOf("folder_md5.json", "manifest.json", "pack_manifest.json")
        val digest = MessageDigest.getInstance("MD5")
        val buf = ByteArray(BUF_SIZE)

        // 先收集 (相对路径, File)，排序时不再重复算 absolutePath
        val entries = ArrayList<Pair<String, File>>()
        dir.walkTopDown().forEach { f ->
            if (!f.isFile) return@forEach
            if (f.name in skip) return@forEach
            // 中间文件一律不进表：.ti_tmp 是 writeAtomic 的临时名，
            // .ti_seed.mcpack 是铺底时的临时包，进了表游戏就判包损坏
            if (f.name.startsWith(".ti_")) return@forEach
            entries += rel(f, dir) to f
        }
        entries.sortBy { it.first }

        for ((path, f) in entries) {
            val key = if (sep == '\\') path.replace('/', '\\') else path
            digest.reset()
            val ok = runCatching {
                FileInputStream(f).use { ins ->
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        digest.update(buf, 0, n)
                    }
                }
            }.isSuccess
            if (!ok) {
                // 读不了就记下来。静默跳过会让表少一条，游戏校验失败却毫无提示。
                failed?.add(path)
                continue
            }
            map[key] = hex(digest.digest())
        }
        return map
    }

    /** 相对路径，统一用 / 分隔（不依赖 File.relativeTo，避免 canonical 差异）。 */
    private fun rel(f: File, root: File): String {
        val base = root.absolutePath.trimEnd('/')
        val p = f.absolutePath
        val out = if (p.startsWith("$base/")) p.substring(base.length + 1) else f.name
        return out.replace(File.separatorChar, '/')
    }

    /** 3.10+ → true；3.9 及以下 → false；版本号不可用 → null。 */
    private fun versionPrefers310(): Boolean? {
        val m = Regex("(\\d+)\\.(\\d+)").find(GamePaths.version) ?: return null
        val major = m.groupValues[1].toIntOrNull() ?: return null
        val minor = m.groupValues[2].toIntOrNull() ?: return null
        return major > 3 || (major == 3 && minor >= 10)
    }

    private fun find310(dir: File): Target? {
        if (!dir.isDirectory) return null
        // 先给 PREFERRED_310 一次快速通道：它存在就基本能用，不必读 manifest 打分
        val preferred = File(dir, PREFERRED_310)
        if (preferred.isDirectory && score(preferred) > 0) return Target(preferred, "3.10")

        // 其余候选一次性打分并缓存到局部 map，避免 maxByOrNull 的比较器
        // 对同一个目录反复调用 score()（每次都重读 manifest.json）。
        val scored = ArrayList<Pair<File, Int>>()
        for (f in dir.listFiles() ?: return null) {
            if (!f.isDirectory) continue
            val s = score(f)
            if (s > 0) scored += f to s
        }
        val best = scored.maxByOrNull { it.second } ?: return null
        return Target(best.first, "3.10")
    }

    private fun find39(dir: File): Target? {
        if (!dir.isDirectory) return null
        val scored = ArrayList<Pair<File, Int>>()
        for (f in dir.listFiles() ?: return null) {
            if (!f.isDirectory || !f.name.contains("FirstPatch", true)) continue
            val s = score(f)
            if (s > 0) scored += f to s
        }
        val best = scored.maxByOrNull { it.second } ?: return null
        return Target(best.first, "3.9")
    }

    private fun score(d: File): Int {
        var s = 0
        if (File(d, "folder_md5.json").isFile) s += 4
        if (File(d, "textures").isDirectory) s += 2
        val mf = File(d, "manifest.json").takeIf { it.isFile }
            ?: File(d, "pack_manifest.json").takeIf { it.isFile }
        if (mf != null) {
            s += 1
            runCatching {
                val name = JSONObject(mf.readText())
                    .optJSONObject("header")?.optString("name").orEmpty()
                if (name.contains("vanilla", true)) s += 8
                if (name.contains("FirstPatch", true)) s += 8
            }
        }
        return s
    }

    // ------------------------------------------------------------------ 注入

    fun inject(context: Context, sourceDir: File, packs: List<File>): Result {
        if (packs.isEmpty()) {
            return Result(false, "源目录无材质包：${sourceDir.absolutePath}", emptyList())
        }
        GamePaths.init(context)
        // 目标目录可能压根不存在（全新安装 / 清过数据 / 刚更新还没进游戏）。
        // findOrCreateTarget 会在这种情况下按版本造一个槽位，后面 ensureManifest
        // 顺手把官方模板补上，注入才能落到实处。
        val target = findOrCreateTarget()
            ?: return Result(false, "资源包目录不存在且无法创建：${GamePaths.filesDir.absolutePath}", emptyList())

        val t0 = System.currentTimeMillis()
        val lines = ArrayList<String>()

        // 目录补齐：目标槽位 + 备份目录。mkdirs 失败会让后面所有写入都白费，先拦下。
        if (!target.dir.isDirectory && !target.dir.mkdirs()) {
            return Result(false, "无法创建资源包目录：${target.dir.absolutePath}", emptyList())
        }

        // 空目录 = 游戏读它会报错（有 manifest 没内容，比没有包更糟）。
        // 先用内置包铺一份最小可用内容，再补 manifest、再算 md5，三件齐了才算合法包。
        val seeded = if (!File(target.dir, "textures").isDirectory) {
            seedFromAssets(context, target.dir)
        } else 0
        if (seeded > 0) lines += "OK 已用内置资源包铺底（$seeded 个文件）"

        val manifestCreated = ensureManifest(target.dir, context)
        if (manifestCreated) lines += "OK 已补写官方 manifest.json（${target.dir.name}）"

        com.kael.texinject.TexInjectHookInit.logExternal(
            "[TexInject/Pack] inject start: ${target.kind} ${target.dir.name}, packs=${packs.size}" +
                ", seed=$seeded" +
                if (manifestCreated) ", manifest=created" else ""
        )
        // 逐个材质包记名字 + md5：出问题时要能对上是哪个包、什么内容
        com.kael.texinject.log.TxLog.section("材质注入")
        for (pk in packs) {
            val m = runCatching { md5(pk) }.getOrDefault("(算不出)")
            val sz = runCatching { pk.length() }.getOrDefault(0L)
            com.kael.texinject.log.TxLog.material(pk.name, m, "注入 (${sz} 字节)")
        }
        com.kael.texinject.log.TxLog.i("Material",
            "目标包 ${target.kind} ${target.dir.name} @ ${target.dir.absolutePath}")
        val md5File = File(target.dir, "folder_md5.json")
        // 目标目录可能是刚建的：folder_md5.json 压根不存在。
        // 这种情况必须重算（下面 needRebuild 靠这个标记），否则游戏找不到校验表。
        val md5FileMissing = !md5File.isFile
        val map = readMd5Map(md5File)
        val sep = if (map.keys.firstOrNull()?.contains('\\') == true) '\\' else '/'

        val bk = backupDir(target.dir.name)
        bk.mkdirs()
        // 快照只做一次，之后永不写入。所以这里的写入一律走 tmp + rename，
        // 硬链接进备份的原 inode 不会被就地覆盖。
        snapshotOnce(md5File, File(bk, "folder_md5.json"))
        val idx = loadIndex(bk)

        var written = 0
        var skipped = 0
        var backedUp = 0

        for (zip in packs) {
            try {
                var n = 0
                var sk = 0
                // ZipFile 走中央目录：entry.size 才是准的（ZipInputStream 常给 -1，
                // 会让"内容没变就跳过"整个失效，每次都重写全包）。
                ZipFile(zip).use { zf ->
                    val entries = zf.entries().asSequence().filter { !it.isDirectory }.toList()
                    val prefix = commonPrefix(entries.map { it.name })
                    for (e in entries) {
                        // normalize 已拒绝绝对路径和 "..", 这里不再每个 entry 调 canonicalPath（很贵的 syscall）
                        val rel = normalize(e.name, prefix) ?: continue
                        val dst = File(target.dir, rel)
                        val key = if (sep == '\\') rel.replace('/', '\\') else rel
                        if (e.size in 0L..MAX_IN_MEMORY) {
                            // 增量：先算包里这份内容的 md5，跟 folder_md5.json 里现存的比对。
                            // 一样就完全跳过 —— 不备份、不写盘、不改 md5（重复注入几乎没有写 I/O）。
                            val data = zf.getInputStream(e).use { it.readBytes() }
                            val newMd5 = md5(data)
                            if (dst.isFile && dst.length() == data.size.toLong() && map[key] == newMd5) {
                                sk++
                            } else {
                                if (recordOriginal(bk, idx, dst, rel)) backedUp++
                                writeAtomic(dst, data)
                                map[key] = newMd5
                                n++
                            }
                        } else {
                            // 超大文件走流式，不整块进内存。
                            // 这里**不算 md5** —— 结尾的 rebuildMd5Map 会全量重扫，
                            // 算了也是白算，白烧一遍 CPU。
                            if (recordOriginal(bk, idx, dst, rel)) backedUp++
                            zf.getInputStream(e).use { ins ->
                                writeAtomicStream(dst) { out -> ins.copyTo(out, BUF_SIZE) }
                            }
                            n++
                        }
                    }
                }
                written += n
                skipped += sk
                lines += if (sk > 0) "OK ${zip.name}：写入 $n，跳过 $sk（内容未变）"
                else "OK ${zip.name}：$n 个文件"
                com.kael.texinject.TexInjectHookInit.logExternal(
                    "[TexInject/Pack] ${zip.name}: write=$n skip=$sk elapsed=${System.currentTimeMillis() - t0}ms"
                )
            } catch (t: Throwable) {
                lines += "ERR ${zip.name}：${t.message}"
            }
        }

        // folder_md5.json 全量重算。
        //
        // 不能只把注入的几条塞回去：注入会让目录里的文件集合发生变化
        // （新增 attachables/、textures/items/ 等等），游戏拿这张表校验整个包，
        // 表与磁盘只要对不上，包就被判损坏直接忽略。
        // 所以每写一次就把整棵树重新 md5 一遍 —— 858 个文件大约几十毫秒，可以接受。
        //
        // 只在真的动过盘（written>0 / 补过 manifest / 铺过底）时才重算；
        // 全是跳过说明什么都没变，那时连读都不用读。
        val needRebuild = written > 0 || backedUp > 0 || manifestCreated || md5FileMissing || seeded > 0
        if (needRebuild) {
            val failedRead = ArrayList<String>()
            val rebuilt = rebuildMd5Map(target.dir, sep, failedRead)
            writeMd5Map(md5File, rebuilt)
            if (failedRead.isEmpty()) {
                lines += "OK folder_md5.json 已重算：${rebuilt.size} 条"
            } else {
                // 有文件读不了 = 表里少了条目 = 游戏校验会失败。必须让用户看见。
                lines += "ERR folder_md5.json 已重算 ${rebuilt.size} 条，" +
                    "但 ${failedRead.size} 个文件读不了（将导致包校验失败）"
                failedRead.take(5).forEach { lines += "  跳过 $it" }
                if (failedRead.size > 5) lines += "  …… 共 ${failedRead.size} 个"
            }
            com.kael.texinject.TexInjectHookInit.logExternal(
                "[TexInject/Pack] folder_md5 rebuilt: ${rebuilt.size} entries" +
                    if (failedRead.isEmpty()) "" else ", FAILED=${failedRead.size}"
            )
        }
        if (written > 0 || backedUp > 0 || manifestCreated) saveIndex(bk, idx)
        com.kael.texinject.TexInjectHookInit.logExternal(
            "[TexInject/Pack] inject done: write=$written skip=$skipped backup=$backedUp " +
                "elapsed=${System.currentTimeMillis() - t0}ms"
        )
        com.kael.texinject.log.TxLog.i("Material",
            "注入结束：写入 $written 个、跳过 $skipped 个、备份 $backedUp 个，" +
                "耗时 ${System.currentTimeMillis() - t0}ms")

        val ms = System.currentTimeMillis() - t0
        // 只要真的落了盘就算成功：只补 manifest / 只重算 md5 也是有效动作
        val ok = written > 0 || skipped > 0 || manifestCreated || needRebuild
        val summary = when {
            !ok -> "注入失败：没有写入任何文件"
            written == 0 && manifestCreated -> "已建好包目录并补写 manifest.json，材质包内容与现存一致"
            written == 0 -> "内容已是最新（跳过 $skipped 个文件），已重算 folder_md5.json"
            else -> "注入完成（${packs.size} 个包 / 写 $written 跳过 $skipped / 备份 $backedUp），" +
                "耗时 ${String.format("%.1f", ms / 1000.0)}s，请重启游戏"
        }
        lines += "目标：${target.kind} ${target.dir.absolutePath}"
        lines += "游戏版本：${GamePaths.version.ifEmpty { "未知" }}（${GamePaths.pkg}）"
        return Result(ok, summary, lines)
    }

    // ------------------------------------------------------------------ 镜像目录（方式二）

    /**
     * 把材质包解开写进我们自己的镜像目录（= 目录映射的物理目录）。
     *
     * 与 [inject] 的区别：不备份、不写 folder_md5.json、不碰官方包、不记索引。
     * 这里是我们的目录，删了也不心疼，所以没有"还原"这回事 —— 清空即还原。
     * 包根的 manifest / folder_md5.json 一律跳过：镜像里的 manifest 一旦被游戏读到，
     * 包身份（uuid/名字）就变了。
     */
    fun injectToMirror(sourceDir: File, packs: List<File>, mirror: File): Result {
        if (packs.isEmpty()) {
            return Result(false, "源目录无材质包：${sourceDir.absolutePath}", emptyList())
        }
        mirror.mkdirs()
        val t0 = System.currentTimeMillis()
        val lines = ArrayList<String>()
        var written = 0
        var skipped = 0

        for (zip in packs) {
            try {
                var n = 0
                var sk = 0
                ZipFile(zip).use { zf ->
                    val entries = zf.entries().asSequence().filter { !it.isDirectory }.toList()
                    val prefix = commonPrefix(entries.map { it.name })
                    for (e in entries) {
                        val rel = normalize(e.name, prefix) ?: continue
                        if (rel == "manifest.json" || rel == "pack_manifest.json" ||
                            rel == "folder_md5.json"
                        ) continue
                        val dst = File(mirror, rel)
                        // 大小相同就跳过：镜像不做 md5，够用且几乎零 I/O
                        if (dst.isFile && dst.length() == e.size) {
                            sk++
                            continue
                        }
                        if (e.size in 0L..MAX_IN_MEMORY) {
                            writeAtomic(dst, zf.getInputStream(e).use { it.readBytes() })
                        } else {
                            zf.getInputStream(e).use { ins ->
                                writeAtomicStream(dst) { out -> ins.copyTo(out) }
                            }
                        }
                        n++
                    }
                }
                written += n
                skipped += sk
                lines += if (sk > 0) "OK ${zip.name}：写入 $n，跳过 $sk（大小未变）"
                else "OK ${zip.name}：$n 个文件"
            } catch (t: Throwable) {
                lines += "ERR ${zip.name}：${t.message}"
            }
        }

        val ms = System.currentTimeMillis() - t0
        val ok = written > 0 || skipped > 0
        val summary = when {
            !ok -> "注入失败：包里没有可用文件"
            written == 0 -> "内容已是最新（跳过 $skipped 个文件），无需写入"
            else -> "已写入映射目录（${packs.size} 个包 / 写 $written 跳过 $skipped），" +
                "耗时 ${String.format("%.1f", ms / 1000.0)}s，请重启游戏"
        }
        lines += "目标：镜像目录 ${mirror.absolutePath}（官方包未改动）"
        lines += "游戏版本：${GamePaths.version.ifEmpty { "未知" }}（${GamePaths.pkg}）"
        com.kael.texinject.TexInjectHookInit.logExternal(
            "[TexInject/Pack] mirror inject: write=$written skip=$skipped " +
                "elapsed=${System.currentTimeMillis() - t0}ms"
        )
        return Result(ok, summary, lines)
    }

    // ------------------------------------------------------------------ 还原

    fun restore(context: Context): Result {
        GamePaths.init(context)
        val target = findTarget()
            ?: return Result(false, "未找到资源包目录", emptyList())
        val bk = backupDir(target.dir.name)
        val idx = loadIndex(bk)
        if (idx.backed.isEmpty() && idx.added.isEmpty()) {
            return Result(false, "没有注入备份，无需还原", emptyList())
        }
        val t0 = System.currentTimeMillis()

        // 1. 先删掉注入时新增的文件（这些备份里没有，必须按索引删）
        var removed = 0
        for (rel in idx.added) {
            val f = File(target.dir, rel)
            if (f.isFile && f.delete()) removed++
            cleanEmptyParents(f.parentFile, target.dir)
        }
        // 2. 备份目录整棵树一次性覆盖回去（比逐条查索引快，也不依赖索引完整性）
        val restored = copyTree(bk, target.dir, setOf(IDX, IDX_JOURNAL, "folder_md5.json"))
        // 3. folder_md5.json 整份还原（原文件）
        val md5Bk = File(bk, "folder_md5.json")
        if (md5Bk.isFile) {
            copyBack(md5Bk, File(target.dir, "folder_md5.json"))
        }
        // 第三步是 folder_md5.json 整份还原，见上。

        idx.backed.clear()
        idx.added.clear()
        saveIndex(bk, idx)

        val ms = System.currentTimeMillis() - t0
        return Result(true, "已还原官方材质（恢复 $restored 个、删 $removed 个），" +
            "耗时 ${String.format("%.1f", ms / 1000.0)}s，请重启游戏",
            listOf(
                "OK 还原 $restored 个文件，删除新增 $removed 个",
                "目标：${target.kind} ${target.dir.absolutePath}",
                "游戏版本：${GamePaths.version.ifEmpty { "未知" }}（${GamePaths.pkg}）"
            ))
    }

    /** 把备份目录整棵树覆盖回目标目录（跳过索引文件本身）。 */
    private fun copyTree(src: File, dst: File, skipNames: Set<String>): Int {
        val children = src.listFiles() ?: return 0
        var n = 0
        for (c in children) {
            if (c.name in skipNames) continue
            val d = File(dst, c.name)
            if (c.isDirectory) {
                d.mkdirs()
                n += copyTree(c, d, skipNames)
            } else {
                if (copyBack(c, d)) n++
            }
        }
        return n
    }

    // ------------------------------------------------------------------ 状态

    fun targetHasContent(): Boolean {
        val t = findTarget() ?: return false
        return File(t.dir, "textures").isDirectory
    }

    fun backupExists(): Boolean {
        val t = findTarget() ?: return false
        val idx = loadIndex(backupDir(t.dir.name))
        return idx.backed.isNotEmpty() || idx.added.isNotEmpty()
    }

    // ------------------------------------------------------------------ 备份索引

    private class Index {
        val backed = LinkedHashSet<String>()
        val added = LinkedHashSet<String>()
    }

    private fun backupDir(packName: String) =
        File(GamePaths.filesDir, "$BACKUP_ROOT/$packName")

    private fun loadIndex(bk: File): Index {
        val idx = Index()
        val f = File(bk, IDX)
        if (f.isFile) runCatching {
            val j = JSONObject(f.readText())
            j.optJSONArray("backed")?.let { a -> for (i in 0 until a.length()) idx.backed.add(a.getString(i)) }
            j.optJSONArray("added")?.let { a -> for (i in 0 until a.length()) idx.added.add(a.getString(i)) }
        }
        // journal 补齐 json 之后追加、还没落盘的部分
        runCatching {
            val jl = File(bk, IDX_JOURNAL)
            if (jl.isFile) jl.forEachLine { line ->
                val t = line.indexOf('\t')
                if (t > 0) {
                    val rel = line.substring(t + 1)
                    when (line.substring(0, t)) {
                        "a" -> idx.added.add(rel)
                        "b" -> idx.backed.add(rel)
                    }
                }
            }
        }
        return idx
    }

    private fun saveIndex(bk: File, idx: Index) {
        runCatching {
            val j = JSONObject()
            j.put("backed", JSONArray(idx.backed.toList()))
            j.put("added", JSONArray(idx.added.toList()))
            writeAtomic(File(bk, IDX), j.toString().toByteArray(Charsets.UTF_8))
            File(bk, IDX_JOURNAL).delete()
        }
    }

    /**
     * 原件快照，只做一次，之后永不写入。
     *
     * 同分区优先硬链接：零拷贝、零额外占用。备份和目标共用同一个 inode，
     * 所以后面所有覆盖必须走 writeAtomic（tmp + rename），原 inode 才不会被就地改写。
     * 跨分区（SD 卡 FUSE）硬链接会失败，自动退回复制。
     *
     * @return 本次是否新建了快照（false = 之前已有，没动）
     */
    private fun snapshotOnce(src: File, dst: File): Boolean {
        if (dst.exists()) return false
        dst.parentFile?.mkdirs()
        if (runCatching { Os.link(src.path, dst.path) }.isSuccess) return true
        return runCatching {
            src.copyTo(dst, overwrite = false)
            true
        }.getOrDefault(false)
    }

    /** 同一个 inode（说明目标就是硬链接出来的备份本体）。 */
    private fun sameInode(a: File, b: File): Boolean = runCatching {
        val sa = Os.stat(a.path)
        val sb = Os.stat(b.path)
        sa.st_ino == sb.st_ino && sa.st_dev == sb.st_dev
    }.getOrDefault(false)

    /** 记录改写前的原始状态：首次遇到就快照，并把动作追加进 journal（中途崩溃也不丢索引）。 */
    private fun recordOriginal(bk: File, idx: Index, dst: File, rel: String): Boolean {
        if (!dst.exists()) {
            if (idx.added.add(rel)) journalAppend(bk, "a", rel)
            return false
        }
        val fresh = snapshotOnce(dst, File(bk, rel))
        if (idx.backed.add(rel)) journalAppend(bk, "b", rel)
        return fresh
    }

    private fun journalAppend(bk: File, kind: String, rel: String) {
        runCatching {
            FileOutputStream(File(bk, IDX_JOURNAL), true).use { out ->
                out.write("$kind\t$rel\n".toByteArray(Charsets.UTF_8))
            }
        }
    }

    /** 写临时文件再 rename：目标原 inode 保持不动，硬链接出来的备份才是"最初的样子"。 */
    private fun writeAtomic(dst: File, data: ByteArray) {
        writeAtomicStream(dst) { it.write(data) }
    }

    private inline fun writeAtomicStream(dst: File, body: (java.io.OutputStream) -> Unit) {
        dst.parentFile?.mkdirs()
        val tmp = File(dst.parentFile, dst.name + ".ti_tmp")
        FileOutputStream(tmp, false).use { raw ->
            java.io.BufferedOutputStream(raw, 1 shl 16).use { out -> body(out) }
        }
        if (!runCatching { Os.rename(tmp.path, dst.path) }.isSuccess) {
            runCatching { tmp.copyTo(dst, overwrite = true) }
            tmp.delete()
        }
    }

    /** 备份 → 目标。同 inode 直接跳过（否则 TRUNCATE 会把备份本身清空）。 */
    private fun copyBack(src: File, dst: File): Boolean {
        if (sameInode(src, dst)) return true
        return runCatching {
            dst.parentFile?.mkdirs()
            FileChannel.open(src.toPath(), StandardOpenOption.READ).use { i ->
                FileChannel.open(
                    dst.toPath(),
                    StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING
                ).use { o ->
                    val n = i.size()
                    var pos = 0L
                    while (pos < n) {
                        val w = i.transferTo(pos, n - pos, o)
                        if (w <= 0L) break
                        pos += w
                    }
                }
            }
            true
        }.getOrDefault(false)
    }

    // ------------------------------------------------------------------ zip

    /**
     * 若整包都套了一层目录（如 MyPack/textures/...），返回 "MyPack/"。
     *
     * 关键：剥之前必须确认剥完还落在资源根上，否则 `textures/` 这种单根包
     * 会被当成"套了一层"而把 textures 本身剥掉，文件就写到包根去了。
     */
    private fun commonPrefix(names: List<String>): String {
        val valid = names.filterNot { it.startsWith("__MACOSX/") || it.startsWith(".") }
        if (valid.isEmpty()) return ""
        if (valid.any { it == "manifest.json" || it == "pack_manifest.json" }) return ""
        val firsts = valid.map { it.substringBefore('/') }.distinct()
        if (firsts.size != 1 || valid.any { !it.contains('/') }) return ""
        val p = firsts[0]
        if (p.lowercase() in RES_ROOTS) return ""
        val stripped = valid.map { it.substringAfter('/') }
        if (stripped.none { it.substringBefore('/').lowercase() in RES_ROOTS }) return ""
        return "$p/"
    }

    private fun normalize(name: String, prefix: String): String? {
        var n = name.replace('\\', '/')
        if (prefix.isNotEmpty() && n.startsWith(prefix)) n = n.substring(prefix.length)
        n = n.trimStart('/')
        if (n.isEmpty()) return null
        if (n.startsWith("__MACOSX/") || n.startsWith(".")) return null
        if (n.split('/').any { it.isEmpty() || it == ".." || it == "." }) return null
        // 不覆盖包的身份证
        if (n == "manifest.json" || n == "pack_manifest.json" || n == "folder_md5.json") return null
        return n
    }

    // ------------------------------------------------------------------ md5 / json

    private fun md5(f: File): String {
        val d = MessageDigest.getInstance("MD5")
        FileInputStream(f).use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                d.update(buf, 0, n)
            }
        }
        return hex(d.digest())
    }

    private fun md5(data: ByteArray): String =
        hex(MessageDigest.getInstance("MD5").digest(data))

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append("%02x".format(b))
        return sb.toString()
    }

    /** folder_md5.json 是 {"路径": "md5", ...}，路径可能是 / 或 \ 分隔，按原样保留。 */
    private fun readMd5Map(f: File): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        if (!f.isFile) return map
        val text = f.readText()
        val re = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"\\s*:\\s*\"([0-9a-fA-F]{32})\"")
        for (m in re.findAll(text)) map[unescape(m.groupValues[1])] = m.groupValues[2]
        return map
    }

    private fun writeMd5Map(f: File, map: Map<String, String>) {
        val sb = StringBuilder(map.size * 72)
        sb.append('{')
        var first = true
        for ((k, v) in map) {
            if (!first) sb.append(", ")
            first = false
            sb.append('"').append(escape(k)).append("\": \"").append(v).append('"')
        }
        sb.append('}')
        writeAtomic(f, sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun escape(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (c in s) when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            else -> sb.append(c)
        }
        return sb.toString()
    }

    private fun unescape(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    '\\' -> { sb.append('\\'); i += 2 }
                    '"' -> { sb.append('"'); i += 2 }
                    '/' -> { sb.append('/'); i += 2 }
                    else -> { sb.append(c); i++ }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private fun cleanEmptyParents(dir: File?, stop: File) {
        var d = dir
        while (d != null && d != stop && d.isDirectory &&
            d.listFiles()?.isEmpty() == true) {
            d.delete()
            d = d.parentFile
        }
    }
}