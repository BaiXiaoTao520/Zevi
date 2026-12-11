/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package com.zex.zexbrowse.browser.engine

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/**
 * 把 [WebViewEngineTab] 渲染到 Compose 里。
 *
 * 用 key 绑定标签实例：切换标签时重建宿主，避免复用同一个 WebView
 * 导致页面状态串到别的标签上。
 */
@Composable
fun EngineWebView(tab: WebViewEngineTab, modifier: Modifier = Modifier) {
    key(tab) {
        AndroidView(
            factory = { tab.view },
            modifier = modifier,
            onRelease = { tab.destroy() }
        )
    }
}

/**
 * 标签销毁时的兜底：界面提前离开组合时也要释放内核资源，
 * 否则 WebView 会继续占用内存与网络连接。
 */
@Composable
fun EngineTabLifecycle(tab: WebViewEngineTab) {
    DisposableEffect(tab) {
        onDispose { tab.destroy() }
    }
}
