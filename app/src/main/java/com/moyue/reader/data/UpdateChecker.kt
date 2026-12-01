package com.moyue.reader.data

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** 检查更新：以 GitHub Releases 为更新源（wacaoniu/MoYue），手动触发，不做任何静默联网 */
object UpdateChecker {

    private const val API = "https://api.github.com/repos/wacaoniu/MoYue/releases/latest"
    private const val LATEST_REDIRECT = "https://github.com/wacaoniu/MoYue/releases/latest"
    private const val UA = "MoYue-Android"
    private val TAG_IN_LOCATION = Regex("""/releases/tag/([^/?#]+)""")

    // 国内直连 GitHub 存放资产的 CDN 常被限速到几 KB/s（能连上、下不动）：
    // 直连探测太慢就依次换这些加速镜像（前缀 + 原始下载地址）。镜像是第三方，安装前会校验 APK 签名
    // 必须与手机上已装的一致（见 UpdateDialog.installBlocker），镜像无法冒名安装；有 sha256 时还会先比对摘要。
    private val MIRRORS = listOf("https://ghfast.top/", "https://gh-proxy.com/")

    // 每个源先探测这么久，期间下到的字节数不到 PROBE_MIN_BYTES 就视为太慢，换下一个源
    private const val PROBE_MS = 8_000L
    private const val PROBE_MIN_BYTES = 600_000L
    private const val MAX_RESUMES = 3

    data class ReleaseInfo(
        val tag: String,        // 如 "v2.5"
        val version: String,    // 如 "2.5"
        val notes: String,      // 更新说明（release body）
        val apkUrl: String,     // APK 下载地址（browser_download_url）
        val apkSize: Long,      // APK 字节数（无 Content-Length 时为 -1）
        val apkSha256: String?, // GitHub API 给出的安装包 sha256（asset.digest），没有则 null
    )

    /** 拉取最新 Release；失败抛异常（中文提示），无 APK 资产返回 null。
     *  API 不可用时（匿名配额 60 次/小时/IP 很容易用光返回 403，或移动网络下连接被重置）
     *  改走不占配额的发布页跳转。 */
    fun check(): ReleaseInfo? {
        val apiError: Exception = try {
            return checkInternal()
        } catch (e: IOException) {
            try {
                return checkInternal()
            } catch (e2: Exception) {
                e2
            }
        } catch (e: Exception) {
            e
        }
        try {
            return checkViaRedirect()
        } catch (_: IOException) {
            // 两条路都不通，按 API 的错误提示
        }
        throw RuntimeException(friendlyError(apiError))
    }

    /** 网络类异常翻成用户能看懂的中文（直连 GitHub 在部分移动网络下会被中断） */
    private fun friendlyError(e: Throwable): String {
        val msg = e.message ?: ""
        val network = e is IOException ||
            msg.contains("stream", true) || msg.contains("timeout", true) ||
            msg.contains("resolve", true) || msg.contains("connection", true)
        return if (network) "网络连接失败：GitHub 在部分移动网络下无法直连，请切换 Wi-Fi 后重试"
        else "检查更新失败：${e.message ?: "未知错误"}"
    }

    private fun checkInternal(): ReleaseInfo? {
        val conn = URL(API).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            if (conn.responseCode != 200) {
                throw RuntimeException("GitHub 返回 ${conn.responseCode}${if (conn.responseCode == 403) "（接口限流，请稍后再试）" else ""}")
            }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val tag = json.optString("tag_name").trim()
            if (tag.isEmpty()) return null
            val asset = json.optJSONArray("assets")?.let { arr ->
                (0 until arr.length()).asSequence()
                    .map { arr.optJSONObject(it) }
                    .firstOrNull { it?.optString("name")?.endsWith(".apk", true) == true }
            }
            ReleaseInfo(
                tag = tag,
                version = tag.removePrefix("v").trim(),
                notes = json.optString("body").trim(),
                apkUrl = asset?.optString("browser_download_url")?.takeIf { it.isNotEmpty() } ?: return null,
                apkSize = asset.optLong("size", -1L),
                apkSha256 = asset.optString("digest").takeIf { it.startsWith("sha256:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim()?.lowercase(),
            )
        } finally {
            conn.disconnect()
        }
    }

    /** 版本号比较：latest 每段数字都大于等于 current 且至少一段更大才算更新（"2.5" > "2.4"，"2.4" 不 > "2.4"） */
    fun isNewer(latest: String, current: String): Boolean {
        val a = latest.split('.').map { it.toIntOrNull() ?: 0 }
        val b = current.split('.').map { it.toIntOrNull() ?: 0 }
        val n = maxOf(a.size, b.size)
        var strictlyGreater = false
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) {
                if (x < y) return false
                strictlyGreater = true
            }
        }
        return strictlyGreater
    }

    /** 备用检查：github.com/<repo>/releases/latest 会 302 到最新 release 的 tag 页，不限流。
     *  拿不到更新说明/大小/sha256；安装包地址按发版约定拼接（资产固定命名为 MoYue-Android-<tag>.apk）。 */
    private fun checkViaRedirect(): ReleaseInfo? {
        val conn = URL(LATEST_REDIRECT).openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", UA)
            val code = conn.responseCode
            val location = conn.getHeaderField("Location") ?: ""
            val tag = TAG_IN_LOCATION.find(location)?.groupValues?.get(1)?.trim()
                ?: throw IOException("HTTP $code")
            val version = tag.removePrefix("v").trim()
            if (version.isEmpty()) return null
            return ReleaseInfo(
                tag = tag,
                version = version,
                notes = "",
                apkUrl = "https://github.com/wacaoniu/MoYue/releases/download/$tag/MoYue-Android-$tag.apk",
                apkSize = -1L,
                apkSha256 = null,
            )
        } finally {
            conn.disconnect()
        }
    }

    /** 文件是否就是这次发布的完整安装包：有 sha256 按摘要比对，否则按大小比对；两者都没有（备用检查）时
     *  只要求非空，完整性交给安装前的 APK 解析与签名校验 */
    fun isIntact(file: File, info: ReleaseInfo): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        val sha = info.apkSha256
        if (sha != null) return sha256(file) == sha
        val size = expectedSize(info)
        return size <= 0 || file.length() == size
    }

    /** 下载到 dest；onProgress(已下载字节, 总字节, 是否经加速镜像) 回调进度（总字节未知时为 -1）。
     *  每个源先探测 PROBE_MS，太慢就换下一个（换源不断点，接着已下的续传）；全都不快则用探测期间
     *  下得最多的那个源慢慢下完。中途断线自动续传；下完按 sha256 / 大小校验，不符则删除换下一个源。 */
    fun download(
        info: ReleaseInfo,
        dest: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (read: Long, total: Long, viaMirror: Boolean) -> Unit = { _, _, _ -> },
    ) {
        val sources = buildList {
            add(info.apkUrl)
            MIRRORS.forEach { add(it + info.apkUrl) }
        }
        dest.parentFile?.mkdirs()
        // 上次没下完的半截文件接着下（已下的前缀可信，最终还有 sha256 兜底）
        var offset = if (expectedSize(info) > 0 && dest.isFile && dest.length() < expectedSize(info)) dest.length() else 0L
        if (offset == 0L) dest.delete()

        var bestSource = sources.first()
        var bestBytes = -1L

        fun verifyOrThrow() {
            if (!isIntact(dest, info)) {
                dest.delete()
                throw IOException("安装包校验失败（下载不完整），请重试")
            }
        }

        // 第一轮：逐个源探测，够快就一口气下完
        for (src in sources) {
            val start = offset
            try {
                val r = fetch(src, src != info.apkUrl, dest, offset, expectedSize(info), probe = true, isCancelled, onProgress)
                offset = r.pos
                if (r.eof) {
                    verifyOrThrow()
                    return
                }
            } catch (e: CancelledException) {
                throw e
            } catch (e: IOException) {
                offset = if (dest.isFile) dest.length() else 0L // 出错前落盘的字节留着重用
            }
            if (offset - start > bestBytes) {
                bestBytes = offset - start
                bestSource = src
            }
        }
        // 第二轮：都不够快，用探测期间下得最多的源慢慢下完（不再限速，只做续传）
        try {
            val r = fetch(bestSource, bestSource != info.apkUrl, dest, offset, expectedSize(info), probe = false, isCancelled, onProgress)
            if (!r.eof) throw IOException("连接中断")
            verifyOrThrow()
        } catch (e: CancelledException) {
            throw e
        } catch (e: IOException) {
            throw IOException("下载失败（GitHub 直连与加速镜像都没能下完）：${e.message ?: "网络异常"}", e)
        }
    }

    private fun expectedSize(info: ReleaseInfo): Long = info.apkSize.takeIf { it > 0 } ?: -1L

    private class CancelledException : IOException("已取消")

    private class FetchResult(val pos: Long, val eof: Boolean)

    /** 从 offset 起下载（带 Range 续传），返回结束后文件已有的字节数及是否读到流尾。
     *  probe=true 时探测期太慢或出错直接抛出换源；probe=false 时断线最多续传 MAX_RESUMES 次。 */
    private fun fetch(
        url: String,
        viaMirror: Boolean,
        dest: File,
        startPos: Long,
        knownTotal: Long,
        probe: Boolean,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long, Boolean) -> Unit,
    ): FetchResult {
        var pos = startPos
        var total = knownTotal
        var probing = probe
        var resumes = 0
        while (true) {
            if (isCancelled()) throw CancelledException()
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 10_000
                conn.readTimeout = if (probing) (PROBE_MS + 5_000).toInt() else 30_000
                conn.setRequestProperty("User-Agent", UA)
                if (pos > 0) conn.setRequestProperty("Range", "bytes=$pos-")
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    throw IOException("HTTP $code")
                }
                val append = code == HttpURLConnection.HTTP_PARTIAL && pos > 0
                if (!append) pos = 0 // 服务器没理 Range，从头下
                if (code == HttpURLConnection.HTTP_PARTIAL) {
                    conn.getHeaderField("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull()
                        ?.takeIf { it > 0 }?.let { total = it }
                } else if (conn.contentLengthLong >= 0) {
                    total = if (append) pos + conn.contentLengthLong else conn.contentLengthLong
                }
                var eof = false
                FileOutputStream(dest, append).use { out ->
                    conn.inputStream.use { input ->
                        val buf = ByteArray(64 * 1024)
                        var probeStart = -1L
                        while (true) {
                            if (isCancelled()) throw CancelledException()
                            val n = input.read(buf)
                            if (n < 0) {
                                eof = true
                                break
                            }
                            out.write(buf, 0, n)
                            pos += n
                            onProgress(pos, total, viaMirror)
                            if (probing) {
                                if (probeStart < 0) probeStart = System.currentTimeMillis()
                                if (System.currentTimeMillis() - probeStart >= PROBE_MS) {
                                    if (pos - startPos < PROBE_MIN_BYTES) throw IOException("速度过慢，换源")
                                    probing = false
                                }
                            }
                        }
                    }
                }
                return FetchResult(pos, eof)
            } catch (e: IOException) {
                if (probing || e is CancelledException || isCancelled() || resumes >= MAX_RESUMES) throw e
                resumes++
                // pos 保持，下一轮带 Range 从断点续传
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
