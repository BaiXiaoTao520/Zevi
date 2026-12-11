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
