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
