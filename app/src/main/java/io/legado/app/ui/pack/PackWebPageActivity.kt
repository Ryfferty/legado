package io.legado.app.ui.pack

import android.net.Uri
import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.constant.AppLog
import io.legado.app.databinding.PackActivityPageWebBinding
import io.legado.app.help.pack.PackUiMountObserver
import io.legado.app.help.pack.PackUiMounts
import io.legado.app.utils.gone
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.utils.visible
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackUiSpec
import io.legado.pack.registry.PackUiEntry
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File

/**
 * 扩展页面·WebView 模板: manifest 声明包内 `path`, 宿主以 file 加载。
 *
 * 隔离铁律:
 * * 页面与子资源只允许当前包修订目录(`files/packs/<id>/code/<revision>/`)
 *   内的 file 资源, canonical 路径双重校验;
 * * 非 file 的资源请求在 `shouldInterceptRequest` 一律返回空响应——页面内
 *   `<script src="https://...">`、fetch/XHR 到网络的加载不发生;
 * * **页面网络按包 `network` 声明分档**(机制论证见 [PackPageNetworkIsolation]):
 *   未声明(none)时 `blockNetworkLoads = true` 在网络层阻断 http/https/ws/wss,
 *   并注入 `connect-src 'none'`; 声明白名单(patterns)时网络层必须放行声明域
 *   (否则白名单 WS 也建不了连), WebSocket 由宿主下发的 CSP `connect-src`
 *   白名单约束——响应头覆盖文档首字节, HTML meta 作字节级兜底; 白名单外域
 *   在 Blink 建连前被拒。开放网络(open)在导入/启用时已显式确认, 页面
 *   connect 类放行全部网络 scheme。WebSocket 不经过 shouldInterceptRequest/
 *   shouldOverrideUrlLoading, 上述 CSP 是声明页面的唯一 WS 防线;
 * * 声明了 network 的页面, 主文档一律由宿主构造响应并携带 CSP 响应头;
 *   非 `.html`/`.htm` 主文档按纯文本提供, 不执行脚本(避免 XHTML/SVG 等
 *   无 meta 注入文档绕过 connect-src); `frame-src`/`object-src 'none'`
 *   阻止嵌套文档继承不到策略而逃逸;
 * * file 页面不得 XHR 其他本地文件或跨源网络
 *   (`allowFileAccessFromFileURLs`/`allowUniversalAccessFromFileURLs` 关闭);
 * * 导航到包外地址直接拒绝并红牌提示, 不注入书源 JS 桥。
 *
 * 按访问构建: 进入页面先等注册表恢复完成再解析文件; 停用/卸载/升级经
 * 注册快照监听即时撤销(onResume 亦兜底), 陈旧渲染 ref 不重定向到新注册。
 */
class PackWebPageActivity : BaseActivity<PackActivityPageWebBinding>() {

    override val binding by viewBinding(PackActivityPageWebBinding::inflate)

    /** 渲染时的挂载 PackRef 编码: 生命周期校验用, 陈旧页面不重定向。 */
    private var mountRef: String? = null

    /** 挂载查询完成(含冷进程注册恢复)后才启用生命周期/监听校验。 */
    private var mountLookupDone = false

    /** 注册快照即时撤销: 后台停用/卸载/升级不经过 onResume 也要撤下页面。 */
    private val mountsChangedListener = {
        if (mountLookupDone && mountRef != null &&
            mountRef?.let { PackUiMounts.resolveRenderedMount(it) } == null
        ) {
            finish()
        }
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        mountRef = intent.getStringExtra(PackPagesActivity.EXTRA_MOUNT_REF)
        // 冷进程直接恢复顶层扩展页面时, 注册表要等首次 manager 访问才从
        // 磁盘恢复; 先等待仅元数据恢复完成再判断缺失, 避免把已安装且启用
        // 的页面误判为缺失关闭(PackUiMounts.awaitSnapshot 在 IO 线程触发恢复)
        lifecycleScope.launch {
            PackUiMounts.awaitSnapshot()
            mountLookupDone = true
            val entry = mountRef?.let { PackUiMounts.resolveRenderedMount(it) }
            val spec = entry?.spec as? PackUiSpec.Page
            if (isDestroyed || isFinishing) return@launch
            if (entry == null || spec == null) {
                finishMissing()
                return@launch
            }
            binding.titleBar.title = spec.title
            val path = spec.path ?: run {
                showError(getString(R.string.pack_page_web_without_path))
                return@launch
            }
            // 只认与挂载 ref 同一修订的 manifest; 查不到/ref 不一致按 None
            // fail-closed, 页面照常显示但页面网络全禁。
            val networkPolicy = PackUiMounts.networkPolicy(entry)
            val pageCsp = PackPageNetworkIsolation.cspFor(networkPolicy)
            binding.webView.settings.apply {
                javaScriptEnabled = true
                allowFileAccess = true
                allowContentAccess = false
                allowFileAccessFromFileURLs = false
                allowUniversalAccessFromFileURLs = false
                domStorageEnabled = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                setSupportMultipleWindows(false)
                setJavaScriptCanOpenWindowsAutomatically(false)
                // WebSocket 不经过 shouldInterceptRequest/shouldOverrideUrlLoading,
                // Chromium 只在 BlockNetworkLoads 生效时经 WillInterceptWebSocket
                // 丢弃握手(android_webview/browser/aw_content_browser_client.cc),
                // 且 host 有 INTERNET 权限时该设置默认 false(AndroidManifest 已
                // 声明 INTERNET), 必须显式赋值。未声明 network 的页面在此全禁;
                // 声明了 network 的页面必须放行网络层, 其 WS 由下面注入的 CSP
                // connect-src 白名单约束(Blink 在建连前校验)。
                blockNetworkLoads = networkPolicy is NetworkPolicy.None
            }
            binding.webView.webViewClient = PackPageWebViewClient(
                revisionRoot = PackUiMounts.revisionRoot(entry),
                csp = pageCsp,
                pageNetworkDeclared = networkPolicy !is NetworkPolicy.None,
            )
            val file = withContext(IO) { PackUiMounts.resolvePackFile(entry, path) }
            if (isDestroyed || isFinishing) return@launch
            if (file == null) {
                showError("[COMPONENT_MISSING] ${path.value}")
                return@launch
            }
            binding.webView.loadUrl(Uri.fromFile(file).toString())
        }
    }

    override fun onResume() {
        super.onResume()
        PackUiMountObserver.addListener(mountsChangedListener)
        // 卸载/升级即撤: 注册恢复完成后的渲染 ref 已不在当前快照(缺失或被
        // 新修订替换)时结束页面; 恢复完成前的判定由创建流程负责
        if (mountLookupDone && mountRef != null &&
            mountRef?.let { PackUiMounts.resolveRenderedMount(it) } == null
        ) {
            finish()
        }
    }

    override fun onPause() {
        PackUiMountObserver.removeListener(mountsChangedListener)
        super.onPause()
    }

    override fun onDestroy() {
        binding.webView.stopLoading()
        binding.webView.destroy()
        super.onDestroy()
    }

    private fun findEntry(): PackUiEntry? {
        return mountRef?.let { PackUiMounts.resolveRenderedMount(it) }
    }

    /** WebView 模板红牌: 收起 WebView 并展示诊断文本。 */
    private fun showError(message: String) {
        binding.webView.gone()
        binding.tvError.text = message
        binding.tvError.visible()
    }

    private fun finishMissing() {
        toastOnUi(R.string.pack_ui_mount_missing)
        finish()
    }

    /**
     * 包页面专用 client: 只放行包修订目录内的 file 导航与子资源,
     * 其余一律拒绝(导航红牌提示, 子资源空响应并记日志)。
     *
     * 主文档一律由宿主构造响应并携带 `Content-Security-Policy` 响应头:
     * 响应头在文档首字节即生效, 覆盖 `<head>` 之前执行的脚本(meta 注入只能
     * 约束其后的内容), 也是声明 network 页面 WS 白名单的主防线。HTML 文档
     * 另注入 CSP meta(见 [PackPageNetworkIsolation]); 非 HTML 主文档按
     * `text/plain` 提供, 不执行脚本——XHTML/SVG 等文档无法可靠注入 meta,
     * 若按原 MIME 加载会在 `blockNetworkLoads=false` 时绕过 connect-src。
     */
    private inner class PackPageWebViewClient(
        private val revisionRoot: File,
        private val csp: String,
        /** 包是否声明了页面网络: 未声明时沿用旧行为(非 HTML 交回 file 加载)。 */
        private val pageNetworkDeclared: Boolean,
    ) : WebViewClient() {

        private val cspHeaders = mapOf(PackPageNetworkIsolation.CSP_HEADER_NAME to csp)

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean = allowNavigation(request.url)

        @Deprecated("Deprecated in Java")
        override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean =
            allowNavigation(url?.let(Uri::parse))

        /** 包内 file 才放行; 包外导航直接拒绝并提示, 不依赖 WS 不适用的导航回调。 */
        private fun allowNavigation(url: Uri?): Boolean {
            if (url != null && isAllowedPackUrl(url)) return false
            toastOnUi(R.string.pack_page_web_navigation_blocked)
            return true
        }

        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
        ): WebResourceResponse? {
            val packFile = resolvePackFile(request.url)
            if (packFile == null) {
                AppLog.put(
                    "扩展包 WebView 页拦截包外资源: ${request.url}",
                    null,
                )
                return blockedResponse()
            }
            if (request.isForMainFrame) {
                return if (pageNetworkDeclared) {
                    documentResponse(packFile)
                } else {
                    htmlResponseWithCsp(packFile)
                }
            }
            return htmlResponseWithCsp(packFile)
        }

        /**
         * 主文档响应: HTML 注入 meta + 响应头 CSP; 其他扩展名以 `text/plain`
         * 提供(宿主自 serve 保证响应头 CSP 覆盖整个文档, 且脚本不执行)。
         * 读文件失败一律空响应 fail-closed, 不回落到无策略的 file 加载。
         */
        private fun documentResponse(file: File): WebResourceResponse {
            if (PackPageNetworkIsolation.isHtmlDocument(file.name)) {
                return htmlResponseWithCsp(file) ?: blockedResponse()
            }
            val stream = runCatching { file.inputStream() }.getOrNull()
                ?: return blockedResponse()
            return WebResourceResponse(
                "text/plain",
                null,
                200,
                "OK",
                cspHeaders,
                stream,
            )
        }

        /**
         * 包内 HTML 文档: 读原字节注入 CSP meta 后自 serve, 并附响应头 CSP。
         * encoding 传 null, 让 WebView 与 file 加载同样按 BOM/`<meta charset>`
         * 探测; 读失败返回 null 由调用方决定 fail-closed(主文档空响应)。
         */
        private fun htmlResponseWithCsp(file: File): WebResourceResponse? {
            if (!PackPageNetworkIsolation.isHtmlDocument(file.name)) return null
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
            return WebResourceResponse(
                "text/html",
                null,
                200,
                "OK",
                cspHeaders,
                ByteArrayInputStream(
                    PackPageNetworkIsolation.injectCspMeta(bytes, csp),
                ),
            )
        }

        private fun resolvePackFile(url: Uri): File? {
            if (url.scheme != "file") return null
            val path = url.path ?: return null
            val canonical = runCatching { File(path).canonicalFile }.getOrNull()
                ?: return null
            if (!canonical.isFile) return null
            val rootPath = revisionRoot.canonicalPath
            if (canonical.path != rootPath &&
                !canonical.path.startsWith(rootPath + File.separator)
            ) {
                return null
            }
            return canonical
        }

        private fun isAllowedPackUrl(url: Uri): Boolean {
            return resolvePackFile(url) != null
        }

        private fun blockedResponse(): WebResourceResponse = WebResourceResponse(
            "text/plain",
            "utf-8",
            ByteArrayInputStream(ByteArray(0)),
        )
    }
}
