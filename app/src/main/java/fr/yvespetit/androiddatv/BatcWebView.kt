package fr.yvespetit.androiddatv

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

private const val BATC_URL = "https://eshail.batc.org.uk/wb/"
private const val BATC_HOST = "eshail.batc.org.uk"

/** Remove BATC's body margins and Bootstrap spectrum gutters, not its chat layout. */
private val SPECTRUM_EDGE_TO_EDGE_SCRIPT = """
    (function () {
        let style = document.getElementById('android-datv-spectrum-layout');
        if (!style) {
            style = document.createElement('style');
            style.id = 'android-datv-spectrum-layout';
            document.head.appendChild(style);
        }
        style.textContent = `
            html, body { overflow-x: hidden !important; }
            body { margin-left: 0 !important; margin-right: 0 !important; }
            #content > .row, #logo-row { margin-left: 0 !important; margin-right: 0 !important; }
            #fft-col { padding-left: 0 !important; padding-right: 0 !important; }
            #c { display: block; }
        `;
        requestAnimationFrame(function () {
            const column = document.getElementById('fft-col');
            if (!column || document.fullscreenElement || typeof window.initCanvas !== 'function') return;
            // Rebuild at the real new width so station hit-testing and drawing
            // use the same coordinates. Do not merely stretch the old canvas.
            const width = column.clientWidth;
            if (width > 0 && width !== window.canvasWidth) {
                window.canvasWidth = width;
                window.initCanvas();
            }
        });
    })();
""".trimIndent()

/**
 * Live BATC wideband spectrum and chat. The JavaScript bridge is exposed only
 * while the top-level page is the trusted BATC HTTPS page.
 */
@Composable
@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
internal fun BatcWebView(
    controller: BatcWebController,
    onSignalSelected: (frequencyMHz: Double, symbolRateKSymbols: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentCallback by rememberUpdatedState(onSignalSelected)

    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(context).apply {
                controller.attach(this)
                setBackgroundColor(Color.BLACK)
                isVerticalScrollBarEnabled = true
                isHorizontalScrollBarEnabled = false
                isNestedScrollingEnabled = true
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                setOnTouchListener { view, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                            view.parent?.requestDisallowInterceptTouchEvent(true)
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                            view.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                    false
                }
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.loadsImagesAutomatically = true
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
                settings.builtInZoomControls = false
                settings.displayZoomControls = false

                addJavascriptInterface(
                    BatcSignalBridge { frequencyMHz, symbolRate ->
                        currentCallback(frequencyMHz, symbolRate)
                    },
                    "AndroidDatv",
                )
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView,
                        request: WebResourceRequest,
                    ): Boolean = !request.url.isTrustedBatcPage()

                    @Deprecated("Required for Android 6 compatibility")
                    override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                        !Uri.parse(url).isTrustedBatcPage()

                    override fun onPageFinished(view: WebView, url: String) {
                        super.onPageFinished(view, url)
                        if (Uri.parse(url).isTrustedBatcPage()) {
                            view.evaluateJavascript(SPECTRUM_EDGE_TO_EDGE_SCRIPT, null)
                            view.evaluateJavascript(SPECTRUM_SELECTION_SCRIPT, null)
                            view.evaluateJavascript(CHAT_KEYBOARD_SCRIPT, null)
                        }
                    }
                }
                loadUrl(BATC_URL)
            }
        },
        update = { webView ->
            if (!Uri.parse(webView.url ?: "").isTrustedBatcPage()) {
                webView.loadUrl(BATC_URL)
            }
        },
        onRelease = { webView ->
            controller.detach(webView)
            webView.removeJavascriptInterface("AndroidDatv")
            webView.stopLoading()
            webView.destroy()
        },
    )
}

internal class BatcWebController {
    private var webView: WebView? = null

    internal fun attach(view: WebView) {
        webView = view
    }

    internal fun detach(view: WebView) {
        if (webView === view) webView = null
    }

    fun showSpectrum() {
        val view = webView ?: return
        hideKeyboard(view)
        view.evaluateJavascript(
            """
                (function () {
                    if (document.activeElement) document.activeElement.blur();
                    document.getElementById('c')?.scrollIntoView({block:'start',inline:'nearest'});
                })();
            """.trimIndent(),
            null,
        )
    }

    fun showChat() {
        val view = webView ?: return
        hideKeyboard(view)
        view.evaluateJavascript(
            """
                (function () {
                    const input = document.getElementById('batchat-bottom-bar');
                    if (!input) return;
                    input.blur();
                    input.scrollIntoView({block:'center',inline:'nearest'});
                    setTimeout(function () { input.blur(); }, 100);
                })();
            """.trimIndent(),
            null,
        )
        view.postDelayed({
            view.evaluateJavascript("document.getElementById('batchat-bottom-bar')?.blur();", null)
            hideKeyboard(view)
        }, 180)
    }

    private fun hideKeyboard(view: WebView) {
        view.clearFocus()
        val inputMethodManager =
            view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        inputMethodManager.hideSoftInputFromWindow(view.windowToken, 0)
    }
}

private class BatcSignalBridge(
    private val callback: (Double, Int) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun onSignalSelected(frequencyMHz: Double, symbolRateKSymbols: Int) {
        if (!frequencyMHz.isFinite()) return
        mainHandler.post { callback(frequencyMHz, symbolRateKSymbols) }
    }
}

private fun Uri.isTrustedBatcPage(): Boolean =
    scheme.equals("https", ignoreCase = true) &&
        host.equals(BATC_HOST, ignoreCase = true) &&
        path.orEmpty().startsWith("/wb/")

private val SPECTRUM_SELECTION_SCRIPT = """
    (function () {
        if (location.protocol !== 'https:' || location.hostname !== '$BATC_HOST' ||
            !location.pathname.startsWith('/wb/')) return;

        function installSpectrumSelection() {
            const canvas = document.getElementById('c');
            if (!canvas) return false;
            if (canvas.dataset.androidDatvSelectionInstalled) return true;
            canvas.dataset.androidDatvSelectionInstalled = '1';
            canvas.style.touchAction = 'pan-y';

            let touchStartX = 0;
            let touchStartY = 0;
            let touchMoved = false;
            canvas.addEventListener('touchstart', function (event) {
                const touch = event.touches && event.touches[0];
                if (!touch) return;
                touchStartX = touch.clientX;
                touchStartY = touch.clientY;
                touchMoved = false;
            }, {capture: true, passive: true});
            canvas.addEventListener('touchmove', function (event) {
                const touch = event.touches && event.touches[0];
                if (!touch) return;
                const dx = Math.abs(touch.clientX - touchStartX);
                const dy = Math.abs(touch.clientY - touchStartY);
                if (dy > 8 && dy > dx) {
                    touchMoved = true;
                    // Do not let the spectrum's own pointer handlers consume
                    // the vertical pan; WebView can then scroll the document.
                    event.stopImmediatePropagation();
                }
            }, {capture: true, passive: true});
            canvas.addEventListener('touchend', function () {
                setTimeout(function () { touchMoved = false; }, 350);
            }, {capture: true, passive: true});

            if (!window.__androidDatvInitialPositioned) {
                window.__androidDatvInitialPositioned = true;
                setTimeout(function () {
                    canvas.scrollIntoView({block: 'start', inline: 'nearest'});
                }, 250);
            }

            canvas.addEventListener('click', function (event) {
                if (touchMoved) return;
                if (!Array.isArray(window.signals)) return;
                const bounds = canvas.getBoundingClientRect();
                // BATC computes signals[] with canvasWidth/canvasHeight, which
                // are CSS pixels. canvas.width/height include devicePixelRatio
                // on Android and must not be used as the click coordinate space.
                const siteWidth = Number.isFinite(window.canvasWidth) ? window.canvasWidth : bounds.width;
                const siteHeight = Number.isFinite(window.canvasHeight) ? window.canvasHeight : bounds.height;
                const x = (event.clientX - bounds.left) * siteWidth / bounds.width;
                const y = (event.clientY - bounds.top) * siteHeight / bounds.height;
                if (y >= siteHeight * 7 / 8) return;

                // 35 and 66 kS/s carriers are only a few CSS pixels wide. Give
                // them a finger-sized target, while selecting the closest peak
                // when several candidates are nearby.
                const tolerance = Math.max(12, siteWidth * 0.012);
                const signal = window.signals
                    .filter(function (item) {
                        return Number.isFinite(item.start) && Number.isFinite(item.end) &&
                            Number.isFinite(item.top) && Number.isFinite(item.frequency) &&
                            Number.isFinite(item.symbolrate) && item.symbolrate > 0 &&
                            y > item.top && x >= item.start - tolerance && x <= item.end + tolerance;
                    })
                    .sort(function (left, right) {
                        const leftDistance = Math.abs(x - (left.start + left.end) / 2);
                        const rightDistance = Math.abs(x - (right.start + right.end) / 2);
                        return leftDistance - rightDistance;
                    })[0];
                if (!signal || !Number.isFinite(signal.frequency) ||
                    !Number.isFinite(signal.symbolrate)) return;

                // Keep BATC's own white selection frame aligned with the tune.
                window.clicked_x = (signal.start + signal.end) / 2;
                window.clicked_y = Math.max(y, signal.top + 1);
                window.signal_selected = signal;
                if (typeof window.render_signal_selected_box === 'function') {
                    window.render_signal_selected_box(window.clicked_x, window.clicked_y);
                }
                AndroidDatv.onSignalSelected(
                    signal.frequency,
                    Math.round(signal.symbolrate)
                );
            });
            return true;
        }

        if (!installSpectrumSelection()) {
            const observer = new MutationObserver(function () {
                if (installSpectrumSelection()) observer.disconnect();
            });
            observer.observe(document.documentElement, {childList: true, subtree: true});
        }
    })();
""".trimIndent()

private val CHAT_KEYBOARD_SCRIPT = """
    (function () {
        if (location.protocol !== 'https:' || location.hostname !== '$BATC_HOST' ||
            !location.pathname.startsWith('/wb/') || window.__androidDatvChatKeyboardInstalled) return;
        window.__androidDatvChatKeyboardInstalled = true;

        function chatInput(event) {
            const input = event.target;
            return input && input.id === 'batchat-bottom-bar' ? input : null;
        }

        function setSendKeyHint(input) {
            if (input) input.setAttribute('enterkeyhint', 'send');
        }

        setSendKeyHint(document.getElementById('batchat-bottom-bar'));
        document.addEventListener('focusin', function (event) {
            setSendKeyHint(chatInput(event));
        }, true);

        let lastHandledInput = null;
        let lastHandledMessage = '';
        let lastHandledAt = 0;

        function sendThroughBATC(input) {
            const message = input.value.trim();
            if (!message || !window.jQuery) return false;

            const handlers = window.jQuery._data && window.jQuery._data(input, 'events');
            if (!handlers || !handlers.keypress || !handlers.keypress.length) return false;

            const now = performance.now();
            if (input === lastHandledInput && message === lastHandledMessage &&
                now - lastHandledAt < 750) return true;

            const enter = window.jQuery.Event('keypress', {
                which: 13,
                keyCode: 13,
                key: 'Enter',
                code: 'Enter'
            });
            window.jQuery(input).triggerHandler(enter);
            lastHandledInput = input;
            lastHandledMessage = message;
            lastHandledAt = now;
            return true;
        }

        function isReturnKey(event) {
            return event.key === 'Enter' || event.code === 'Enter' ||
                event.keyCode === 13 || event.which === 13;
        }

        function handleKeyboardReturn(event) {
            const input = chatInput(event);
            if (input && isReturnKey(event) && sendThroughBATC(input)) {
                event.preventDefault();
                event.stopImmediatePropagation();
            }
        }

        document.addEventListener('keydown', handleKeyboardReturn, true);
        document.addEventListener('keypress', handleKeyboardReturn, true);
        document.addEventListener('keyup', handleKeyboardReturn, true);
        document.addEventListener('beforeinput', function (event) {
            const input = chatInput(event);
            const insertsReturn = event.inputType === 'insertLineBreak' ||
                event.inputType === 'insertParagraph' || event.data === '\\n' || event.data === '\\r';
            if (input && insertsReturn && sendThroughBATC(input)) {
                event.preventDefault();
                event.stopImmediatePropagation();
            }
        }, true);
    })();
""".trimIndent()
