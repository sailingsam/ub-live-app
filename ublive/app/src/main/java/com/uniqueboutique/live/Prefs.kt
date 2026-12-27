package com.uniqueboutique.live

import android.content.Context
import android.content.SharedPreferences

/** Everything the app remembers. Stored privately on the phone only. */
class Prefs(context: Context) {
  private val sp: SharedPreferences =
    context.applicationContext.getSharedPreferences("ublive", Context.MODE_PRIVATE)

  fun serverUrl(p: Platform): String = sp.getString("${p.id}_url", null)?.takeIf { it.isNotBlank() } ?: p.defaultUrl
  fun setServerUrl(p: Platform, url: String) {
    val c = Endpoints.clean(url)
    sp.edit().putString("${p.id}_url", if (c.isEmpty() || c == p.defaultUrl) null else c).apply()
  }

  fun key(p: Platform): String = sp.getString("${p.id}_key", "") ?: ""
  fun setKey(p: Platform, key: String) {
    sp.edit().putString("${p.id}_key", Endpoints.clean(key))
      .putLong("${p.id}_key_time", System.currentTimeMillis()).apply()
  }

  /** An Instagram key is made for one live. One that was fetched long ago will not work any more. */
  private fun instagramKeyIsOld(now: Long = System.currentTimeMillis()): Boolean {
    val saved = sp.getLong("${Platform.INSTAGRAM.id}_key_time", 0L)
    return isOlderThan(saved, now, INSTAGRAM_KEY_LIFE_MS)
  }

  /** The switch on the main screen. */
  fun isOn(p: Platform): Boolean = sp.getBoolean("${p.id}_on", false)
  fun setOn(p: Platform, on: Boolean) = sp.edit().putBoolean("${p.id}_on", on).apply()

  // Facebook automatic mode (Graph API): the app creates the live post itself.
  var fbAuto: Boolean
    get() = sp.getBoolean("fb_auto", false)
    set(v) = sp.edit().putBoolean("fb_auto", v).apply()
  var fbPageId: String
    get() = sp.getString("fb_page_id", "") ?: ""
    set(v) = sp.edit().putString("fb_page_id", Endpoints.clean(v)).apply()
  var fbToken: String
    get() = sp.getString("fb_token", "") ?: ""
    set(v) = sp.edit().putString("fb_token", Endpoints.clean(v)).apply()
  /** Live video that we created and did not finish yet (so we can end it after a crash). */
  var fbTest: Boolean
    get() = sp.getBoolean("fb_test", false)
    set(v) = sp.edit().putBoolean("fb_test", v).apply()
  var fbOpenLiveId: String
    get() = sp.getString("fb_open_live", "") ?: ""
    set(v) = sp.edit().putString("fb_open_live", v).apply()

  // YouTube login mode: the app creates the live itself, with a title.
  var ytLogin: Boolean
    get() = sp.getBoolean("yt_login", false)
    set(v) = sp.edit().putBoolean("yt_login", v).apply()
  /** Id of the reusable YouTube stream made for this channel ("" = not known yet). */
  var ytStreamId: String
    get() = sp.getString("yt_stream_id", "") ?: ""
    set(v) = sp.edit().putString("yt_stream_id", v).apply()
  /** E-mail of the Google account chosen for YouTube ("" = whatever Google picks). Not a secret. */
  var ytAccount: String
    get() = sp.getString("yt_account", "") ?: ""
    set(v) = sp.edit().putString("yt_account", v).apply()
  /** Lives planned from this phone that may still be waiting, newest last. */
  var planned: List<Planned>
    get() = Planned.fromJson(sp.getString("planned", "") ?: "")
    set(v) = sp.edit().putString("planned", Planned.toJson(v)).apply()
  var ytChannel: String
    get() = sp.getString("yt_channel", "") ?: ""
    set(v) = sp.edit().putString("yt_channel", v).apply()
  var ytUnlisted: Boolean
    get() = sp.getBoolean("yt_unlisted", false)
    set(v) = sp.edit().putBoolean("yt_unlisted", v).apply()

  /** Is a title asked for before going live on these platforms? */
  fun usesTitle(platforms: Collection<Platform>): Boolean =
    (Platform.YOUTUBE in platforms && ytLogin) || (Platform.FACEBOOK in platforms && fbAuto)

  var liveTitle: String
    get() = sp.getString("title", "") ?: ""
    set(v) = sp.edit().putString("title", v.trim()).apply()

  var quality: Quality
    get() = Quality.byId(sp.getString("quality", null))
    set(v) = sp.edit().putString("quality", v.id).apply()

  var frontCamera: Boolean
    get() = sp.getBoolean("front_camera", false)
    set(v) = sp.edit().putBoolean("front_camera", v).apply()

  /** "hi" or "en" */
  var language: String
    get() = sp.getString("lang", "hi") ?: "hi"
    set(v) = sp.edit().putString("lang", v).apply()

  /** Is there enough saved to try going live on this platform? */
  fun isConfigured(p: Platform): Boolean {
    if (p == Platform.FACEBOOK && fbAuto) return fbPageId.isNotEmpty() && fbToken.isNotEmpty()
    if (p == Platform.YOUTUBE && ytLogin) return true
    if (p == Platform.INSTAGRAM && key(p).isNotEmpty() && instagramKeyIsOld()) {
      setKey(p, "")
      setOn(p, false)
      return false
    }
    return Endpoints.build(serverUrl(p), key(p)) != null
  }

  companion object {
    const val INSTAGRAM_KEY_LIFE_MS = 4 * 60 * 60 * 1000L

    /** Also true when the clock went backwards, so a wrong phone clock can not keep a key forever. */
    fun isOlderThan(savedAt: Long, now: Long, life: Long): Boolean = now - savedAt > life || savedAt > now + 60_000
  }
}
