package com.thelightphone.lightpage

import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LightWebViewClientTest {

    private val injection =
        PageInjector(baseCss = "", readerCss = "", readabilityJs = "", purifyJs = "", hooksJs = "")

    @Test
    fun `tls error is surfaced`() {
        val client = client()
        val handler = mockk<SslErrorHandler>(relaxed = true)
        val error = mockk<SslError>()

        client.onReceivedSslError(mockk(), handler, error)

        verify { handler.cancel() }
        assertEquals(BrowserError.Tls, lastError)
    }

    @Test
    fun `renderer crash is surfaced`() {
        val client = client()
        val detail = mockk<RenderProcessGoneDetail>()

        val consumed = client.onRenderProcessGone(mockk(), detail)

        assertTrue(consumed)
        assertEquals(BrowserError.RendererGone, lastError)
    }

    @Test
    fun `main frame network error is surfaced as offline`() {
        val client = client()
        val request = mainFrameRequest()
        val error = mockk<WebResourceError>().apply {
            every { errorCode } returns WebViewClient.ERROR_HOST_LOOKUP
        }

        client.onReceivedError(mockk(), request, error)

        assertEquals(BrowserError.Offline, lastError)
    }

    @Test
    fun `main frame ssl error is surfaced as tls`() {
        val client = client()
        val request = mainFrameRequest()
        val error = mockk<WebResourceError>().apply {
            every { errorCode } returns WebViewClient.ERROR_FAILED_SSL_HANDSHAKE
        }

        client.onReceivedError(mockk(), request, error)

        assertEquals(BrowserError.Tls, lastError)
    }

    @Test
    fun `non main frame network error is ignored`() {
        val client = client()
        val request = mockk<WebResourceRequest>().apply {
            every { isForMainFrame } returns false
        }
        val error = mockk<WebResourceError>().apply {
            every { errorCode } returns WebViewClient.ERROR_HOST_LOOKUP
        }

        client.onReceivedError(mockk(), request, error)

        assertNull(lastError)
    }

    @Test
    fun `main frame http error is surfaced`() {
        val client = client()
        val request = mainFrameRequest()
        val response = mockk<WebResourceResponse>().apply {
            every { statusCode } returns 404
        }

        client.onReceivedHttpError(mockk(), request, response)

        assertEquals(BrowserError.Http(404), lastError)
    }

    @Test
    fun `non main frame http error is ignored`() {
        val client = client()
        val request = mockk<WebResourceRequest>().apply {
            every { isForMainFrame } returns false
        }
        val response = mockk<WebResourceResponse>().apply {
            every { statusCode } returns 500
        }

        client.onReceivedHttpError(mockk(), request, response)

        assertNull(lastError)
    }

    @Test
    fun `blocked scheme is reported and navigation is overridden`() {
        val client = client()
        val request = mockk<WebResourceRequest>().apply {
            every { url } returns uri("file")
        }

        val override = client.shouldOverrideUrlLoading(mockk(), request)

        assertTrue(override)
        assertEquals(BrowserError.UnsupportedScheme("file"), lastError)
    }

    @Test
    fun `allowed scheme is not overridden`() {
        val client = client()
        val request = mockk<WebResourceRequest>().apply {
            every { url } returns uri("https")
        }

        val override = client.shouldOverrideUrlLoading(mockk(), request)

        assertFalse(override)
        assertNull(lastError)
    }

    @Test
    fun `onPageStarted clears error and reports loading`() {
        val client = client()
        val view = webView()
        client.onPageStarted(view, "https://example.com", mockk<Bitmap>())

        val update = lastUpdate
        assertEquals("https://example.com", update?.url)
        assertTrue(update?.loading == true)
        assertTrue(update?.clearError == true)
        assertEquals(LoadingPhase.PAGE_STARTING, update?.loadingPhase)
    }

    @Test
    fun `onPageFinished preserves existing error`() {
        val client = client()
        val view = webView()
        client.onReceivedError(view, mainFrameRequest(), mockk<WebResourceError>().apply {
            every { errorCode } returns WebViewClient.ERROR_HOST_LOOKUP
        })
        assertEquals(BrowserError.Offline, lastError)

        client.onPageFinished(view, "https://example.com")

        assertEquals(BrowserError.Offline, lastError)
        val update = lastUpdate
        assertEquals("https://example.com", update?.url)
        assertFalse(update?.loading == true)
    }

    @Test
    fun `onPageStarted injects base style with dark theme`() {
        val injector = mockk<PageInjector>(relaxed = true)
        val client = LightWebViewClient(injection = injector, onState = {})
        val view = webView()

        client.onPageStarted(view, "https://example.com", mockk<Bitmap>())

        verify { injector.injectBaseStyle(view, PageTheme.DARK) }
    }

    @Test
    fun `onPageFinished injects reader libraries and page hooks when CSS is enabled`() {
        val injector = mockk<PageInjector>(relaxed = true)
        val client = LightWebViewClient(injection = injector, onState = {})
        val view = webView()

        client.onPageFinished(view, "https://example.com")

        verifyOrder {
            injector.injectReaderLibraries(view)
            injector.injectPageHooks(view)
        }
    }

    @Test
    fun `CSS disabled skips all injection and still reports phases`() {
        val injector = mockk<PageInjector>(relaxed = true)
        val updates = mutableListOf<WebStateUpdate>()
        val client = LightWebViewClient(injection = injector, onState = { updates += it })
        val view = webView()
        client.refreshState(view, BrowserUiState(requestedUrl = "https://example.com", cssInjectionEnabled = false))

        client.onPageStarted(view, "https://example.com", mockk<Bitmap>())
        client.onPageCommitVisible(view, "https://example.com")
        client.onPageFinished(view, "https://example.com")

        verify(exactly = 0) { injector.injectBaseStyle(view, PageTheme.DARK) }
        verify(exactly = 0) { injector.injectReaderLibraries(view) }
        verify(exactly = 0) { injector.injectPageHooks(view) }
        assertEquals(
            listOf(
                LoadingPhase.PAGE_STARTING,
                LoadingPhase.PAGE_COMMIT_VISIBLE,
                LoadingPhase.PAGE_FINISHED,
                LoadingPhase.PAGE_FINISHED
            ),
            updates.mapNotNull { it.loadingPhase }
        )
    }

    @Test
    fun `refreshState updates theme used by onPageStarted`() {
        val injector = mockk<PageInjector>(relaxed = true)
        val client = LightWebViewClient(injection = injector, onState = {})
        val view = webView()
        val lightState = BrowserUiState(
            requestedUrl = "https://example.com",
            pageTheme = PageTheme.LIGHT
        )

        client.refreshState(view, lightState)
        client.onPageStarted(view, "https://example.com", mockk<Bitmap>())

        verify { injector.injectBaseStyle(view, PageTheme.LIGHT) }
    }

    private var lastError: BrowserError? = null
    private var lastUpdate: WebStateUpdate? = null

    private fun client(): LightWebViewClient {
        lastError = null
        lastUpdate = null
        return LightWebViewClient(
            injection = injection,
            onState = {
                lastError = when {
                    it.error != null -> it.error
                    it.clearError -> null
                    else -> lastError
                }
                lastUpdate = it
            }
        )
    }

    private fun webView(): WebView = mockk<WebView>(relaxed = true).apply {
        every { canGoBack() } returns false
        every { canGoForward() } returns false
    }

    private fun mainFrameRequest(scheme: String = "https", host: String = "example.com"): WebResourceRequest {
        val uri = mockk<Uri>().apply {
            every { this@apply.scheme } returns scheme
        }
        return mockk<WebResourceRequest>().apply {
            every { isForMainFrame } returns true
            every { this@apply.url } returns uri
        }
    }

    private fun uri(scheme: String): Uri = mockk<Uri>().apply {
        every { this@apply.scheme } returns scheme
    }
}
