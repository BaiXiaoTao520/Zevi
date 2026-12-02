/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package com.zex.zexbrowse.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 热门推荐的浏览器扩展。
 *
 * [slug] 是 addons.mozilla.org 上的扩展标识：图标从 AMO 接口取，
 * 安装地址用 AMO 的 latest.xpi 固定路径，始终指向该扩展的最新版本。
 */
data class CatalogExtension(
    val slug: String,
    val name: String,
    val summary: String
) {
    /** AMO 固定下载路径：不需要跟随版本号变化 */
    val xpiUrl: String get() = "https://addons.mozilla.org/firefox/downloads/latest/$slug/latest.xpi"

    /** 扩展详情页，用于安装前核对来源 */
    val pageUrl: String get() = "https://addons.mozilla.org/firefox/addon/$slug/"
}

val recommendedExtensions: List<CatalogExtension> = listOf(
    CatalogExtension("ublock-origin", "uBlock Origin", "拦截广告与追踪脚本，占用低、规则全"),
    CatalogExtension("darkreader", "Dark Reader", "为任意网页生成深色主题，可逐站开关"),
    CatalogExtension("tampermonkey", "Tampermonkey", "运行用户脚本，给网页加功能"),
    CatalogExtension("bitwarden-password-manager", "Bitwarden", "开源密码管理器，跨设备同步"),
    CatalogExtension("immersive-translate", "沉浸式翻译", "双语对照翻译网页内容")
)

/**
 * 从 AMO 接口取扩展图标。
 *
 * 不写死图标地址：AMO 的图标文件名带哈希，换版本就会变，写死迟早失效。
 * 这里按 slug 查一次并缓存，失败返回 null，界面退回占位图标。
 */
object AmoIcons {
    private val client = OkHttpClient()
    private val cache = HashMap<String, String>()

    suspend fun iconUrl(slug: String): String? = withContext(Dispatchers.IO) {
        cache[slug]?.let { return@withContext it }
        runCatching {
            val request = Request.Builder()
                .url("https://addons.mozilla.org/api/v5/addons/addon/$slug/")
                .header("Accept", "application/json")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string() ?: return@use null
                JSONObject(body).optString("icon_url").takeIf { it.isNotBlank() }?.also { cache[slug] = it }
            }
        }.getOrNull()
    }
}

/**
 * 把扩展包下载到缓存目录。
 *
 * 安装前先落一份到本地：一来能确认地址真的可达、能拿到体积给用户看，
 * 二来用户取消时可以直接删掉这个临时文件，不留残包。
 */
suspend fun downloadExtensionPackage(context: Context, url: String): File? = withContext(Dispatchers.IO) {
    runCatching {
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val body = response.body ?: return@use null
            val file = File(context.cacheDir, "ext_${System.currentTimeMillis()}.xpi")
            file.outputStream().use { output -> body.byteStream().copyTo(output) }
            file
        }
    }.getOrNull()
}
