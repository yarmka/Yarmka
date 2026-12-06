package com.yarmka.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.MutableContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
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

        val C_BG = Color.parseColor("#0B1020")
        val C_SURFACE = Color.parseColor("#131A2E")
        val C_SURFACE2 = Color.parseColor("#1B2440")
        val C_ACCENT = Color.parseColor("#38BDF8")
        val C_OK = Color.parseColor("#22C55E")
        val C_WARN = Color.parseColor("#F59E0B")
        val C_ERR = Color.parseColor("#EF4444")
        val C_TEXT = Color.parseColor("#E5E7EB")
        val C_MUTED = Color.parseColor("#94A3B8")

        // Makes the page believe it is always visible/focused, so it never pauses itself in the background.
        val VIS_JS = """
(function(){try{
  if(window.__yKeep)return;window.__yKeep=1;
  var d=document;
  try{Object.defineProperty(d,'hidden',{get:function(){return false},configurable:true});}catch(e){}
  try{Object.defineProperty(d,'visibilityState',{get:function(){return 'visible'},configurable:true});}catch(e){}
  try{Object.defineProperty(d,'webkitHidden',{get:function(){return false},configurable:true});}catch(e){}
  try{Object.defineProperty(d,'webkitVisibilityState',{get:function(){return 'visible'},configurable:true});}catch(e){}
  d.hasFocus=function(){return true};
  var stop=function(e){e.stopImmediatePropagation();};
  d.addEventListener('visibilitychange',stop,true);
  window.addEventListener('blur',stop,true);
}catch(e){}})()
"""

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
    private lateinit var topBar: LinearLayout
    private lateinit var dot: View
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var banner: TextView
    private lateinit var notebook: WebView
    private lateinit var linux: WebView
    private lateinit var keysBar: HorizontalScrollView
    private lateinit var fab: TextView
    private lateinit var menu: FrameLayout
    private lateinit var menuCard: LinearLayout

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
    private var sessionStartAt = 0L
    private var pingMs = -1L
    private var restarts = 0
    private var keysShown = false
    private var updateUrl = ""
    private var lastUpdateCheck = 0L
    private val deadUntil = HashMap<String, Long>()
    private var authDialog: AlertDialog? = null
    private var reusing = false
    private var exiting = false
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private val fileReq = 77

    // modifier keys for the extra keys bar: Ctrl, Alt, Shift, Win
    private val modCodes = intArrayOf(
        KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_ALT_LEFT,
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_META_LEFT
    )
    private val modOn = BooleanArray(4)
    private val modViews = arrayOfNulls<TextView>(4)

    private val ticker = object : Runnable {
        override fun run() {
            try {
                tick()
            } catch (e: Exception) {
            }
            h.postDelayed(this, 3000)
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("yarmka", Context.MODE_PRIVATE)
        window.statusBarColor = C_SURFACE
        window.navigationBarColor = Color.BLACK
        WebView.setWebContentsDebuggingEnabled(true)
        reusing = Holder.notebook != null && Holder.linux != null && Holder.state != null
        buildUi()
        if (reusing) restoreState()
        applyOrientation()
        applyAwake()
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        } else if (Build.VERSION.SDK_INT < 29) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 2)
        }
        KeepAliveService.start(this, "جاري التشغيل...")
        askBattery(false)
        if (!reusing) {
            loadNotebook()
            resumeLastLinux()
        }
        h.postDelayed(ticker, 3000)
        h.postDelayed({ checkUpdate(false) }, 6000)
    }

    override fun onResume() {
        super.onResume()
        if (linuxShown) immersive(true)
        notebook.resumeTimers()
        notebook.evaluateJavascript(VIS_JS, null)
        linux.evaluateJavascript(VIS_JS, null)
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
        try { authDialog?.dismiss() } catch (e: Exception) {}
        authDialog = null
        if (exiting) {
            notebook.destroy()
            linux.destroy()
            Holder.clear()
        } else {
            // Not an explicit exit (config change, system kill of the UI, swipe from recents):
            // keep both pages running and hand them to the next Activity instead of destroying them.
            saveState()
            for (w in arrayOf<WebView>(notebook, linux)) {
                (w.parent as? ViewGroup)?.removeView(w)
                (w.context as? MutableContextWrapper)?.baseContext = applicationContext
            }
        }
        super.onDestroy()
    }

    private fun saveState() {
        val m = HashMap<String, Any?>()
        m["phase"] = phase.name
        m["loaded"] = loaded
        m["loadedAt"] = loadedAt
        m["runClickedAt"] = runClickedAt
        m["clickTries"] = clickTries
        m["menuTries"] = menuTries
        m["candidate"] = candidate
        m["candAlive"] = candAlive
        m["urlSeenAt"] = urlSeenAt
        m["readyUrl"] = readyUrl
        m["user"] = user
        m["pass"] = pass
        m["authTries"] = authTries
        m["failCount"] = failCount
        m["lastProbeAt"] = lastProbeAt
        m["lastRestart"] = lastRestart
        m["linuxShown"] = linuxShown
        m["sessionStartAt"] = sessionStartAt
        m["pingMs"] = pingMs
        m["restarts"] = restarts
        m["updateUrl"] = updateUrl
        m["deadUntil"] = HashMap(deadUntil)
        Holder.state = m
    }

    @Suppress("UNCHECKED_CAST")
    private fun restoreState() {
        val m = Holder.state ?: return
        phase = try { Phase.valueOf(m["phase"] as String) } catch (e: Exception) { Phase.BOOT }
        loaded = m["loaded"] as? Boolean ?: false
        loadedAt = m["loadedAt"] as? Long ?: 0L
        runClickedAt = m["runClickedAt"] as? Long ?: 0L
        clickTries = m["clickTries"] as? Int ?: 0
        menuTries = m["menuTries"] as? Int ?: 0
        candidate = m["candidate"] as? String ?: ""
        candAlive = m["candAlive"] as? Boolean
        urlSeenAt = m["urlSeenAt"] as? Long ?: 0L
        readyUrl = m["readyUrl"] as? String ?: ""
        user = m["user"] as? String ?: ""
        pass = m["pass"] as? String ?: ""
        authTries = m["authTries"] as? Int ?: 0
        failCount = m["failCount"] as? Int ?: 0
        lastProbeAt = m["lastProbeAt"] as? Long ?: 0L
        lastRestart = m["lastRestart"] as? Long ?: 0L
        sessionStartAt = m["sessionStartAt"] as? Long ?: 0L
        pingMs = m["pingMs"] as? Long ?: -1L
        restarts = m["restarts"] as? Int ?: 0
        updateUrl = m["updateUrl"] as? String ?: ""
        (m["deadUntil"] as? HashMap<String, Long>)?.let { deadUntil.putAll(it) }
        probing = false
        val wasShown = m["linuxShown"] as? Boolean ?: false
        if (phase == Phase.READY && readyUrl.isNotEmpty()) showLinux(wasShown)
        Holder.state = null
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (menu.visibility == View.VISIBLE) {
            toggleMenu(false)
            return
        }
        if (linuxShown) {
            toggleMenu(true)
            return
        }
        if (notebook.canGoBack()) notebook.goBack() else moveTaskToBack(true)
    }

    // ------------------------------------------------------------------ UI helpers

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int = 0): GradientDrawable {
        val g = GradientDrawable()
        g.setColor(color)
        g.cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != 0) g.setStroke(dp(1), strokeColor)
        return g
    }

    private fun circle(color: Int): GradientDrawable {
        val g = GradientDrawable()
        g.shape = GradientDrawable.OVAL
        g.setColor(color)
        return g
    }

    private fun lp(w: Int, hh: Int) = LinearLayout.LayoutParams(w, hh)

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------ UI

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        val root = FrameLayout(this)
        root.setBackgroundColor(C_BG)

        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL

        // top bar
        topBar = LinearLayout(this)
        topBar.orientation = LinearLayout.HORIZONTAL
        topBar.gravity = Gravity.CENTER_VERTICAL
        topBar.setBackgroundColor(C_SURFACE)
        topBar.setPadding(dp(14), dp(8), dp(6), dp(8))

        dot = View(this)
        dot.background = circle(C_ACCENT)
        val dlp = lp(dp(10), dp(10))
        dlp.rightMargin = dp(10)
        topBar.addView(dot, dlp)

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        val title = TextView(this)
        title.text = "Yarmka"
        title.setTextColor(C_ACCENT)
        title.textSize = 12f
        title.typeface = android.graphics.Typeface.DEFAULT_BOLD
        status = TextView(this)
        status.setTextColor(C_TEXT)
        status.textSize = 13f
        status.maxLines = 2
        status.text = "جاري التشغيل..."
        col.addView(title)
        col.addView(status)
        topBar.addView(col, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.weight = 1f })

        val menuBtn = TextView(this)
        menuBtn.text = "☰"
        menuBtn.textSize = 24f
        menuBtn.setTextColor(C_TEXT)
        menuBtn.gravity = Gravity.CENTER
        menuBtn.setOnClickListener { toggleMenu(true) }
        topBar.addView(menuBtn, lp(dp(52), dp(44)))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progress.isIndeterminate = true

        banner = TextView(this)
        banner.setBackgroundColor(C_WARN)
        banner.setTextColor(Color.BLACK)
        banner.textSize = 13f
        banner.gravity = Gravity.CENTER
        banner.setPadding(dp(10), dp(8), dp(10), dp(8))
        banner.visibility = View.GONE
        banner.setOnClickListener {
            if (updateUrl.isNotEmpty()) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(updateUrl)))
                } catch (e: Exception) {
                }
            }
        }

        // web views
        val content = FrameLayout(this)
        if (reusing) {
            notebook = Holder.notebook!!
            linux = Holder.linux!!
            for (w in arrayOf<WebView>(notebook, linux)) {
                (w.parent as? ViewGroup)?.removeView(w)
                (w.context as? MutableContextWrapper)?.baseContext = this
            }
        } else {
            val kn = KeepWebView(MutableContextWrapper(this))
            val kl = KeepWebView(MutableContextWrapper(this))
            notebook = kn
            linux = kl
            Holder.notebook = kn
            Holder.linux = kl
        }
        content.addView(notebook, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        content.addView(linux, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        linux.visibility = View.INVISIBLE

        keysBar = buildKeysBar()
        keysBar.visibility = View.GONE

        column.addView(topBar, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        column.addView(progress, lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))
        column.addView(banner, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        column.addView(content, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0).also { it.weight = 1f })
        column.addView(keysBar, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // floating menu button for full-screen Linux
        fab = TextView(this)
        fab.text = "⋮"
        fab.textSize = 22f
        fab.setTextColor(Color.WHITE)
        fab.gravity = Gravity.CENTER
        fab.background = rounded(Color.parseColor("#CC131A2E"), 22, C_ACCENT)
        fab.alpha = 0.55f
        fab.visibility = View.GONE
        fab.setOnClickListener { toggleMenu(true) }
        val flp = FrameLayout.LayoutParams(dp(44), dp(44))
        flp.gravity = Gravity.TOP or Gravity.END
        flp.topMargin = dp(28)
        flp.rightMargin = dp(10)
        root.addView(fab, flp)

        // menu sheet
        menu = FrameLayout(this)
        menu.setBackgroundColor(Color.parseColor("#B3000000"))
        menu.visibility = View.GONE
        menu.setOnClickListener { toggleMenu(false) }
        val sv = ScrollView(this)
        menuCard = LinearLayout(this)
        menuCard.orientation = LinearLayout.VERTICAL
        menuCard.background = rounded(C_SURFACE, 18, C_SURFACE2)
        menuCard.setPadding(dp(12), dp(14), dp(12), dp(10))
        menuCard.isClickable = true
        sv.addView(menuCard, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val mlp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        mlp.gravity = Gravity.CENTER
        mlp.leftMargin = dp(14)
        mlp.rightMargin = dp(14)
        mlp.topMargin = dp(24)
        mlp.bottomMargin = dp(24)
        menu.addView(sv, mlp)
        root.addView(menu, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        setContentView(root)
        setupNotebook()
        setupLinux()
    }

    private fun keyChip(label: String, onClick: () -> Unit): TextView {
        val t = TextView(this)
        t.text = label
        t.textSize = 13f
        t.setTextColor(C_TEXT)
        t.gravity = Gravity.CENTER
        t.setPadding(dp(14), 0, dp(14), 0)
        t.background = rounded(C_SURFACE2, 10)
        t.setOnClickListener { onClick() }
        val l = lp(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40))
        l.rightMargin = dp(6)
        t.layoutParams = l
        return t
    }

    private fun buildKeysBar(): HorizontalScrollView {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.setPadding(dp(6), dp(5), dp(6), dp(5))
        row.addView(keyChip("Esc") { keyTap(KeyEvent.KEYCODE_ESCAPE) })
        row.addView(keyChip("Tab") { keyTap(KeyEvent.KEYCODE_TAB) })
        val names = arrayOf("Ctrl", "Alt", "Shift", "Win")
        for (i in 0 until 4) {
            val v = keyChip(names[i]) {
                modOn[i] = !modOn[i]
                refreshMods()
            }
            modViews[i] = v
            row.addView(v)
        }
        row.addView(keyChip("↑") { keyTap(KeyEvent.KEYCODE_DPAD_UP) })
        row.addView(keyChip("↓") { keyTap(KeyEvent.KEYCODE_DPAD_DOWN) })
        row.addView(keyChip("←") { keyTap(KeyEvent.KEYCODE_DPAD_LEFT) })
        row.addView(keyChip("→") { keyTap(KeyEvent.KEYCODE_DPAD_RIGHT) })
        row.addView(keyChip("Enter") { keyTap(KeyEvent.KEYCODE_ENTER) })
        row.addView(keyChip("Del") { keyTap(KeyEvent.KEYCODE_FORWARD_DEL) })
        row.addView(keyChip("Home") { keyTap(KeyEvent.KEYCODE_MOVE_HOME) })
        row.addView(keyChip("End") { keyTap(KeyEvent.KEYCODE_MOVE_END) })
        row.addView(keyChip("PgUp") { keyTap(KeyEvent.KEYCODE_PAGE_UP) })
        row.addView(keyChip("PgDn") { keyTap(KeyEvent.KEYCODE_PAGE_DOWN) })
        row.addView(keyChip("F5") { keyTap(KeyEvent.KEYCODE_F5) })
        row.addView(keyChip("F11") { keyTap(KeyEvent.KEYCODE_F11) })
        row.addView(keyChip("Ctrl+C") { sendKeys(KeyEvent.KEYCODE_C, listOf(KeyEvent.KEYCODE_CTRL_LEFT)) })
        row.addView(keyChip("Ctrl+V") { sendKeys(KeyEvent.KEYCODE_V, listOf(KeyEvent.KEYCODE_CTRL_LEFT)) })
        row.addView(keyChip("Ctrl+Z") { sendKeys(KeyEvent.KEYCODE_Z, listOf(KeyEvent.KEYCODE_CTRL_LEFT)) })
        row.addView(keyChip("Alt+Tab") { sendKeys(KeyEvent.KEYCODE_TAB, listOf(KeyEvent.KEYCODE_ALT_LEFT)) })
        val sv = HorizontalScrollView(this)
        sv.isHorizontalScrollBarEnabled = false
        sv.setBackgroundColor(C_SURFACE)
        sv.addView(row)
        return sv
    }

    private fun refreshMods() {
        for (i in 0 until 4) {
            modViews[i]?.background = rounded(if (modOn[i]) C_ACCENT else C_SURFACE2, 10)
            modViews[i]?.setTextColor(if (modOn[i]) Color.BLACK else C_TEXT)
        }
    }

    private fun metaOf(mods: List<Int>): Int {
        var m = 0
        for (k in mods) {
            m = m or when (k) {
                KeyEvent.KEYCODE_CTRL_LEFT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
                KeyEvent.KEYCODE_ALT_LEFT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
                KeyEvent.KEYCODE_SHIFT_LEFT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
                KeyEvent.KEYCODE_META_LEFT -> KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
                else -> 0
            }
        }
        return m
    }

    private fun sendKeys(code: Int, mods: List<Int>) {
        linux.requestFocus()
        val meta = metaOf(mods)
        val t = SystemClock.uptimeMillis()
        for (m in mods) linux.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, m, 0, meta))
        linux.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0, meta))
        linux.dispatchKeyEvent(KeyEvent(t, t + 30, KeyEvent.ACTION_UP, code, 0, meta))
        for (m in mods.reversed()) linux.dispatchKeyEvent(KeyEvent(t, t + 40, KeyEvent.ACTION_UP, m, 0, 0))
    }

    private fun keyTap(code: Int) {
        val mods = ArrayList<Int>()
        for (i in 0 until 4) if (modOn[i]) mods.add(modCodes[i])
        sendKeys(code, mods)
        for (i in 0 until 4) modOn[i] = false
        refreshMods()
    }

    private fun pasteTyping() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
        if (text.isEmpty()) {
            toast("الحافظة فاضية")
            return
        }
        val ev = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.take(2000).toCharArray())
        if (ev == null) {
            toast("النص فيه رموز غير مدعومة (اللصق يدعم الإنجليزي والأرقام فقط)")
            return
        }
        showLinux(true)
        linux.requestFocus()
        var i = 0
        val step = object : Runnable {
            override fun run() {
                var n = 0
                while (i < ev.size && n < 12) {
                    linux.dispatchKeyEvent(ev[i])
                    i++
                    n++
                }
                if (i < ev.size) h.postDelayed(this, 15)
            }
        }
        h.post(step)
    }

    // ------------------------------------------------------------------ menu

    private fun item(label: String, onClick: () -> Unit): TextView {
        val t = TextView(this)
        t.text = label
        t.textSize = 14f
        t.setTextColor(C_TEXT)
        t.gravity = Gravity.CENTER
        t.setPadding(dp(8), dp(10), dp(8), dp(10))
        t.background = rounded(C_SURFACE2, 12)
        t.setOnClickListener {
            toggleMenu(false)
            onClick()
        }
        val l = lp(0, dp(58))
        l.weight = 1f
        l.setMargins(dp(4), dp(4), dp(4), dp(4))
        t.layoutParams = l
        return t
    }

    private fun gridRow(a: TextView, b: TextView?) {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        r.addView(a)
        if (b != null) {
            r.addView(b)
        } else {
            val sp = View(this)
            val l = lp(0, dp(58))
            l.weight = 1f
            sp.layoutParams = l
            r.addView(sp)
        }
        menuCard.addView(r, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun fmtTime(ms: Long): String {
        val s = ms / 1000
        return String.format("%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
    }

    @Suppress("DEPRECATION")
    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }

    private fun buildMenu() {
        menuCard.removeAllViews()
        val head = TextView(this)
        head.setTextColor(C_MUTED)
        head.textSize = 12f
        head.setPadding(dp(6), 0, dp(6), dp(8))
        val sess = if (phase == Phase.READY) fmtTime(System.currentTimeMillis() - sessionStartAt) else "—"
        val ping = if (pingMs >= 0) "$pingMs ms" else "—"
        head.text = "Yarmka ${versionName()}  •  مدة الجلسة: $sess  •  الاستجابة: $ping  •  إعادات التشغيل: $restarts"
        menuCard.addView(head)

        val ld = prefs.getBoolean("linux_desktop", true)
        val nd = prefs.getBoolean("nb_desktop", true)
        val awake = prefs.getBoolean("awake", true)
        val orient = when (prefs.getInt("orient", 0)) {
            1 -> "أفقي"
            2 -> "عمودي"
            else -> "تلقائي"
        }

        gridRow(item("🖥  لينكس") { showLinux(true) }, item("📓  النوت بوك") { showLinux(false) })
        gridRow(
            item("⌨  الكيبورد") { toggleKeyboard() },
            item(if (keysShown) "🎹  إخفاء الأزرار" else "🎹  أزرار إضافية") { toggleKeysBar() }
        )
        gridRow(item("📋  لصق من الحافظة") { pasteTyping() }, item("🔄  إعادة تحميل لينكس") { reloadLinux() })
        gridRow(item("▶  تشغيل الآن") { clickRun(true) }, item("🔁  إعادة تشغيل الجلسة") { lastRestart = 0L; restart("يدوي") })
        gridRow(
            item("🖥  وضع سطح المكتب\nلينكس: " + if (ld) "مفعّل" else "متوقف") { toggleDesktop("linux_desktop") },
            item("📓  وضع سطح المكتب\nالنوت بوك: " + if (nd) "مفعّل" else "متوقف") { toggleDesktop("nb_desktop") }
        )
        gridRow(
            item("📐  حجم شاشة لينكس\n" + prefs.getInt("linux_w", 1280)) { cycleWidth("linux_w", linux, "linux_desktop") },
            item("📐  حجم شاشة النوت بوك\n" + prefs.getInt("nb_w", 1280)) { cycleWidth("nb_w", notebook, "nb_desktop") }
        )
        gridRow(item("↻  اتجاه الشاشة: $orient") { cycleOrientation() }, item(if (awake) "💡  الشاشة تبقى مضاءة" else "🌙  الشاشة تنطفئ") { toggleAwake() })
        val ar = prefs.getBoolean("auto_restart", false)
        gridRow(
            item("♻  إعادة التشغيل التلقائي\n" + if (ar) "مفعّل" else "متوقف (الصفحة لا تُغلق)") { toggleAutoRestart() },
            item("🔐  إدخال اليوزر والباسورد") { showLoginDialog(null) }
        )
        gridRow(item("🔗  نسخ رابط لينكس") { copyText(readyUrl, "الرابط") }, item("🔑  نسخ كلمة المرور") { copyText(pass, "كلمة المرور") })
        gridRow(item("✏  رابط النوت بوك") { editLink() }, item("🔋  إعدادات البطارية") { askBattery(true) })
        gridRow(
            item(if (updateUrl.isNotEmpty()) "⬆  تحديث متوفر!" else "⬆  تحقق من التحديث") {
                if (updateUrl.isNotEmpty()) openUpdate() else checkUpdate(true)
            },
            item("✖  خروج") { exitApp() }
        )
    }

    private fun toggleMenu(show: Boolean) {
        if (show) {
            buildMenu()
            menu.visibility = View.VISIBLE
        } else {
            menu.visibility = View.GONE
        }
        updateChrome()
    }

    private fun updateChrome() {
        fab.visibility = if (linuxShown && menu.visibility != View.VISIBLE) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------------ settings actions

    private fun copyText(t: String, what: String) {
        if (t.isEmpty()) {
            toast("$what غير جاهز بعد")
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("yarmka", t))
        toast("تم نسخ $what")
    }

    private fun toggleDesktop(key: String) {
        val v = !prefs.getBoolean(key, true)
        prefs.edit().putBoolean(key, v).apply()
        if (key == "linux_desktop") applyLinuxMode(true) else applyNotebookMode(true)
        toast(if (v) "تم تفعيل وضع سطح المكتب" else "تم إيقاف وضع سطح المكتب")
    }

    private fun applyLinuxMode(reload: Boolean) {
        val d = prefs.getBoolean("linux_desktop", true)
        val s = linux.settings
        s.userAgentString = if (d) DESKTOP_UA else WebSettings.getDefaultUserAgent(this)
        s.useWideViewPort = d
        s.loadWithOverviewMode = d
        if (reload && readyUrl.isNotEmpty()) linux.reload()
    }

    private fun applyNotebookMode(reload: Boolean) {
        val d = prefs.getBoolean("nb_desktop", true)
        val s = notebook.settings
        s.userAgentString = if (d) DESKTOP_UA else WebSettings.getDefaultUserAgent(this)
        s.useWideViewPort = d
        s.loadWithOverviewMode = d
        if (reload) {
            loaded = false
            notebook.reload()
        }
    }

    private val widths = intArrayOf(800, 960, 1280, 1600, 1920)

    /** Forces a wide virtual screen (like Chrome's "Desktop site") so the whole desktop fits on the phone. */
    private fun viewportJs(w: Int): String =
        "(function(){try{var c='width=" + w + ", user-scalable=yes';" +
            "var m=document.querySelector('meta[name=viewport]');" +
            "if(!m){m=document.createElement('meta');m.name='viewport';(document.head||document.documentElement).appendChild(m);}" +
            "if(m.getAttribute('content')!==c){m.setAttribute('content',c);" +
            "setTimeout(function(){window.dispatchEvent(new Event('resize'));},300);}}catch(e){}})()"

    private fun applyViewport(v: WebView, desktopKey: String, widthKey: String) {
        if (!prefs.getBoolean(desktopKey, true)) return
        v.evaluateJavascript(viewportJs(prefs.getInt(widthKey, 1280)), null)
    }

    private fun cycleWidth(widthKey: String, v: WebView, desktopKey: String) {
        val cur = prefs.getInt(widthKey, 1280)
        val idx = widths.indexOf(cur)
        val next = widths[(idx + 1) % widths.size]
        prefs.edit().putInt(widthKey, next).apply()
        toast("حجم الشاشة: $next")
        applyViewport(v, desktopKey, widthKey)
    }

    private fun cycleOrientation() {
        val n = (prefs.getInt("orient", 0) + 1) % 3
        prefs.edit().putInt("orient", n).apply()
        applyOrientation()
    }

    private fun applyOrientation() {
        requestedOrientation = when (prefs.getInt("orient", 0)) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private fun toggleAutoRestart() {
        val v = !prefs.getBoolean("auto_restart", false)
        prefs.edit().putBoolean("auto_restart", v).apply()
        toast(if (v) "تم تفعيل إعادة التشغيل التلقائي" else "تم إيقاف إعادة التشغيل التلقائي")
    }

    private fun toggleAwake() {
        prefs.edit().putBoolean("awake", !prefs.getBoolean("awake", true)).apply()
        applyAwake()
    }

    private fun applyAwake() {
        if (prefs.getBoolean("awake", true)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun toggleKeysBar() {
        keysShown = !keysShown
        keysBar.visibility = if (keysShown) View.VISIBLE else View.GONE
    }

    private fun reloadLinux() {
        if (readyUrl.isEmpty()) {
            toast("لينكس غير جاهز بعد")
            return
        }
        authTries = 0
        linux.loadUrl(readyUrl)
        showLinux(true)
    }

    private fun editLink() {
        val e = EditText(this)
        e.setText(notebookUrl())
        AlertDialog.Builder(this)
            .setTitle("رابط نوت بوك Kaggle")
            .setView(e)
            .setPositiveButton("حفظ") { _, _ ->
                val v = e.text.toString().trim()
                if (v.startsWith("https://")) {
                    prefs.edit().putString("nb", v).apply()
                    lastRestart = 0L
                    restart("تغيير الرابط")
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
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
            toast("لينكس غير جاهز بعد")
            return
        }
        linuxShown = on
        linux.visibility = if (on) View.VISIBLE else View.INVISIBLE
        topBar.visibility = if (on) View.GONE else View.VISIBLE
        progress.visibility = if (on || phase == Phase.READY) View.GONE else View.VISIBLE
        banner.visibility = if (!on && updateUrl.isNotEmpty()) View.VISIBLE else View.GONE
        immersive(on)
        if (on) linux.requestFocus()
        updateChrome()
    }

    private fun toggleKeyboard() {
        if (linuxShown) linux.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        @Suppress("DEPRECATION")
        imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
    }

    private fun exitApp() {
        exiting = true
        Holder.clear()
        stopService(Intent(this, KeepAliveService::class.java))
        finishAndRemoveTask()
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    private fun askBattery(force: Boolean) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            if (force) toast("البطارية بدون قيود بالفعل")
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

    // ------------------------------------------------------------------ updates

    @Suppress("DEPRECATION")
    private fun currentCode(): Int = try {
        packageManager.getPackageInfo(packageName, 0).versionCode
    } catch (e: Exception) {
        0
    }

    private fun checkUpdate(manual: Boolean) {
        lastUpdateCheck = System.currentTimeMillis()
        io.execute {
            try {
                val c = URL("https://api.github.com/repos/yarmka/Yarmka/releases/latest").openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 8000
                c.setRequestProperty("Accept", "application/vnd.github+json")
                val body = c.inputStream.bufferedReader().readText()
                c.disconnect()
                val j = JSONObject(body)
                val n = j.getString("tag_name").removePrefix("build-").toIntOrNull() ?: 0
                var apk = ""
                val assets = j.getJSONArray("assets")
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.getString("name").endsWith(".apk")) apk = a.getString("browser_download_url")
                }
                h.post { onUpdateInfo(n, apk, manual) }
            } catch (e: Exception) {
                if (manual) h.post { toast("تعذر التحقق من التحديث") }
            }
        }
    }

    private fun onUpdateInfo(n: Int, apk: String, manual: Boolean) {
        if (n > currentCode() && apk.isNotEmpty()) {
            updateUrl = apk
            banner.text = "⬆ تحديث جديد (نسخة $n) — اضغط هنا للتنزيل"
            if (!linuxShown) banner.visibility = View.VISIBLE
            if (manual) toast("يوجد تحديث جديد")
        } else {
            updateUrl = ""
            banner.visibility = View.GONE
            if (manual) toast("أنت على آخر نسخة")
        }
    }

    private fun openUpdate() {
        if (updateUrl.isEmpty()) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(updateUrl)))
        } catch (e: Exception) {
        }
    }

    // ------------------------------------------------------------------ file upload / download

    private fun makeChromeClient(): WebChromeClient = object : WebChromeClient() {
        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            fileCb?.onReceiveValue(null)
            fileCb = filePathCallback
            return try {
                val i = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                startActivityForResult(i, fileReq)
                true
            } catch (e: Exception) {
                fileCb?.onReceiveValue(null)
                fileCb = null
                toast("تعذر فتح منتقي الملفات")
                false
            }
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            request?.deny()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == fileReq) {
            fileCb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCb = null
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun setupDownloads(w: WebView) {
        w.setDownloadListener { url, ua, cd, mime, _ ->
            if (!url.startsWith("http")) {
                toast("هذا النوع من التنزيل غير مدعوم")
            } else {
                try {
                    val r = DownloadManager.Request(Uri.parse(url))
                    r.setMimeType(mime)
                    r.addRequestHeader("User-Agent", ua)
                    val ck = CookieManager.getInstance().getCookie(url)
                    if (ck != null) r.addRequestHeader("Cookie", ck)
                    if (w === linux && user.isNotEmpty()) {
                        val tok = Base64.encodeToString("$user:$pass".toByteArray(), Base64.NO_WRAP)
                        r.addRequestHeader("Authorization", "Basic $tok")
                    }
                    r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, URLUtil.guessFileName(url, cd, mime))
                    (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(r)
                    toast("بدأ التنزيل — يظهر في مجلد التنزيلات")
                } catch (e: Exception) {
                    toast("تعذر التنزيل")
                }
            }
        }
    }

    // ------------------------------------------------------------------ web views

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupNotebook() {
        val s = notebook.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.setSupportZoom(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.mediaPlaybackRequiresUserGesture = false
        applyNotebookMode(false)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(notebook, true)
        keepRendererAlive(notebook)
        notebook.webChromeClient = makeChromeClient()
        setupDownloads(notebook)
        notebook.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                view?.evaluateJavascript(VIS_JS, null)
                applyViewport(notebook, "nb_desktop", "nb_w")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                loaded = true
                loadedAt = System.currentTimeMillis()
                view?.evaluateJavascript(VIS_JS, null)
                applyViewport(notebook, "nb_desktop", "nb_w")
            }

            @android.annotation.TargetApi(Build.VERSION_CODES.O)
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                h.post { recreateWebView(false) }
                return true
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
        s.setSupportZoom(false)
        applyLinuxMode(false)
        linux.setBackgroundColor(Color.BLACK)
        keepRendererAlive(linux)
        linux.webChromeClient = makeChromeClient()
        setupDownloads(linux)
        linux.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                view?.evaluateJavascript(VIS_JS, null)
                applyViewport(linux, "linux_desktop", "linux_w")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                view?.evaluateJavascript(VIS_JS, null)
                applyViewport(linux, "linux_desktop", "linux_w")
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: android.webkit.WebResourceError?) {
                if (request?.isForMainFrame == true && Build.VERSION.SDK_INT >= 23) {
                    setStatus("تعذر فتح لينكس: " + (error?.description ?: ""), 2)
                }
            }

            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                if (request?.isForMainFrame == true && errorResponse != null && errorResponse.statusCode >= 400) {
                    toast("لينكس رجّع خطأ " + errorResponse.statusCode)
                }
                if (request?.isForMainFrame == true && errorResponse?.statusCode == 401) {
                    // The normal auth callback comes first; if it never did, ask for the login ourselves.
                    h.postDelayed({
                        if (authDialog?.isShowing != true && phase == Phase.READY) showLoginDialog(null)
                    }, 1500)
                }
            }

            @android.annotation.TargetApi(Build.VERSION_CODES.O)
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                h.post { recreateWebView(true) }
                return true
            }

            override fun onReceivedHttpAuthRequest(view: WebView?, handler: HttpAuthHandler?, host: String?, realm: String?) {
                if (handler == null) return
                if (user.isNotEmpty() && pass.isNotEmpty() && authTries < 5) {
                    authTries++
                    handler.proceed(user, pass)
                } else {
                    promptAuth(handler)
                }
            }
        }
    }

    /** Tells Android to keep the page's renderer process at high priority even when the app is in the background. */
    private fun keepRendererAlive(w: WebView) {
        if (Build.VERSION.SDK_INT >= 26) w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
    }

    /** Only used if the browser engine itself crashed: without this the whole app would be killed. */
    private fun recreateWebView(isLinux: Boolean) {
        val old: WebView = if (isLinux) linux else notebook
        val parent = old.parent as? ViewGroup
        val idx = parent?.indexOfChild(old) ?: -1
        parent?.removeView(old)
        try { old.destroy() } catch (e: Exception) {}
        val nw = KeepWebView(MutableContextWrapper(this))
        val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        if (idx >= 0) parent?.addView(nw, idx, lp) else parent?.addView(nw, lp)
        if (isLinux) {
            linux = nw
            Holder.linux = nw
            nw.visibility = if (linuxShown) View.VISIBLE else View.INVISIBLE
            setupLinux()
            if (readyUrl.isNotEmpty()) {
                authTries = 0
                linux.loadUrl(readyUrl)
            }
        } else {
            notebook = nw
            Holder.notebook = nw
            setupNotebook()
            loadNotebook()
        }
    }

    private fun basicAuthHeaders(): Map<String, String> {
        val tok = Base64.encodeToString("$user:$pass".toByteArray(), Base64.NO_WRAP)
        return mapOf("Authorization" to "Basic $tok")
    }

    private fun promptAuth(handler: HttpAuthHandler) = showLoginDialog(handler)

    /** Username/password dialog for the Linux desktop. [handler] is null when opened manually or after a 401. */
    private fun showLoginDialog(handler: HttpAuthHandler?) {
        if (isFinishing || authDialog?.isShowing == true) {
            handler?.cancel()
            return
        }
        val u = EditText(this)
        u.hint = "اسم المستخدم"
        u.setText(user)
        u.setSingleLine(true)
        val p = EditText(this)
        p.hint = "كلمة المرور"
        p.setText(pass)
        p.setSingleLine(true)
        p.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(20), dp(8), dp(20), 0)
        box.addView(u)
        box.addView(p)
        val d = AlertDialog.Builder(this)
            .setTitle("دخول لينكس")
            .setView(box)
            .setPositiveButton("دخول") { _, _ ->
                user = u.text.toString().trim()
                pass = p.text.toString()
                authTries = 0
                if (handler != null) {
                    handler.proceed(user, pass)
                } else if (readyUrl.isNotEmpty()) {
                    linux.loadUrl(readyUrl, basicAuthHeaders())
                }
            }
            .setNegativeButton("إلغاء") { _, _ -> handler?.cancel() }
            .setOnCancelListener { handler?.cancel() }
            .create()
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        authDialog = d
        d.show()
        u.requestFocus()
    }

    // ------------------------------------------------------------------ logic

    private fun setStatus(t: String, lvl: Int = 0) {
        status.text = t
        val c = when (lvl) {
            1 -> C_OK
            2 -> C_ERR
            3 -> C_WARN
            else -> C_ACCENT
        }
        dot.background = circle(c)
    }

    private fun notebookUrl(): String = prefs.getString("nb", DEFAULT_NOTEBOOK) ?: DEFAULT_NOTEBOOK

    private fun loadNotebook() {
        loaded = false
        notebook.loadUrl(notebookUrl())
    }

    private fun tick() {
        notebook.resumeTimers()
        notebook.evaluateJavascript(VIS_JS, null)
        if (phase == Phase.READY) linux.evaluateJavascript(VIS_JS, null)
        val now = System.currentTimeMillis()
        applyViewport(notebook, "nb_desktop", "nb_w")
        if (phase == Phase.READY) applyViewport(linux, "linux_desktop", "linux_w")
        if (now - lastUpdateCheck > 6 * 3600000L) checkUpdate(false)
        if (phase == Phase.READY) {
            monitorReady(now)
            val ping = if (pingMs >= 0) " • ${pingMs}ms" else ""
            if (failCount >= 3 && !prefs.getBoolean("auto_restart", false)) {
                setStatus("الاتصال ضعيف — الصفحة باقية ولن تُغلق", 3)
            } else {
                setStatus("لينكس يعمل • " + fmtTime(now - sessionStartAt) + ping, 1)
            }
        }
        if (!loaded) {
            if (phase != Phase.READY) setStatus("جاري تحميل Kaggle...")
            return
        }
        notebook.evaluateJavascript(SCAN_JS) { raw -> onScan(raw) }
    }

    private fun onScan(raw: String?) {
        if (raw == null || raw == "null") return
        val j = try { JSONObject(raw) } catch (e: Exception) { return }
        val now = System.currentTimeMillis()

        if (j.optBoolean("login")) {
            if (phase != Phase.READY) setStatus("سجّل دخولك في Kaggle (الدخول بالإيميل أفضل)", 3)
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
                setStatus("فحص رابط لينكس...")
                return
            }
            if (candAlive == true) {
                if (pass.isNotEmpty() || now - urlSeenAt > 60000L) {
                    startLinux(cand)
                } else {
                    setStatus("بانتظار بيانات الدخول...")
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
            val ms = probe(c)
            h.post {
                probing = false
                if (c == candidate) {
                    if (ms >= 0) {
                        candAlive = true
                        pingMs = ms
                    } else {
                        deadUntil[c] = System.currentTimeMillis() + 30000L
                        candidate = ""
                        candAlive = null
                    }
                }
            }
        }
    }

    /** Returns response time in ms, or -1 if the tunnel is not alive. */
    private fun probe(u: String): Long {
        return try {
            val t0 = SystemClock.elapsedRealtime()
            val c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.instanceFollowRedirects = false
            c.requestMethod = "GET"
            val code = c.responseCode
            c.disconnect()
            if (code < 500 && code != 404) SystemClock.elapsedRealtime() - t0 else -1L
        } catch (e: Exception) {
            -1L
        }
    }

    private fun maybeRun(now: Long) {
        if (runClickedAt != 0L) {
            val mins = (now - runClickedAt) / 60000L
            setStatus("النوت بوك يشتغل... بانتظار رابط لينكس ($mins دقيقة)")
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
            setStatus("جاري فتح النوت بوك...")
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
                    setStatus("تشغيل كل الخلايا...")
                    KeepAliveService.start(this, "النوت بوك يبدأ...")
                }
                "opened-menu" -> {
                    menuTries++
                    setStatus("فتح قائمة Run...")
                }
                "confirmed" -> setStatus("تأكيد...")
                else -> setStatus("أبحث عن Run All ($clickTries) — اضغط (تشغيل الآن) إذا تأخر", 3)
            }
        }
    }

    private fun startLinux(u: String, resumedAt: Long = 0L) {
        phase = Phase.READY
        readyUrl = u
        failCount = 0
        authTries = 0
        lastProbeAt = System.currentTimeMillis()
        sessionStartAt = if (resumedAt > 0L) resumedAt else lastProbeAt
        prefs.edit().putString("last_url", u).putString("last_user", user).putString("last_pass", pass)
            .putLong("last_start", sessionStartAt).apply()
        if (user.isNotEmpty() && pass.isNotEmpty()) linux.loadUrl(u, basicAuthHeaders()) else linux.loadUrl(u)
        setStatus("لينكس يعمل", 1)
        KeepAliveService.start(this, "سطح مكتب لينكس يعمل")
        if (resumedAt == 0L) KeepAliveService.alert(this, "لينكس جاهز ✅")
        showLinux(true)
        // Don't wait for the page to ask: if we have no login details yet, ask right away.
        if (user.isEmpty() || pass.isEmpty()) h.postDelayed({ if (phase == Phase.READY) showLoginDialog(null) }, 1200)
    }

    private fun monitorReady(now: Long) {
        if (probing || now - lastProbeAt < 20000L) return
        lastProbeAt = now
        probing = true
        val u = readyUrl
        io.execute {
            val ms = probe(u)
            h.post {
                probing = false
                if (u == readyUrl) {
                    if (ms >= 0) {
                        failCount = 0
                        pingMs = ms
                    } else {
                        failCount++
                        if (failCount >= 3 && prefs.getBoolean("auto_restart", false)) restart("انقطع الاتصال")
                    }
                }
            }
        }
    }

    /** On a fresh start: if the last Linux page is still alive, open it straight away (same page as before). */
    private fun resumeLastLinux() {
        val u = prefs.getString("last_url", "") ?: ""
        if (u.isEmpty()) return
        val usr = prefs.getString("last_user", "") ?: ""
        val pw = prefs.getString("last_pass", "") ?: ""
        val started = prefs.getLong("last_start", System.currentTimeMillis())
        setStatus("استرجاع آخر صفحة لينكس...")
        io.execute {
            val ms = probe(u)
            h.post {
                if (phase != Phase.BOOT || isFinishing) return@post
                if (ms >= 0) {
                    user = usr
                    pass = pw
                    pingMs = ms
                    startLinux(u, started)
                } else {
                    prefs.edit().remove("last_url").apply()
                }
            }
        }
    }

    private fun restart(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastRestart < 180000L) return
        lastRestart = now
        restarts++
        if (readyUrl.isNotEmpty()) deadUntil[readyUrl] = now + 30000L
        prefs.edit().remove("last_url").apply()
        phase = Phase.BOOT
        readyUrl = ""
        candidate = ""
        candAlive = null
        runClickedAt = 0L
        clickTries = 0
        menuTries = 0
        failCount = 0
        pingMs = -1L
        linux.loadUrl("about:blank")
        showLinux(false)
        setStatus("إعادة تشغيل ($reason)...", 3)
        KeepAliveService.start(this, "إعادة تشغيل الجلسة...")
        KeepAliveService.alert(this, "$reason — جاري إعادة التشغيل")
        loadNotebook()
    }
}
