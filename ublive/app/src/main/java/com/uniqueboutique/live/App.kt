package com.uniqueboutique.live

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat

class App : Application() {
  override fun onCreate() {
    super.onCreate()
    LiveEngine.init(this)
  }

  companion object {
    /** Must be called from an Activity. Does nothing when that language is already active. */
    fun applyLanguage(lang: String) {
      if (AppCompatDelegate.getApplicationLocales().toLanguageTags() == lang) return
      AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(lang))
    }
  }
}
