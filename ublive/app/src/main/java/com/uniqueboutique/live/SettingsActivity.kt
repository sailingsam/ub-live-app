package com.uniqueboutique.live

import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.widget.EditText
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.google.android.material.textfield.TextInputLayout
import com.uniqueboutique.live.databinding.ActivitySettingsBinding

/** One-time setup: stream keys, quality, language. Meant for the family "tech person". */
class SettingsActivity : AppCompatActivity() {

  private lateinit var b: ActivitySettingsBinding
  private val prefs get() = LiveEngine.prefs
  private lateinit var ytAuth: YtAuth
  private val io = java.util.concurrent.Executors.newSingleThreadExecutor()

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    LiveEngine.init(this)
    ytAuth = YtAuth(this)
    b = ActivitySettingsBinding.inflate(layoutInflater)
    setContentView(b.root)
    ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
      val bars = insets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
      b.root.updatePadding(left = bars.left, right = bars.right, bottom = bars.bottom)
      b.toolbar.updatePadding(top = bars.top)
      insets
    }
    b.toolbar.setNavigationOnClickListener { finish() }

    if (savedInstanceState == null) load()
    b.fbAuto.setOnCheckedChangeListener { _, _ -> showFacebookMode() }
    showFacebookMode()
    b.ytPaste.setOnClickListener { paste(b.ytKey) }
    b.ytConnect.setOnClickListener { connectYouTube() }
    b.ytDisconnect.setOnClickListener {
      prefs.ytLogin = false
      prefs.ytChannel = ""
      prefs.ytStreamId = ""
      prefs.ytAccount = ""
      if (!prefs.isConfigured(Platform.YOUTUBE)) prefs.setOn(Platform.YOUTUBE, false)
      showYouTubeMode()
    }
    showYouTubeMode()
    b.fbPaste.setOnClickListener { paste(b.fbKey) }
    b.igOpen.setOnClickListener { startActivity(Intent(this, InstaActivity::class.java)) }
    b.save.setOnClickListener { save() }
    b.version.text = getString(R.string.version_line, BuildConfig.VERSION_NAME)

    if (LiveEngine.isBusy) {
      b.save.isEnabled = false
      Toast.makeText(this, R.string.set_live_locked, Toast.LENGTH_LONG).show()
    }
  }

  private fun load() {
    b.ytKey.setText(prefs.key(Platform.YOUTUBE))
    b.fbKey.setText(prefs.key(Platform.FACEBOOK))
    b.fbAuto.isChecked = prefs.fbAuto
    b.fbPageId.setText(prefs.fbPageId)
    b.fbToken.setText(prefs.fbToken)
    b.fbTest.isChecked = prefs.fbTest
    b.liveTitle.setText(prefs.liveTitle)
    b.quality.check(when (prefs.quality) {
      Quality.AUTO -> R.id.qAuto
      Quality.HIGH -> R.id.qHigh
      Quality.NORMAL -> R.id.qNormal
      Quality.LOW -> R.id.qLow
    })
    b.language.check(if (prefs.language == "en") R.id.langEn else R.id.langHi)
  }

  private fun showYouTubeMode() {
    val connected = prefs.ytLogin
    b.ytConnect.isVisible = !connected
    b.ytConnect.isEnabled = !LiveEngine.isBusy
    b.ytConnectedGroup.isVisible = connected
    b.ytKeyGroup.isVisible = !connected
    b.ytStatus.text = if (connected) getString(R.string.set_yt_connected, prefs.ytChannel)
    else getString(R.string.set_yt_login_help)
    b.ytVisibility.check(if (prefs.ytUnlisted) R.id.ytUnlisted else R.id.ytPublic)
  }

  /** Google sign-in, then a look at the channel so we can show its name (and know it exists). */
  private fun connectYouTube() {
    if (LiveEngine.isBusy) return
    b.ytConnect.isEnabled = false
    ytAuth.pickAccount { account ->
      if (isFinishing || isDestroyed) return@pickAccount
      if (account == null) {
        b.ytConnect.isEnabled = true
        return@pickAccount
      }
      connectYouTubeAs(account)
    }
  }

  private fun connectYouTubeAs(account: String) {
    ytAuth.token(account) { token ->
      if (isFinishing || isDestroyed) return@token
      if (token == null) {
        b.ytConnect.isEnabled = true
        Toast.makeText(this, R.string.set_yt_connect_failed, Toast.LENGTH_LONG).show()
        return@token
      }
      io.execute {
        val result = runCatching { LiveEngine.ytApi.channelTitle(token) }
        runOnUiThread {
          if (isFinishing || isDestroyed) return@runOnUiThread
          b.ytConnect.isEnabled = true
          val name = result.getOrNull()
          if (name == null) {
            val e = result.exceptionOrNull()
            android.util.Log.w("UBLive", "youtube channel check failed: ${e?.message}")
            val noChannel = e is YtApi.YtException && e.reason == "channelNotFound"
            Toast.makeText(this,
              if (noChannel) R.string.set_yt_no_channel else R.string.set_yt_connect_failed,
              Toast.LENGTH_LONG).show()
          } else {
            prefs.ytLogin = true
            if (prefs.ytAccount != account) prefs.ytStreamId = ""
            prefs.ytAccount = account
            if (prefs.ytChannel != name) prefs.ytStreamId = ""
            prefs.ytChannel = name
            prefs.setOn(Platform.YOUTUBE, true)
            showYouTubeMode()
          }
        }
      }
    }
  }

  override fun onDestroy() {
    io.shutdown()
    super.onDestroy()
  }

  private fun showFacebookMode() {
    b.fbAutoGroup.isVisible = b.fbAuto.isChecked
    b.fbKeyGroup.isVisible = !b.fbAuto.isChecked
  }

  private fun paste(target: EditText) {
    val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
    val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
    if (!text.isNullOrBlank()) target.setText(Endpoints.clean(text))
  }

  /** @return false when the key box holds something that can never work. */
  private fun check(layout: TextInputLayout, url: String, key: String, name: Int): Boolean {
    val bad = Endpoints.clean(key).isNotEmpty() && Endpoints.build(url.ifBlank { "x" }, key) == null
    layout.error = if (bad) getString(R.string.set_bad_key, getString(name)) else null
    return !bad
  }

  private fun save() {
    if (LiveEngine.isBusy) return
    // The server addresses are fixed per platform; nobody has to type them.
    val ytUrl = prefs.serverUrl(Platform.YOUTUBE)
    val fbUrl = prefs.serverUrl(Platform.FACEBOOK)
    val ytKey = b.ytKey.text.toString()
    val fbKey = b.fbKey.text.toString()
    val okYt = prefs.ytLogin || check(b.ytKeyLayout, ytUrl, ytKey, R.string.youtube)
    val okFb = b.fbAuto.isChecked || check(b.fbKeyLayout, fbUrl, fbKey, R.string.facebook)
    if (!okYt || !okFb) {
      b.scroll.smoothScrollTo(0, if (!okYt) 0 else b.fbKeyGroup.top)
      return
    }
    // Automatic mode with an empty box would silently leave Facebook "not set up".
    if (b.fbAuto.isChecked) {
      val noId = Endpoints.clean(b.fbPageId.text.toString()).isEmpty()
      val noToken = Endpoints.clean(b.fbToken.text.toString()).isEmpty()
      b.fbPageIdLayout.error = if (noId) getString(R.string.set_fb_missing) else null
      b.fbTokenLayout.error = if (noToken) getString(R.string.set_fb_missing) else null
      if (noId || noToken) {
        b.scroll.smoothScrollTo(0, b.fbAutoGroup.top)
        return
      }
    }

    val wasYt = prefs.isConfigured(Platform.YOUTUBE)
    val wasFb = prefs.isConfigured(Platform.FACEBOOK)

    prefs.setKey(Platform.YOUTUBE, ytKey)
    prefs.setKey(Platform.FACEBOOK, fbKey)
    prefs.fbAuto = b.fbAuto.isChecked
    prefs.fbPageId = b.fbPageId.text.toString()
    prefs.fbToken = b.fbToken.text.toString()
    prefs.fbTest = b.fbTest.isChecked
    prefs.liveTitle = b.liveTitle.text.toString()
    prefs.ytUnlisted = b.ytVisibility.checkedRadioButtonId == R.id.ytUnlisted
    prefs.quality = when (b.quality.checkedRadioButtonId) {
      R.id.qHigh -> Quality.HIGH
      R.id.qNormal -> Quality.NORMAL
      R.id.qLow -> Quality.LOW
      else -> Quality.AUTO
    }

    // A platform that just got set up is switched on, one that lost its key is switched off.
    for ((p, was) in listOf(Platform.YOUTUBE to wasYt, Platform.FACEBOOK to wasFb)) {
      val now = prefs.isConfigured(p)
      if (now && !was) prefs.setOn(p, true)
      if (!now) prefs.setOn(p, false)
    }

    val lang = if (b.language.checkedRadioButtonId == R.id.langEn) "en" else "hi"
    val langChanged = lang != prefs.language
    prefs.language = lang
    Toast.makeText(this, R.string.set_saved, Toast.LENGTH_SHORT).show()
    finish()
    if (langChanged) App.applyLanguage(lang)
  }
}
