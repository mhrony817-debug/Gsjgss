package com.example

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintManager
import android.util.Base64
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebViewAssetLoader
import com.example.ui.theme.MyApplicationTheme
import java.io.File
import java.io.IOException

internal const val COVER_PAGE_ASSET_URL =
    "https://appassets.androidplatform.net/assets/Cover_Page_v2.html"

internal const val ANDROID_BRIDGE_BOOTSTRAP_JS = """
(function() {
    if (window.__coverPageAndroidBridgeReady) return;
    window.__coverPageAndroidBridgeReady = true;

    window.print = function() {
        try {
            window.dispatchEvent(new Event('beforeprint'));
        } catch (e) {}
        if (window.AndroidBridge && window.AndroidBridge.printCoverPage) {
            var jobName = (typeof getPdfBaseName === 'function')
                ? getPdfBaseName()
                : (document.title || 'Student_Cover_Page');
            window.AndroidBridge.printCoverPage(jobName);
        }
    };

    navigator.canShare = function(shareData) {
        return !!(shareData && Array.isArray(shareData.files) && shareData.files.length > 0);
    };

    navigator.share = function(shareData) {
        return new Promise(function(resolve, reject) {
            if (!shareData || !Array.isArray(shareData.files) || shareData.files.length === 0) {
                reject(new Error('No file provided to share'));
                return;
            }
            var file = shareData.files[0];
            var reader = new FileReader();
            reader.onload = function() {
                try {
                    if (window.AndroidBridge && window.AndroidBridge.sharePdfBase64) {
                        window.AndroidBridge.sharePdfBase64(
                            String(reader.result || ''),
                            file.name || 'Student_Cover_Page.pdf'
                        );
                        resolve();
                    } else {
                        reject(new Error('AndroidBridge unavailable'));
                    }
                } catch (err) {
                    reject(err);
                }
            };
            reader.onerror = function() {
                reject(reader.error || new Error('Failed to read PDF blob'));
            };
            reader.readAsDataURL(file);
        });
    };
})();
"""

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MyApplicationTheme {
                CoverPageMakerScreen(
                    onExitApp = { finish() }
                )
            }
        }
    }
}

private class WebViewHolder {
    var instance: WebView? = null
}

private sealed interface JsDialogState {
    data class Alert(val message: String, val result: JsResult) : JsDialogState
    data class Confirm(val message: String, val result: JsResult) : JsDialogState
    data class Prompt(val message: String, val defaultValue: String, val result: JsPromptResult) : JsDialogState
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun CoverPageMakerScreen(onExitApp: () -> Unit) {
    val context = LocalContext.current
    val activity = context as? ComponentActivity
    val hostContext: Context = activity ?: context
    val rootView = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val webViewHolder = remember { WebViewHolder() }
    var webViewGeneration by remember { mutableIntStateOf(0) }
    var jsDialogState by remember { mutableStateOf<JsDialogState?>(null) }
    var showExitDialog by remember { mutableStateOf(false) }
    var pendingFileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val callback = pendingFileCallback
        pendingFileCallback = null
        if (uri != null) {
            callback?.onReceiveValue(arrayOf(uri))
        } else {
            callback?.onReceiveValue(null)
        }
    }

    val documentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val callback = pendingFileCallback
        pendingFileCallback = null
        if (uri != null) {
            callback?.onReceiveValue(arrayOf(uri))
        } else {
            callback?.onReceiveValue(null)
        }
    }

    val assetLoader = remember(hostContext) {
        createCoverPageAssetLoader(hostContext)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> webViewHolder.instance?.onResume()
                Lifecycle.Event.ON_PAUSE -> webViewHolder.instance?.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            pendingFileCallback?.onReceiveValue(null)
            pendingFileCallback = null
        }
    }

    BackHandler(enabled = true) {
        val imeVisible = ViewCompat.getRootWindowInsets(rootView)
            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        val currentWebView = webViewHolder.instance
        if (imeVisible && activity != null) {
            WindowInsetsControllerCompat(activity.window, rootView)
                .hide(WindowInsetsCompat.Type.ime())
        } else if (currentWebView?.canGoBack() == true) {
            currentWebView.goBack()
        } else {
            showExitDialog = true
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        key(webViewGeneration) {
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("cover_page_webview"),
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            allowFileAccess = false
                            allowContentAccess = true
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            builtInZoomControls = true
                            displayZoomControls = false
                            textZoom = 100
                            cacheMode = WebSettings.LOAD_DEFAULT
                        }

                        val bridge = AndroidBridge(
                            context = hostContext,
                            onPrint = { jobName ->
                                postDelayed({
                                    printCurrentCoverPage(hostContext, this, jobName)
                                }, 60L)
                            }
                        )
                        addJavascriptInterface(bridge, "AndroidBridge")

                        webViewClient = CoverPageWebViewClient(
                            context = hostContext,
                            assetLoader = assetLoader,
                            onRenderProcessCrash = { crashedView ->
                                if (webViewHolder.instance === crashedView) {
                                    webViewHolder.instance = null
                                }
                                if (webViewGeneration < 2) {
                                    webViewGeneration++
                                }
                            }
                        )

                    webChromeClient = object : WebChromeClient() {
                        override fun onJsAlert(
                            view: WebView?,
                            url: String?,
                            message: String?,
                            result: JsResult
                        ): Boolean {
                            jsDialogState = JsDialogState.Alert(message.orEmpty(), result)
                            return true
                        }

                        override fun onJsConfirm(
                            view: WebView?,
                            url: String?,
                            message: String?,
                            result: JsResult
                        ): Boolean {
                            jsDialogState = JsDialogState.Confirm(message.orEmpty(), result)
                            return true
                        }

                        override fun onJsPrompt(
                            view: WebView?,
                            url: String?,
                            message: String?,
                            defaultValue: String?,
                            result: JsPromptResult
                        ): Boolean {
                            jsDialogState = JsDialogState.Prompt(
                                message = message.orEmpty(),
                                defaultValue = defaultValue.orEmpty(),
                                result = result
                            )
                            return true
                        }

                        override fun onShowFileChooser(
                            webView: WebView?,
                            filePathCallback: ValueCallback<Array<Uri>>?,
                            fileChooserParams: FileChooserParams?
                        ): Boolean {
                            if (filePathCallback == null) return false
                            pendingFileCallback?.onReceiveValue(null)
                            pendingFileCallback = filePathCallback

                            val acceptTypes = fileChooserParams?.acceptTypes.orEmpty()
                                .filter { it.isNotBlank() }
                            val isImageOnly = acceptTypes.isEmpty() ||
                                acceptTypes.all { it.startsWith("image/") }

                            if (isImageOnly) {
                                imagePickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            } else {
                                documentPickerLauncher.launch(acceptTypes.toTypedArray())
                            }
                            return true
                        }
                    }

                        loadUrl(COVER_PAGE_ASSET_URL)
                        webViewHolder.instance = this
                    }
                },
                onRelease = { view ->
                    if (webViewHolder.instance === view) {
                        webViewHolder.instance = null
                    }
                    view.stopLoading()
                    (view.parent as? ViewGroup)?.removeView(view)
                    view.destroy()
                }
            )
        }
    }

    when (val dialog = jsDialogState) {
        is JsDialogState.Alert -> {
            AlertDialog(
                onDismissRequest = {
                    dialog.result.cancel()
                    jsDialogState = null
                },
                text = { Text(dialog.message) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            dialog.result.confirm()
                            jsDialogState = null
                        },
                        modifier = Modifier.testTag("js_alert_ok_button")
                    ) {
                        Text(stringResource(android.R.string.ok))
                    }
                }
            )
        }

        is JsDialogState.Confirm -> {
            AlertDialog(
                onDismissRequest = {
                    dialog.result.cancel()
                    jsDialogState = null
                },
                text = { Text(dialog.message) },
                dismissButton = {
                    TextButton(
                        onClick = {
                            dialog.result.cancel()
                            jsDialogState = null
                        },
                        modifier = Modifier.testTag("js_confirm_cancel_button")
                    ) {
                        Text(stringResource(android.R.string.cancel))
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            dialog.result.confirm()
                            jsDialogState = null
                        },
                        modifier = Modifier.testTag("js_confirm_ok_button")
                    ) {
                        Text(stringResource(android.R.string.ok))
                    }
                }
            )
        }

        is JsDialogState.Prompt -> {
            var inputValue by remember(dialog) { mutableStateOf(dialog.defaultValue) }
            AlertDialog(
                onDismissRequest = {
                    dialog.result.cancel()
                    jsDialogState = null
                },
                title = { Text(dialog.message) },
                text = {
                    OutlinedTextField(
                        value = inputValue,
                        onValueChange = { inputValue = it },
                        singleLine = true,
                        modifier = Modifier.testTag("js_prompt_input")
                    )
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            dialog.result.cancel()
                            jsDialogState = null
                        }
                    ) {
                        Text(stringResource(android.R.string.cancel))
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            dialog.result.confirm(inputValue)
                            jsDialogState = null
                        }
                    ) {
                        Text(stringResource(android.R.string.ok))
                    }
                }
            )
        }

        null -> Unit
    }

    if (showExitDialog) {
        AlertDialog(
            onDismissRequest = { showExitDialog = false },
            title = { Text(stringResource(R.string.exit_dialog_title)) },
            text = { Text(stringResource(R.string.exit_dialog_message)) },
            dismissButton = {
                TextButton(
                    onClick = { showExitDialog = false },
                    modifier = Modifier.testTag("exit_cancel_button")
                ) {
                    Text(stringResource(R.string.exit_dialog_stay))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showExitDialog = false
                        onExitApp()
                    },
                    modifier = Modifier.testTag("exit_confirm_button")
                ) {
                    Text(stringResource(R.string.exit_dialog_exit))
                }
            }
        )
    }
}

internal fun createCoverPageAssetLoader(context: Context): WebViewAssetLoader {
    return WebViewAssetLoader.Builder()
        .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
        .build()
}

internal class CoverPageWebViewClient(
    private val context: Context,
    private val assetLoader: WebViewAssetLoader,
    private val onRenderProcessCrash: (WebView) -> Unit = {}
) : WebViewClient() {

    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest
    ): WebResourceResponse? {
        return resolveInterceptedRequest(context, assetLoader, request.url)
    }

    override fun onPageCommitVisible(view: WebView, url: String?) {
        super.onPageCommitVisible(view, url)
        view.evaluateJavascript(ANDROID_BRIDGE_BOOTSTRAP_JS.trimIndent(), null)
    }

    override fun onPageFinished(view: WebView, url: String?) {
        super.onPageFinished(view, url)
        view.evaluateJavascript(ANDROID_BRIDGE_BOOTSTRAP_JS.trimIndent(), null)
    }

    @SuppressLint("NewApi")
    override fun onRenderProcessGone(
        view: WebView,
        detail: RenderProcessGoneDetail
    ): Boolean {
        view.stopLoading()
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
        onRenderProcessCrash(view)
        return true
    }
}

internal fun resolveInterceptedRequest(
    context: Context,
    assetLoader: WebViewAssetLoader,
    url: Uri
): WebResourceResponse? {
    val urlStr = url.toString().lowercase()
    if (urlStr.contains("html2canvas")) {
        openAssetResponse(context, "html2canvas.min.js", "application/javascript")?.let {
            return it
        }
    }
    if (urlStr.contains("jspdf")) {
        openAssetResponse(context, "jspdf.umd.min.js", "application/javascript")?.let {
            return it
        }
    }
    return assetLoader.shouldInterceptRequest(url)
}

private fun openAssetResponse(
    context: Context,
    assetName: String,
    mimeType: String
): WebResourceResponse? {
    return try {
        val stream = context.assets.open(assetName)
        WebResourceResponse(
            mimeType,
            "UTF-8",
            200,
            "OK",
            mapOf("Access-Control-Allow-Origin" to "*"),
            stream
        )
    } catch (_: IOException) {
        null
    }
}

internal fun buildA4NoMarginPrintAttributes(): PrintAttributes {
    return PrintAttributes.Builder()
        .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
        .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
        .setResolution(PrintAttributes.Resolution("pdf", "pdf", 300, 300))
        .build()
}

private class AfterPrintRestoreAdapter(
    private val delegate: PrintDocumentAdapter,
    private val onFinished: () -> Unit
) : PrintDocumentAdapter() {
    override fun onStart() {
        delegate.onStart()
    }

    override fun onLayout(
        oldAttributes: PrintAttributes?,
        newAttributes: PrintAttributes?,
        cancellationSignal: CancellationSignal?,
        callback: LayoutResultCallback?,
        extras: Bundle?
    ) {
        delegate.onLayout(oldAttributes, newAttributes, cancellationSignal, callback, extras)
    }

    override fun onWrite(
        pages: Array<out PageRange>?,
        destination: ParcelFileDescriptor?,
        cancellationSignal: CancellationSignal?,
        callback: WriteResultCallback?
    ) {
        delegate.onWrite(pages, destination, cancellationSignal, callback)
    }

    override fun onFinish() {
        try {
            delegate.onFinish()
        } finally {
            onFinished()
        }
    }
}

internal fun printCurrentCoverPage(
    context: Context,
    webView: WebView,
    rawJobName: String? = null
) {
    val printManager = context.getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return
    val jobName = sanitizePrintJobName(rawJobName, context.getString(R.string.app_name))
    val delegate = webView.createPrintDocumentAdapter(jobName)
    val adapter = AfterPrintRestoreAdapter(delegate) {
        webView.post {
            webView.evaluateJavascript(
                "try { window.dispatchEvent(new Event('afterprint')); } catch (e) {}",
                null
            )
        }
    }
    printManager.print(jobName, adapter, buildA4NoMarginPrintAttributes())
}

class AndroidBridge(
    private val context: Context,
    private val onPrint: (String?) -> Unit
) {
    @JavascriptInterface
    fun printCoverPage() {
        onPrint(null)
    }

    @JavascriptInterface
    fun printCoverPage(jobName: String?) {
        onPrint(jobName)
    }

    @JavascriptInterface
    fun sharePdfBase64(base64Data: String, rawFileName: String?) {
        try {
            val cleanBase64 = base64Data.substringAfter("base64,", base64Data).trim()
            val pdfBytes = Base64.decode(cleanBase64, Base64.DEFAULT)
            if (pdfBytes.isEmpty()) {
                throw IllegalArgumentException("Empty PDF payload")
            }

            val fileName = sanitizePdfFileName(rawFileName)
            val outFile = File(context.cacheDir, fileName)
            outFile.writeBytes(pdfBytes)

            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile
            )
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, fileName.removeSuffix(".pdf").replace('_', ' '))
                clipData = ClipData.newUri(context.contentResolver, fileName, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(
                shareIntent,
                context.getString(R.string.share_pdf_chooser_title)
            ).apply {
                if (context !is ComponentActivity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(chooser)
        } catch (_: Exception) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(
                    context,
                    context.getString(R.string.share_pdf_error),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
}

internal fun sanitizePrintJobName(rawName: String?, fallback: String): String {
    val trimmed = rawName?.trim().orEmpty()
    return if (trimmed.isEmpty()) {
        fallback
    } else {
        trimmed.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }
}

internal fun sanitizePdfFileName(rawName: String?): String {
    val trimmed = rawName?.trim().orEmpty()
    val base = if (trimmed.isEmpty()) {
        "Student_Cover_Page.pdf"
    } else {
        trimmed.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }
    return if (base.lowercase().endsWith(".pdf")) base else "$base.pdf"
}
