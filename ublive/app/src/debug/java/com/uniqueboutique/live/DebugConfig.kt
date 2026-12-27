package com.uniqueboutique.live

import android.content.Intent

/**
 * Test builds only: lets a computer fill in the settings with
 * `adb shell am start -n com.uniqueboutique.live/.MainActivity --es yt_key abc --es yt_on 1`.
 * This file is not part of the release app.
 */
object DebugConfig {
  fun apply(intent: Intent?, prefs: Prefs) {
    val extras = intent?.extras ?: return
    for (p in Platform.entries) {
      extras.getString("${p.id}_url")?.let { prefs.setServerUrl(p, it) }
      extras.getString("${p.id}_key")?.let { prefs.setKey(p, it) }
      extras.getString("${p.id}_on")?.let { prefs.setOn(p, it == "1") }
    }
    extras.getString("lang")?.let { prefs.language = it }
    extras.getString("quality")?.let { prefs.quality = Quality.byId(it) }
    extras.getString("fb_auto")?.let { prefs.fbAuto = it == "1" }
    extras.getString("fb_page_id")?.let { prefs.fbPageId = it }
    extras.getString("fb_token")?.let { prefs.fbToken = it }
    extras.getString("fb_api_base")?.let { LiveEngine.fbApi = FbApi(it) }
    extras.getString("ig_page")?.let { InstaActivity.startUrl = it }
  }
}
