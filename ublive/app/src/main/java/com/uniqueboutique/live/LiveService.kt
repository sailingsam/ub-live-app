package com.uniqueboutique.live

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the live running when the screen is off or another app (for example Facebook, to read
 * comments) is open. Shows a notification the whole time, and stops itself when the live ends.
 */
class LiveService : Service(), LiveEngine.Listener {

  private var wakeLock: PowerManager.WakeLock? = null
  private var wifiLock: WifiManager.WifiLock? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    LiveEngine.init(this)
    val nm = getSystemService(NotificationManager::class.java)
    if (Build.VERSION.SDK_INT >= 26) {
      nm.createNotificationChannel(
        NotificationChannel(CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW))
    }
    val type = if (Build.VERSION.SDK_INT >= 30) {
      ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    } else 0
    try {
      ServiceCompat.startForeground(this, NOTIF_ID, notification(), type)
    } catch (e: Exception) {
      // Not allowed right now (app not on screen). The live still works while the app is open.
      android.util.Log.w("UBLive", "foreground refused: ${e.message}")
    }
    val pm = getSystemService(PowerManager::class.java)
    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ublive:live").apply {
      setReferenceCounted(false)
      acquire(6 * 60 * 60 * 1000L)
    }
    val wm = applicationContext.getSystemService(WifiManager::class.java)
    @Suppress("DEPRECATION")
    wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ublive:wifi")?.apply {
      setReferenceCounted(false)
      runCatching { acquire() }
    }
    LiveEngine.addListener(this)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (!LiveEngine.isBusy) stopSelf()
    return START_NOT_STICKY
  }

  override fun onLiveChanged() {
    if (!LiveEngine.isBusy) {
      stopSelf()
      return
    }
    runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification()) }
  }

  override fun onDestroy() {
    LiveEngine.removeListener(this)
    runCatching { wakeLock?.release() }
    runCatching { wifiLock?.release() }
    super.onDestroy()
  }

  /** The app was swiped away from the recent apps list: end the live cleanly. */
  override fun onTaskRemoved(rootIntent: Intent?) {
    LiveEngine.stop()
    super.onTaskRemoved(rootIntent)
  }

  private fun notification(): Notification {
    val open = PendingIntent.getActivity(
      this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val live = LiveEngine.activePlatforms().count { LiveEngine.state(it).status == DestStatus.LIVE }
    val text = if (live > 0) getString(R.string.notif_text_live) else getString(R.string.notif_text_connecting)
    return NotificationCompat.Builder(this, CHANNEL)
      .setSmallIcon(R.drawable.ic_notif)
      .setContentTitle(getString(R.string.notif_title))
      .setContentText(text)
      .setContentIntent(open)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setShowWhen(LiveEngine.liveSince != 0L)
      .setUsesChronometer(LiveEngine.liveSince != 0L)
      .setWhen(System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - LiveEngine.liveSince))
      .setColor(ContextCompat.getColor(this, R.color.live_red))
      .build()
  }

  companion object {
    private const val CHANNEL = "live"
    private const val NOTIF_ID = 1

    fun start(context: Context) {
      ContextCompat.startForegroundService(context, Intent(context, LiveService::class.java))
    }
  }
}
