/*
 * Copyright 2026 Zevi contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.zex.zexbrowse.data

import com.zex.zexbrowse.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 点分段的预发布标记：14.0.2.beta、14.0.2.rc1 这类写法 */
private val PRERELEASE_MARK = Regex("\\.(alpha|beta|rc|dev|snapshot|preview|nightly)", RegexOption.IGNORE_CASE)

/**
 * 是否为预发布版本。
 *
 * 两种写法都要认：`14.0.2-beta`（连字符）与 `14.0.2.beta`（点分段）。
 * 只认连字符的话，点分段版本会被当成正式版，更新面板与通道判断都会出错。
 */
internal fun isPrereleaseVersion(version: String): Boolean =
    version.contains('-') || PRERELEASE_MARK.containsMatchIn(version)

data class ReleaseInfo(
    val version: String,
    val notes: String,
    val downloadUrl: String,
    /** 枫源镜像已同步该版本时的验证页路径；为空表示当前版本在该站不可用 */
    val fyhubPath: String = ""
) {
    /** 预发布（14.0.2-beta / 14.0.2.beta），决定用哪一套更新面板 */
    val prerelease: Boolean get() = isPrereleaseVersion(version)
}

data class Contributor(val name: String, val avatarUrl: String, val contributions: Int)

class UpdateChecker(
    private val client: OkHttpClient = defaultClient()
) {

    /**
     * 检查结果的三种情况。
     *
     * 与只返回 `ReleaseInfo?` 相比，关键是能区分「确实没有新版」与「网络不可达」：
     * 前者是真实结论，应该告诉用户「已是最新」；
     * 后者是检查失败，不能当成「已是最新」误导用户（这是本次修正的重点）。
     */
    data class CheckOutcome(
        /** 有新版本时的信息，未检出为 null */
        val release: ReleaseInfo?,
        /** 是否至少有一个来源成功响应（用于区分「无更新」与「断网」） */
        val anySourceOk: Boolean
    ) {
        /** 确实已是最新：检出无新版本，且至少一个源可用 */
        val isUpToDate: Boolean get() = release == null && anySourceOk
        /** 网络不可达：所有来源都失败，无法判断是否有更新 */
        val isUnreachable: Boolean get() = release == null && !anySourceOk
    }

    /**
     * 执行一次检查并报告来源可用性。
     *
     * 实现上与 [latest] 共用同一套聚合逻辑，但额外记录
     * 「是否有任意来源真的返回了结果」——这是区分断网与无更新的唯一依据。
     */
    suspend fun check(includePrerelease: Boolean = false): CheckOutcome {
        val remote = MirrorChyan.latest(BuildConfig.VERSION_NAME)
        val mirrorOk = remote.code == 0
        val mirrorVersion = remote.version?.takeIf { remote.succeeded && isNewer(it) }
            ?.let(::normalizeVersion)

        val github = githubLatest(includePrerelease)
        val githubOk = github != null

        // 枫源镜像：只查资产列表，不需要验证；取其中比本机新的最高版本
        val fyhubAssets = FyHubMirror.fetchAssets(client)
        val fyhub = fyhubAssets.orEmpty()
            .filter { isNewer(it.version) }
            .maxWithOrNull { a, b -> if (isNewer(a.version, b.version)) 1 else -1 }

        val anySourceOk = mirrorOk || githubOk || fyhubAssets != null

        return CheckOutcome(
            release = aggregate(remote, mirrorVersion, github, fyhub, includePrerelease),
            anySourceOk = anySourceOk
        )
    }

    /**
     * 检查是否有新版本。本地已是最新或所有来源都不可用时返回 null。
     *
     * 三个来源同时参与，各自贡献自己擅长的部分：
     * - Mirror酱：国内连通性最好，负责确认版本号与更新日志；
     * - GitHub：唯一能拿到 assets 直链的源，应用内下载依赖它；
     * - 枫源镜像：已同步该版本时标记可走站点验证页下载。
     *
     * 三者并存而非短路：任一渠道出问题时其余仍可用。
     */
    suspend fun latest(includePrerelease: Boolean = false): ReleaseInfo? = check(includePrerelease).release

    /**
     * 把各来源的结果合并成一个结论（取最高版本 + 优先用 GitHub 的说明与直链）。
     *
     * 拆出来供 [check] 调用：先把「是否有可达来源」判定完，再聚合版本信息。
     */
    private fun aggregate(
        remote: MirrorChyan.Result,
        mirrorVersion: String?,
        github: ReleaseInfo?,
        fyhub: FyHubAsset?,
        includePrerelease: Boolean
    ): ReleaseInfo? {
        // 多方取最高版本，避免任何单一来源滞后掩盖真实的新版本。
        // 不能用拼接数字的方式比大小（段数不同的版本会得出错误结果），
        // 直接复用 isNewer 的逐段比较。
        val candidates = listOfNotNull(
            mirrorVersion?.let { ReleaseInfo(it, remote.releaseNote, "") },
            github,
            fyhub?.let { ReleaseInfo(it.version, "", "") }
        // 正式版通道要把预发布排除掉：GitHub 的列表/Atom 源会把 Pre-release 一起带出来，
        // 不过滤的话选了「正式版」也会收到 beta。
        ).filter { isNewer(it.version) && (includePrerelease || !it.prerelease) }

        if (candidates.isEmpty()) return null

        val best = candidates.reduce { a, b -> if (isNewer(b.version, a.version)) b else a }

        // 说明优先用 GitHub：它是唯一带完整 Markdown 正文的源；
        // Mirror酱 的 release_note 作次选，两者都空时用 best 自带的
        val notes = listOfNotNull(
            github?.notes?.takeIf { it.isNotBlank() },
            remote.releaseNote.takeIf { it.isNotBlank() && mirrorVersion != null },
            best.notes.takeIf { it.isNotBlank() }
        ).firstOrNull() ?: ""

        return best.copy(
            notes = notes,
            // 应用内下载只用 GitHub assets 直链：它是永久地址。
            // Mirror酱 与枫源都要求经网页完成验证，不能当作应用内下载地址。
            // 预发布可用 release 页面作为回退；更新面板在浏览器中打开该地址。
            downloadUrl = github?.takeIf { sameVersion(it.version, best.version) }?.downloadUrl.orEmpty(),
            // 枫源已同步同一个版本号时给出验证页路径，版本对不上就不展示该入口
            fyhubPath = fyhub?.takeIf { sameVersion(it.version, best.version) }?.downloadPath.orEmpty()
        )
    }

    /**
     * GitHub 最新版本：Releases API 与 Atom 订阅源双通道并行。
     *
     * 两条通道信息互补：API 带 assets 下载直链，Atom 带更新说明且不受同一频控。
     * 任一成功即可返回；两者都失败时返回 null。
     */
    private suspend fun githubLatest(includePrerelease: Boolean): ReleaseInfo? = coroutineScope {
        val viaApi = async { githubLatestViaApi(includePrerelease) }
        val viaAtom = async { githubLatestViaAtom(includePrerelease) }
        val api = viaApi.await()
        val atom = viaAtom.await()

        when {
            // 只有一路可用时直接用
            api == null -> atom
            atom == null -> api
            // 两路都有：版本取较高的一方，说明取非空的，同版本下载地址优先用 API 的直链
            else -> {
                val useAtom = isNewer(atom.version, api.version)
                ReleaseInfo(
                    version = if (useAtom) atom.version else api.version,
                    notes = if (useAtom) atom.notes.ifBlank { api.notes } else api.notes.ifBlank { atom.notes },
                    downloadUrl = when {
                        sameVersion(api.version, atom.version) -> api.downloadUrl.ifBlank { atom.downloadUrl }
                        useAtom -> atom.downloadUrl
                        else -> api.downloadUrl
                    }
                )
            }
        }
    }

    /**
     * 通道一：GitHub Releases REST API（未认证有每小时频控）。
     *
     * 正式版通道用 /releases/latest——GitHub 自己会跳过预发布；
     * Beta 通道必须改用列表接口，因为 latest 永远不会返回 Pre-release。
     */
    private suspend fun githubLatestViaApi(includePrerelease: Boolean): ReleaseInfo? = withContext(Dispatchers.IO) {
        runCatching {
            val url = if (includePrerelease) {
                "https://api.github.com/repos/BaiXiaoTao520/Zevi/releases?per_page=20"
            } else {
                "https://api.github.com/repos/BaiXiaoTao520/Zevi/releases/latest"
            }
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .build()

            client.newCall(request).execute().use { response ->
                // 404 表示仓库无 release；403/429 表示触发频控，交给另一条通道
                if (!response.isSuccessful) return@use null
                val responseBody = response.body ?: return@use null
                val text = responseBody.string()
                if (!includePrerelease) return@use parseGithubRelease(JSONObject(text))
                // 列表接口按创建时间倒序，仍按版本号取最高，避免同批发布里挑到较小的那个
                val array = org.json.JSONArray(text)
                (0 until array.length())
                    .map { array.getJSONObject(it) }
                    .filter { !it.optBoolean("draft", false) }
                    .map { parseGithubRelease(it) }
                    .filter { it.version.isNotBlank() }
                    .maxWithOrNull { a, b -> if (isNewer(a.version, b.version)) 1 else -1 }
            }
        }.getOrNull()
    }

    /** 把一条 GitHub release JSON 转成 [ReleaseInfo] */
    private fun parseGithubRelease(json: JSONObject): ReleaseInfo {
        val releaseTag = json.optString("tag_name")
        val tag = releaseTag.removePrefix("v")
        val prerelease = json.optBoolean("prerelease", false) || isPrereleaseVersion(tag)
        val assets = json.optJSONArray("assets")
        val apkAsset = assets?.let { array ->
            (0 until array.length())
                .map { array.getJSONObject(it) }
                .firstOrNull { it.optString("name").endsWith(".apk", ignoreCase = true) }
        }
        val direct = apkAsset?.optString("browser_download_url").orEmpty()
        return ReleaseInfo(
            version = tag,
            notes = json.optString("body"),
            // 两条通道都用「Zevi-版本号-arm64-v8a.apk」命名，
            // latest/download 那条固定路径已不再指向正式包，只能按版本号拼确切地址
            downloadUrl = direct.ifBlank {
                "https://github.com/BaiXiaoTao520/Zevi/releases/download/v$tag/Zevi-$tag-arm64-v8a.apk"
            }
        )
    }

    /**
     * 通道二：官方 Releases Atom 订阅源。
     *
     * 不经过 api.github.com，因此不受未认证 API 的频控；但不提供 assets 下载直链，
     * 正式版回退到 latest 的固定路径；预发布回退到对应的 release 页面。
     */
    private suspend fun githubLatestViaAtom(includePrerelease: Boolean): ReleaseInfo? = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url("https://github.com/BaiXiaoTao520/Zevi/releases.atom")
                .header("Accept", "application/atom+xml")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string() ?: return@use null
                // Atom 按发布时间倒序；先按通道过滤，再按版本号取最高。
                Regex("<entry>(.*?)</entry>", RegexOption.DOT_MATCHES_ALL)
                    .findAll(body)
                    .mapNotNull { parseAtomEntry(it.groupValues[1]) }
                    .filter { includePrerelease || !it.prerelease }
                    .maxWithOrNull { a, b -> if (isNewer(a.version, b.version)) 1 else -1 }
            }
        }.getOrNull()
    }

    /** 解析 Atom 的单个 entry；缺少标题时返回 null */
    private fun parseAtomEntry(entry: String): ReleaseInfo? {
        val title = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
            .find(entry)?.groupValues?.getOrNull(1)?.trim() ?: return null
        val version = title.removePrefix("v").trim()
        if (version.isBlank()) return null
        // 说明是 HTML 转义后的正文；这里只取纯文本给弹窗展示
        val content = Regex("<content[^>]*>(.*?)</content>", RegexOption.DOT_MATCHES_ALL)
            .find(entry)?.groupValues?.getOrNull(1).orEmpty()
        val prerelease = isPrereleaseVersion(version)
        return ReleaseInfo(
            version = version,
            notes = atomTextToPlain(content),
            // Atom does not list assets. The API can provide a confirmed APK URL for the same release.
            downloadUrl = if (prerelease) {
                Regex("""<link\b[^>]*\bhref="(https://github\.com/BaiXiaoTao520/Zevi/releases/tag/[^"]+)"""", RegexOption.IGNORE_CASE)
                    .find(entry)?.groupValues?.get(1) ?: githubReleasePage(title)
            } else {
                // 与 API 路径保持一致的版本化地址；latest/download 已不再指向正式包
                "https://github.com/BaiXiaoTao520/Zevi/releases/download/v$version/Zevi-$version-arm64-v8a.apk"
            }
        )
    }

    private fun githubReleasePage(tag: String) = "https://github.com/BaiXiaoTao520/Zevi/releases/tag/$tag"

    /**
     * 把 Atom 的正文还原成纯文本。
     *
     * Atom 里的 content 是 XML 转义后的 HTML（形如 `&lt;h2&gt;`），
     * 必须先解实体再削标签，否则标签会原样显示。
     */
    private fun atomTextToPlain(raw: String): String {
        if (raw.isBlank()) return ""
        val html = unescapeXml(raw)
        return html
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("</(p|li|h[1-6]|div)>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), "")
            .replace(Regex("[ \\t]+\\n"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    /** 单遍解 XML 实体，避免 `&amp;lt;` 被二次解码成 `<` */
    private fun unescapeXml(value: String): String {
        val entities = mapOf(
            "lt" to "<", "gt" to ">", "quot" to "\"", "#39" to "'", "amp" to "&"
        )
        return Regex("&(lt|gt|quot|#39|amp);").replace(value) { match ->
            entities[match.groupValues[1]] ?: match.value
        }
    }

    suspend fun contributors(): List<Contributor> = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("https://api.github.com/repos/BaiXiaoTao520/Zevi/contributors").build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "HTTP ${response.code}" }
            val body = response.body ?: error("empty body")
            val array = org.json.JSONArray(body.string())
            (0 until array.length()).map { index ->
                val item = array.getJSONObject(index)
                Contributor(item.optString("login"), item.optString("avatar_url"), item.optInt("contributions"))
            }
        }
    }

    fun isNewer(remote: String, local: String = BuildConfig.VERSION_NAME): Boolean {
        val remoteParts = versionParts(remote)
        val localParts = versionParts(local)
        val count = maxOf(remoteParts.size, localParts.size)
        for (index in 0 until count) {
            val remotePart = remoteParts.getOrElse(index) { 0 }
            val localPart = localParts.getOrElse(index) { 0 }
            if (remotePart != localPart) return remotePart > localPart
        }
        // 数字部分相同：正式版高于同号的测试版（12.5.0 > 12.5.0-beta）。
        val remoteLabel = prereleaseLabel(remote)
        val localLabel = prereleaseLabel(local)
        if (remoteLabel == null || localLabel == null) {
            return remoteLabel == null && localLabel != null
        }

        // 先按标签名称排序（alpha < beta < rc），同名时按末尾数字排序（beta < beta2 < beta10）。
        val remoteName = remoteLabel.trimEnd { it in '0'..'9' }
        val localName = localLabel.trimEnd { it in '0'..'9' }
        val nameOrder = remoteName.compareTo(localName, ignoreCase = true)
        if (nameOrder != 0) return nameOrder > 0

        val remoteNumber = remoteLabel.substring(remoteName.length).trimStart('0')
        val localNumber = localLabel.substring(localName.length).trimStart('0')
        return if (remoteNumber.length != localNumber.length) {
            remoteNumber.length > localNumber.length
        } else {
            remoteNumber > localNumber
        }
    }

    private fun sameVersion(first: String, second: String): Boolean =
        normalizeVersion(first) == normalizeVersion(second)

    private fun normalizeVersion(version: String): String =
        version.trim().removePrefix("v").removePrefix("V")

    private fun prereleaseLabel(version: String): String? {
        val normalized = comparableVersion(version)
        // Treat beta, beta2 and beta.2 as the same label with different ordinals.
        normalized.substringAfter('-', "").ifEmpty { null }?.let {
            return it.replace(PrereleaseOrdinal, "$1")
        }
        // 14.0.2.beta：最后一段不是纯数字时视为标签，否则 14.0.2 会被误判成预发布
        val tail = normalized.substringAfterLast('.', "")
        return tail.takeIf { it.isNotEmpty() && it.any { char -> !char.isDigit() } }
    }

    /**
     * 把版本号拆成数字段。
     *
     * 必须先去 v 前缀：Mirror酱 返回的 version_name 形如 "v1.1.0"，
     * GitHub 的 tag 也可能带 v。若不去，"v11".toIntOrNull() 为 null → 该段变成 0，
     * 导致 v11.1.7 被当成 0.1.7，永远比本地 11.x 小，新版本检测直接失效。
     */
    private fun versionParts(version: String): List<Int> =
        comparableVersion(version)
            .substringBefore('-')
            .split('.')
            .map { part -> part.toIntOrNull() ?: 0 }

    // A dotted prerelease marker starts the suffix; its ordinal is not a core version part.
    private fun comparableVersion(version: String): String =
        normalizeVersion(version).substringBefore('+').replaceFirst(DottedPrerelease, "$1-")

    companion object {
        private val DottedPrerelease = Regex(
            """^([0-9]+(?:\.[0-9]+)*)\.(?=(?:alpha|beta|rc|dev|snapshot|preview|nightly)(?:\.|[0-9]|$))""",
            RegexOption.IGNORE_CASE
        )
        private val PrereleaseOrdinal = Regex("""\.([0-9]+)$""")

        // 更新检查与镜像查询都需要等待网络，统一设置较短超时，避免长时间无响应
        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }
}
