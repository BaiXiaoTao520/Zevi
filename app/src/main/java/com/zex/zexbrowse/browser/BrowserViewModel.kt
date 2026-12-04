/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package com.zex.zexbrowse.browser

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zex.zexbrowse.BuildConfig
import com.zex.zexbrowse.CrashReporter
import com.zex.zexbrowse.R
import com.zex.zexbrowse.ZeviApplication
import com.zex.zexbrowse.data.BrowserDatabase
import com.zex.zexbrowse.data.CUSTOM_SEARCH_PREFIX
import com.zex.zexbrowse.data.HistoryEntity
import com.zex.zexbrowse.download.DownloadFileName
import com.zex.zexbrowse.download.DownloadScheduler
import com.zex.zexbrowse.util.StorageCleanupResult
import com.zex.zexbrowse.util.clearStorageDirectory
import com.zex.zexbrowse.data.BrowserSettings
import com.zex.zexbrowse.data.FakeSites
import com.zex.zexbrowse.data.MainlandSearchEngines
import com.zex.zexbrowse.data.SecurityScanner
import com.zex.zexbrowse.data.SettingsStore
import com.zex.zexbrowse.data.resolveCustomSearchTemplate
import com.zex.zexbrowse.media.MediaPlaybackController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import org.mozilla.geckoview.WebRequestError
import org.mozilla.geckoview.WebResponse
import org.mozilla.geckoview.StorageController
import java.net.URLEncoder
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

internal fun canReuseBlankTab(url: String, incognito: Boolean, requestedIncognito: Boolean, hasPendingLoad: Boolean): Boolean =
    incognito == requestedIncognito && !hasPendingLoad && (url.isBlank() || url == "about:blank")

internal fun <T> selectedOrSingleReusableTab(tabs: List<T>, selected: T?, isReusable: (T) -> Boolean): T? =
    selected?.takeIf(isReusable) ?: tabs.singleOrNull(isReusable)

data class BrowserTab(val id: String = UUID.randomUUID().toString(), val session: GeckoSession, val incognito: Boolean, val title: String = "", val url: String = "", val progress: Int = 0, val loading: Boolean = false, val failed: Boolean = false, val failedUrl: String = "", val errorCode: Int = 0, val errorCategory: Int = 0, val preview: Bitmap? = null, val canGoBack: Boolean = false, val canGoForward: Boolean = false, val risk: SecurityScanner.RiskAssessment = SecurityScanner.RiskAssessment(), /** 命中受限的大陆搜索引擎时记录主域名，非空则展示二次确认页 */ val restrictedEngine: String? = null, val beforeRestrictedUrl: String = "", /** 命中假冒站点时记录主机名，非空则展示禁止访问页（不给继续访问） */ val fakeSite: String? = null)
/** 网页选择框的快照：界面只依赖这些字段，不直接接触 GeckoView 类型 */
data class ChoicePromptData(
    /** 可选项文案，已剔除分隔线与禁用项 */
    val labels: List<String>,
    /** 当前选中项在本列表中的下标 */
    val selected: Set<Int>,
    /** true = 复选框组，false = 下拉/单选 */
    val multiple: Boolean
)

/** 网页对话框的种类：alert() / confirm() / prompt() */
enum class AlertPromptKind { ALERT, CONFIRM, TEXT }

internal enum class ExtensionUpdateStatus { UPDATING, UPDATED, UNCHANGED, FAILED }

/** 网页对话框的快照 */
data class AlertPromptData(
    val message: String,
    val kind: AlertPromptKind,
    /** 仅 prompt() 有值，作为输入框的初始内容 */
    val inputDefault: String?
)

class BrowserViewModel(application: Application) : AndroidViewModel(application) {
    private val runtime = (application as ZeviApplication).runtime
    private fun forceDarkApplication() = getApplication<Application>() as ZeviApplication
    // 网页媒体播放期间的前台服务与音频焦点管理（避免后台/锁屏时音频断续）
    private val mediaPlayback = MediaPlaybackController(getApplication())
    private val database = BrowserDatabase.create(application)
    private val settingsStore = SettingsStore(application)
    private val downloadScheduler = DownloadScheduler(application)
    val downloads = database.downloadDao().observeAll()
    val history = database.dao().history()
    private val _tabs = MutableStateFlow<List<BrowserTab>>(emptyList()); val tabs = _tabs.asStateFlow()
    private val _selectedId = MutableStateFlow<String?>(null); val selectedId = _selectedId.asStateFlow()
    // 界面层注入：网页/外链触发下载时回调（用于弹出下载确认框）。
    // 冷启动直接打开直链时，该回调可能在界面就绪前就被触发，此时先缓存，待界面注入后补发，避免下载被丢弃。
    private var externalDownloadHandler: ((String) -> Unit)? = null
    private val bufferedExternalDownloads = ArrayDeque<String>()
    var onExternalDownload: (String) -> Unit
        get() = externalDownloadHandler ?: {}
        set(value) {
            externalDownloadHandler = value
            while (bufferedExternalDownloads.isNotEmpty()) value(bufferedExternalDownloads.removeFirst())
        }
    private val riskyNavigationGate = RiskyNavigationGate()
    internal val riskySiteWarnings = riskyNavigationGate.warnings

    fun clearSecurityAllowance() { riskyNavigationGate.clearAllowances() }
    internal fun dismissRiskySite(tabId: String, warning: RiskySiteWarning) = riskyNavigationGate.dismiss(tabId, warning)
    internal fun proceedRiskySite(tabId: String, warning: RiskySiteWarning) {
        val tab = _tabs.value.firstOrNull { it.id == tabId } ?: return
        val uri = riskyNavigationGate.proceed(tabId, warning) ?: return
        tab.session.loadUri(uri)
    }

    /** 当前安全防护模式（由界面层同步） */
    var securityMode: String = "standard"

    private fun notifyExternalDownload(url: String) {
        val handler = externalDownloadHandler
        if (handler != null) handler(url) else bufferedExternalDownloads.addLast(url)
    }
    // 界面层注入：网页请求选择文件（<input type="file"> 等）时回调。
    // 参数：mimeTypes（可为空）、是否允许多选、结果回调（用户选中的文件 URI，取消为 null）。
    var filePickerHandler: ((Array<out String>?, Boolean, (Array<Uri>?) -> Unit) -> Unit)? = null
    // 界面层注入：网页弹选择框（<select>、单选、复选框组）时回调。
    // 第二个参数是结果回调：选中的下标集合，null 表示用户取消。
    var choicePromptHandler: ((ChoicePromptData, (Set<Int>?) -> Unit) -> Unit)? = null
    // 界面层注入：网页弹对话框（alert / confirm / prompt）时回调。
    // 第二个参数是结果回调：是否确认、prompt 的输入内容。
    var alertPromptHandler: ((AlertPromptData, (Boolean, String?) -> Unit) -> Unit)? = null
    // 界面层注入：网页请求打开外部应用（非 http(s) 的自定义 scheme 等）时回调，由界面弹窗询问用户是否允许跳转。
    // 是否询问由用户在「网页权限管理 → 跳转至外部 APP 权限」中的策略决定。
    var externalAppHandler: ((String) -> Unit)? = null
    // 界面层注入：网站请求读取剪贴板时回调。参数：发起请求的站点、结果回调（true=允许，false=拒绝）。
    // 是否先询问用户由界面层根据用户的剪贴板读取策略决定，本层只负责转发与返回结果。
    var clipboardReadHandler: ((String, (Boolean) -> Unit) -> Unit)? = null
    // 界面层注入：长按链接时回调。参数：链接地址、链接文字（可能为空）、来源标签是否无痕。
    // 长按普通文本走 SelectionActionDelegate，不经过这里。
    var linkMenuHandler: ((String, String?, Boolean) -> Unit)? = null
    // 界面层注入：网页文本被选中时回调。参数：可执行的动作 id 列表、执行回调。
    // 动作 id 为 SelectionActionDelegate.ACTION_*，由界面层决定显示哪几项。
    var selectionActionHandler: ((List<String>, (String) -> Unit) -> Unit)? = null
    // 界面层注入：网页收回选择（滚动、点空白）时回调，用于收起操作面板。
    var selectionHideHandler: (() -> Unit)? = null
    // 界面层注入：网页请求麦克风等媒体权限时回调。参数：发起请求的站点、可用的音频设备、结果回调。
    // 是否询问用户由界面层根据用户的麦克风策略决定，本层只负责转发与返回结果。
    var mediaPermissionHandler: ((String, Array<out GeckoSession.PermissionDelegate.MediaSource>, GeckoSession.PermissionDelegate.MediaCallback) -> Unit)? = null
    private var browserSettings = BrowserSettings()
    private var cookiePolicyEnabled: Boolean? = null
    private var initialized = false
    private var incognitoContextId: String? = null
    // 不随 ViewModel 销毁而取消的协程：退出清理、写历史等必须在进程结束前跑完。
    private val applicationScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
    )
    private var lastColorScheme = GeckoRuntimeSettings.COLOR_SCHEME_SYSTEM
    // 记录强制暗化扩展当前是否启用，用于在开关变化时触发页面重载使样式生效/失效
    private var lastForceDark: Boolean? = null
    // 记录已应用到会话的 UA，避免重复设置导致无谓刷新；
    // 初始化为 null 表示“尚未应用任何 UA”，首次应用时按需设置
    private var lastUserAgent: String? = null
    // 待加载地址：因外部链接新建的标签，需等会话挂载到 GeckoView 后再 loadUri，
    // 否则在 open() 后立即 loadUri 会因会话尚未附加而被丢弃（表现为空白新标签）
    private val pendingInitialLoads = HashMap<String, String>()
    // 期望中的加载：id -> 目标地址。
    // 断网时 Gecko 不会回调 onLoadError，而是把会话退回 about:blank 只发 PageStart/PageStop，
    // 只能靠这张表判断「这次导航没落地」，否则页面会一直停在空白页。
    private val expectedLoads = HashMap<String, String>()
    // 每个标签最后一次真正加载过的 http(s) 地址。
    // 加载已确认失败但没有失败网址时，刷新可用它作为后备地址。
    private val lastRealUrls = HashMap<String, String>()
    private val pendingLoadAttempts = HashMap<String, Int>()
    private val pendingLoadCallbacks = HashMap<String, Runnable>()
    // 已把会话挂到 GeckoView 上的标签 id。
    // 未挂载前 loadUri 会被静默丢弃，load() 据此决定「立即加载」还是「先入队等挂载」。
    // Missing means never attached; false means detached after an earlier attachment.
    private val sessionAttachments = HashMap<String, Boolean>()
    // 记录「地址是下载直链、未能加载成页面」的标签对应的下载网址。
    // 这类标签会话停在 about:blank，刷新无意义；改为用工具栏刷新按钮手动重新触发下载弹窗。
    private val pendingDownloads = HashMap<String, String>()
    // 待确认的加载失败：Gecko 的 onPageStop/onLoadError 与 onExternalResponse（下载信号）
    // 回调时序不确定，下载可能先触发失败回调。这里先延迟一小段时间再确认失败，
    // 若期间收到下载信号则取消，避免把「下载」误判成「页面加载失败」而弹出错误页。
    private val pendingFailures = HashMap<String, Runnable>()
    // 已主动拒绝的外部应用导航：对应地址不再当成「加载失败」弹错误页。
    // 拒绝一个 sogou:// 之类的 scheme 时 Gecko 会回 onLoadError（UNKNOWN_PROTOCOL），
    // 若照常处理，用户会从正常的结果页被踢到完整错误页。
    private val blockedExternalUris = HashMap<String, MutableSet<String>>()
    // 已在哪个标签里确认过哪些搜索引擎（标签 id -> 引擎归并键集合）。
    //
    // 作用域刻意限定为「当前标签的一次浏览」：
    // - 同一标签内翻页、360 这类动态跟随的结果页不断产生新 URL，
    //   不按引擎归并就会每翻一页弹一次确认；
    // - 但不做全局永久放行：用户关掉这个标签、或在另一个标签重新打开，
    //   仍会重新提醒——这是安全隐患，不能因为一次点击就长期免提醒。
    private val confirmedSearchHosts = HashMap<String, MutableSet<String>>()
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    val selected get() = _tabs.value.firstOrNull { it.id == _selectedId.value }

    /**
     * 内核版本号（如 "160.0"），用于生成 UA。
     *
     * 优先用构建配置的版本：GeckoSession.getDefaultUserAgent() 在部分渠道/首次初始化时
     * 会返回一个与真实内核不同的旧版本号（实测会停在 150），
     * 导致版本检测网站报「不是最新版」。
     * 构建配置与依赖坐标同源（app/build.gradle.kts 的 geckoViewVersion），
     * 所以它一定等于实际打包进 APK 的内核版本，比运行时自报更可靠。
     *
     */
    private val engineVersion: String by lazy {
        val configured = FALLBACK_ENGINE_VERSION.substringBefore('.').takeIf { it.toIntOrNull() != null }
        val runtime = runCatching { GeckoSession.getDefaultUserAgent() }.getOrNull().orEmpty()
        val runtimeMajor = Regex("Firefox/([0-9]+)").find(runtime)?.groupValues?.getOrNull(1)
            ?: Regex("rv:([0-9]+)").find(runtime)?.groupValues?.getOrNull(1)
        // 取两者中较大的主版本号：避免内核已升级但 UA 仍报旧版
        val major = listOfNotNull(configured, runtimeMajor)
            .mapNotNull { it.toIntOrNull() }
            .maxOrNull()
            ?: return@lazy FALLBACK_ENGINE_VERSION
        "$major.0"
    }

    init {
        runCatching { lastColorScheme = runtime.settings.getPreferredColorScheme() }
        // 切换标签时通知扩展：tabs.onActivated 靠这个事件驱动，
        // 不通知的话依赖「当前标签」的扩展会一直以为自己停在第一个标签上。
        viewModelScope.launch {
            var previous: GeckoSession? = null
            _selectedId.collect { id ->
                val session = _tabs.value.firstOrNull { it.id == id }?.session
                if (session === previous) return@collect
                previous?.let { runCatching { runtime.webExtensionController.setTabActive(it, false) } }
                previous = session
                dismissExtensionPopup()
                publishExtensionActions()
                if (session == null) return@collect
                runCatching { runtime.webExtensionController.setTabActive(session, true) }
            }
        }
        // 内存压力：释放可重新捕获的后台标签预览图，保留会话及前进/后退历史。
        (application as? ZeviApplication)?.onMemoryPressure = { level ->
            if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                val activeId = _selectedId.value
                _tabs.value = _tabs.value.map { tab ->
                    if (tab.id != activeId) tab.copy(preview = null) else tab
                }
            }
        }
    }

    // Gecko's cookie policy is runtime-wide, so it also affects existing tabs.
    fun syncSettings(settings: BrowserSettings) {
        if (cookiePolicyEnabled != settings.cookiesEnabled) {
            val behavior = if (settings.cookiesEnabled) {
                ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS
            } else {
                ContentBlocking.CookieBehavior.ACCEPT_NONE
            }
            runtime.settings.contentBlocking.setCookieBehavior(behavior)
            runtime.settings.contentBlocking.setCookieBehaviorPrivateMode(behavior)
            cookiePolicyEnabled = settings.cookiesEnabled
        }
        browserSettings = settings
        if (!initialized) {
            initialized = true
            runCatching { newTab() }
                .onFailure { CrashReporter.record(getApplication<Application>(), it) }
        }
    }

    fun newTab(incognito: Boolean = false, initialUrl: String? = null): GeckoSession {
        val (session, id) = createSession(incognito)
        _tabs.value = _tabs.value + BrowserTab(id, session, incognito); _selectedId.value = id
        session.open(runtime)
        if (initialUrl != null) {
            pendingInitialLoads[id] = normalize(initialUrl)
            expectedLoads[id] = pendingInitialLoads[id]!!
            android.util.Log.d("ZexIntent", "newTab initial url=${pendingInitialLoads[id]} id=$id")
            // Queue the first attempt even if the attachment callback has not arrived.
            schedulePendingLoad(id)
        }
        return session
    }

    /**
     * 外部链接（其它应用打开/分享）优先复用当前标签，避免首启时出现两个标签页。
     *
     * 仅当当前标签还停在空白页（无地址或 about:blank）时才复用；
     * 否则返回 false，由调用方新建标签，避免覆盖用户正在浏览的网页。
     */
    fun loadExternalUrl(url: String): Boolean {
        // 标签已全部关完时先补一个：外部链接总得有个标签承载
        if (_tabs.value.isEmpty()) newTab()
        val tab = selected ?: return false
        val currentUrl = tab.url
        val isBlankTab = currentUrl.isBlank() || currentUrl == "about:blank"
        if (!isBlankTab) return false
        // 已有一个未开始加载的待加载地址时不覆盖（避免连续外链互相覆盖）
        if (pendingInitialLoads.containsKey(tab.id)) return false
        // 复用新标签的首次加载链路：视图可能尚未就绪，交由 pendingInitialLoads 重试确保生效
        pendingInitialLoads[tab.id] = normalize(url)
        expectedLoads[tab.id] = pendingInitialLoads[tab.id]!!
        schedulePendingLoad(tab.id)
        return true
    }

    /** Reuse the selected blank private tab, or the only available blank private tab. */
    fun loadInIncognito(input: String): Boolean {
        val target = normalize(input)
        val blankIncognito = selectedOrSingleReusableTab(_tabs.value, selected) {
            canReuseBlankTab(it.url, it.incognito, requestedIncognito = true, hasPendingLoad = it.id in pendingInitialLoads)
        } ?: return false
        _selectedId.value = blankIncognito.id
        cancelPendingFailure(blankIncognito.id)
        if (sessionAttachments[blankIncognito.id] == true) {
            runCatching { blankIncognito.session.loadUri(target) }
        } else {
            pendingInitialLoads[blankIncognito.id] = target
            expectedLoads[blankIncognito.id] = target
            pendingLoadAttempts.remove(blankIncognito.id)
            schedulePendingLoad(blankIncognito.id)
        }
        return true
    }

    // GeckoView 视图挂载完会话后调用；此时 loadUri 才能可靠生效。
    fun onSessionAttached(id: String) {
        val wasAttached = sessionAttachments.put(id, true)
        if (id !in pendingInitialLoads) return
        if (wasAttached == false) {
            // A rebuilt view can start a fresh attempt immediately.
            cancelPendingLoadCallback(id)
            pendingLoadAttempts.remove(id)
            loadPending(id)
        } else if (wasAttached == null && id !in pendingLoadCallbacks) {
            loadPending(id)
        }
    }

    /**
     * GeckoView 视图销毁时调用。
     *
     * 视图被重建（切换硬件加速、页面离开组合）后，旧视图已不再是该会话的宿主，
     * 必须清掉挂载标记；否则 load() 会以为「已挂载」而直接 loadUri，
     * 在真正挂载完成前又被静默丢弃，重新变成空白页。
     */
    fun onSessionDetached(id: String) {
        sessionAttachments.replace(id, false)
    }

    // 外部链接的待加载地址需重试：视图刚挂载时 display 可能尚未就绪，
    // loadUri 会被静默丢弃，故在确认页面真正开始加载（onPageStart）前保留待加载项并重试。
    private fun loadPending(id: String) {
        val target = pendingInitialLoads[id] ?: return
        val tab = _tabs.value.firstOrNull { it.id == id }
        // 不能用 tab.url / tab.loading 判断是否已开始加载：会话初挂载会先产生 about:blank，
        // 把 tab.url 填成非空、并可能触发一次 onPageStart，从而提前清除待加载地址，
        // 表现为「打开了浏览器页却是空白标签」。只在真正的 http(s) 页面开始加载时才停止重试。
        if (tab == null) { clearPending(id); return }
        val attempt = (pendingLoadAttempts[id] ?: 0) + 1
        if (attempt > MaxPendingLoadAttempts) {
            // 重试链跑完仍未开始加载：不能把用户留在空白页。
            // 地址还是 about: 说明这次导航根本没落地，转成错误页给出重试入口。
            // errorCode 传 0 走通用文案——这里拿不到真实的网络错误码，不臆造。
            val stillBlank = tab.url.isBlank() || tab.url.startsWith("about:")
            if (stillBlank && !tab.failed) {
                update(id) { it.copy(failed = true, failedUrl = target, errorCode = 0, errorCategory = 0) }
            }
            clearPending(id)
            expectedLoads.remove(id)
            return
        }
        pendingLoadAttempts[id] = attempt
        android.util.Log.d("ZexIntent", "loadPending id=$id attempt=$attempt url=$target")
        runCatching { tab.session.loadUri(target) }
        if (id in pendingInitialLoads) schedulePendingLoad(id, PendingLoadRetryMillis)
    }

    private fun schedulePendingLoad(id: String, delayMillis: Long = 0L) {
        cancelPendingLoadCallback(id)
        val callback = Runnable {
            pendingLoadCallbacks.remove(id)
            loadPending(id)
        }
        pendingLoadCallbacks[id] = callback
        mainHandler.postDelayed(callback, delayMillis)
    }

    private fun cancelPendingLoadCallback(id: String) {
        pendingLoadCallbacks.remove(id)?.let { mainHandler.removeCallbacks(it) }
    }

    /**
     * 当前是否真的能上网。
     *
     * 只看 NET_CAPABILITY_INTERNET 不够：连着 WiFi 但出口不通、飞行模式下残留的
     * 网络对象都会让它返回 true，于是「加载失败」被当成「页面已加载完成」丢掉。
     * 必须要求系统验证过（VALIDATED）才算有网。
     */
    private fun hasInternet(): Boolean = runCatching {
        val cm = getApplication<Application>()
            .getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching false
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)

    private fun clearPending(id: String) {
        cancelPendingLoadCallback(id)
        pendingInitialLoads.remove(id)
        pendingLoadAttempts.remove(id)
    }

    /**
     * 延迟确认加载失败：等待可能的下载信号，避免下载场景误弹错误页。
     *
     * 延迟到期后再做一次实时校验：搜索站（如搜狗）结果页会不断触发后台跳转/重定向，
     * Gecko 可能因此报一次 abort，但主页面其实已经渲染完成。
     * 若到时页面已完整加载，就不能再把正常结果页换成错误页。
     */
    /** 断网、超时、连不上主机这类网络失败，必须无条件弹错误页 */
    private fun isNetworkFailure(errorCode: Int): Boolean = errorCode == WebRequestError.ERROR_OFFLINE ||
        errorCode == WebRequestError.ERROR_NET_TIMEOUT ||
        errorCode == WebRequestError.ERROR_CONNECTION_REFUSED ||
        errorCode == WebRequestError.ERROR_NET_RESET ||
        errorCode == WebRequestError.ERROR_NET_INTERRUPT ||
        errorCode == WebRequestError.ERROR_UNKNOWN_HOST ||
        // 实测：飞行模式下 DNS 解析失败上报 37，与上面的常量值不一定一致，按数值兜底
        errorCode == 37

    private fun scheduleFailure(id: String, uri: String?, errorCode: Int, errorCategory: Int) {
        cancelPendingFailure(id)
        val task = Runnable {
            pendingFailures.remove(id)
            val tab = _tabs.value.firstOrNull { it.id == id }
            // 断网、超时时 Gecko 同样会把进度跑到 100、PageStop 也报成功，和正常加载完完全全一样，
            // 「进度跑满」根本不能证明页面加载成功，只会把真正的失败吞成一张空白页。
            // 所以只有「确实能上网」且「不是网络类错误」时才允许按进度跳过，
            // 留给页面内推广跳转那种 abort 用，避免误报。
            if (hasInternet() && !isNetworkFailure(errorCode) && tab != null && !tab.loading &&
                tab.progress >= 100 && tab.url.startsWith("http") && !tab.failed
            ) {
                android.util.Log.d("ZexIntent", "skipFailure id=$id url=${tab.url} 页面已加载完成")
                return@Runnable
            }
            android.util.Log.d("ZexIntent", "showFailure id=$id uri=$uri code=$errorCode")
            update(id) { it.copy(failed = true, failedUrl = uri ?: it.url, errorCode = errorCode, errorCategory = errorCategory) }
        }
        pendingFailures[id] = task
        mainHandler.postDelayed(task, FailureConfirmDelayMillis)
    }

    /** 收到下载信号时取消待确认的失败，确保下载不会弹错误页 */
    private fun cancelPendingFailure(id: String) {
        pendingFailures.remove(id)?.let { mainHandler.removeCallbacks(it) }
    }

    /**
     * 判断两个地址是否指向同一份下载：忽略查询串与锚点的差异。
     * 刷新下载直链时 URL 可能与首次记录时略有出入（如追加的跟踪参数），
     * 按前缀比较足以避免误删记录。
     */
    private fun isSameDownloadTarget(current: String, pending: String): Boolean {
        if (current == pending) return true
        val a = current.substringBefore('?').substringBefore('#')
        val b = pending.substringBefore('?').substringBefore('#')
        return a == b
    }

    // GeckoView requires onNewSession to return a session that has NOT been opened yet;
    // GeckoView opens it itself. Opening it here throws AssertionError.
    private fun createNewSessionForUri(uri: String, incognito: Boolean): GeckoSession {
        val (session, id) = createSession(incognito)
        _tabs.value = _tabs.value + BrowserTab(id, session, incognito); _selectedId.value = id
        return session
    }

    private fun createSession(incognito: Boolean): Pair<GeckoSession, String> {
        val sessionSettings = GeckoSessionSettings.Builder()
            .usePrivateMode(incognito)
            // 广告拦截：开启时对该会话启用 GeckoView 原生追踪保护（拦截广告/追踪请求）
            .useTrackingProtection(browserSettings.adBlockEnabled)
            // 会话转为非活动（切换标签/离开浏览页）时也保持媒体播放，避免音频被打断
            .suspendMediaWhenInactive(false)
        if (incognito) {
            val contextId = incognitoContextId ?: UUID.randomUUID().toString().also { incognitoContextId = it }
            sessionSettings.contextId(contextId)
        }
        userAgentOverride(browserSettings)?.let(sessionSettings::userAgentOverride)
        val session = GeckoSession(sessionSettings.build())
        val id = UUID.randomUUID().toString()
        actionExtensions.values.forEach { attachSessionActionDelegate(it, session) }
        val connectionSecurity = ConnectionSecurityState()
        var httpLoadInProgress = false
        var httpLoadFailed = false
        var requestedAboutUrl: String? = null
        // 媒体播放委托：播放时启动前台服务 + 申请音频焦点，停止时释放（修复后台/锁屏音频断续）
        mediaPlayback.attach(session)
        session.setProgressDelegate(object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                val followsFailedHttpLoad = httpLoadFailed
                httpLoadFailed = false
                httpLoadInProgress = url.startsWith("http://", ignoreCase = true) ||
                    url.startsWith("https://", ignoreCase = true)
                val isRequestedAbout = url == requestedAboutUrl
                requestedAboutUrl = null
                // 只有真正开始加载「别的页面」时，才丢弃下载直链记录；
                // 若开始加载的正是这条下载直链本身（或刷新它），必须保留，
                // 否则用户取消一次下载弹窗后，刷新按钮就再也无法重新弹出窗口。
                if (url.startsWith("http")) {
                    clearPending(id)
                    val pendingDownload = pendingDownloads[id]
                    if (pendingDownload == null || !isSameDownloadTarget(url, pendingDownload)) {
                        pendingDownloads.remove(id)
                    }
                }
                android.util.Log.d("ZexIntent", "onPageStart id=$id url=$url")
                // 页面已真正开始加载，待加载重试链必须立即停止。
                // 否则它会在 400ms 后再次 loadUri，把正在进行的重定向链条打断，
                // 表现为搜索后停在空白页。http(s) 和扩展页开始加载时清除，
                // 会话初挂载时的 about:blank 不能中断重试。
                // 只有真正的 http(s) 加载才算「新一次导航」，才作废上一次的失败确认。
                // 加载失败后 Gecko 会自己导航到 about:blank，那一次不能取消待确认的失败，
                // 否则 900ms 的确认计时被清掉，错误页永远不出现，用户看到的是一张空白页。
                if (url.startsWith("http")) {
                    clearPending(id)
                    cancelPendingFailure(id)
                    expectedLoads.remove(id)
                    lastRealUrls[id] = url
                } else if (url.startsWith("moz-extension://", ignoreCase = true)) {
                    clearPending(id)
                    expectedLoads.remove(id)
                } else if (url.startsWith("about:") && id !in pendingInitialLoads) {
                    // 有待加载地址时，初始空白页不能中断重试；若始终未开始加载，由重试耗尽判定失败。
                    // 期望加载某个地址，结果会话被退回 about:blank：这就是加载失败，
                    // 但 Gecko 不会补一次 onLoadError。这里直接判定，避免一直空白。
                    val expectedLoad = expectedLoads.remove(id)
                    val offline = !isRequestedAbout && !hasInternet()
                    // http 的 PageStart 会把期望地址消费掉，只有「上一次 http 加载确实失败」
                    // 时，才允许退回 about:blank 时拿最后真实地址兜底。
                    val expected = if (isRequestedAbout) null else
                        expectedLoad ?: lastRealUrls[id]?.takeIf { followsFailedHttpLoad && offline }
                    if (isRequestedAbout) cancelPendingFailure(id)
                    if (expected != null) {
                        cancelPendingFailure(id)
                        update(id) { tab ->
                            if (tab.failed) tab else tab.copy(
                                failed = true,
                                failedUrl = expected,
                                errorCode = if (offline) WebRequestError.ERROR_OFFLINE else 0,
                                errorCategory = if (offline) WebRequestError.ERROR_CATEGORY_NETWORK else 0,
                                loading = false,
                                progress = 0
                            )
                        }
                        return
                    }
                }
                update(id) { tab ->
                    // 加载失败后 Gecko 会导航到 about:blank 之类的内部页；
                    // 此时必须保留 failed 与失败网址，否则错误页会被冲掉、变成空白页。
                    if (tab.restrictedEngine != null) tab
                    else if (url.startsWith("about:") && tab.failed && !isRequestedAbout) tab.copy(loading = true, risk = connectionSecurity.onPageStart(tab.url))
                    else tab.copy(url = url, risk = connectionSecurity.onPageStart(url), loading = true, failed = false, failedUrl = "", errorCode = 0, errorCategory = 0, progress = 0)
                }
            }
            override fun onPageStop(session: GeckoSession, success: Boolean) {
                val stoppedHttpLoad = httpLoadInProgress
                httpLoadInProgress = false
                httpLoadFailed = false
                update(id) { it.copy(loading = false, progress = if (success) 100 else it.progress) }
                if (success) {
                    cancelPendingFailure(id)
                    if (!incognito) saveHistory(id)
                } else {
                    val tab = _tabs.value.firstOrNull { it.id == id }
                    // 已收到下载信号（onExternalResponse）时忽略此次 abort，不弹错误页
                    val isDownloadAbort = pendingDownloads[id] != null
                    // 当前标签停留在被拒绝的外部应用链接上时同样不算失败：
                    // 搜狗等搜索页会自动尝试跳 App，此时当前页仍是正常的结果页，不能换成错误页
                    val currentUrl = tab?.url.orEmpty()
                    val isBlockedExternal = currentUrl.isNotBlank() && isBlockedExternal(id, currentUrl)
                    val isPendingBlank = id in pendingInitialLoads &&
                        (currentUrl.isBlank() || currentUrl.startsWith("about:"))
                    if (!isDownloadAbort && !isBlockedExternal && !isPendingBlank) {
                        httpLoadFailed = stoppedHttpLoad
                        scheduleFailure(id, tab?.url, 0, 0)
                    }
                }
            }
            override fun onProgressChange(session: GeckoSession, progress: Int) = update(id) { it.copy(progress = progress) }
            override fun onSecurityChange(session: GeckoSession, securityInfo: GeckoSession.ProgressDelegate.SecurityInformation) {
                // 证书与混合内容状态由 Gecko 判定，比自己去解析 URL 可靠
                val mixedActive = securityInfo.mixedModeActive
                val mixedPassive = securityInfo.mixedModePassive
                val hasCert = securityInfo.certificate != null
                val secure = securityInfo.isSecure && !securityInfo.isException
                update(id) { tab ->
                    // A blocked fake-site page owns its risk; Gecko may still report the previous page.
                    if (tab.fakeSite != null) tab else tab.copy(
                        risk = connectionSecurity.onSecurityChange(
                            securityOrigin = securityInfo.origin,
                            isSecure = secure,
                            mixedActive = mixedActive,
                            mixedPassive = mixedPassive,
                            hasCertificate = hasCert,
                            // 传入 GeckoView 自己的常量，不靠硬编码数值
                            contentLoaded = GeckoSession.ProgressDelegate.SecurityInformation.CONTENT_LOADED
                        )
                    )
                }
            }
        })
        session.setContentDelegate(object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) { update(id) { it.copy(title = title?.takeIf(String::isNotBlank) ?: it.title) } }
            override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                // 收到下载信号：立即取消可能已排队的「加载失败」，避免下载时误弹错误页
                cancelPendingFailure(id)
                // 网页本身也可能被当成外部响应（带 Content-Disposition 的 HTML），
                // 照单全收会出现一个点下去没有文件的「下载」，必须先判掉。
                if (!isRealFileDownload(response)) {
                    android.util.Log.d("ZexIntent", "ignoreNonFileResponse uri=${response.uri} type=${response.headers["Content-Type"]}")
                    return
                }
                pendingDownloads[id] = response.uri
                clearPending(id)
                notifyExternalDownload(response.uri)
            }

            /**
             * 长按链接/图片/媒体时触发。
             *
             * 只处理带链接的情况：长按纯文本由 SelectionActionDelegate 负责，
             * 两者同时弹面板会互相盖住。
             */
            override fun onContextMenu(
                session: GeckoSession,
                screenX: Int,
                screenY: Int,
                element: GeckoSession.ContentDelegate.ContextElement
            ) {
                val link = element.linkUri?.takeIf { it.isNotBlank() } ?: return
                val handler = linkMenuHandler ?: return
                handler(link, element.linkText?.takeIf { it.isNotBlank() } ?: element.title, incognito)
            }
        })
        val documentPrompts = documentPromptDelegate({ filePickerHandler }, { choicePromptHandler })
        session.setPromptDelegate(object : GeckoSession.PromptDelegate by documentPrompts {
            /** alert()：纯提示，只能确认或关闭 */
            override fun onAlertPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.AlertPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                val handler = alertPromptHandler
                if (handler == null) {
                    result.complete(prompt.dismiss())
                    return result
                }
                // 官方文档明确 AlertPrompt「只能被关闭，不能被确认」，这里统一 dismiss
                handler(AlertPromptData(prompt.message.orEmpty(), AlertPromptKind.ALERT, null)) { _, _ ->
                    result.complete(prompt.dismiss())
                }
                return result
            }

            /** confirm()：两个按钮，返回值决定 confirm() 的布尔结果 */
            override fun onButtonPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.ButtonPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                val handler = alertPromptHandler
                if (handler == null) {
                    result.complete(prompt.dismiss())
                    return result
                }
                handler(AlertPromptData(prompt.message.orEmpty(), AlertPromptKind.CONFIRM, null)) { ok, _ ->
                    result.complete(
                        if (ok) {
                            prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.POSITIVE)
                        } else {
                            prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.NEGATIVE)
                        }
                    )
                }
                return result
            }

            /** prompt()：带输入框，确认时把文本回传给网页 */
            override fun onTextPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.TextPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                val handler = alertPromptHandler
                if (handler == null) {
                    result.complete(prompt.dismiss())
                    return result
                }
                handler(AlertPromptData(prompt.message.orEmpty(), AlertPromptKind.TEXT, prompt.defaultValue)) { ok, input ->
                    result.complete(if (ok) prompt.confirm(input.orEmpty()) else prompt.dismiss())
                }
                return result
            }
        })
        session.setSelectionActionDelegate(object : GeckoSession.SelectionActionDelegate {
            // 网站请求读取剪贴板：交由界面层弹出询问框（按站点永久记住允许/拒绝），再回传结果。
            override fun onShowClipboardPermissionRequest(
                session: GeckoSession,
                permission: GeckoSession.SelectionActionDelegate.ClipboardPermission
            ): GeckoResult<AllowOrDeny> {
                val result = GeckoResult<AllowOrDeny>()
                val handler = clipboardReadHandler
                if (handler == null) {
                    result.complete(AllowOrDeny.DENY)
                    return result
                }
                handler(permission.uri) { allow ->
                    result.complete(if (allow) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
                }
                return result
            }

            /**
             * 网页里有文本被选中（或输入框光标被点开）时触发。
             *
             * 这个版本的回调不再传动作数组，改为从 selection.availableActions 里读；
             * 执行动作同样走 selection.execute(id)。没有界面层接手时主动 hide，
             * 否则 Gecko 会一直等着，下一次选择不会再次回调。
             */
            override fun onShowActionRequest(
                session: GeckoSession,
                selection: GeckoSession.SelectionActionDelegate.Selection
            ) {
                val actions = selection.availableActions.toList()
                val handler = selectionActionHandler
                if (handler == null || actions.isEmpty()) {
                    runCatching { selection.hide() }
                    return
                }
                handler(actions) { action -> runCatching { selection.execute(action) } }
            }

            /** 网页收回选择（滚动、点击别处、选择变化）时收起面板 */
            override fun onHideAction(session: GeckoSession, reason: Int) {
                selectionHideHandler?.invoke()
            }
        })
        session.setPermissionDelegate(object : GeckoSession.PermissionDelegate {
            // 网页发起麦克风/摄像头等媒体请求时触发，转发给界面层去申请系统运行时权限
            override fun onMediaPermissionRequest(
                session: GeckoSession,
                uri: String,
                video: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                audio: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                callback: GeckoSession.PermissionDelegate.MediaCallback
            ) {
                // 策略由界面层处理（始终拒绝直接回绝、始终允许直接放行、每次询问先弹窗）
                val handler = mediaPermissionHandler
                if (handler != null && audio != null && audio.isNotEmpty()) handler(uri, audio, callback) else callback.reject()
            }
        })
        session.setNavigationDelegate(object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(session: GeckoSession, url: String?, permissions: List<GeckoSession.PermissionDelegate.ContentPermission>, hasUserGesture: Boolean) {
                if (url != null) {
                    android.util.Log.d("ZexIntent", "onLocationChange id=$id url=$url")
                    if (url.startsWith("http")) lastRealUrls[id] = url
                    update(id) { tab ->
                        if (tab.restrictedEngine != null || (url.startsWith("about:") && tab.failed)) tab
                        else tab.copy(url = url, risk = connectionSecurity.onLocationChange(url))
                    }
                }
            }
            // 记录失败的具体错误码与分类，供错误页展示原因；返回 null 表示不自定义错误页，交回 Gecko 默认处理。
            override fun onLoadError(session: GeckoSession, uri: String?, error: WebRequestError): GeckoResult<String>? {
                android.util.Log.d("ZexIntent", "onLoadError id=$id uri=$uri code=${error.code} category=${error.category}")
                // 已收到下载信号时，Gecko 会因导航被下载接管而回调 onLoadError，
                // 这并非真正的加载失败，不能弹错误页。
                val pendingDownload = pendingDownloads[id]
                val isDownloadAbort = pendingDownload != null && (uri == null || isSameDownloadTarget(uri, pendingDownload))
                // 被我们主动拒绕的外部应用导航同样不是失败，否则当前页面会被错误页覆盖
                val isBlockedExternal = uri != null && isBlockedExternal(id, uri)
                if (!isDownloadAbort && !isBlockedExternal) {
                    // 真正的网络错误：先停掉首屏重试链。
                    // 那条链每 400ms 重新 loadUri 一次，每次失败都会让 scheduleFailure 重新计时，
                    // 断网时会把 900ms 的确认延迟不断往后推，最坏要 8 秒以上才弹出错误页，
                    // 用户看到的就是「页面一直空白，没有报错页」。
                    // 与 onLoadRequest 一样精确匹配 URL，避免清除另一个待加载地址。
                    // uri 可能为 null（DNS 直接失败等）：此时无法与待加载地址比对，
                    // 但只要还有待加载项，这次失败就属于它。不清掉的话重试链会继续，
                    // 每次失败都把 900ms 的确认计时重置，错误页永远不出现，
                    // 用户看到的就是「一直空白，没有报错页」。
                    val pendingTarget = pendingInitialLoads[id]
                    if (pendingTarget != null && (uri == null || uri == pendingTarget)) clearPending(id)
                    scheduleFailure(id, uri ?: pendingTarget, error.code, error.category)
                }
                return null
            }
            override fun onLoadRequest(session: GeckoSession, request: GeckoSession.NavigationDelegate.LoadRequest): GeckoResult<AllowOrDeny>? {
                // 下载交给 Gecko 自己判断（onExternalResponse）：
                // 很多站点的下载地址先 302 到验证/登录页，按后缀提前拒绝会让验证页根本加载不出来。
                val uri = request.uri

                // addons.mozilla.org 的「添加到 Firefox」最终会导航到一个 .xpi 地址。
                // 这里拦下来直接交给扩展控制器安装，而不是让 Gecko 当成普通下载，
                // 否则用户点完只会得到一个文件，还得自己找地方装。
                if ((uri.startsWith("https://") || uri.startsWith("http://")) &&
                    Uri.parse(uri).path?.endsWith(".xpi", ignoreCase = true) == true
                ) {
                    // 交给界面下载并弹确认面板：直接静默安装的话，
                    // 用户看不到来源与体积，也没有取消的机会
                    onExtensionInstallRequest(uri)
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }

                // 国内搜索引擎：先拦下来做隐私确认，用户确认后才放行。
                // 覆盖点链接、重定向、脚本跳转等不走地址栏的路径。
                // 已确认过该主机的，后续导航（翻页、动态跳转）一律直接放行。
                if (!isSearchHostConfirmed(uri, id)) MainlandSearchEngines.match(uri)?.let { hit ->
                    if (pendingInitialLoads[id] == uri) clearPending(id)
                    update(id) {
                        it.copy(
                            url = uri,
                            loading = false,
                            progress = 0,
                            failed = false,
                            failedUrl = "",
                            beforeRestrictedUrl = if (it.restrictedEngine == null) it.url else it.beforeRestrictedUrl,
                            restrictedEngine = hit
                        )
                    }
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }

                // 假冒站点：同样是硬拦截，且优先于受限引擎判定，
                // 避免 micyou.cn 这类站被当成普通网页加载。
                FakeSites.match(uri)?.let { hit ->
                    if (pendingInitialLoads[id] == uri) clearPending(id)
                    update(id) {
                        it.copy(
                            url = uri,
                            loading = false,
                            progress = 0,
                            failed = false,
                            failedUrl = "",
                            restrictedEngine = null,
                            beforeRestrictedUrl = "",
                            // 同时刷新扫描结论：地址栏护盾读的是 risk，
                            // 不一起设就会在禁止访问页上仍显示「安全」
                            risk = SecurityScanner.assessUrl(uri),
                            fakeSite = hit
                        )
                    }
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }

                // 风险站点拦截：检查所有顶层导航，包括自动跳转和重定向，不拦子帧。
                if (riskyNavigationGate.shouldBlock(id, uri, true, securityMode)) {
                    // A denied initial load must not be retried while the warning is pending.
                    if (pendingInitialLoads[id] == uri) clearPending(id)
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }

                // 外部应用 scheme：只有用户真的点了链接才值得询问。
                // 搜索站的结果页常带自动跳转的推广链接（如 sogou://），
                // 若连它们也弹窗，用户搜索一会儿就会被莫名其妙地问「是否打开外部应用」。
                val userInitiated = request.hasUserGesture || request.isDirectNavigation
                if (uri.isExternalAppUri()) {
                    // 无论是否询问，都要登记：拒绝后 Gecko 会回 onLoadError，
                    // 没登记就会被当成加载失败，把用户从当前页面踢到错误页。
                    markBlockedExternal(id, uri)
                    if (userInitiated) requestExternalApp(uri)
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                // A requested internal page is a navigation, even without a user gesture.
                if (request.target == GeckoSession.NavigationDelegate.TARGET_WINDOW_CURRENT) {
                    requestedAboutUrl = uri.takeIf { it.startsWith("about:") }
                }
                // 正常导航时清掉旧的提示态（搜索引擎/假冒），否则旧提示会盖在新页面上
                if (userInitiated) update(id) {
                    if (it.restrictedEngine != null || it.fakeSite != null) {
                        it.copy(restrictedEngine = null, beforeRestrictedUrl = "", fakeSite = null)
                    } else it
                }
                return null
            }
            override fun onSubframeLoadRequest(session: GeckoSession, request: GeckoSession.NavigationDelegate.LoadRequest): GeckoResult<AllowOrDeny>? {
                // 假冒站点：子帧也一律拒，无法通过 iframe 嵌入绕过
                if (FakeSites.match(request.uri) != null) {
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                // 已确认过该主机的子帧也放行，否则确认后页面里的搜索框（常为 iframe）
                // 或 360 这类动态加载的结果页会加载不出来，看起来像确认按钮无效。
                if (!isSearchHostConfirmed(request.uri, id) && MainlandSearchEngines.match(request.uri) != null) {
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                return null
            }
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) = update(id) { it.copy(canGoBack = canGoBack) }
            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) = update(id) { it.copy(canGoForward = canGoForward) }
            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                if (uri.isExternalAppUri()) { markBlockedExternal(id, uri); return null }
                return GeckoResult.fromValue(createNewSessionForUri(uri, incognito))
            }
        })
        return session to id
    }

    fun select(id: String) { _selectedId.value = id }
    private fun clearTabState(id: String) {
        _tabs.value.firstOrNull { it.id == id }?.let { tab ->
            sessionActions.remove(tab.session)
            actionExtensions.values.forEach { extension ->
                runCatching { tab.session.webExtensionController.setActionDelegate(extension, null) }
            }
        }
        clearPending(id)
        riskyNavigationGate.dismiss(id)
        sessionAttachments.remove(id)
        cancelPendingFailure(id)
        pendingDownloads.remove(id)
        blockedExternalUris.remove(id)
        // 标签已销毁，它记录的搜索引擎确认状态也一并丢掉：
        // 否则同 id 永不复用但仍会残留，且语义上“关标签 = 结束这次浏览”
        confirmedSearchHosts.remove(id)
        expectedLoads.remove(id)
        lastRealUrls.remove(id)
    }

    fun close(id: String) {
        clearTabState(id)
        val closing = _tabs.value.firstOrNull { it.id == id }
        runCatching { closing?.session?.close() }
        _tabs.value = _tabs.value.filterNot { it.id == id }
        clearIncognitoContextIfEmpty()
        // 选中项优先落在同类型标签上：无痕标签关完后不能直接跳到普通标签，
        // 那会让用户以为「无痕标签变成了普通标签」。同类也没有后才回退到剩余任一标签。
        val sameKind = _tabs.value.lastOrNull { it.incognito == (closing?.incognito ?: false) }
        _selectedId.value = (sameKind ?: _tabs.value.lastOrNull())?.id
    }
    // 仅关闭普通标签，不动无痕标签。
    // 不再自动补空白标签：真的关空后由界面层展示「暂无标签」。
    fun closeAllNormal() {
        _tabs.value.filter { !it.incognito }.forEach { tab ->
            clearTabState(tab.id)
            runCatching { tab.session.close() }
        }
        _tabs.value = _tabs.value.filter { it.incognito }
        _selectedId.value = _tabs.value.lastOrNull()?.id
    }
    fun closeAllIncognito() {
        _tabs.value.filter { it.incognito }.forEach { tab ->
            clearTabState(tab.id)
            runCatching { tab.session.close() }
        }
        _tabs.value = _tabs.value.filterNot { it.incognito }
        purgeIncognitoContext()
        // 与前两处保持一致：不再自动补空白标签，由界面层按空态处理
        _selectedId.value = _tabs.value.lastOrNull()?.id
    }
    // 退出无痕浏览：彻底关闭全部无痕标签并清除其 Cookie/缓存，普通标签不受影响
    fun exitIncognito() {
        val incognitoTabs = _tabs.value.filter { it.incognito }
        if (incognitoTabs.isEmpty()) {
            // 标签可能已经在 close() 里逐个关完，此时仍要确保存储上下文被清掉，
            // 不能因为「没有无痕标签」就直接返回。
            purgeIncognitoContext()
            return
        }
        incognitoTabs.forEach { tab ->
            clearTabState(tab.id)
            runCatching { tab.session.close() }
        }
        _tabs.value = _tabs.value.filterNot { it.incognito }
        purgeIncognitoContext()
        // 调用方（首页退出无痕、标签页退出全部）都会回首页，这里不再补空白标签
        _selectedId.value = _tabs.value.lastOrNull()?.id
    }

    /**
     * 清除无痕存储上下文里的全部数据。
     *
     * 必须在主线程调用：GeckoRuntime.getStorageController() 带 @UiThread 断言，
     * 从 IO 线程访问会直接抛 IllegalThreadStateException 闪退（已有线上崩溃记录）。
     * 这里先切到 Main 拿到 controller 并发出清除请求，再回到应用级协程记录失败，
     * 保证即使 ViewModel 被销毁也能记下异常。
     */
    private fun purgeIncognitoContext() {
        if (_extensionPageSession.value?.settings?.usePrivateMode == true) closeExtensionPage()
        backgroundExtensionPages.filter { it.settings.usePrivateMode }.forEach(::closeDedicatedExtensionSession)
        val contextId = incognitoContextId ?: return
        incognitoContextId = null
        applicationScope.launch {
            runCatching {
                withContext(Dispatchers.Main) {
                    runtime.storageController.clearDataForSessionContext(contextId)
                }
            }.onFailure {
                // 清除失败时记入崩溃日志，便于排查残留数据问题；不向用户弹窗避免干扰
                // 不能用 application：AndroidViewModel 的 application 属性是 private，
                // 构造函数参数同名也不在方法作用域内，统一走 getApplication()
                CrashReporter.record(getApplication(), it)
            }
        }
    }
    fun toggleDesktopUserAgent() {
        val desktopUA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
        val isDesktop = selected?.session?.settings?.userAgentOverride?.contains("X11") == true
        selected?.session?.settings?.let { s ->
            s.setUserAgentOverride(if (isDesktop) userAgentOverride(browserSettings) else desktopUA)
        }
        selected?.session?.reload()
    }

    fun applyForceDark(dark: Boolean, force: Boolean) {
        runCatching {
            // 应用深色主题时向网页传入深色偏好（未适配的网页由内置扩展强制暗化）；
            // 浅色主题时传入浅色偏好，避免浅色应用里出现深色网页。
            val scheme = if (dark) GeckoRuntimeSettings.COLOR_SCHEME_DARK else GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
            // 强制暗化仅在「应用深色主题 + 开启强制适配」时生效；
            // 关闭开关后必须真正停用内置扩展，否则网页仍会被强制暗化（历史遗留问题）。
            val forceDarkEnabled = dark && force
            val schemeChanged = lastColorScheme != scheme
            val forceDarkChanged = lastForceDark != forceDarkEnabled
            runtime.settings.setPreferredColorScheme(scheme)
            forceDarkApplication().setForceDarkExtensionEnabled(forceDarkEnabled)
            if (schemeChanged || forceDarkChanged) {
                lastColorScheme = scheme
                lastForceDark = forceDarkEnabled
                // 扩展的启用/停用需重新加载页面才能生效
                _tabs.value.forEach { tab -> runCatching { tab.session.reload() } }
            }
        }
    }

    /**
     * 应用 HTTPS-Only 设置到 Gecko 运行时。
     *
     * 用 GeckoView 原生能力（setAllowInsecureConnections）：
     * - 关闭 → ALLOW_ALL（允许所有非 HTTPS 连接）
     * - 仅隐私标签页 → HTTPS_ONLY_PRIVATE
     * - 所有标签页 → HTTPS_ONLY
     */
    fun applyHttpsOnly(enabled: Boolean, mode: String) {
        val level = when {
            !enabled -> GeckoRuntimeSettings.ALLOW_ALL
            mode == "private" -> GeckoRuntimeSettings.HTTPS_ONLY_PRIVATE
            else -> GeckoRuntimeSettings.HTTPS_ONLY
        }
        runCatching { runtime.settings.setAllowInsecureConnections(level) }
    }

    /**
     * 应用「广告拦截」设置。
     *
     * 双层防护：
     * 1) 请求层：更新 GeckoView 反跟踪类别（关闭时置为 NONE），
     *    并同步每个已有会话的 useTrackingProtection（新建会话在 createSession 中已按设置设置）；
     * 2) 展示层：启用/停用内置 zex_adblock 扩展，用 CSS 隐藏网络层拦不到的常见内联广告位。
     *
     * 会话设置变更需重载页面才能生效，所以状态真正变化时对所有标签页 reload 一次。
     */
    fun applyAdBlock(enabled: Boolean) {
        val categories = if (enabled) {
            ContentBlocking.AntiTracking.AD or
                ContentBlocking.AntiTracking.ANALYTIC or
                ContentBlocking.AntiTracking.SOCIAL or
                ContentBlocking.AntiTracking.CRYPTOMINING
        } else {
            ContentBlocking.AntiTracking.NONE
        }
        runCatching { runtime.settings.contentBlocking.setAntiTracking(categories) }
        // 拦截数据库始终开启：关闭拦截后仍要能读到历史累计值（它只记录拦截事件的汇总，
        // 不记录访问内容），否则用户一关开关次数就归零，看起来像数据丢了
        runCatching { runtime.settings.contentBlocking.setContentBlockingDatabaseStatus(true) }
        runCatching { (getApplication<Application>() as ZeviApplication).setAdBlockExtensionEnabled(enabled) }

        var changed = false
        _tabs.value.forEach { tab ->
            runCatching {
                if (tab.session.settings.useTrackingProtection != enabled) {
                    tab.session.settings.setUseTrackingProtection(enabled)
                    changed = true
                }
            }
        }
        if (changed) {
            _tabs.value.forEach { tab -> runCatching { tab.session.reload() } }
        }
    }

    /**
     * 读取累计拦截次数（真实数据）。
     *
     * 数据来自 GeckoView 的拦截数据库（contentBlockingDatabase）：每次真正拦下广告/追踪请求，
     * Gecko 会记一条事件，这里只做汇总读取，不自己计数——否则刷新页面、撤销拦截等
     * 情形都会让自己维护的计数器失真。
     */
    fun loadBlockedCount(onResult: (Result<Long>) -> Unit) {
        runCatching {
            runtime.contentBlockingController.sumAllTrackingDbEvents()
                .accept({ total: Int? ->
                    onResult(
                        if (total != null) Result.success(total.toLong())
                        else Result.failure(IllegalStateException("Missing blocked count"))
                    )
                }, { error ->
                    onResult(Result.failure(error ?: IllegalStateException("Blocked count query failed")))
                })
        }.onFailure { onResult(Result.failure(it)) }
    }

    fun applyCurrentUserAgentToSelected() {
        val ua = userAgentOverride(browserSettings)
        // 仅当 UA 真正变化时才重新加载，避免无谓刷新打断正在播放的音频
        if (ua == lastUserAgent) return
        lastUserAgent = ua
        selected?.let { tab ->
            runCatching { tab.session.settings?.setUserAgentOverride(ua) }
            // 该标签正等待外部链接首次加载（会话尚未/刚挂载）时不能 reload：
            // 此时会话内容仍为 about:blank，reload 会打断 pendingInitialLoads 的加载重试，
            // 表现为自定义 UA 下从外部应用打开链接只停在空白页。
            if (!pendingInitialLoads.containsKey(tab.id)) runCatching { tab.session.reload() }
        }
    }
    /**
     * 加载一个地址（地址栏、首页搜索、外部链接共用）。
     *
     * 不能直接调 loadUri：首页搜索时浏览页还没组合，
     * GeckoView 尚未通过 setSession 挂到会话上，此时 loadUri 会被静默丢弃，
     * 表现为「搜索后直接是一个空白页」，且因为是竞态（渲染与挂载先后不定）只有概率出现。
     * 解法：视图已通过 onSessionAttached 声明就绪时才直接加载，
     * 否则先入队，等挂载回调到来时由重试链控制加载时机。
     */
    fun load(input: String, tab: BrowserTab? = selected) {
        val target = normalize(input)
        // An explicit navigation targets the selected session, including private sessions.
        val targetTab = tab ?: if (_tabs.value.isEmpty()) {
            newTab()
            selected
        } else null
        targetTab ?: return
        // 假冒站点：硬拦截，不发请求。优先于其它判定，
        // 因为这类站点不管从哪个入口进入都不应该被加载。
        FakeSites.match(target)?.let { hit ->
            clearPending(targetTab.id)
            cancelPendingFailure(targetTab.id)
            update(targetTab.id) {
                it.copy(
                    url = target,
                    loading = false,
                    progress = 0,
                    failed = false,
                    failedUrl = "",
                    restrictedEngine = null,
                    beforeRestrictedUrl = "",
                    // 同上：护盾与详情弹窗都依赖 risk
                    risk = SecurityScanner.assessUrl(target),
                    fakeSite = hit
                )
            }
            return
        }
        // 国内搜索引擎：不发请求，先把标签置为隐私确认态。
        // 放在发请求之前，保证在用户确认前不会先发出一轮请求。
        // 已确认过该主机的直接放行：翻页、360 这类动态跟随的结果页
        // 会不断产生新 URL，否则每翻一页都弹一次确认。
        if (!isSearchHostConfirmed(target, targetTab.id)) MainlandSearchEngines.match(target)?.let { hit ->
            clearPending(targetTab.id)
            cancelPendingFailure(targetTab.id)
            update(targetTab.id) {
                it.copy(
                    url = target,
                    loading = false,
                    progress = 0,
                    failed = false,
                    failedUrl = "",
                    beforeRestrictedUrl = if (it.restrictedEngine == null) it.url else it.beforeRestrictedUrl,
                    restrictedEngine = hit
                )
            }
            return
        }
        cancelPendingFailure(targetTab.id)
        // 正常导航时清掉旧的提示态（受限/假冒），否则旧提示会盖在新页面上
        update(targetTab.id) {
            if (it.restrictedEngine != null || it.fakeSite != null) {
                it.copy(restrictedEngine = null, beforeRestrictedUrl = "", fakeSite = null)
            } else it
        }
        if (sessionAttachments[targetTab.id] == true) {
            // Stop any earlier retry from replacing this explicit navigation.
            clearPending(targetTab.id)
            expectedLoads[targetTab.id] = target
            runCatching { targetTab.session.loadUri(target) }
            return
        }
        // 视图尚未挂载：交给待加载重试链，它会在 onPageStart 后自行停止
        expectedLoads[targetTab.id] = target
        pendingInitialLoads[targetTab.id] = target
        pendingLoadAttempts.remove(targetTab.id)
        schedulePendingLoad(targetTab.id)
    }
    /** Home searches use a normal blank tab or create a new normal tab. */
    fun loadFromHome(input: String) {
        val blankNormal = _tabs.value.singleOrNull {
            canReuseBlankTab(it.url, it.incognito, requestedIncognito = false, hasPendingLoad = it.id in pendingInitialLoads)
        }
        val targetTab = if (blankNormal != null) {
            _selectedId.value = blankNormal.id
            blankNormal
        } else {
            newTab()
            selected
        }
        load(input, targetTab)
    }
    fun back(onHome: () -> Unit) {
        val tab = selected ?: return
        if (tab.restrictedEngine != null) {
            val previousUrl = tab.beforeRestrictedUrl
            update(tab.id) { it.copy(url = previousUrl, restrictedEngine = null, beforeRestrictedUrl = "") }
            if (previousUrl.isBlank() || previousUrl == "about:blank") onHome()
        } else if (tab.fakeSite != null) {
            // 禁止访问页没有“上一条真实页面”可回（它可能在首屏就被拦），
            // 统一交给调用方回首页，避免停在被拦地址上
            update(tab.id) { it.copy(fakeSite = null) }
            onHome()
        } else tab.session.goBack()
    }; fun forward() { selected?.session?.goForward() }

    /**
     * 该地址所属的搜索引擎是否已被用户确认过。
     *
     * 按「引擎」而非完整 URL 判定：搜索页翻页、360 这类动态跟随的结果页
     * 会持续产生新 URL，按完整 URL 放行会导致每一页都重新弹确认；
     * 同时又按引擎归并（www / m / 裸域 算同一个），避免切到同一引擎的
     * 移动版入口时再弹一次。
     * 解析不出引擎时返回 false（宁可多提醒一次，也不默认放行）。
     */
    private fun isSearchHostConfirmed(url: String, tabId: String): Boolean {
        val key = MainlandSearchEngines.engineKey(url) ?: return false
        return confirmedSearchHosts[tabId]?.contains(key) == true
    }

    /**
     * 用户在隐私确认页选择「继续访问」。
     *
     * 只在当前标签内记住该引擎：同标签的后续导航（翻页、动态跳转、
     * www / m 切换、子帧）不再提醒；
     * 新开标签或关闭后重新打开同一引擎，仍会重新提醒。
     */
    fun continueToRestricted(url: String) {
        val tab = selected ?: return
        MainlandSearchEngines.engineKey(url)?.let { key ->
            confirmedSearchHosts.getOrPut(tab.id) { mutableSetOf() }.add(key)
        }
        update(tab.id) { it.copy(restrictedEngine = null, beforeRestrictedUrl = "") }
        load(url, tab)
    }
    fun reload() {
        val tab = selected ?: return
        // 假冒站点：刷新不重发，保持禁止访问页
        if (tab.fakeSite != null) return
        // 国内搜索引擎：不能走 session.reload()（会把地址重新发一次而绕过确认），
        // 而是重新走 load，由它再次弹确认页。
        if (tab.restrictedEngine != null) {
            load(tab.url, tab)
            return
        }
        // 手动重试时先清掉待确认失败，避免旧计时器在新一次加载过程中再次弹出错误页
        cancelPendingFailure(tab.id)
        val pending = pendingDownloads[tab.id]
        val retryUrl = if (tab.failed) {
            tab.failedUrl.takeIf { it.isNotBlank() }
                ?: lastRealUrls[tab.id]?.takeIf { tab.url.startsWith("about:") }
        } else null
        // 标签地址是下载直链（未被加载成页面、会被 onLoadRequest 拒绝）时，刷新按钮改为手动重新触发下载弹窗：
        // 既避免自动重试导致「点取消后反复弹出」，也避免一次性弹框被取消后「再也弹不出来」。
        if (pending != null) {
            notifyExternalDownload(pending)
        } else if (retryUrl != null) {
            // 加载失败后 Gecko 已把会话地址改成 about:blank，直接 reload 只会重载空白页；
            // 必须重新加载失败的原始网址，否则错误页里的「重新加载」和工具栏重试都会变白屏。
            expectedLoads[tab.id] = retryUrl
            tab.session.loadUri(retryUrl)
        } else {
            tab.session.reload()
        }
    }
    /** 立即停止当前标签的加载（用于加载中的工具栏按钮，避免用户卡在加载状态） */
    fun stopLoading() { selected?.session?.stop() }
    /**
     * 加入下载队列（与网页下载、外链下载同一套后台下载体系）。
     * 下载记录 id 通过 [onEnqueued] 回调返回，便于调用方跟踪进度（不阻塞界面线程）。
     */
    fun enqueueDownload(url: String, fileName: String, expectedHash: String, onEnqueued: (String) -> Unit = {}) {
        selected?.let { tab -> if (pendingDownloads[tab.id] == url) pendingDownloads.remove(tab.id) }
        viewModelScope.launch {
            val id = runCatching {
                downloadScheduler.enqueue(
                    url, fileName, expectedHash,
                    browserSettings.downloadDirectoryMode == "external",
                    browserSettings.externalDownloadTreeUri
                )
            }.getOrNull()
            if (id != null) onEnqueued(id)
        }
    }
    fun cancelDownload(id: String) { viewModelScope.launch { downloadScheduler.cancel(id) } }
    /**
     * 取消推荐页的下载：按下载地址定位任务并清掉半成品与记录。
     * 不用记录 Id——入队是异步的，弹窗刚打开时 Id 可能还没回填。
     */
    fun cancelAndRemoveDownloadByUrl(url: String) {
        viewModelScope.launch {
            val record = database.downloadDao().findBySourceUrl(url) ?: return@launch
            downloadScheduler.cancel(record.id)
            downloadScheduler.delete(record.id, record.targetUri, deleteFile = false)
        }
    }
    fun pauseDownload(id: String) { viewModelScope.launch { downloadScheduler.pause(id) } }
    /** 继续用暂停的下载；记录已不存在时提示重新下载 */
    fun resumeDownload(id: String) {
        viewModelScope.launch {
            if (!downloadScheduler.resume(id)) {
                android.widget.Toast.makeText(getApplication(), getApplication<Application>().getString(R.string.dl_err_no_resume), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    /**
     * 重试一条已取消或已失败的下载。
     *
     * 走「删旧建新」而不是续传：取消时文件已被删、失败时内容不完整，
     * 拼起来比重新下一遍风险还高。旧记录在新任务成功入队后才清，
     * 所以列表里不会出现两条同名条目，也不会因为入队失败而连记录都没了。
     * 不复用旧文件：取消时文件已被删、失败时内容不完整。
     */
    fun retryDownload(id: String) {
        viewModelScope.launch {
            val ok = runCatching {
                downloadScheduler.retry(
                    id,
                    browserSettings.downloadDirectoryMode == "external",
                    browserSettings.externalDownloadTreeUri
                )
            }.getOrDefault(false)
            if (!ok) {
                android.widget.Toast.makeText(getApplication(), getApplication<Application>().getString(R.string.dl_retry_failed), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    /**
     * 判断这次外部响应是不是真的文件下载。
     *
     * Gecko 把「服务器要求存盘」的响应交给 onExternalResponse，但网页本身也可能走到这里，
     * 而且这类响应往往**也带 Content-Disposition**，只看「有没有文件名」就放行，
     * 会出现点下去没有文件的假下载。
     *
     * 因此改为按下面顺序判定：
     * 1. MIME 是网页 → 不是文件（即使带了 filename 也不弹下载框）；
     * 2. 文件名没有扩展名、或扩展名本身就是网页类型 → 不是真文件；
     * 3. 其余保持原有行为（当作下载）。
     */
    private fun isRealFileDownload(response: WebResponse): Boolean {
        val contentType = response.headers["Content-Type"].orEmpty().lowercase()
        // 网页优先判掉，不能因为带了 filename 就当成下载
        if (contentType.startsWith("text/html") || contentType.startsWith("application/xhtml")) {
            return false
        }
        val disposition = response.headers["Content-Disposition"].orEmpty()
        val fileName = DownloadFileName.fromContentDisposition(disposition)
        if (fileName != null) {
            // 文件名本身必须像个真实文件（带扩展名，且扩展名不是网页类型）
            val lower = fileName.lowercase()
            val looksReal = lower.contains('.') &&
                lower.substringAfterLast('.') !in setOf("html", "htm", "php", "aspx", "jsp")
            if (looksReal) return true
            // 带的是 .html 这类：明显是网页，不能当下载
            return false
        }
        // 其余保持原有行为（当作下载），不影响普通站点
        return true
    }
    fun deleteDownload(id: String, uri: String, deleteFile: Boolean) { viewModelScope.launch { downloadScheduler.delete(id, uri, deleteFile) } }
    private suspend fun clearHistoryData() {
        try {
            database.dao().clearHistory()
        } finally {
            settingsStore.clearSearchHistory()
        }
    }

    fun clearHistory(onComplete: (Boolean) -> Unit = {}) {
        applicationScope.launch {
            val result = runCatching { clearHistoryData() }
            result.exceptionOrNull()?.let { CrashReporter.record(getApplication(), it) }
            withContext(Dispatchers.Main) { onComplete(result.isSuccess) }
        }
    }
    internal fun clearStorageCache(includeBrowserData: Boolean, onComplete: (StorageCleanupResult) -> Unit) {
        applicationScope.launch {
            val app = getApplication<Application>()
            // Delete the app cache before asking Gecko to clear its own data.
            val result = clearStorageDirectory(app.cacheDir) { error ->
                android.util.Log.w("StorageCleanup", "Could not clean or measure the cache", error)
            }
            if (includeBrowserData) {
                clearBrowserData { success -> onComplete(result.copy(success = result.success && success)) }
            } else {
                withContext(Dispatchers.Main) { onComplete(result) }
            }
        }
    }

    internal fun clearStorageDownloads(onComplete: (StorageCleanupResult) -> Unit) {
        applicationScope.launch {
            val result = downloadScheduler.clearInactiveFiles()
            withContext(Dispatchers.Main) { onComplete(result) }
        }
    }

    // ────────────────────────────────────────────────────────────────
    // 扩展管理
    //
    // 走 GeckoView 的 WebExtensionController：安装/卸载/启停都由它执行，
    // 安装源是 addons.mozilla.org 的 latest.xpi，Gecko 自己校验签名。
    // 内置扩展（强制暗色、广告隐藏、假冒站点拦截）不在这里展示，避免被误删。
    // ────────────────────────────────────────────────────────────────
    private val builtInExtensionIds = setOf(
        "zex-dark@zexbrowse",
        "zex-adblock@zexbrowse",
        "zex-compliance@zexbrowse"
    )

    private var extensionUpdateCompletion: GeckoResult<Unit>? = null

    /**
     * 检查并应用扩展更新。
     *
     * GeckoView 没有「只检查不更新」的接口，update() 会直接下载并安装新版本，
     * 所以界面上先让用户确认，再调用这里。
     */
    internal fun updateExtensions(
        extensions: List<WebExtension>,
        onProgress: (String, ExtensionUpdateStatus) -> Unit,
        onDone: (Int) -> Unit
    ) {
        if (extensions.isEmpty()) {
            onDone(0)
            return
        }
        val controller = runtime.webExtensionController
        if (controller.promptDelegate != null) {
            onDone(0)
            return
        }
        val delegate = object : WebExtensionController.PromptDelegate {
            override fun onUpdatePrompt(
                extension: WebExtension,
                newPermissions: Array<String>,
                newOrigins: Array<String>,
                newDataCollectionPermissions: Array<String>
            ): GeckoResult<AllowOrDeny> = GeckoResult.fromValue(AllowOrDeny.DENY)
        }
        // The batch confirmation does not show new permissions, so deny those requests explicitly.
        if (runCatching { controller.setPromptDelegate(delegate) }.isFailure) {
            onDone(0)
            return
        }
        val completion = GeckoResult<Unit>()
        extensionUpdateCompletion = completion
        var updated = 0
        // 逐个更新：并发更新时扩展之间会互相重载、权限提示也容易挤在一起，
        // 串行执行虽然慢一点，但每一步的状态都是确定的
        fun step(index: Int) {
            if (index >= extensions.size) {
                if (controller.promptDelegate === delegate) controller.setPromptDelegate(null)
                extensionUpdateCompletion = null
                completion.complete(Unit)
                onDone(updated)
                return
            }
            val extension = extensions[index]
            onProgress(extension.id, ExtensionUpdateStatus.UPDATING)
            val before = extension.metaData.version
            fun finish(status: ExtensionUpdateStatus) {
                if (status == ExtensionUpdateStatus.UPDATED) updated++
                onProgress(extension.id, status)
                step(index + 1)
            }
            runCatching {
                controller.update(extension).accept({ result ->
                    finish(
                        if (result != null && result.metaData.version != before) {
                            ExtensionUpdateStatus.UPDATED
                        } else {
                            ExtensionUpdateStatus.UNCHANGED
                        }
                    )
                }, { finish(ExtensionUpdateStatus.FAILED) })
            }.onFailure { finish(ExtensionUpdateStatus.FAILED) }
        }
        step(0)
    }

    /** 列出用户安装的扩展（不含内置扩展） */
    fun loadInstalledExtensions(onResult: (Result<List<WebExtension>>) -> Unit) {
        fun listFailure(cause: Throwable?) =
            Result.failure<List<WebExtension>>(cause ?: IllegalStateException("GeckoView extension list failed"))

        runCatching {
            runtime.webExtensionController.list().accept({ list ->
                // 内置扩展一律不暴露：强制暗色、广告隐藏、假冒站点拦截都是应用自己的功能，
                // 出现在扩展列表里会让用户以为是可以自行卸载的第三方扩展。
                // 除了按 id 精确匹配，再按 zex- 前缀兜一层，以后新增内置扩展不会被漏掉。
                val extensions = list?.filterNot { it.id in builtInExtensionIds || it.id.startsWith("zex-") }
                if (extensions != null) {
                    val installedIds = extensions.mapTo(HashSet()) { it.id }
                    (actionExtensions.keys - installedIds).forEach(::removeExtensionActions)
                    attachActionDelegates(extensions)
                    publishExtensionActions()
                }
                onResult(if (extensions == null) listFailure(null) else Result.success(extensions))
            }, { onResult(listFailure(it)) })
        }.onFailure { onResult(listFailure(it)) }
    }

    /** Takes ownership of the confirmed package until Gecko finishes installing it. */
    fun installExtension(
        file: File,
        expectedId: String,
        allowPrivate: Boolean,
        onResult: (WebExtension?) -> Unit
    ) = installExtensionPackage(file, expectedId, allowPrivate, onResult)

    /**
     * 已安装扩展的工具栏动作（browserAction / pageAction）。
     *
     * GeckoView 把按钮状态通过 [WebExtension.ActionDelegate] 推上来，
     * 应用要自己渲染按钮、自己调 [WebExtension.Action.click] 才算真的接上；
     * 不接的话日志里就是一句 `No listener for GeckoView:BrowserAction:Update`。
     */
    private val _extensionActions = MutableStateFlow<Map<String, WebExtension.Action>>(emptyMap())
    val extensionActions: StateFlow<Map<String, WebExtension.Action>> = _extensionActions

    private data class CachedAction(val action: WebExtension.Action, val isPageAction: Boolean)

    private val actionExtensions = mutableMapOf<String, WebExtension>()
    private val defaultActions = mutableMapOf<String, CachedAction>()
    private val sessionActions = mutableMapOf<GeckoSession, MutableMap<String, CachedAction>>()

    private fun documentPromptDelegate(
        fileHandler: () -> ((Array<out String>?, Boolean, (Array<Uri>?) -> Unit) -> Unit)?,
        choiceHandler: () -> ((ChoicePromptData, (Set<Int>?) -> Unit) -> Unit)?
    ): GeckoSession.PromptDelegate = object : GeckoSession.PromptDelegate {
        // 网页触发文件选择（如上传图片/视频）时，交由界面层拉起系统文件选择器，选择完成后回传给网页。
        override fun onFilePrompt(
            session: GeckoSession,
            prompt: GeckoSession.PromptDelegate.FilePrompt
        ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
            val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
            val handler = fileHandler()
            if (handler == null) {
                result.complete(prompt.dismiss())
                return result
            }
            handler(prompt.mimeTypes, prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE) { uris ->
                if (uris == null || uris.isEmpty()) result.complete(prompt.dismiss())
                else result.complete(prompt.confirm(getApplication<Application>(), uris))
            }
            return result
        }

        /**
         * 网页选择框：<select> 下拉、单选、复选框组。
         *
         * 不实现这个方法时，Gecko 的请求会被静默丢弃——表现就是「点下拉框没反应」。
         * 分隔线与禁用项不参与选择，但要保留它们到真实 Choice 的映射，
         * 否则回传的选项会错位。
         */
        override fun onChoicePrompt(
            session: GeckoSession,
            prompt: GeckoSession.PromptDelegate.ChoicePrompt
        ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
            val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
            val handler = choiceHandler()
            if (handler == null) {
                result.complete(prompt.dismiss())
                return result
            }
            val labels = mutableListOf<String>()
            val real = mutableListOf<GeckoSession.PromptDelegate.ChoicePrompt.Choice>()
            prompt.choices.forEach choiceLoop@{ choice ->
                if (choice.separator || choice.disabled) return@choiceLoop
                val group = choice.items
                if (group == null) {
                    labels += choice.label
                    real += choice
                } else {
                    // <optgroup>：分组名本身不可选，把子项平铺进列表。
                    // 不展开的话，分组名会变成一个假选项，组里的真实选项反而看不到。
                    group.forEach childLoop@{ child ->
                        if (child.separator || child.disabled) return@childLoop
                        labels += child.label
                        real += child
                    }
                }
            }
            val multiple = prompt.type == GeckoSession.PromptDelegate.ChoicePrompt.Type.MULTIPLE
            // 选中状态挂在每个 Choice 上，不是 prompt 上的下标
            val selected = real.indices.filter { real[it].selected }.toSet()
            handler(ChoicePromptData(labels, selected, multiple)) { picked ->
                if (picked == null) {
                    result.complete(prompt.dismiss())
                    return@handler
                }
                val chosen = picked.filter { it in real.indices }.sorted().map { real[it] }
                when {
                    chosen.isEmpty() && (!multiple || picked.isNotEmpty()) -> result.complete(prompt.dismiss())
                    multiple -> result.complete(prompt.confirm(chosen.toTypedArray()))
                    else -> result.complete(prompt.confirm(chosen.first()))
                }
            }
            return result
        }
    }

    /**
     * 扩展专属浏览页的会话。
     *
     * 扩展的设置页（moz-extension://…）不放进普通标签：那条链路会混进标签管理，
     * 用户还得靠普通刷新返回键去操作。这里单独开一个会话，配独立工具栏。
     */
    private val _extensionPageSession = MutableStateFlow<GeckoSession?>(null)
    val extensionPageSession = _extensionPageSession.asStateFlow()
    data class ExtensionPageRestriction(val url: String, val host: String)
    private val _extensionPageRestriction = MutableStateFlow<ExtensionPageRestriction?>(null)
    val extensionPageRestriction = _extensionPageRestriction.asStateFlow()
    private val confirmedExtensionPageEngines = mutableSetOf<String>()

    var extensionPageFilePickerHandler: ((Array<out String>?, Boolean, (Array<Uri>?) -> Unit) -> Unit)? = null
    var extensionPageChoicePromptHandler: ((ChoicePromptData, (Set<Int>?) -> Unit) -> Unit)? = null
    private var pendingExtensionPageUrl: String? = null
    private val backgroundExtensionPages = mutableSetOf<GeckoSession>()

    private fun createExtensionPageSession(): GeckoSession {
        val incognito = selected?.incognito == true
        val settings = GeckoSessionSettings.Builder().usePrivateMode(incognito)
        if (incognito) settings.contextId(incognitoContextId)
        val session = GeckoSession(settings.build())
        // 专属页会话也挂上动作委托：否则 Gecko 推送 BrowserAction 更新时
        // 会因为找不到监听者反复打印 "No listener"
        actionExtensions.values.forEach { attachSessionActionDelegate(it, session) }
        session.setPromptDelegate(documentPromptDelegate(
            { extensionPageFilePickerHandler.takeIf { _extensionPageSession.value === session } },
            { extensionPageChoicePromptHandler.takeIf { _extensionPageSession.value === session } }
        ))
        // 扩展页面里的链接大量使用 target=_blank / window.open（例如篡改猴的「寻找新脚本」）。
        // 不接 onNewSession 的话点击完全没反应，用户会以为页面卡死。
        // 这里统一在当前会话里加载，保持单页浏览。
        // 扩展调 window.close() 时收起这一页，而不是留一个关不掉的空页面
        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCloseRequest(session: GeckoSession) {
                closeDedicatedExtensionSession(session)
            }
        }
        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onNewSession(
                session: GeckoSession,
                uri: String
            ): GeckoResult<GeckoSession>? {
                // 回调里不能立刻改当前会话的地址，延到下一轮主线程再加载
                mainHandler.post {
                    if (_extensionPageSession.value !== session) return@post
                    val host = MainlandSearchEngines.match(uri)
                    if (host != null && MainlandSearchEngines.engineKey(uri) !in confirmedExtensionPageEngines) {
                        _extensionPageRestriction.value = ExtensionPageRestriction(uri, host)
                    } else {
                        _extensionPageRestriction.value = null
                        runCatching { session.loadUri(uri) }
                    }
                }
                return null
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny>? {
                // mailto: / tel: / intent: 这类地址浏览器打不开，
                // 不转交系统应用的话点下去同样毫无反应
                val uri = request.uri
                if (uri.isExternalAppUri()) {
                    if (request.hasUserGesture || request.isDirectNavigation) requestExternalApp(uri)
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                return null
            }
        }
        return session
    }

    fun openExtensionPage(url: String): Boolean {
        val session = runCatching { createExtensionPageSession() }.getOrNull() ?: return false
        if (runCatching { session.open(runtime) }.isFailure) {
            runCatching { session.close() }
            return false
        }
        showExtensionPage(session, url)
        return true
    }

    private fun showExtensionPage(session: GeckoSession, urlToLoad: String? = null) {
        closeExtensionPage()
        pendingExtensionPageUrl = urlToLoad
        _extensionPageSession.value = session
    }

    private fun closeDedicatedExtensionSession(session: GeckoSession) {
        if (_extensionPageSession.value === session) {
            closeExtensionPage()
        } else if (backgroundExtensionPages.remove(session)) {
            runCatching { session.close() }
        }
    }

    fun onExtensionPageAttached(session: GeckoSession) {
        if (_extensionPageSession.value !== session) return
        val url = pendingExtensionPageUrl ?: return
        pendingExtensionPageUrl = null
        runCatching { session.loadUri(url) }
    }

    fun continueToExtensionPageRestriction(request: ExtensionPageRestriction) {
        val session = _extensionPageSession.value ?: return
        if (_extensionPageRestriction.value !== request) return
        MainlandSearchEngines.engineKey(request.url)?.let { confirmedExtensionPageEngines.add(it) }
        _extensionPageRestriction.value = null
        runCatching { session.loadUri(request.url) }
    }

    fun closeExtensionPage() {
        val session = _extensionPageSession.value
        pendingExtensionPageUrl = null
        _extensionPageRestriction.value = null
        confirmedExtensionPageEngines.clear()
        _extensionPageSession.value = null
        session?.let { runCatching { it.close() } }
        // 专属页会话关闭后，Gecko 会把「当前活动会话」留在那个已关闭的会话上，
        // 日志表现为 No listener for GeckoView:BrowserAction:Update ——
        // 之后扩展按钮的点击没有承接者，面板再也弹不出来。
        // 这里把活动会话切回当前标签，并重新挂上动作委托。
        selected?.let { tab ->
            runCatching { runtime.webExtensionController.setTabActive(tab.session, true) }
            actionExtensions.values.forEach { attachSessionActionDelegate(it, tab.session) }
            publishExtensionActions()
        }
    }

    private val _extensionPopup = MutableStateFlow<GeckoSession?>(null)
    val extensionPopup = _extensionPopup.asStateFlow()
    private var popupExtensionId: String? = null
    internal enum class ExtensionNavigation { FOREGROUND_TAB, OPTIONS_PAGE }
    private val extensionNavigationEvents = Channel<ExtensionNavigation>(Channel.BUFFERED)
    internal val extensionNavigation = extensionNavigationEvents.receiveAsFlow()

    private fun attachActionDelegates(extensions: List<WebExtension>) {
        if (!viewModelScope.isActive) return
        extensions.filterNot { it.id in builtInExtensionIds || it.id.startsWith("zex-") }
            .forEach { extension ->
                actionExtensions[extension.id] = extension
                _tabs.value.forEach { attachSessionActionDelegate(extension, it.session) }
                runCatching { extension.setActionDelegate(actionDelegate(null)) }
                attachTabDelegate(extension)
            }
    }

    /**
     * 接住扩展的 tabs 接口。
     *
     * 篡改猴「寻找新脚本」、部分扩展的「打开设置」都走 browser.tabs.create，
     * 不注册这个委托时 Gecko 会直接抛 “tabs.create is not supported”，
     * 表现就是点了完全没反应。
     */
    private fun attachTabDelegate(extension: WebExtension) {
        runCatching {
            extension.setTabDelegate(object : WebExtension.TabDelegate {
                override fun onNewTab(
                    source: WebExtension,
                    createDetails: WebExtension.CreateTabDetails
                ): GeckoResult<GeckoSession>? {
                    val url = createDetails.url
                    if (url?.isBlank() == true) return null
                    // 扩展自己的页面（moz-extension://）走专属扩展页：
                    // 放进普通标签会混进标签管理，也没有返回/刷新/强制退出这套控件
                    if (url?.startsWith("moz-extension://", ignoreCase = true) == true) {
                        val session = runCatching { createExtensionPageSession() }.getOrNull() ?: return null
                        // GeckoView opens this session and loads the requested URL.
                        if (createDetails.active != false) {
                            showExtensionPage(session)
                            dismissExtensionPopup()
                            extensionNavigationEvents.trySend(ExtensionNavigation.OPTIONS_PAGE)
                        } else {
                            backgroundExtensionPages.add(session)
                        }
                        return GeckoResult.fromValue(session)
                    }
                    val incognito = selected?.incognito == true
                    val (session, id) = createSession(incognito)
                    // GeckoView opens the returned session and loads the URL, defaulting to about:blank.
                    _tabs.value = _tabs.value + BrowserTab(id, session, incognito)
                    if (createDetails.active != false) {
                        _selectedId.value = id
                        extensionNavigationEvents.trySend(ExtensionNavigation.FOREGROUND_TAB)
                    }
                    return GeckoResult.fromValue(session)
                }

                override fun onOpenOptionsPage(source: WebExtension) {
                    val url = source.metaData.optionsPageUrl?.takeIf { it.isNotBlank() } ?: return
                    if (openExtensionPage(url)) {
                        dismissExtensionPopup()
                        extensionNavigationEvents.trySend(ExtensionNavigation.OPTIONS_PAGE)
                    }
                }
            })
        }
    }

    private fun attachSessionActionDelegate(extension: WebExtension, session: GeckoSession) {
        runCatching { session.webExtensionController.setActionDelegate(extension, actionDelegate(session)) }
    }

    private fun actionDelegate(tabSession: GeckoSession?) = object : WebExtension.ActionDelegate {
        private fun update(extension: WebExtension, action: WebExtension.Action, isPageAction: Boolean) {
            if (extension.id !in actionExtensions ||
                (tabSession != null && _tabs.value.none { it.session === tabSession })
            ) return
            val actions = if (tabSession == null) defaultActions
                else sessionActions.getOrPut(tabSession) { mutableMapOf() }
            actions[extension.id] = CachedAction(action, isPageAction)
            publishExtensionActions()
        }

        override fun onBrowserAction(extension: WebExtension, session: GeckoSession?, action: WebExtension.Action) =
            update(extension, action, isPageAction = false)

        override fun onPageAction(extension: WebExtension, session: GeckoSession?, action: WebExtension.Action) =
            update(extension, action, isPageAction = true)

        override fun onTogglePopup(extension: WebExtension, action: WebExtension.Action): GeckoResult<GeckoSession>? {
            if (popupExtensionId == extension.id) {
                dismissExtensionPopup()
                return null
            }
            return openExtensionPopup(extension, tabSession)
        }

        override fun onOpenPopup(extension: WebExtension, action: WebExtension.Action): GeckoResult<GeckoSession>? =
            openExtensionPopup(extension, tabSession)
    }

    private fun eligibleActionExtension(id: String, tab: BrowserTab): WebExtension? =
        actionExtensions[id]?.takeIf { !tab.incognito || it.metaData.allowedInPrivateBrowsing }

    private fun publishExtensionActions() {
        val tab = selected
        val overrides = sessionActions[tab?.session].orEmpty()
        _extensionActions.value = (defaultActions.keys + overrides.keys).mapNotNull { id ->
            if (tab == null || eligibleActionExtension(id, tab) == null) return@mapNotNull null
            val default = defaultActions[id]
            val override = overrides[id]
            val action = when {
                override == null -> default?.action
                default?.isPageAction == override.isPageAction -> override.action.withDefault(default.action)
                else -> override.action
            }
            action?.let { id to it }
        }.toMap()
    }

    private fun removeExtensionActions(id: String) {
        val extension = actionExtensions.remove(id) ?: return
        runCatching { extension.setActionDelegate(null) }
        _tabs.value.forEach { tab ->
            runCatching { tab.session.webExtensionController.setActionDelegate(extension, null) }
        }
        defaultActions.remove(id)
        sessionActions.values.forEach { it.remove(id) }
        if (popupExtensionId == id) dismissExtensionPopup()
    }

    private fun openExtensionPopup(extension: WebExtension, source: GeckoSession?): GeckoResult<GeckoSession>? {
        val installed = actionExtensions[extension.id] ?: return null
        val tab = selected ?: return null
        // 不校验 source：用过扩展专属页/上一个弹窗之后，Gecko 回报的来源会话
        // 可能是那个已关闭的会话，据此拒绝会让面板此后再也打不开
        if (tab.incognito && !installed.metaData.allowedInPrivateBrowsing) return null
        dismissExtensionPopup()
        val settings = GeckoSessionSettings.Builder().usePrivateMode(tab.incognito)
        if (tab.incognito) settings.contextId(incognitoContextId)
        val popup = GeckoSession(settings.build())
        // 弹窗会话同样挂上动作委托，避免 No listener 噪音
        actionExtensions.values.forEach { attachSessionActionDelegate(it, popup) }
        popup.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCloseRequest(session: GeckoSession) {
                // 延迟 300ms 再收起：扩展常见的做法是「关掉旧面板再打开新面板」，
                // 立刻收起会让面板闪一下；这段时间内若已换了新面板就不再处理。
                // 超时后仍无新面板则收起，避免留下内容失效的空壳盖住网页。
                mainHandler.postDelayed({
                    if (_extensionPopup.value === session) dismissExtensionPopup()
                }, 300)
            }
        }
        // 扩展面板里的链接大多是 target=_blank / window.open（篡改猴的「寻找新脚本」就是），
        // 不接 onNewSession 时 Gecko 会直接丢弃这次导航，表现就是点了完全没反应。
        popup.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onNewSession(
                session: GeckoSession,
                uri: String
            ): GeckoResult<GeckoSession>? {
                // 延后一轮主线程再改地址，避免和 Gecko 自身的导航流程打架
                mainHandler.post { runCatching { session.loadUri(uri) } }
                return null
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny>? {
                // 与专属扩展页一致：mailto / tel / intent 交给系统应用
                val uri = request.uri
                if (uri.isExternalAppUri()) {
                    if (request.hasUserGesture || request.isDirectNavigation) requestExternalApp(uri)
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                return null
            }
        }
        popup.open(runtime)
        popupExtensionId = extension.id
        _extensionPopup.value = popup
        return GeckoResult.fromValue(popup)
    }

    fun dismissExtensionPopup(expectedSession: GeckoSession? = _extensionPopup.value) {
        val popup = _extensionPopup.value
        if (popup !== expectedSession) return
        _extensionPopup.value = null
        popupExtensionId = null
        popup?.close()
    }

    /** 用户点了工具栏上的扩展按钮 */
    fun clickExtensionAction(id: String) {
        publishExtensionActions()
        val tab = selected ?: return
        val extension = eligibleActionExtension(id, tab) ?: return
        // 兜底一：当前标签的会话可能因为进出扩展专属页而丢了动作委托，这里补挂一次
        attachSessionActionDelegate(extension, tab.session)
        // 兜底二：快照里没有这个 id 时（会话切换后可能没刷新到），直接用缓存的动作
        val action = _extensionActions.value[id] ?: defaultActions[id]?.action
        android.util.Log.d(
            "ZexExt",
            "click id=$id published=${_extensionActions.value.size} fallback=${_extensionActions.value[id] == null} action=${action != null}"
        )
        if (action != null) {
            runCatching { action.takeIf { it.enabled != false }?.click() }
            return
        }
        // 兜底三：快照和缓存都空，说明默认动作委托已经丢了（日志里 published=0、action=false）。
        // 重新挂上委托，等 Gecko 回传一次动作状态后再点。
        runCatching { extension.setActionDelegate(actionDelegate(null)) }
        mainHandler.postDelayed({
            val retryTab = selected ?: return@postDelayed
            if (retryTab.id != tab.id || eligibleActionExtension(id, retryTab) == null) return@postDelayed
            publishExtensionActions()
            val retry = _extensionActions.value[id] ?: defaultActions[id]?.action
            android.util.Log.d("ZexExt", "retry id=$id action=${retry != null}")
            runCatching { retry?.takeIf { it.enabled != false }?.click() }
        }, 250)
    }

    /** 界面层注入：网页里点了扩展安装（如 addons.mozilla.org 的「添加到 Firefox」）时回调 */
    var onExtensionInstallRequest: (String) -> Unit = {}

    /** Takes ownership of a confirmed web or picker package whose extension ID is unknown. */
    fun installExtensionFromUrl(file: File, allowPrivate: Boolean, onResult: (WebExtension?) -> Unit) =
        installExtensionPackage(file, null, allowPrivate, onResult)

    private fun installExtensionPackage(
        file: File,
        expectedId: String?,
        allowPrivate: Boolean,
        onResult: (WebExtension?) -> Unit
    ) {
        // Keep ownership of the confirmed package until the update releases the delegate.
        extensionUpdateCompletion?.let { completion ->
            completion.accept({ installExtensionPackage(file, expectedId, allowPrivate, onResult) }, null)
            return
        }

        val controller = runtime.webExtensionController
        if (controller.promptDelegate != null) {
            file.delete()
            onResult(null)
            return
        }

        // Gecko supplies the install source URI in the prompt. Consent applies to this package once.
        val installUri = Uri.fromFile(file).toString()
        var approved = false
        val delegate = object : WebExtensionController.PromptDelegate {
            override fun onInstallPromptRequest(
                extension: WebExtension,
                permissions: Array<String>,
                origins: Array<String>,
                dataCollectionPermissions: Array<String>
            ): GeckoResult<WebExtension.PermissionPromptResponse> {
                val allow = !approved && extension.location == installUri &&
                    (expectedId == null || extension.id == expectedId)
                if (allow) approved = true
                return GeckoResult.fromValue(
                    WebExtension.PermissionPromptResponse(allow, allow && allowPrivate, false)
                )
            }
        }
        var finished = false
        fun finish(extension: WebExtension?) {
            if (finished) return
            finished = true
            if (controller.promptDelegate === delegate) controller.setPromptDelegate(null)
            file.delete()
            if (extension != null) attachActionDelegates(listOf(extension))
            onResult(extension)
        }

        runCatching {
            controller.setPromptDelegate(delegate)
            controller.install(installUri).accept({ finish(it) }, { finish(null) })
        }.onFailure { finish(null) }
    }

    /** 按 id 找已安装扩展：详情页只持有 id，避免把 Gecko 对象存进界面状态 */
    fun findExtension(id: String, onResult: (WebExtension?) -> Unit) {
        runCatching {
            runtime.webExtensionController.list().accept({ list ->
                onResult(list?.firstOrNull { it.id == id })
            }, { onResult(null) })
        }.onFailure { onResult(null) }
    }

    /**
     * 是否允许扩展在隐私浏览中运行。
     *
     * 默认关闭：扩展能看到页面内容，隐私标签页的意义就是不留痕迹，
     * 所以由用户在安装时自己决定，不替用户默认打开。
     */
    fun setExtensionPrivateBrowsing(extension: WebExtension, allowed: Boolean, onResult: (Boolean) -> Unit) {
        runCatching {
            runtime.webExtensionController
                .setAllowedInPrivateBrowsing(extension, allowed)
                .accept({ updated ->
                    if (updated != null && updated.id in actionExtensions) {
                        actionExtensions[updated.id] = updated
                        publishExtensionActions()
                    }
                    onResult(updated?.metaData?.allowedInPrivateBrowsing == allowed)
                }, { onResult(false) })
        }.onFailure { onResult(false) }
    }

    fun uninstallExtension(extension: WebExtension, onResult: (Boolean) -> Unit) {
        runCatching {
            runtime.webExtensionController.uninstall(extension).accept({
                removeExtensionActions(extension.id)
                publishExtensionActions()
                onResult(true)
            }, { onResult(false) })
        }.onFailure { onResult(false) }
    }

    fun setExtensionEnabled(extension: WebExtension, enabled: Boolean, onResult: (WebExtension?) -> Unit) {
        runCatching {
            val controller = runtime.webExtensionController
            val result = if (enabled) {
                controller.enable(extension, WebExtensionController.EnableSource.APP)
            } else {
                controller.disable(extension, WebExtensionController.EnableSource.APP)
            }
            result.accept({ onResult(it) }, { onResult(null) })
        }.onFailure { onResult(null) }
    }

    fun clearBrowserData(cookies: Boolean = true, cache: Boolean = true, history: Boolean = true, onComplete: (Boolean) -> Unit = {}) {
        var flags = 0L
        if (cookies) flags = flags or StorageController.ClearFlags.COOKIES or StorageController.ClearFlags.DOM_STORAGES
        if (cache) flags = flags or StorageController.ClearFlags.ALL_CACHES
        val clearFlags = flags
        applicationScope.launch {
            val historyResult = runCatching { if (history) clearHistoryData() }
            val storageResult = runCatching {
                if (clearFlags != 0L) withContext(Dispatchers.Main) {
                    suspendCoroutine<Unit> { continuation ->
                        runtime.storageController.clearData(clearFlags).accept(
                            { continuation.resume(Unit) },
                            { continuation.resumeWithException(it ?: IllegalStateException("GeckoView clearData failed")) }
                        )
                    }
                }
            }
            historyResult.exceptionOrNull()?.let { CrashReporter.record(getApplication(), it) }
            storageResult.exceptionOrNull()?.let { CrashReporter.record(getApplication(), it) }
            withContext(Dispatchers.Main) { onComplete(historyResult.isSuccess && storageResult.isSuccess) }
        }
    }
    // 退出清理需要不随 ViewModel 销毁而取消的协程，否则进程结束时历史可能未清完
    private fun clearIncognitoContextIfEmpty() {
        if (_tabs.value.none { it.incognito }) {
            purgeIncognitoContext()
        }
    }
    private companion object {
        const val MaxPendingLoadAttempts = 20
        const val PendingLoadRetryMillis = 400L
        /** 失败确认延迟：等待可能的下载信号（onExternalResponse）到达，避免误弹错误页 */
        const val FailureConfirmDelayMillis = 900L
        /** 极少数情况下取不到默认 UA 时的兜底版本，取自构建配置，与依赖坐标保持同一来源 */
        val FALLBACK_ENGINE_VERSION = BuildConfig.GECKOVIEW_VERSION
    }
    private fun update(id: String, transform: (BrowserTab) -> BrowserTab) {
        // 内容未变化时不重新赋值，避免 StateFlow 发出等价列表导致无谓重组
        var changed = false
        val next = _tabs.value.map { tab ->
            if (tab.id == id) {
                val updated = transform(tab)
                if (updated != tab) changed = true
                updated
            } else tab
        }
        if (changed) _tabs.value = next
    }
    // 需交给外部应用打开的链接：非浏览器自身处理的 scheme（http/https 及本地/内部 scheme 之外的自定义 scheme、intent: 等）
    private fun String.isExternalAppUri(): Boolean {
        val scheme = substringBefore("://").substringBefore(':').lowercase()
        if (scheme.isEmpty()) return false
        return scheme !in listOf("http", "https", "file", "about", "data", "blob", "javascript", "resource", "moz-extension", "content", "jar", "wyciwyg", "view-source")
    }
    private fun requestExternalApp(uri: String) {
        // 跳转外部应用仍先由界面层弹窗询问；策略为「始终拒绝」时界面层直接忽略，不再询问。
        // 策略为「始终允许」时界面层不弹窗直接跳转（实现见界面层 externalAppHandler）。
        externalAppHandler?.invoke(uri)
    }

    /** 记录一个被拒绝的外部应用导航，供 onLoadError 识别「这不是真的加载失败」 */
    private fun markBlockedExternal(id: String, uri: String) {
        val set = blockedExternalUris.getOrPut(id) { mutableSetOf() }
        // 搜索页会不断冒新的推广链接，限制条数避免无上限增长
        if (set.size > 64) set.clear()
        set.add(uri)
        // 同一跳转的查询串/锚点可能变化（推广链接普遍带追踪参数），
        // 额外按 scheme+host 登记一份，避免精确匹配落空后又弹错误页。
        schemeHostKey(uri)?.let { set.add(it) }
    }

    /** 取 scheme://host 作为宽松匹配键；解析不出 host 时返回 null */
    private fun schemeHostKey(uri: String): String? = runCatching {
        val parsed = java.net.URI(uri)
        val host = parsed.host?.takeIf { it.isNotBlank() }
        if (host == null) null else "${parsed.scheme}://$host"
    }.getOrNull()

    /** 该地址（或它所属的 scheme+host）是否已被我们主动拒绘过 */
    private fun isBlockedExternal(id: String, uri: String): Boolean {
        val set = blockedExternalUris[id] ?: return false
        if (uri in set) return true
        val key = schemeHostKey(uri) ?: return false
        return key in set
    }
    private fun saveHistory(id: String) { val tab = _tabs.value.firstOrNull { it.id == id } ?: return; if (tab.url.startsWith("http")) viewModelScope.launch(Dispatchers.IO) { database.dao().addHistory(HistoryEntity(title = tab.title, url = tab.url)) } }

    private fun userAgentOverride(settings: BrowserSettings): String? {
        // 简化标识：去掉设备型号、Build 号等隐私信息，但必须保持 Firefox UA 的合法格式，
        // 且版本号必须跟随实际内核（不能写死，否则升级内核后 UA 仍声称旧版本）。
        // 注意 Gecko/ 后面固定为 20100101（不是版本号），且需带 rv: 标记；
        // 写成 "Gecko/131" 这类非法格式会被必应等站点的反爬规则直接拒绝（请求被 blocked）。
        if (settings.simplifiedUserAgent) {
            return "Mozilla/5.0 (Android 14; Mobile; rv:$engineVersion) Gecko/20100101 Firefox/$engineVersion"
        }
        val userAgent = when (settings.userAgentMode) {
            "android_chrome" -> "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
            "desktop_chrome" -> "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
            "desktop_firefox" -> "Mozilla/5.0 (X11; Linux x86_64; rv:$engineVersion) Gecko/20100101 Firefox/$engineVersion"
            "custom" -> settings.customUserAgent.trim().takeIf(String::isNotEmpty)
            // 默认模式也显式声明 Firefox 版本号：内核自报的 UA 可能停在旧版本（实测 150），
            // 会让版本检测网站误判「不是最新版」。这里直接用构建配置的内核版本。
            else -> "Mozilla/5.0 (Android 14; Mobile; rv:$engineVersion) Gecko/20100101 Firefox/$engineVersion"
        }
        return userAgent
    }

    private fun normalize(value: String): String {
        val text = value.trim()
        if (text.matches(Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://.*"))) return text
        if (text.startsWith("www.") || text.matches(Regex("^[^\\s/]+\\.[^\\s/]+.*"))) return "https://$text"
        val encoded = URLEncoder.encode(text, "UTF-8")
        // 自定义搜索引擎统一以「custom:<标题>」形式保存，可添加多个、各自独立生效；
        // 旧版只有单个自定义搜索（custom），此时回退到 customSearchUrl 以兼容已有配置。
        val template = when {
            // 百度已下架：旧配置里仍可能是 "baidu"，此时回退到 Google，
            // 否则模板会因匹配不到而落到默认分支（行为一致，但显式列出便于阅读）
            browserSettings.searchEngine == "baidu" -> "https://www.google.com/search?q={query}"
            browserSettings.searchEngine == "bing" -> "https://www.bing.com/search?q={query}"
            browserSettings.searchEngine == "duckduckgo" -> "https://duckduckgo.com/?q={query}"
            // 元宝搜索：用户提供的入口，参数名为 query
            browserSettings.searchEngine == "yuanbao" -> "https://so.qq.com/isearch?query={query}"
            browserSettings.searchEngine.startsWith(CUSTOM_SEARCH_PREFIX) -> resolveCustomSearchTemplate(browserSettings)
            browserSettings.searchEngine == "custom" -> browserSettings.customSearchUrl
            else -> "https://www.google.com/search?q={query}"
        }
        return (template.takeIf { it.contains("{query}") } ?: "https://www.google.com/search?q={query}").replace("{query}", encoded)
    }
    init {
        loadInstalledExtensions {}
    }

    override fun onCleared() {
        closeExtensionPage()
        backgroundExtensionPages.toList().forEach(::closeDedicatedExtensionSession)
        dismissExtensionPopup()
        actionExtensions.keys.toList().forEach(::removeExtensionActions)
        // 释放媒体资源（前台服务 / 音频焦点），避免应用退出后残留常驻通知或占着焦点
        mediaPlayback.release()
        // 先解开内存压力回调：它在 Application 上持有引用，
        // 不置空会让已销毁的 ViewModel 一直被引用，且回调里再访问会话会出错
        forceDarkApplication().let { app ->
            if (app.onMemoryPressure != null) app.onMemoryPressure = null
        }
        _tabs.value.forEach { clearTabState(it.id) }
        _tabs.value.forEach { it.session.close() }
        super.onCleared()
    }
}
