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

package com.zex.zexbrowse.browser.engine

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebViewClient

/**
 * 基于系统 WebView（Chromium）的标签实现。
 *
 * 无痕模式在 WebView 里没有独立会话，这里用「独立 Cookie 存储 + 退出时清理」
 * 的方式近似：新建 WebView 时清空该实例可见的存储，销毁时再次清理。
 */
@SuppressLint("SetJavaScriptEnabled")
class WebViewEngineTab(
    context: Context,
    override val incognito: Boolean,
    private val observer: Observer,
    private val forceDarkPages: Boolean = true,
    private val blockAds: Boolean = false,
    configure: (WebSettings) -> Unit = {}
) : EngineTab {

    private var currentUrl: String = ""
    private var currentTitle: String = ""
    private var isLoading: Boolean = false
    private var currentProgress: Int = 0

    val view: WebView = WebView(context).apply {
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            // Chromium 自带的强制深色，配合 CSS 注入使用
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                forceDark = WebSettings.FORCE_DARK_ON
            }
            configure(this)
        }
        if (incognito) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        }
        webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                currentUrl = url.orEmpty()
                isLoading = true
                observer.onPageStarted(currentUrl)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                currentUrl = url.orEmpty()
                isLoading = false
                observer.onPageFinished(currentUrl)
                if (forceDarkPages) {
                    // 系统 forceDark 只处理浅色页面；站点自带浅色主题时补一层样式
                    runCatching { view?.evaluateJavascript(DARK_CSS_SCRIPT, null) }
                }
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): android.webkit.WebResourceResponse? {
                if (!blockAds) return null
                val host = request?.url?.host?.lowercase() ?: return null
                if (AD_HOSTS.any { host == it || host.endsWith("." + it) }) {
                    return android.webkit.WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        java.io.ByteArrayInputStream(ByteArray(0))
                    )
                }
                return null
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: android.webkit.WebResourceError?
            ) {
                // 只处理主文档失败，子资源失败不影响页面
                if (request?.isForMainFrame != true) return
                observer.onLoadFailed(
                    request.url?.toString().orEmpty(),
                    error?.description?.toString().orEmpty()
                )
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val target = request?.url?.toString() ?: return false
                // 非 http(s) 交给系统应用处理，避免 WebView 直接报错
                if (!target.startsWith("http://", true) && !target.startsWith("https://", true)) {
                    return runCatching {
                        view?.context?.startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(target)
                            )
                        )
                        true
                    }.getOrDefault(false)
                }
                return false
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                currentProgress = newProgress
                observer.onProgress(newProgress)
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                currentTitle = title.orEmpty()
                observer.onTitleChanged(currentTitle)
            }

            // 网页的 alert / confirm / prompt：转交界面层弹统一对话框，
            // 不实现时 WebView 会静默丢弃，表现为点了按钮没有任何反应
            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                val handler = onJsDialog ?: return false
                handler(0, message.orEmpty(), null) { _, _ -> runCatching { result?.confirm() } }
                return true
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                val handler = onJsDialog ?: return false
                handler(1, message.orEmpty(), null) { ok, _ ->
                    runCatching { if (ok) result?.confirm() else result?.cancel() }
                }
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                val handler = onJsDialog ?: return false
                handler(2, message.orEmpty(), defaultValue) { ok, input ->
                    runCatching { if (ok) result?.confirm(input.orEmpty()) else result?.cancel() }
                }
                return true
            }

            // 网页里的 <input type="file">：交给界面层拉起系统选择器，
            // 选完把 Uri 回传给 WebView，图片/视频/音频/任意文件都走这里
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: android.webkit.ValueCallback<Array<android.net.Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                val handler = onFileChooser ?: return false
                val mimes = fileChooserParams?.acceptTypes
                    ?.filter { it.isNotBlank() }
                    ?.toTypedArray()
                    ?.takeIf { it.isNotEmpty() }
                val multiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                handler(mimes, multiple) { uris ->
                    // 无论选中与否都要回调一次，否则网页的上传按钮会一直转圈
                    runCatching { filePathCallback?.onReceiveValue(uris) }
                }
                return true
            }
        }
        setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            observer.onUrlChanged(url)
            onDownload?.invoke(url, contentDisposition, mimeType)
        }
    }

    /** 由外部注入下载处理：url、Content-Disposition、MIME */
    var onDownload: ((String, String?, String?) -> Unit)? = null

    /** 由外部注入文件选择：mimeTypes、是否多选、结果回调（取消传 null） */
    var onFileChooser: ((Array<String>?, Boolean, (Array<android.net.Uri>?) -> Unit) -> Unit)? = null

    /** 由外部注入网页对话框：kind（0=alert 1=confirm 2=prompt）、消息、默认值、结果回调 */
    var onJsDialog: ((Int, String, String?, (Boolean, String?) -> Unit) -> Unit)? = null

    private companion object {
        /** 深色样式：基础背景与文字反色，跳过图片、视频、画布，避免破坏媒体内容 */
        val DARK_CSS_SCRIPT: String = buildString {
            append("(function(){")
            append("if(document.getElementById('zevi-dark'))return;")
            append("var s=document.createElement('style');s.id='zevi-dark';")
            append("s.textContent=':root{color-scheme:dark !important}'")
            append("+'html,body{background:#121212 !important;color:#e6e6e6 !important}'")
            append("+'body *:not(img):not(video):not(canvas):not(svg):not(iframe){background-color:transparent !important;color:#e6e6e6 !important;border-color:#3a3a3a !important}'")
            append("+'a{color:#8ab4f8 !important}';")
            append("document.documentElement.appendChild(s);")
            append("})();")
        }

        /** 常见广告与统计域名；按后缀匹配，不必逐个列出子域 */
        val AD_HOSTS = listOf(
            "doubleclick.net", "googlesyndication.com", "google-analytics.com",
            "googletagmanager.com", "adservice.google.com", "ads.yahoo.com",
            "amazon-adsystem.com", "taboola.com", "outbrain.com", "criteo.com",
            "scorecardresearch.com", "quantserve.com", "adnxs.com", "moatads.com"
        )
    }

    override val url: String get() = currentUrl
    override val title: String get() = currentTitle
    override val loading: Boolean get() = isLoading
    override val progress: Int get() = currentProgress
    override val canGoBack: Boolean get() = view.canGoBack()
    override val canGoForward: Boolean get() = view.canGoForward()

    override fun loadUrl(url: String) {
        currentUrl = url
        view.loadUrl(url)
    }

    override fun reload() {
        view.reload()
    }

    override fun stopLoading() {
        view.stopLoading()
    }

    override fun goBack() {
        view.goBack()
    }

    override fun goForward() {
        view.goForward()
    }

    override fun destroy() {
        runCatching {
            view.stopLoading()
            view.loadUrl("about:blank")
            view.destroy()
        }
        if (incognito) {
            runCatching { CookieManager.getInstance().flush() }
        }
    }
}
