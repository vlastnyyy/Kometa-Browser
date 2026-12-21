package ru.kometa.browser

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale

const val NEWTAB = "https://appassets.androidplatform.net/assets/newtab.html"
private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
private val ENGINES = listOf(
    Triple("Яндекс", "https://yandex.ru/search/", "text"),
    Triple("Google", "https://www.google.com/search", "q"),
    Triple("DuckDuckGo", "https://duckduckgo.com/", "q")
)

class Tab(val id: Int, var url: String, var title: String = "") {
    var web: WebView? = null
    var state: Bundle? = null
    var icon: Bitmap? = null
    var last: Long = SystemClock.elapsedRealtime()
    var playing = false
    var desktop = false
}

class MainActivity : AppCompatActivity() {
    private lateinit var root: FrameLayout
    private lateinit var main: LinearLayout
    private lateinit var addr: EditText
    private lateinit var tabsBtn: TextView
    private lateinit var menuBtn: TextView
    private lateinit var prog: ProgressBar
    private lateinit var content: FrameLayout
    private lateinit var sugg: ListView
    private lateinit var panel: LinearLayout
    private lateinit var tabList: ListView
    private lateinit var fs: FrameLayout

    private val tabs = mutableListOf<Tab>()
    private var cur: Tab? = null
    private var nextId = 1
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private lateinit var loader: WebViewAssetLoader

    private var adblock = true
    private var darkPages = false
    private var engine = 0
    private var background = false
    private var silent = false

    private val cache = HashMap<String, List<String>>()
    private var suggReq = 0
    private var suggTask: Runnable? = null
    private var suggItems: List<String> = emptyList()

    private var customView: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private var fileCb: ValueCallback<Array<Uri>>? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsRu = false
    private var ttsTarget: Tab? = null

    private val mobileUA by lazy {
        WebSettings.getDefaultUserAgent(this).replace("; wv", "").replace("Version/4.0 ", "")
    }
    private val docStart by lazy { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) }

    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val d = res.data
        val uris = if (res.resultCode == RESULT_OK && d != null) {
            WebChromeClient.FileChooserParams.parseResult(res.resultCode, d)
        } else null
        fileCb?.onReceiveValue(uris)
        fileCb = null
    }
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    // ------------------------------------------------------------ запуск

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("kometa", MODE_PRIVATE)
        adblock = prefs.getBoolean("adblock", true)
        darkPages = prefs.getBoolean("dark", false)
        engine = prefs.getInt("engine", 0).coerceIn(0, ENGINES.size - 1)

        root = findViewById(R.id.root)
        main = findViewById(R.id.main)
        addr = findViewById(R.id.addr)
        tabsBtn = findViewById(R.id.tabsBtn)
        menuBtn = findViewById(R.id.menuBtn)
        prog = findViewById(R.id.prog)
        content = findViewById(R.id.content)
        sugg = findViewById(R.id.sugg)
        panel = findViewById(R.id.panel)
        tabList = findViewById(R.id.tabList)
        fs = findViewById(R.id.fs)

        loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        initTts()
        setupUi()
        restoreSession()
        handleIntent(intent)
        ui.postDelayed(hib, 20_000)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                onBack()
            }
        })
    }

    private fun handleIntent(i: Intent?) {
        val d = i?.data ?: return
        if (d.scheme == "http" || d.scheme == "https") newTab(d.toString())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun setupUi() {
        addr.setOnFocusChangeListener { _, f ->
            if (f) {
                silent = true
                addr.setText(urlForEdit())
                silent = false
                addr.selectAll()
            } else {
                hideSuggest()
                showUrlText()
            }
        }
        addr.setOnEditorActionListener { _, _, _ ->
            go(addr.text.toString())
            true
        }
        addr.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!silent && addr.hasFocus()) onType(s?.toString() ?: "")
            }
        })
        tabsBtn.setOnClickListener { showPanel() }
        menuBtn.setOnClickListener { showMenu() }
        findViewById<TextView>(R.id.panelNew).setOnClickListener {
            panel.visibility = View.GONE
            newTab(NEWTAB)
        }
        findViewById<TextView>(R.id.panelDone).setOnClickListener { panel.visibility = View.GONE }
        tabList.adapter = tabAdapter
        tabList.setOnItemClickListener { _, _, pos, _ ->
            panel.visibility = View.GONE
            if (pos in tabs.indices) activate(tabs[pos])
        }
        sugg.setOnItemClickListener { _, _, pos, _ ->
            suggItems.getOrNull(pos)?.let { go(it) }
        }
    }

    private fun onBack() {
        if (customView != null) {
            hideCustom()
            return
        }
        if (panel.visibility == View.VISIBLE) {
            panel.visibility = View.GONE
            return
        }
        if (sugg.visibility == View.VISIBLE) {
            hideSuggest()
            addr.clearFocus()
            return
        }
        val w = cur?.web
        if (w != null && w.canGoBack()) {
            w.goBack()
            return
        }
        finish()
    }

    // ------------------------------------------------------------ адресная строка

    private fun urlForEdit(): String {
        val u = cur?.url ?: ""
        return if (u == NEWTAB) "" else u
    }

    private fun pretty(u: String): String {
        val h = Uri.parse(u).host
        return if (h != null) h.removePrefix("www.") else u
    }

    private fun showUrlText() {
        if (addr.hasFocus()) return
        val u = cur?.url ?: ""
        silent = true
        addr.setText(if (u == NEWTAB || u.isBlank()) "" else pretty(u))
        silent = false
    }

    private fun normalize(input: String): String {
        val s = input.trim()
        if (s.isEmpty()) return ""
        if (s.startsWith("http://") || s.startsWith("https://") || s.startsWith("file://") || s.startsWith("about:")) return s
        if (!s.contains(' ') && (s.contains('.') || s.startsWith("localhost"))) return "https://$s"
        val e = ENGINES[engine]
        return "${e.second}?${e.third}=${Net.enc(s)}"
    }

    private fun go(text: String) {
        val u = normalize(text)
        if (u.isEmpty()) return
        hideSuggest()
        addr.clearFocus()
        hideKeyboard()
        val t = cur ?: return
        t.url = u
        t.web?.loadUrl(u)
        showUrlText()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(addr.windowToken, 0)
    }

    private fun showSuggest(list: List<String>) {
        if (list.isEmpty()) {
            hideSuggest()
            return
        }
        suggItems = list
        sugg.adapter = ArrayAdapter(this, R.layout.item_row, list)
        sugg.visibility = View.VISIBLE
    }

    private fun hideSuggest() {
        sugg.visibility = View.GONE
        suggItems = emptyList()
    }

    private fun onType(q: String) {
        val t = q.trim()
        suggTask?.let { ui.removeCallbacks(it) }
        if (t.isEmpty()) {
            hideSuggest()
            return
        }
        val cached = cache[t]
        if (cached != null) {
            showSuggest(cached)
            return
        }
        val my = ++suggReq
        val task = Runnable {
            Net.pool.execute {
                val r = Net.suggest(t)
                runOnUiThread {
                    cache[t] = r
                    if (my == suggReq && addr.hasFocus() && addr.text.toString().trim() == t) showSuggest(r)
                }
            }
        }
        suggTask = task
        ui.postDelayed(task, 90)
    }

    // ------------------------------------------------------------ вкладки

    private fun restoreSession() {
        val raw = prefs.getString("tabs", null)
        if (raw != null) {
            try {
                val a = JSONArray(raw)
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    tabs.add(Tab(nextId++, o.getString("u"), o.optString("t")))
                }
            } catch (e: Exception) {
            }
        }
        if (tabs.isEmpty()) tabs.add(Tab(nextId++, NEWTAB))
        val idx = prefs.getInt("cur", 0).coerceIn(0, tabs.size - 1)
        activate(tabs[idx])
    }

    private fun saveSession() {
        val a = JSONArray()
        for (t in tabs) a.put(JSONObject().put("u", t.url).put("t", t.title))
        val idx = tabs.indexOf(cur).coerceAtLeast(0)
        prefs.edit().putString("tabs", a.toString()).putInt("cur", idx).apply()
    }

    private fun newTab(url: String) {
        val t = Tab(nextId++, url)
        tabs.add(t)
        activate(t)
    }

    private fun activate(t: Tab) {
        val prev = cur
        if (prev != null && prev !== t) {
            prev.last = SystemClock.elapsedRealtime()
            val pw = prev.web
            if (pw != null && !prev.playing) pw.onPause()
        }
        cur = t
        content.removeAllViews()
        if (t.web == null) ensureWeb(t)
        val w = t.web
        if (w != null) {
            (w.parent as? ViewGroup)?.removeView(w)
            content.addView(
                w,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            w.onResume()
        }
        t.last = SystemClock.elapsedRealtime()
        addr.clearFocus()
        hideSuggest()
        updateChrome()
        saveSession()
    }

    private fun updateChrome() {
        tabsBtn.text = tabs.size.toString()
        showUrlText()
        prog.visibility = View.GONE
    }

    private fun ensureWeb(t: Tab) {
        val w = makeWeb(t)
        t.web = w
        val st = t.state
        if (st != null) {
            w.restoreState(st)
            t.state = null
        } else if (t.url.isNotBlank()) {
            w.loadUrl(t.url)
        }
    }

    private fun destroyWeb(t: Tab) {
        val w = t.web ?: return
        t.web = null
        t.playing = false
        (w.parent as? ViewGroup)?.removeView(w)
        w.stopLoading()
        w.destroy()
    }

    private fun closeTab(t: Tab) {
        val idx = tabs.indexOf(t)
        if (idx < 0) return
        tabs.removeAt(idx)
        destroyWeb(t)
        if (tabs.isEmpty()) {
            newTab(NEWTAB)
            return
        }
        if (t === cur) {
            activate(tabs[minOf(idx, tabs.size - 1)])
        } else {
            updateChrome()
            saveSession()
        }
    }

    // Вкладки, которыми не пользуются, выгружаются из памяти (история и позиция сохраняются).
    private fun hibernate(maxIdleMs: Long) {
        val now = SystemClock.elapsedRealtime()
        for (t in tabs) {
            val w = t.web ?: continue
            if (t === cur || t.playing) continue
            if (now - t.last < maxIdleMs) continue
            val b = Bundle()
            w.saveState(b)
            t.state = b
            destroyWeb(t)
        }
        if (panel.visibility == View.VISIBLE) tabAdapter.notifyDataSetChanged()
    }

    private val hib = object : Runnable {
        override fun run() {
            hibernate(120_000)
            ui.postDelayed(this, 20_000)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) hibernate(0)
    }

    private fun showPanel() {
        addr.clearFocus()
        hideKeyboard()
        hideSuggest()
        tabAdapter.notifyDataSetChanged()
        panel.visibility = View.VISIBLE
    }

    private val tabAdapter = object : BaseAdapter() {
        override fun getCount() = tabs.size
        override fun getItem(position: Int): Any = tabs[position]
        override fun getItemId(position: Int): Long = tabs[position].id.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val v = convertView ?: LayoutInflater.from(this@MainActivity).inflate(R.layout.item_tab, parent, false)
            val t = tabs[position]
            val title = if (t.title.isNotBlank()) t.title else if (t.url == NEWTAB) "Новая вкладка" else pretty(t.url)
            v.findViewById<TextView>(R.id.ttl).text = title
            val sub = if (t.url == NEWTAB) "" else pretty(t.url)
            v.findViewById<TextView>(R.id.sub).text = if (t.web == null) "$sub  ·  спит" else sub
            val ico = v.findViewById<ImageView>(R.id.ico)
            val letter = v.findViewById<TextView>(R.id.letter)
            val ic = t.icon
            if (ic != null) {
                ico.setImageBitmap(ic)
                ico.visibility = View.VISIBLE
                letter.visibility = View.INVISIBLE
            } else {
                ico.visibility = View.GONE
                letter.visibility = View.VISIBLE
                letter.text = title.take(1).uppercase()
            }
            v.setBackgroundColor(if (t === cur) 0xFF2A2142.toInt() else 0)
            v.findViewById<TextView>(R.id.cls).setOnClickListener {
                closeTab(t)
                notifyDataSetChanged()
            }
            return v
        }
    }

    // ------------------------------------------------------------ WebView

    private fun applyDesktop(w: WebView, desktop: Boolean) {
        val s = w.settings
        s.userAgentString = if (desktop) DESKTOP_UA else mobileUA
        s.useWideViewPort = true
        s.loadWithOverviewMode = desktop
    }

    private fun applyDark(w: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(w.settings, darkPages)
        }
    }

    private fun scriptsLoaded(): String = Scripts.all(userJs())

    @SuppressLint("SetJavaScriptEnabled")
    private fun makeWeb(t: Tab): WebView {
        val w = WebView(this)
        w.setBackgroundColor(0xFF120F1C.toInt())
        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.setSupportMultipleWindows(true)
        s.javaScriptCanOpenWindowsAutomatically = true
        s.setSupportZoom(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.allowFileAccess = false
        s.allowContentAccess = false
        applyDesktop(w, t.desktop)
        applyDark(w)
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        w.addJavascriptInterface(Bridge(t), "Android")
        if (docStart) {
            WebViewCompat.addDocumentStartJavaScript(w, scriptsLoaded(), setOf("*"))
        }
        w.webViewClient = Client(t)
        w.webChromeClient = Chrome(t)
        w.setDownloadListener { url, ua, cd, mime, _ ->
            try {
                val name = URLUtil.guessFileName(url, cd, mime)
                val req = DownloadManager.Request(Uri.parse(url))
                req.setTitle(name)
                req.setMimeType(mime)
                req.addRequestHeader("User-Agent", ua)
                CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
                req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                toast("Загрузка началась: $name")
            } catch (e: Exception) {
                toast("Не удалось скачать файл")
            }
        }
        return w
    }

    private inner class Client(val t: Tab) : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val u = request?.url ?: return null
            loader.shouldInterceptRequest(u)?.let { return it }
            if (adblock && Ads.blocked(u.host)) {
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }
            return null
        }

        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val u = request?.url ?: return false
            val sc = u.scheme ?: ""
            if (sc == "http" || sc == "https" || sc == "about" || sc == "data" || sc == "blob" || sc == "file") return false
            try {
                val i = if (sc == "intent") Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, u)
                i.addCategory(Intent.CATEGORY_BROWSABLE)
                startActivity(i)
            } catch (e: Exception) {
            }
            return true
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            if (url != null) t.url = url
            if (!docStart) view?.evaluateJavascript(scriptsLoaded(), null)
            if (t === cur) {
                prog.progress = 0
                prog.visibility = View.VISIBLE
                showUrlText()
            }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            if (url != null) t.url = url
            if (t === cur) prog.visibility = View.GONE
            saveSession()
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            if (url != null) t.url = url
            if (t === cur) showUrlText()
        }
    }

    private inner class Chrome(val t: Tab) : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            if (t !== cur) return
            prog.progress = newProgress
            prog.visibility = if (newProgress < 100) View.VISIBLE else View.GONE
        }

        override fun onReceivedTitle(view: WebView?, title: String?) {
            t.title = title ?: ""
            if (panel.visibility == View.VISIBLE) tabAdapter.notifyDataSetChanged()
        }

        override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
            if (icon != null) t.icon = Bitmap.createScaledBitmap(icon, 48, 48, true)
        }

        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
            if (resultMsg == null) return false
            val nt = Tab(nextId++, "")
            tabs.add(nt)
            val w = makeWeb(nt)
            nt.web = w
            val tr = resultMsg.obj as WebView.WebViewTransport
            tr.webView = w
            resultMsg.sendToTarget()
            activate(nt)
            return true
        }

        override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
            if (view == null) return
            if (customView != null) {
                callback?.onCustomViewHidden()
                return
            }
            customView = view
            customCb = callback
            fs.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            fs.visibility = View.VISIBLE
            main.visibility = View.GONE
            bars(false)
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }

        override fun onHideCustomView() {
            hideCustom()
        }

        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            if (filePathCallback == null || fileChooserParams == null) return false
            fileCb?.onReceiveValue(null)
            fileCb = filePathCallback
            return try {
                picker.launch(fileChooserParams.createIntent())
                true
            } catch (e: Exception) {
                fileCb = null
                false
            }
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            request?.deny()
        }
    }

    private fun hideCustom() {
        val v = customView ?: return
        fs.removeView(v)
        fs.visibility = View.GONE
        main.visibility = View.VISIBLE
        customView = null
        customCb?.onCustomViewHidden()
        customCb = null
        bars(true)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    private fun bars(show: Boolean) {
        val c = WindowCompat.getInsetsController(window, window.decorView)
        if (show) {
            c.show(WindowInsetsCompat.Type.systemBars())
        } else {
            c.hide(WindowInsetsCompat.Type.systemBars())
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    // ------------------------------------------------------------ мост страница <-> приложение

    private inner class Bridge(val t: Tab) {
        @JavascriptInterface
        fun post(raw: String) {
            try {
                val j = JSONObject(raw)
                when (j.optString("cmd")) {
                    "audio" -> {
                        val on = j.optBoolean("on")
                        runOnUiThread {
                            t.playing = on
                            updateService()
                        }
                    }
                    "suggest" -> {
                        val q = j.optString("text")
                        Net.pool.execute {
                            val r = Net.suggest(q)
                            val data = JSONObject().put("q", q).put("items", JSONArray(r)).toString()
                            runOnUiThread { t.web?.evaluateJavascript("window.setSuggest&&window.setSuggest($data)", null) }
                        }
                    }
                    "tr" -> {
                        val id = j.optInt("id")
                        val text = j.optString("text")
                        Net.pool.execute {
                            val r = Net.translate(text)
                            val arg = if (r == null) "null" else JSONObject.quote(r)
                            runOnUiThread { t.web?.evaluateJavascript("window.__kmTr&&window.__kmTr($id,$arg)", null) }
                        }
                    }
                    "tts" -> {
                        val id = j.optInt("id")
                        val text = j.optString("text")
                        Net.pool.execute {
                            val r = Net.tts(text)
                            val arg = if (r == null) "null" else JSONObject.quote(r)
                            runOnUiThread { t.web?.evaluateJavascript("window.__kmTts&&window.__kmTts($id,$arg)", null) }
                        }
                    }
                }
            } catch (e: Exception) {
            }
        }

        @JavascriptInterface
        fun speak(id: String, text: String, rate: Double) {
            runOnUiThread {
                ttsTarget = t
                speakNative(id, text, rate)
            }
        }

        @JavascriptInterface
        fun hasRu(): Boolean = ttsReady && ttsRu

        @JavascriptInterface
        fun toast(msg: String) {
            runOnUiThread { this@MainActivity.toast(msg) }
        }

        @JavascriptInterface
        fun engine(): String {
            val e = ENGINES[this@MainActivity.engine]
            return JSONObject().put("action", e.second).put("param", e.third).toString()
        }
    }

    // ------------------------------------------------------------ голос

    private fun initTts() {
        tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) {
                val r = tts?.setLanguage(Locale("ru", "RU")) ?: TextToSpeech.LANG_NOT_SUPPORTED
                ttsRu = r >= TextToSpeech.LANG_AVAILABLE
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        spoken(utteranceId)
                    }

                    @Suppress("OVERRIDE_DEPRECATION")
                    override fun onError(utteranceId: String?) {
                        spoken(utteranceId)
                    }
                })
                ttsReady = true
            }
        }
    }

    private fun spoken(id: String?) {
        if (id == null) return
        val t = ttsTarget
        runOnUiThread { t?.web?.evaluateJavascript("window.__kmSpoken&&window.__kmSpoken('$id')", null) }
    }

    private fun speakNative(id: String, text: String, rate: Double) {
        val engineTts = tts
        if (engineTts == null || !ttsReady) {
            spoken(id)
            return
        }
        engineTts.setSpeechRate(rate.toFloat())
        engineTts.speak(text, TextToSpeech.QUEUE_ADD, null, id)
    }

    // ------------------------------------------------------------ меню

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    }

    private fun showMenu() {
        val pm = PopupMenu(this, menuBtn)
        val m = pm.menu
        m.add(0, 1, 0, "Новая вкладка")
        m.add(0, 2, 0, "Вперёд")
        m.add(0, 3, 0, "Обновить")
        m.add(0, 4, 0, "Озвучка видео на русском")
        m.add(0, 5, 0, if (cur?.desktop == true) "Мобильная версия сайта" else "Версия для компьютера")
        m.add(0, 6, 0, "Расширения")
        m.add(0, 7, 0, "Поисковая система")
        m.add(0, 8, 0, "Загрузки")
        m.add(0, 9, 0, "Очистить данные сайтов")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> newTab(NEWTAB)
                2 -> cur?.web?.let { if (it.canGoForward()) it.goForward() }
                3 -> cur?.web?.reload()
                4 -> {
                    val t = cur
                    if (t != null && t.url.contains("youtube.com")) {
                        t.web?.evaluateJavascript("window.__kmToggle&&window.__kmToggle()", null)
                    } else {
                        toast("Откройте видео на YouTube")
                    }
                }
                5 -> {
                    val t = cur
                    val w = t?.web
                    if (t != null && w != null) {
                        t.desktop = !t.desktop
                        applyDesktop(w, t.desktop)
                        w.reload()
                    }
                }
                6 -> extensionsDialog()
                7 -> engineDialog()
                8 -> try {
                    startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
                } catch (e: Exception) {
                    toast("Не удалось открыть загрузки")
                }
                9 -> AlertDialog.Builder(this)
                    .setTitle("Очистить данные сайтов?")
                    .setMessage("Будут удалены куки, кэш и входы в аккаунты.")
                    .setPositiveButton("Очистить") { _, _ ->
                        CookieManager.getInstance().removeAllCookies(null)
                        WebStorage.getInstance().deleteAllData()
                        tabs.forEach { it.web?.clearCache(true) }
                        toast("Готово")
                    }
                    .setNegativeButton("Отмена", null)
                    .show()
            }
            true
        }
        pm.show()
    }

    private fun engineDialog() {
        val names = ENGINES.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Поисковая система")
            .setSingleChoiceItems(names, engine) { d, i ->
                engine = i
                prefs.edit().putInt("engine", i).apply()
                d.dismiss()
            }
            .show()
    }

    private fun extensionsDialog() {
        val items = arrayOf("Блокировщик рекламы", "Тёмные страницы")
        val checked = booleanArrayOf(adblock, darkPages)
        AlertDialog.Builder(this)
            .setTitle("Расширения")
            .setMultiChoiceItems(items, checked) { _, i, c ->
                checked[i] = c
                if (i == 0) {
                    adblock = c
                    prefs.edit().putBoolean("adblock", c).apply()
                } else {
                    darkPages = c
                    prefs.edit().putBoolean("dark", c).apply()
                    tabs.forEach { t -> t.web?.let { applyDark(it) } }
                }
            }
            .setPositiveButton("Готово", null)
            .setNeutralButton("Мои скрипты") { _, _ -> scriptsDialog() }
            .setNegativeButton("О расширениях") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("О расширениях")
                    .setMessage(
                        "Расширения из магазина Chrome на Android в браузерах на системном WebView установить нельзя: " +
                            "такой поддержки в нём нет. Вместо них здесь встроены блокировщик рекламы и тёмные страницы, " +
                            "а также свои скрипты (как в Tampermonkey): вставьте код JavaScript, и он будет запускаться " +
                            "на нужных сайтах.\n\nЕсли нужны именно расширения из магазина, установите Firefox для Android."
                    )
                    .setPositiveButton("Понятно", null)
                    .show()
            }
            .show()
    }

    private fun loadScripts(): MutableList<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        try {
            val a = JSONArray(prefs.getString("scripts", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(o.getString("n") to o.getString("c"))
            }
        } catch (e: Exception) {
        }
        return out
    }

    private fun saveScripts(l: List<Pair<String, String>>) {
        val a = JSONArray()
        l.forEach { a.put(JSONObject().put("n", it.first).put("c", it.second)) }
        prefs.edit().putString("scripts", a.toString()).apply()
    }

    private fun userJs(): String = loadScripts().joinToString("") { Scripts.userBlock(it.second) }

    private fun scriptsDialog() {
        val list = loadScripts()
        val names = list.map { it.first }.toMutableList()
        names.add("+ Добавить скрипт")
        AlertDialog.Builder(this)
            .setTitle("Мои скрипты")
            .setItems(names.toTypedArray()) { _, i ->
                if (i == list.size) {
                    addScriptDialog()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle(list[i].first)
                        .setMessage("Удалить скрипт?")
                        .setPositiveButton("Удалить") { _, _ ->
                            list.removeAt(i)
                            saveScripts(list)
                            toast("Удалено. Откройте новую вкладку")
                        }
                        .setNegativeButton("Отмена", null)
                        .show()
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun addScriptDialog() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        val pad = (16 * resources.displayMetrics.density).toInt()
        box.setPadding(pad, pad, pad, 0)
        val name = EditText(this)
        name.hint = "Название"
        val code = EditText(this)
        code.hint = "Код JavaScript (можно со строкой // @match https://сайт/*)"
        code.minLines = 6
        code.gravity = Gravity.TOP
        box.addView(name)
        box.addView(code)
        AlertDialog.Builder(this)
            .setTitle("Новый скрипт")
            .setView(box)
            .setPositiveButton("Сохранить") { _, _ ->
                val n = name.text.toString().trim().ifEmpty { "Скрипт" }
                val c = code.text.toString()
                if (c.isNotBlank()) {
                    val l = loadScripts()
                    l.add(n to c)
                    saveScripts(l)
                    toast("Сохранено. Откройте новую вкладку")
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // ------------------------------------------------------------ жизненный цикл

    private fun updateService() {
        val any = tabs.any { it.playing }
        try {
            val i = Intent(this, AudioService::class.java)
            if (any && background) startForegroundService(i) else stopService(i)
        } catch (e: Exception) {
        }
    }

    override fun onPause() {
        super.onPause()
        background = true
        val t = cur
        if (t != null && !t.playing) t.web?.onPause()
        saveSession()
        updateService()
    }

    override fun onResume() {
        super.onResume()
        background = false
        cur?.web?.onResume()
        updateService()
    }

    override fun onDestroy() {
        ui.removeCallbacks(hib)
        tts?.shutdown()
        for (t in tabs) destroyWeb(t)
        super.onDestroy()
    }
}
