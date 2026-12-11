/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package com.zex.zexbrowse.browser.engine

/**
 * 浏览器内核抽象。
 *
 * 引擎从 GeckoView 换成 Chromium（系统 WebView）后，上层页面只依赖这层接口，
 * 不再直接持有内核对象，便于后续继续替换或并存。
 */
interface EngineTab {

    /** 当前地址 */
    val url: String

    /** 页面标题 */
    val title: String

    /** 是否正在加载 */
    val loading: Boolean

    /** 加载进度 0..100 */
    val progress: Int

    val canGoBack: Boolean
    val canGoForward: Boolean

    /** 是否无痕会话 */
    val incognito: Boolean

    fun loadUrl(url: String)

    fun reload()

    fun stopLoading()

    fun goBack()

    fun goForward()

    /** 释放内核资源；调用后不可再使用 */
    fun destroy()

    /** 引擎侧事件回调，均由主线程派发 */
    interface Observer {
        fun onPageStarted(url: String) {}
        fun onPageFinished(url: String) {}
        fun onProgress(progress: Int) {}
        fun onTitleChanged(title: String) {}
        fun onUrlChanged(url: String) {}
        fun onLoadFailed(url: String, description: String) {}
    }
}
