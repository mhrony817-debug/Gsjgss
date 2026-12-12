package com.example

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.print.PrintAttributes
import android.util.Base64
import android.webkit.WebView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun `manifest locks portrait and declares zero extra permissions`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("Cover Page Maker", context.getString(R.string.app_name))

        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS or PackageManager.GET_ACTIVITIES or PackageManager.GET_PROVIDERS
        )
        val requestedPermissions = packageInfo.requestedPermissions.orEmpty().toSet()
        assertFalse(requestedPermissions.contains(Manifest.permission.INTERNET))
        assertFalse(requestedPermissions.contains(Manifest.permission.READ_EXTERNAL_STORAGE))
        assertFalse(requestedPermissions.contains(Manifest.permission.WRITE_EXTERNAL_STORAGE))
        assertFalse(requestedPermissions.contains("android.permission.READ_MEDIA_IMAGES"))

        val mainActivity = packageInfo.activities?.firstOrNull { it.name.endsWith("MainActivity") }
        assertNotNull(mainActivity)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, mainActivity?.screenOrientation)

        val provider = packageInfo.providers?.firstOrNull {
            it.authority == "${context.packageName}.fileprovider"
        }
        assertNotNull(provider)
    }

    @Test
    fun `offline assets and cover page html exist and intercept requests offline`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val htmlText = context.assets.open("Cover_Page_v2.html").bufferedReader().use { it.readText() }
        assertTrue(htmlText.contains("html2canvas/1.4.1/html2canvas.min.js"))
        assertTrue(htmlText.contains("jspdf/2.5.1/jspdf.umd.min.js"))
        assertTrue(htmlText.contains("shareCoverToWhatsApp('pdf')"))
        assertTrue(htmlText.contains("cu_cover_student_slots_v3"))

        assertTrue(COVER_PAGE_ASSET_URL.startsWith("https://appassets.androidplatform.net/assets/"))
        assertFalse(COVER_PAGE_ASSET_URL.startsWith("file://"))

        val assetLoader = createCoverPageAssetLoader(context)

        val htmlResponse = resolveInterceptedRequest(context, assetLoader, Uri.parse(COVER_PAGE_ASSET_URL))
        assertNotNull(htmlResponse)
        assertEquals("text/html", htmlResponse?.mimeType)

        val html2canvasResponse = resolveInterceptedRequest(
            context,
            assetLoader,
            Uri.parse("https://cdnjs.cloudflare.com/ajax/libs/html2canvas/1.4.1/html2canvas.min.js")
        )
        assertNotNull(html2canvasResponse)
        assertEquals("application/javascript", html2canvasResponse?.mimeType)
        assertEquals("*", html2canvasResponse?.responseHeaders?.get("Access-Control-Allow-Origin"))
        val html2canvasJs = html2canvasResponse!!.data.bufferedReader().use { it.readText() }
        assertTrue(html2canvasJs.contains("html2canvas"))

        val jspdfResponse = resolveInterceptedRequest(
            context,
            assetLoader,
            Uri.parse("https://cdnjs.cloudflare.com/ajax/libs/jspdf/2.5.1/jspdf.umd.min.js")
        )
        assertNotNull(jspdfResponse)
        assertEquals("application/javascript", jspdfResponse?.mimeType)
        assertEquals("*", jspdfResponse?.responseHeaders?.get("Access-Control-Allow-Origin"))
        val jspdfJs = jspdfResponse!!.data.bufferedReader().use { it.readText() }
        assertTrue(jspdfJs.contains("jsPDF"))
    }

    @Test
    fun `webview configures settings and back button shows exit dialog`() {
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("cover_page_webview").assertIsDisplayed()

        val webView = findWebView(composeTestRule.activity.window.decorView)
        assertNotNull(webView)
        assertTrue(webView!!.settings.javaScriptEnabled)
        assertTrue(webView.settings.domStorageEnabled)
        assertFalse(webView.settings.allowFileAccess)
        assertEquals(100, webView.settings.textZoom)
        assertNotNull(shadowOf(webView).getJavascriptInterface("AndroidBridge"))
        assertFalse(shadowOf(webView).wasDestroyCalled())

        composeTestRule.activityRule.scenario.onActivity { activity ->
            activity.onBackPressedDispatcher.onBackPressed()
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("exit_confirm_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("exit_cancel_button").performClick()
        composeTestRule.waitForIdle()
        assertFalse(shadowOf(webView).wasDestroyCalled())

        // Verify onRenderProcessGone handles renderer crash gracefully and mounts a fresh WebView
        val detail = object : android.webkit.RenderProcessGoneDetail() {
            override fun didCrash(): Boolean = true
            override fun rendererPriorityAtExit(): Int = 2
        }
        var handled = false
        composeTestRule.activityRule.scenario.onActivity {
            handled = webView.webViewClient.onRenderProcessGone(webView, detail)
        }
        composeTestRule.waitForIdle()
        assertTrue(handled)
        assertTrue(shadowOf(webView).wasDestroyCalled())
        val recreatedWebView = findWebView(composeTestRule.activity.window.decorView)
        assertNotNull(recreatedWebView)
        assertFalse(recreatedWebView === webView)
        assertFalse(shadowOf(recreatedWebView!!).wasDestroyCalled())
    }

    @Test
    fun `sharePdfBase64 writes cache file and launches ACTION_SEND chooser`() {
        val samplePdfBytes = "%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF".toByteArray()
        val dataUrl = "data:application/pdf;base64," +
            Base64.encodeToString(samplePdfBytes, Base64.NO_WRAP)

        val bridge = AndroidBridge(composeTestRule.activity) {}
        bridge.sharePdfBase64(dataUrl, "Mahmudul_Hasan_Rony_Cover_Page.pdf")

        val expectedFile = File(composeTestRule.activity.cacheDir, "Mahmudul_Hasan_Rony_Cover_Page.pdf")
        assertTrue(expectedFile.exists())
        assertEquals(samplePdfBytes.size.toLong(), expectedFile.length())

        val launchedIntent = shadowOf(composeTestRule.activity).nextStartedActivity
        assertNotNull(launchedIntent)
        assertEquals(Intent.ACTION_CHOOSER, launchedIntent.action)

        @Suppress("DEPRECATION")
        val targetIntent = launchedIntent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull(targetIntent)
        assertEquals(Intent.ACTION_SEND, targetIntent?.action)
        assertEquals("application/pdf", targetIntent?.type)
        assertTrue((targetIntent?.flags ?: 0) and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)

        @Suppress("DEPRECATION")
        val sharedUri = targetIntent?.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        assertNotNull(sharedUri)
        assertEquals("${composeTestRule.activity.packageName}.fileprovider", sharedUri?.authority)
        assertTrue(sharedUri.toString().endsWith("/Mahmudul_Hasan_Rony_Cover_Page.pdf"))
    }

    @Test
    fun `print attributes enforce ISO A4 with zero margins and bridge invokes print`() {
        val attributes = buildA4NoMarginPrintAttributes()
        assertEquals(PrintAttributes.MediaSize.ISO_A4, attributes.mediaSize)
        assertEquals(PrintAttributes.Margins.NO_MARGINS, attributes.minMargins)

        var capturedJobName: String? = null
        val bridge = AndroidBridge(composeTestRule.activity) { jobName ->
            capturedJobName = jobName
        }
        bridge.printCoverPage("Kamrul_Islam_Cover_Page")
        assertEquals("Kamrul_Islam_Cover_Page", capturedJobName)
        assertEquals("Student_Cover_Page.pdf", sanitizePdfFileName("  "))
        assertEquals("A_B_Cover_Page.pdf", sanitizePdfFileName("A/B Cover Page"))
    }

    private fun findWebView(view: android.view.View): WebView? {
        if (view is WebView) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                findWebView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }
}
