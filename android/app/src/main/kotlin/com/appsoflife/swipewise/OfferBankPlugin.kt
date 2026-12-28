package com.appsoflife.swipewise

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * A bank the app can open. Hosts and paths are fixed here: a setting from the
 * server can pick another page below [offersArea], never another site.
 */
internal enum class OfferSite(
    val id: String,
    private val domain: String,
    val origin: String,
    val signIn: String,
    /** Start of path + `#` + fragment. The script runs only below it. */
    val scriptArea: String,
    val offersArea: String,
) {
    CHASE(
        "chase", "chase.com", "https://secure.chase.com",
        "/web/auth/dashboard",
        "/web/auth/dashboard#/dashboard/",
        "/web/auth/dashboard#/dashboard/merchantOffers/",
    ),
    US_BANK(
        "usbank", "usbank.com", "https://onlinebanking.usbank.com",
        "/auth/login/",
        "/digital/servicing/dominjection/",
        "/digital/servicing/dominjection/",
    );

    /** The bank's own site, over https. Pages elsewhere are not opened. */
    fun owns(url: Uri): Boolean {
        val host = url.host?.lowercase() ?: return false
        return url.scheme == "https" && (host == domain || host.endsWith(".$domain"))
    }

    fun runsScriptAt(url: Uri) = isAtOrigin(url) && place(url).startsWith(scriptArea)

    /** Full address of [path], or null when it isn't an offers page of this bank. */
    fun offersUrl(path: String): String? {
        if (!path.startsWith(offersArea) || ".." in path) return null
        val url = Uri.parse(origin + path)
        return if (isAtOrigin(url) && place(url).startsWith(offersArea)) url.toString() else null
    }

    private fun isAtOrigin(url: Uri) =
        "${url.scheme}://${url.host}" == origin && url.port == -1 && url.userInfo == null

    companion object {
        fun byId(id: String?) = entries.firstOrNull { it.id == id }

        /** Path and page, without the queries: those carry account ids. */
        fun place(url: Uri) =
            url.path.orEmpty() + "#" + url.fragment.orEmpty().substringBefore('?').substringBefore(';')
    }
}

/** Settings from the server count only with our signature, whoever served them. */
internal object OfferSignature {
    /** The private half is not on any server (`tool/sign_offers_config.sh`). */
    private const val PUBLIC_KEY =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEPe673B6Ck/z6r9ccT5U1vYkgM4sw" +
            "hjIdTcXf2TLDButtSBNiySQes+dHK5iO7HzdO6QbhfnBzBA3OKExWn4eNA=="

    fun matches(payload: String?, signature: String?): Boolean {
        if (payload == null || signature == null) return false
        return runCatching {
            val key = KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(PUBLIC_KEY)))
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(payload.toByteArray())
                verify(Base64.getDecoder().decode(signature))
            }
        }.getOrDefault(false)
    }
}

/**
 * The bank's own site in a WebView, for signing in and reading offers.
 *
 * The view sits in the activity beside Flutter's: in front while the person
 * signs in, behind it while the script works. Behind, it stays attached and
 * laid out, so the page goes on loading. What the page says is data from the
 * outside: Dart checks every message.
 */
class OfferBankPlugin : FlutterPlugin, ActivityAware, MethodChannel.MethodCallHandler {
    private lateinit var context: Context
    private lateinit var channel: MethodChannel
    private var activity: Activity? = null
    private var session: Session? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, CHANNEL)
        channel.setMethodCallHandler(this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        close()
        channel.setMethodCallHandler(null)
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding.activity
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) =
        onAttachedToActivity(binding)

    override fun onDetachedFromActivity() {
        if (session != null) {
            OfferSyncService.cutOff(context)
            event("gone")
        }
        close()
        activity = null
    }

    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "supported" -> result.success(supported())
            "isSigned" -> result.success(
                OfferSignature.matches(call.argument("payload"), call.argument("signature")),
            )
            "open" -> open(call, result)
            "load" -> {
                val url = call.argument<String>("path")?.let { path -> session?.site?.offersUrl(path) }
                if (url != null) session?.web?.loadUrl(url)
                result.success(url != null)
            }
            "reload" -> result.success(session?.web?.reload() != null)
            "place" -> {
                session?.place(call.arguments as? Map<*, *>)
                result.success(null)
            }
            "awake" -> {
                session?.awake(call.arguments == true)
                result.success(null)
            }
            "work" -> {
                if (session != null) {
                    OfferSyncService.work(
                        context,
                        OfferSyncService.Note(
                            title = call.argument<String>("title").orEmpty(),
                            body = call.argument<String>("body").orEmpty(),
                            done = call.argument<Int>("done") ?: 0,
                            total = call.argument<Int>("total") ?: 0,
                            cutOff = call.argument("cutOff"),
                        ),
                    )
                }
                result.success(null)
            }
            "rest" -> {
                OfferSyncService.rest(context)
                result.success(null)
            }
            "isWorking" -> result.success(OfferSyncService.isRunning)
            "back" -> result.success(session?.back() ?: false)
            "send" -> result.success(session?.send(call.arguments as String) ?: false)
            "close" -> {
                close()
                result.success(null)
            }
            "keepOnly" -> {
                keepOnly(call.arguments<List<String>>().orEmpty().toSet())
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    /**
     * Separate cookies per bank and a message channel tied to one site: an old
     * WebView without them can't do this safely. Asking loads WebView, so the
     * answer is kept until WebView changes.
     */
    private fun supported(): Boolean {
        val version = runCatching { WebViewCompat.getCurrentWebViewPackage(context)?.versionName }.getOrNull() ?: return false
        val prefs = prefs()
        if (prefs.getString(KEY_CHECKED, null) == version) return prefs.getBoolean(KEY_SUPPORTED, false)
        val ok = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
                WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        }.getOrDefault(false)
        prefs.edit().putString(KEY_CHECKED, version).putBoolean(KEY_SUPPORTED, ok).apply()
        return ok
    }

    private fun open(call: MethodCall, result: MethodChannel.Result) {
        val site = OfferSite.byId(call.argument("bank"))
        val profile = call.argument<String>("profile")
        val activity = activity
        if (site == null || profile == null || !PROFILE.matches(profile) || activity == null || !supported()) {
            result.error("unavailable", null, null)
            return
        }
        close()
        // Written first: a sign-in must never exist that `keepOnly` can't find.
        val prefs = prefs()
        prefs.edit().putStringSet(KEY_PROFILES, prefs.getStringSet(KEY_PROFILES, emptySet()).orEmpty() + profile).commit()
        session = try {
            Session(activity, site, profile)
        } catch (e: Exception) {
            Log.w("SW.offers", "bank page not opened: ${e.javaClass.simpleName}")
            result.error("unavailable", null, null)
            return
        }
        session?.web?.loadUrl(site.origin + site.signIn)
        result.success(null)
    }

    private fun close() {
        if (session != null) OfferSyncService.rest(context)
        session?.end()
        session = null
    }

    /**
     * Erases every bank sign-in but [keep]. Android can't delete a profile that
     * was used since the app started, so it is emptied now and deleted by a
     * later call: the app calls this at each start.
     */
    private fun keepOnly(keep: Set<String>) {
        val prefs = prefs()
        val known = prefs.getStringSet(KEY_PROFILES, emptySet()).orEmpty()
        val gone = known - keep
        if (gone.isEmpty() || !supported()) return
        if (session?.profile in gone) close()
        val store = ProfileStore.getInstance()
        val left = gone.filterNot { name ->
            runCatching {
                store.deleteProfile(name)
                true
            }.getOrElse {
                // Only now: opening a profile is what makes it undeletable.
                runCatching {
                    store.getProfile(name)?.run {
                        cookieManager.removeAllCookies { cookieManager.flush() }
                        webStorage.deleteAllData()
                    }
                }
                false
            }
        }
        prefs.edit().putStringSet(KEY_PROFILES, (known - gone) + left).commit()
    }

    private fun prefs() = context.getSharedPreferences("offers", Context.MODE_PRIVATE)

    private fun event(type: String, value: Any? = null) = channel.invokeMethod(type, value)

    /**
     * Tells its page that it is still on screen while a sync goes on without the
     * app: a page that knows it is hidden slows down its own work.
     */
    private class PageView(activity: Activity) : WebView(activity) {
        override fun onWindowVisibilityChanged(visibility: Int) =
            super.onWindowVisibilityChanged(if (OfferSyncService.isRunning) VISIBLE else visibility)
    }

    private inner class Session(private val activity: Activity, val site: OfferSite, val profile: String) {
        private val content: ViewGroup = activity.findViewById(android.R.id.content)
        private val flutter: View? = content.getChildAt(0)
        private var front = false
        private val holder = object : FrameLayout(activity) {
            // Behind, nothing that Flutter leaves over may reach the page.
            override fun dispatchTouchEvent(e: MotionEvent) = front && super.dispatchTouchEvent(e)
        }
        val web = PageView(activity)
        private var page: JavaScriptReplyProxy? = null
        private val script = activity.assets.open("offers/${site.id}.js").bufferedReader().use { it.readText() }

        init {
            WebViewCompat.setProfile(web, profile)
            web.settings.apply {
                @Suppress("SetJavaScriptEnabled")
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            web.webViewClient = Client()
            WebViewCompat.addWebMessageListener(web, LISTENER, setOf(site.origin)) { _, message, _, mainFrame, reply ->
                val text = message.data
                if (mainFrame && text != null && text.length <= MAX_MESSAGE) {
                    page = reply
                    event("message", text)
                }
            }
            holder.addView(web, FrameLayout.LayoutParams(-1, -1))
            // Flutter sizes this view around the bars and the keyboard already.
            ViewCompat.setOnApplyWindowInsetsListener(holder) { _, _ -> WindowInsetsCompat.CONSUMED }
            // For as long as the page is attached, also behind Flutter: Android can
            // draw the window before Flutter's first frame when the app comes back.
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            content.addView(holder, 0, FrameLayout.LayoutParams(-1, -1))
            place(null)
        }

        /** In front at the given place, or behind Flutter when null. */
        fun place(at: Map<*, *>?) {
            front = at != null
            fun px(key: String) = (at?.get(key) as? Number)?.toInt() ?: 0
            holder.layoutParams = if (front) {
                FrameLayout.LayoutParams(px("width"), px("height")).apply {
                    leftMargin = px("left")
                    topMargin = px("top")
                }
            } else {
                FrameLayout.LayoutParams(-1, -1)
            }
            holder.importantForAccessibility =
                if (front) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            holder.descendantFocusability =
                if (front) ViewGroup.FOCUS_AFTER_DESCENDANTS else ViewGroup.FOCUS_BLOCK_DESCENDANTS
            if (front) {
                holder.bringToFront()
            } else {
                leavePage()
                flutter?.bringToFront()
            }
        }

        private fun leavePage() {
            activity.getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(holder.windowToken, 0)
            web.clearFocus()
            flutter?.requestFocus()
        }

        /** While the script works: Android cuts the network of a phone that went to sleep. */
        fun awake(on: Boolean) {
            if (on) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        fun back(): Boolean {
            if (!web.canGoBack()) return false
            web.goBack()
            return true
        }

        fun send(json: String): Boolean {
            val page = page ?: return false
            return runCatching { page.postMessage(json) }.isSuccess
        }

        fun end() {
            ProfileStore.getInstance().getProfile(profile)?.cookieManager?.flush()
            leavePage()
            content.removeView(holder)
            holder.removeAllViews()
            web.destroy()
            activity.window.clearFlags(
                WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            )
        }

        private fun at(url: String?, loaded: Boolean) {
            val uri = Uri.parse(url ?: return)
            if (site.runsScriptAt(uri)) web.evaluateJavascript(script, null)
            event("page", mapOf("host" to uri.host, "place" to OfferSite.place(uri), "loaded" to loaded))
        }

        private inner class Client : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) =
                r.isForMainFrame && !site.owns(r.url)

            override fun onPageStarted(v: WebView, url: String?, icon: Bitmap?) {
                page = null
            }

            override fun doUpdateVisitedHistory(v: WebView, url: String?, isReload: Boolean) = at(url, false)

            override fun onPageFinished(v: WebView, url: String?) = at(url, true)

            override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                if (r.isForMainFrame) event("failed")
            }

            override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (session === this@Session) {
                    close()
                    event("gone")
                }
                return true
            }

            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? =
                if (BuildConfig.DEBUG) fakePage(r.url) else null
        }

        /**
         * Test pages at the bank's address (`tool/offers_fake/README.md`): with
         * `files/offers_fake/` on the phone, nothing goes to the network.
         */
        private fun fakePage(url: Uri): WebResourceResponse? {
            val root = File(context.filesDir, "offers_fake")
            if (!root.isDirectory) return null
            val file = File(root, "${url.host}.html")
            return if (file.isFile) WebResourceResponse("text/html", "utf-8", file.inputStream())
            else WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), null)
        }
    }

    companion object {
        const val CHANNEL = "com.appsoflife/offers"
        private const val LISTENER = "swipewiseOffers"
        private const val MAX_MESSAGE = 4 * 1024 * 1024
        private const val KEY_CHECKED = "webview"
        private const val KEY_SUPPORTED = "supported"
        private const val KEY_PROFILES = "profiles"
        private val PROFILE = Regex("offers_[0-9a-f]{16}")
    }
}
