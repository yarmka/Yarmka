package com.yarmka.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Yarmka: opens the Kaggle notebook, presses "Run All", waits for the Cloudflare link,
 * then shows the Linux desktop full screen. The notebook page stays alive in the background
 * and the app restarts the whole thing if the tunnel dies.
 */
class MainActivity : Activity() {

    companion object {
        const val DEFAULT_NOTEBOOK = "https://www.kaggle.com/code/yarmka/personal-computer/edit"
        const val DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        // Reads the notebook page (and same-origin iframes): tunnel URLs, login details, login-page detection.
        val SCAN_JS = """
(function(){
  var r={login:false,urls:[],user:"",pass:""};
  try{
    var h=location.href;
    r.login=/accounts\.google\.com|\/account\/login|\/account\/signin|\/account\/signup/i.test(h);
    var parts=[];
    parts.push(document.body?document.body.innerText:"");
    var fr=document.getElementsByTagName("iframe");
    for(var i=0;i<fr.length;i++){
      try{var d=fr[i].contentDocument;if(d&&d.body)parts.push(d.body.innerText||"");}catch(e){}
    }
    var t=parts.join("\n");
    var re=/https:\/\/([a-z0-9]+(?:-[a-z0-9]+)+)\.trycloudflare\.com/gi,m,seen={};
    while((m=re.exec(t))!==null){var u=m[0].toLowerCase();if(!seen[u]){seen[u]=1;r.urls.push(u);}}
    var mu=t.match(/USUARIO\s*:\s*([^\s"']{3,})/g);
    if(mu){var x=mu[mu.length-1].replace(/^USUARIO\s*:\s*/,"");if(x!=="No")r.user=x;}
    var mp=t.match(/PASSWORD\s*:\s*([^\s"']{4,})/g);
    if(mp){r.pass=mp[mp.length-1].replace(/^PASSWORD\s*:\s*/,"");}
  }catch(e){}
  return r;
})()
"""

        // Finds and clicks "Run All" (or opens the Run menu first). Returns a short status string.
        val CLICK_JS = """
(function(){
  function vis(e){var r=e.getBoundingClientRect();return r.width>0&&r.height>0;}
  function lab(e){return ((e.innerText||e.textContent||"")+"").trim();}
  function find(rx,sel,last){
    var els=document.querySelectorAll(sel),hit=null;
    for(var i=0;i<els.length;i++){
      var e=els[i],t=lab(e),a=(e.getAttribute("aria-label")||"").trim();
      if(((t.length<=14&&rx.test(t))||(a.length<=20&&rx.test(a)))&&vis(e)){hit=e;if(!last)return e;}
    }
    return hit;
  }
  var dlg=document.querySelectorAll("[role=dialog] button,[role=alertdialog] button,dialog button");
  for(var i=0;i<dlg.length;i++){
    var t=lab(dlg[i]);
    if(/^(run all|continue|start session|got it)${'$'}/i.test(t)&&vis(dlg[i])){dlg[i].click();return "confirmed";}
  }
  var all=find(/^run all${'$'}/i,"button,[role=menuitem],[role=button],li,a",false)||find(/^run all${'$'}/i,"span,div",true);
  if(all){all.click();return "clicked-all";}
  if(ALLOW){
    var run=find(/^run${'$'}/i,"button,[role=button],[role=menuitem]",false);
    if(run){run.click();return "opened-menu";}
  }
  return "not-found";
})()
"""
    }

    private enum class Phase { BOOT, READY }

    private lateinit var prefs: SharedPreferences
    private lateinit var bar: LinearLayout
    private lateinit var status: TextView
    private lateinit var notebook: WebView
    private lateinit var linux: WebView

    private val h = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private var phase = Phase.BOOT
    private var loaded = false
    private var loadedAt = 0L
    private var runClickedAt = 0L
    private var clickTries = 0
    private var menuTries = 0
    private var candidate = ""
    private var candAlive: Boolean? = null
    private var urlSeenAt = 0L
    private var readyUrl = ""
    private var user = ""
    private var pass = ""
    private var authTries = 0
    private var probing = false
    private var failCount = 0
    private var lastProbeAt = 0L
    private var lastRestart = 0L
    private var linuxShown = false
    private val deadUntil = HashMap<String, Long>()

    private val ticker = object : Runnable {
        override fun run() {
            try {
                tick()
            } catch (e: Exception) {
            }
            h.postDelayed(this, 3000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("yarmka", Context.MODE_PRIVATE)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WebView.setWebContentsDebuggingEnabled(true)
        buildUi()
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        KeepAliveService.start(this, "Starting...")
        askBattery(false)
        loadNotebook()
        h.postDelayed(ticker, 3000)
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun btn(t: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = t
        b.isAllCaps = false
        b.textSize = 12f
        b.setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40))
        lp.rightMargin = dp(6)
        b.layoutParams = lp
        return b
    }

    private fun buildUi() {
        val rootLayout = LinearLayout(this)
        rootLayout.orientation = LinearLayout.VERTICAL
        rootLayout.setBackgroundColor(Color.BLACK)

        bar = LinearLayout(this)
        bar.orientation = LinearLayout.VERTICAL
        bar.setBackgroundColor(Color.parseColor("#0F172A"))
        bar.setPadding(dp(8), dp(6), dp(8), dp(6))

        status = TextView(this)
        status.setTextColor(Color.WHITE)
        status.textSize = 13f
        status.text = "Starting..."
        bar.addView(status)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.addView(btn("Linux") { showLinux(true) })
        row.addView(btn("Notebook") { showLinux(false) })
        row.addView(btn("Keyboard") { toggleKeyboard() })
        row.addView(btn("Run now") { clickRun(true) })
        row.addView(btn("Restart") { lastRestart = 0L; restart("manual") })
        row.addView(btn("Link") { editLink() })
        row.addView(btn("Battery") { askBattery(true) })
        row.addView(btn("Exit") { exitApp() })
        val sv = HorizontalScrollView(this)
        sv.isHorizontalScrollBarEnabled = false
        sv.addView(row)
        bar.addView(sv)

        val content = FrameLayout(this)
        notebook = WebView(this)
        linux = WebView(this)
        content.addView(notebook, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        content.addView(linux, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        linux.visibility = View.INVISIBLE

        rootLayout.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        rootLayout.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(rootLayout)

        setupNotebook()
        setupLinux()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupNotebook() {
        val s = notebook.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.setSupportZoom(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.userAgentString = DESKTOP_UA
        s.mediaPlaybackRequiresUserGesture = false
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(notebook, true)
        notebook.webChromeClient = WebChromeClient()
        notebook.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                loaded = true
                loadedAt = System.currentTimeMillis()
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url?.toString() ?: return false
                return !(u.startsWith("http://") || u.startsWith("https://"))
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupLinux() {
        val s = linux.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        linux.setBackgroundColor(Color.BLACK)
        linux.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.deny()
            }
        }
        linux.webViewClient = object : WebViewClient() {
            override fun onReceivedHttpAuthRequest(view: WebView?, handler: HttpAuthHandler?, host: String?, realm: String?) {
                if (handler == null) return
                if (user.isNotEmpty() && pass.isNotEmpty() && authTries < 2) {
                    authTries++
                    handler.proceed(user, pass)
                } else {
                    promptAuth(handler)
                }
            }
        }
    }

    private fun promptAuth(handler: HttpAuthHandler) {
        val u = EditText(this)
        u.hint = "Username"
        u.setText(user)
        val p = EditText(this)
        p.hint = "Password"
        p.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(20), dp(8), dp(20), 0)
        box.addView(u)
        box.addView(p)
        AlertDialog.Builder(this)
            .setTitle("Linux login")
            .setView(box)
            .setPositiveButton("OK") { _, _ ->
                user = u.text.toString()
                pass = p.text.toString()
                handler.proceed(user, pass)
            }
            .setNegativeButton("Cancel") { _, _ -> handler.cancel() }
            .setOnCancelListener { handler.cancel() }
            .show()
    }

    private fun editLink() {
        val e = EditText(this)
        e.setText(notebookUrl())
        AlertDialog.Builder(this)
            .setTitle("Kaggle notebook link")
            .setView(e)
            .setPositiveButton("Save") { _, _ ->
                val v = e.text.toString().trim()
                if (v.startsWith("https://")) {
                    prefs.edit().putString("nb", v).apply()
                    restart("link changed")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    private fun setStatus(t: String) {
        status.text = t
    }

    @Suppress("DEPRECATION")
    private fun immersive(on: Boolean) {
        window.decorView.systemUiVisibility = if (on) {
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        } else {
            View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    private fun showLinux(on: Boolean) {
        if (on && readyUrl.isEmpty()) {
            toast("Linux is not ready yet")
            return
        }
        linuxShown = on
        linux.visibility = if (on) View.VISIBLE else View.INVISIBLE
        bar.visibility = if (on) View.GONE else View.VISIBLE
        immersive(on)
        if (on) linux.requestFocus()
    }

    private fun toggleKeyboard() {
        if (linuxShown) linux.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        @Suppress("DEPRECATION")
        imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (linuxShown) {
            bar.visibility = if (bar.visibility == View.GONE) View.VISIBLE else View.GONE
            return
        }
        if (notebook.canGoBack()) notebook.goBack() else moveTaskToBack(true)
    }

    private fun exitApp() {
        stopService(Intent(this, KeepAliveService::class.java))
        finishAndRemoveTask()
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    private fun askBattery(force: Boolean) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            if (force) toast("Battery is already unrestricted")
            return
        }
        if (!force && prefs.getBoolean("askedBattery", false)) return
        prefs.edit().putBoolean("askedBattery", true).apply()
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: Exception) {
            }
        }
    }

    // ------------------------------------------------------------------ logic

    private fun notebookUrl(): String = prefs.getString("nb", DEFAULT_NOTEBOOK) ?: DEFAULT_NOTEBOOK

    private fun loadNotebook() {
        loaded = false
        notebook.loadUrl(notebookUrl())
    }

    private fun tick() {
        notebook.resumeTimers()
        val now = System.currentTimeMillis()
        if (phase == Phase.READY) monitorReady(now)
        if (!loaded) {
            if (phase != Phase.READY) setStatus("Loading Kaggle...")
            return
        }
        notebook.evaluateJavascript(SCAN_JS) { raw -> onScan(raw) }
    }

    private fun onScan(raw: String?) {
        if (raw == null || raw == "null") return
        val j = try { JSONObject(raw) } catch (e: Exception) { return }
        val now = System.currentTimeMillis()

        if (j.optBoolean("login")) {
            if (phase != Phase.READY) setStatus("Sign in to Kaggle in the page below (email sign-in works best)")
            return
        }
        val u = j.optString("user")
        val p = j.optString("pass")
        if (u.isNotEmpty() && p.isNotEmpty()) {
            user = u
            pass = p
        }
        if (phase == Phase.READY) return

        var cand = ""
        val arr = j.optJSONArray("urls")
        if (arr != null) {
            for (i in arr.length() - 1 downTo 0) {
                val c = arr.getString(i)
                if ((deadUntil[c] ?: 0L) <= now) {
                    cand = c
                    break
                }
            }
        }
        if (cand.isNotEmpty()) {
            if (cand != candidate) {
                candidate = cand
                urlSeenAt = now
                candAlive = null
            }
            if (candAlive == null) {
                probeCandidate(cand)
                setStatus("Checking the Linux link...")
                return
            }
            if (candAlive == true) {
                if (pass.isNotEmpty() || now - urlSeenAt > 60000L) {
                    startLinux(cand)
                } else {
                    setStatus("Waiting for the login details...")
                }
                return
            }
        }
        maybeRun(now)
    }

    private fun probeCandidate(c: String) {
        if (probing) return
        probing = true
        io.execute {
            val ok = probe(c)
            h.post {
                probing = false
                if (c == candidate) {
                    if (ok) {
                        candAlive = true
                    } else {
                        deadUntil[c] = System.currentTimeMillis() + 30000L
                        candidate = ""
                        candAlive = null
                    }
                }
            }
        }
    }

    private fun probe(u: String): Boolean {
        return try {
            val c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.instanceFollowRedirects = false
            c.requestMethod = "GET"
            val code = c.responseCode
            c.disconnect()
            code < 500 && code != 404
        } catch (e: Exception) {
            false
        }
    }

    private fun maybeRun(now: Long) {
        if (runClickedAt != 0L) {
            val mins = (now - runClickedAt) / 60000L
            setStatus("Notebook is running... waiting for the Linux link ($mins min)")
            if (now - runClickedAt < 90000L) {
                notebook.evaluateJavascript("var ALLOW=false;$CLICK_JS", null)
            }
            if (now - runClickedAt > 40 * 60000L) {
                runClickedAt = 0L
                clickTries = 0
                menuTries = 0
            }
            return
        }
        if (now - loadedAt < 8000L) {
            setStatus("Opening the notebook...")
            return
        }
        clickRun(false)
    }

    private fun clickRun(manual: Boolean) {
        val allow = manual || menuTries < 3
        notebook.evaluateJavascript("var ALLOW=$allow;$CLICK_JS") { r ->
            val res = (r ?: "").trim('"')
            clickTries++
            when (res) {
                "clicked-all" -> {
                    runClickedAt = System.currentTimeMillis()
                    setStatus("Running all cells...")
                    KeepAliveService.start(this, "Notebook is starting...")
                }
                "opened-menu" -> {
                    menuTries++
                    setStatus("Opening the Run menu...")
                }
                "confirmed" -> setStatus("Confirming...")
                else -> setStatus("Looking for Run All ($clickTries) - tap Run All yourself if it takes long")
            }
        }
    }

    private fun startLinux(u: String) {
        phase = Phase.READY
        readyUrl = u
        failCount = 0
        authTries = 0
        lastProbeAt = System.currentTimeMillis()
        linux.loadUrl(u)
        setStatus("Linux is running")
        KeepAliveService.start(this, "Linux desktop is running")
        showLinux(true)
    }

    private fun monitorReady(now: Long) {
        if (probing || now - lastProbeAt < 20000L) return
        lastProbeAt = now
        probing = true
        val u = readyUrl
        io.execute {
            val ok = probe(u)
            h.post {
                probing = false
                if (u == readyUrl) {
                    if (ok) {
                        failCount = 0
                    } else {
                        failCount++
                        if (failCount >= 3) restart("tunnel stopped responding")
                    }
                }
            }
        }
    }

    private fun restart(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastRestart < 180000L) return
        lastRestart = now
        if (readyUrl.isNotEmpty()) deadUntil[readyUrl] = now + 30000L
        phase = Phase.BOOT
        readyUrl = ""
        candidate = ""
        candAlive = null
        runClickedAt = 0L
        clickTries = 0
        menuTries = 0
        failCount = 0
        linux.loadUrl("about:blank")
        showLinux(false)
        setStatus("Restarting ($reason)...")
        KeepAliveService.start(this, "Restarting the session...")
        loadNotebook()
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onResume() {
        super.onResume()
        if (linuxShown) immersive(true)
        notebook.resumeTimers()
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onStop() {
        notebook.resumeTimers()
        super.onStop()
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        if (isFinishing) {
            notebook.destroy()
            linux.destroy()
        }
        super.onDestroy()
    }
}
