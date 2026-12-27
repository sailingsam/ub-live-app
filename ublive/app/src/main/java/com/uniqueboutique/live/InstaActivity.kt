package com.uniqueboutique.live

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.uniqueboutique.live.databinding.ActivityInstaBinding
import org.json.JSONObject

/**
 * Instagram only allows outside cameras through its website ("Live Producer"), and gives a new
 * key for every live. This screen shows that website, picks the key up from the page, and later
 * is where the "Go live" button of Instagram is pressed.
 *
 * The web page is kept alive between visits, because Instagram needs the same page open from
 * "get key" until "end live".
 */
class InstaActivity : AppCompatActivity() {

  private lateinit var b: ActivityInstaBinding
  private lateinit var web: WebView
  private val handler = Handler(Looper.getMainLooper())
  private var foundKey = ""
  private var foundUrl = ""

  @SuppressLint("SetJavaScriptEnabled")
  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    LiveEngine.init(this)
    b = ActivityInstaBinding.inflate(layoutInflater)
    setContentView(b.root)
    ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
      val bars = insets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
      b.root.updatePadding(left = bars.left, right = bars.right, bottom = bars.bottom)
      b.toolbar.updatePadding(top = bars.top)
      insets
    }
    b.toolbar.setNavigationOnClickListener { finish() }
    b.toolbar.menu.add(R.string.ig_reload).setOnMenuItemClickListener { web.reload(); true }

    web = Holder.obtain(this)
    (web.parent as? ViewGroup)?.removeView(web)
    b.webHolder.addView(web, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    web.webChromeClient = object : WebChromeClient() {
      override fun onProgressChanged(view: WebView?, newProgress: Int) {
        b.progress.progress = newProgress
        b.progress.isInvisible = newProgress >= 100
      }
    }

    // A used key is gone after the live; start the Instagram page fresh for the next one.
    val needFresh = Holder.keyTaken && !LiveEngine.isBusy && !LiveEngine.prefs.isConfigured(Platform.INSTAGRAM)
    if (web.url == null || needFresh) {
      Holder.keyTaken = false
      web.loadUrl(startUrl)
    }

    b.useKey.setOnClickListener { useKey(foundKey, foundUrl) }
    b.pasteKey.setOnClickListener { useClipboard() }
    b.back.setOnClickListener { finish() }
    onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
      override fun handleOnBackPressed() {
        if (web.canGoBack() && !LiveEngine.isBusy) web.goBack() else finish()
      }
    })
    render()
  }

  override fun onResume() {
    super.onResume()
    web.onResume()
    handler.post(scanner)
  }

  override fun onPause() {
    handler.removeCallbacks(scanner)
    CookieManager.getInstance().flush()
    super.onPause()
  }

  override fun onDestroy() {
    b.webHolder.removeView(web)
    web.webChromeClient = null
    Holder.detach()
    super.onDestroy()
  }

  private val liveWithInstagram: Boolean
    get() = LiveEngine.isBusy && LiveEngine.state(Platform.INSTAGRAM).status != DestStatus.OFF

  private fun render() {
    val live = LiveEngine.isBusy
    b.useKey.isVisible = !live && foundKey.isNotEmpty()
    b.pasteKey.isVisible = !live && foundKey.isEmpty()
    b.back.isVisible = live
    b.step.setText(when {
      liveWithInstagram -> R.string.ig_live_hint
      live -> R.string.set_live_locked
      foundKey.isNotEmpty() -> R.string.ig_step_found
      Holder.loginSeen -> R.string.ig_step_login
      else -> R.string.ig_step_create
    })
  }

  /** Look at the page every second for the stream key Instagram shows. */
  private val scanner = object : Runnable {
    override fun run() {
      web.evaluateJavascript(DESKTOP_JS, null)
      if (!LiveEngine.isBusy) {
        web.evaluateJavascript(SCAN_JS) { raw -> onScan(raw) }
      } else render()
      handler.postDelayed(this, 1200)
    }
  }

  private fun onScan(raw: String?) {
    if (isFinishing || isDestroyed) return
    val result = parseScan(raw)
    Holder.loginSeen = result.login
    foundKey = result.key
    foundUrl = result.url
    render()
  }

  private fun useClipboard() {
    val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
    val text = Endpoints.clean(clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString())
    val key = extractKey(text)
    if (key.isEmpty()) {
      Toast.makeText(this, R.string.ig_not_found, Toast.LENGTH_LONG).show()
      return
    }
    useKey(key, foundUrl)
  }

  private fun useKey(key: String, url: String) {
    if (LiveEngine.isBusy || !Endpoints.looksLikeInstagramKey(key)) return
    val prefs = LiveEngine.prefs
    if (isTrustedInstagramServer(url)) prefs.setServerUrl(Platform.INSTAGRAM, url)
    prefs.setKey(Platform.INSTAGRAM, key)
    prefs.setOn(Platform.INSTAGRAM, prefs.isConfigured(Platform.INSTAGRAM))
    Holder.keyTaken = true
    Toast.makeText(this, R.string.ig_done, Toast.LENGTH_LONG).show()
    finish()
  }

  /** Keeps one WebView for the whole app run. */
  @SuppressLint("StaticFieldLeak") // holds the application context between screens
  private object Holder {
    private var web: WebView? = null
    private var wrapper: MutableContextWrapper? = null
    var keyTaken = false
    var loginSeen = true

    @SuppressLint("SetJavaScriptEnabled", "RestrictedApi", "RequiresFeature")
    fun obtain(activity: Context): WebView {
      wrapper?.baseContext = activity
      web?.let { return it }
      val w = MutableContextWrapper(activity)
      val view = WebView(w)
      view.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        // Instagram shows "Live video" only to computers, so we say we are one.
        userAgentString = desktopUserAgent(userAgentString)
        useWideViewPort = true
        loadWithOverviewMode = true
        builtInZoomControls = true
        displayZoomControls = false
        setSupportMultipleWindows(false)
        mediaPlaybackRequiresUserGesture = false
      }
      view.setInitialScale(1)
      CookieManager.getInstance().apply {
        setAcceptCookie(true)
        setAcceptThirdPartyCookies(view, true)
      }
      // The browser also tells sites "I am Android" in newer, separate ways. Change those too.
      if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
        val major = Regex("Chrome/(\\d+)").find(view.settings.userAgentString)?.groupValues?.get(1) ?: "130"
        val brands = listOf(
          UserAgentMetadata.BrandVersion.Builder().setBrand("Chromium").setMajorVersion(major).setFullVersion("$major.0.0.0").build(),
          UserAgentMetadata.BrandVersion.Builder().setBrand("Google Chrome").setMajorVersion(major).setFullVersion("$major.0.0.0").build(),
          UserAgentMetadata.BrandVersion.Builder().setBrand("Not?A_Brand").setMajorVersion("99").setFullVersion("99.0.0.0").build())
        runCatching {
          WebSettingsCompat.setUserAgentMetadata(view.settings, UserAgentMetadata.Builder()
            .setBrandVersionList(brands)
            .setFullVersion("$major.0.0.0")
            .setPlatform("Windows")
            .setPlatformVersion("10.0.0")
            .setArchitecture("x86")
            .setBitness(64)
            .setModel("")
            .setMobile(false)
            .build())
        }
      }
      if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
        runCatching { WebSettingsCompat.setRequestedWithHeaderOriginAllowList(view.settings, emptySet()) }
      }
      view.webViewClient = object : WebViewClient() {
        override fun onPageStarted(v: WebView, url: String?, favicon: android.graphics.Bitmap?) {
          v.evaluateJavascript(DESKTOP_JS, null)
        }
        override fun onPageFinished(v: WebView, url: String?) {
          v.evaluateJavascript(DESKTOP_JS, null)
        }
      }
      wrapper = w
      web = view
      return view
    }

    fun detach() {
      val w = wrapper ?: return
      w.baseContext = w.baseContext.applicationContext
    }
  }

  data class Scan(val url: String, val key: String, val login: Boolean)

  companion object {
    /** Tests replace this with a practice page. */
    var startUrl = "https://www.instagram.com/"

    fun desktopUserAgent(mobile: String?): String {
      val chrome = Regex("Chrome/([\\d.]+)").find(mobile ?: "")?.groupValues?.get(1) ?: "130.0.0.0"
      val major = chrome.substringBefore('.')
      return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
          "Chrome/$major.0.0.0 Safari/537.36"
    }

    /** Only take a server address from the page if it really is Instagram's / Meta's. */
    fun isTrustedInstagramServer(url: String?): Boolean {
      val u = Endpoints.clean(url)
      if (!u.startsWith("rtmps://", ignoreCase = true)) return false
      val host = runCatching { java.net.URI(u.replaceFirst("rtmps", "https", ignoreCase = true)).host }
        .getOrNull()?.lowercase() ?: return false
      return listOf("instagram.com", "facebook.com", "fbcdn.net").any { host == it || host.endsWith(".$it") }
    }

    /** The clipboard may hold just the key, or the whole address with the key at the end. */
    fun extractKey(text: String?): String {
      val t = Endpoints.clean(text)
      if (Endpoints.looksLikeInstagramKey(t)) return t
      if (Endpoints.isRtmpUrl(t)) {
        val tail = t.substringAfter("://").substringAfter('/').substringAfter('/', "")
        if (Endpoints.looksLikeInstagramKey(tail)) return tail
      }
      return ""
    }

    /** Turn what the page script returned into something safe to use. */
    fun parseScan(raw: String?): Scan {
      if (raw.isNullOrEmpty() || raw == "null") return Scan("", "", false)
      return try {
        // evaluateJavascript gives a JSON string that itself contains JSON
        val inner = if (raw.startsWith("\"")) JSONObject("{\"v\":$raw}").getString("v") else raw
        val json = JSONObject(inner)
        val key = Endpoints.clean(json.optString("key"))
        val url = Endpoints.clean(json.optString("url"))
        Scan(
          url = if (isTrustedInstagramServer(url)) url else "",
          key = if (Endpoints.looksLikeInstagramKey(key)) key else "",
          login = json.optBoolean("login"))
      } catch (_: Exception) {
        Scan("", "", false)
      }
    }

    /**
     * Runs inside the page: makes it lay itself out as wide as a computer screen (the phone then
     * shows it zoomed out), and hides the "this is a touch phone" signs sites look at.
     */
    const val DESKTOP_JS = """(function(){
  try{
    var m=document.querySelector('meta[name="viewport"]');
    if(m){if(m.getAttribute('content')!=='width=1280')m.setAttribute('content','width=1280');}
    else if(document.head){m=document.createElement('meta');m.name='viewport';m.content='width=1280';document.head.appendChild(m);}
    if(!window.__ubDesktop){
      window.__ubDesktop=true;
      Object.defineProperty(navigator,'maxTouchPoints',{get:function(){return 0;}});
      Object.defineProperty(navigator,'platform',{get:function(){return 'Win32';}});
    }
  }catch(e){}
})()"""

    /** Runs inside the Instagram page: reads the stream address and key that the page shows. */
    const val SCAN_JS = """(function(){
  var url='',key='';
  function isKey(v){return v.length>=20&&v.length<600&&!/\s/.test(v)&&!/^(rtmp|http)/i.test(v)&&(v.indexOf('s_vt=ig')>=0||/^\d{8,}\?s_/.test(v)||(v.indexOf('?s_')>=0&&v.indexOf('&a=')>=0));}
  var els=document.querySelectorAll('input,textarea');
  for(var i=0;i<els.length;i++){
    var v=(els[i].value||'').trim();
    if(!v)continue;
    if(/^rtmps?:\/\//i.test(v)){url=v;continue;}
    if(isKey(v))key=v;
  }
  if(!key||!url){
    var text=document.body?document.body.innerText:'';
    if(!url){var mu=text.match(/rtmps:\/\/[^\s]+/i);if(mu)url=mu[0];}
    if(!key){var mk=text.match(/\d{8,}\?s_[^\s]+/);if(mk&&isKey(mk[0]))key=mk[0];}
  }
  var login=!!document.querySelector('input[name="username"],input[name="password"],input[name="email"],input[name="pass"]');
  return JSON.stringify({url:url,key:key,login:login});
})()"""
  }
}
