package com.uniqueboutique.live

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.uniqueboutique.live.databinding.ActivityMainBinding

/** The one screen mom uses: camera, three big app buttons, one big GO LIVE button. */
class MainActivity : AppCompatActivity(), LiveEngine.Listener, SurfaceHolder.Callback {

  private lateinit var b: ActivityMainBinding
  private val prefs get() = LiveEngine.prefs
  private val handler = Handler(Looper.getMainLooper())
  private val cards = HashMap<Platform, View>()
  private var dialog: AlertDialog? = null
  private var askedPermissionOnce = false
  private var lastPhase = Phase.IDLE
  private var igPromptShown = false

  private lateinit var ytAuth: YtAuth
  /** True between pressing GO LIVE and the engine taking over, so a second tap does nothing. */
  private var preparingLive = false
  /** For short questions to YouTube that must not block the screen. */
  private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
  private var shownComments = -1

  private val permissionLauncher =
    registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
      askedPermissionOnce = true
      refreshPermissionPanel()
      if (hasPermissions()) startCamera()
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    LiveEngine.init(this)
    ytAuth = YtAuth(this)
    if (BuildConfig.DEBUG) DebugConfig.apply(intent, prefs)
    App.applyLanguage(prefs.language)
    b = ActivityMainBinding.inflate(layoutInflater)
    setContentView(b.root)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

    ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
      val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
      b.top.updatePadding(top = bars.top + dp(8), left = bars.left + dp(8), right = bars.right + dp(8))
      b.bottom.updatePadding(bottom = bars.bottom + dp(20))
      b.permPanel.updatePadding(top = bars.top + dp(28), bottom = bars.bottom + dp(28))
      insets
    }

    for (p in Platform.entries) {
      val card = LayoutInflater.from(this).inflate(R.layout.item_platform, b.cards, false)
      val badge = card.findViewById<TextView>(R.id.badge)
      when (p) {
        Platform.FACEBOOK -> { badge.text = "f"; badge.setBackgroundResource(R.drawable.circle_fb) }
        Platform.YOUTUBE -> { badge.text = "▶"; badge.setBackgroundResource(R.drawable.circle_yt) }
        Platform.INSTAGRAM -> { badge.text = "◎"; badge.setBackgroundResource(R.drawable.circle_ig) }
      }
      card.findViewById<TextView>(R.id.name).text = name(p)
      card.setOnClickListener { onCardClicked(p) }
      b.cards.addView(card)
      cards[p] = card
    }

    b.preview.holder.addCallback(this)
    b.go.setOnClickListener { onGoClicked() }
    b.flip.setOnClickListener { LiveEngine.switchCamera() }
    b.mic.setOnClickListener { LiveEngine.toggleMute() }
    b.settings.setOnClickListener { askOpenSettings() }
    b.schedule.setOnClickListener { askSchedule() }
    b.permButton.setOnClickListener { onPermissionButton() }
    lastPhase = LiveEngine.phase
    LiveEngine.finishLeftoverFacebookLive()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    if (BuildConfig.DEBUG) {
      DebugConfig.apply(intent, prefs)
      render()
    }
  }

  override fun onStart() {
    super.onStart()
    LiveEngine.addListener(this)
    refreshPermissionPanel()
    if (hasPermissions()) startCamera()
    render()
    handler.post(ticker)
  }

  /** Coming back from the phone's settings after allowing camera/mic there. */
  override fun onResume() {
    super.onResume()
    if (b.permPanel.isVisible && hasPermissions()) {
      refreshPermissionPanel()
      startCamera()
      render()
    }
  }

  override fun onStop() {
    super.onStop()
    handler.removeCallbacks(ticker)
    LiveEngine.removeListener(this)
    LiveEngine.detachPreview()
    // Free the camera for other apps when we are not live.
    if (!LiveEngine.isBusy) LiveEngine.release()
  }

  override fun onDestroy() {
    dialog?.dismiss()
    dialog = null
    worker.shutdown()
    super.onDestroy()
  }

  // ---------------------------------------------------------------- permissions

  private fun neededPermissions(): Array<String> {
    val list = arrayListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
    if (Build.VERSION.SDK_INT >= 33) list.add(Manifest.permission.POST_NOTIFICATIONS)
    return list.toTypedArray()
  }

  private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

  private fun hasPermissions() = granted(Manifest.permission.CAMERA) && granted(Manifest.permission.RECORD_AUDIO)

  private fun requestPermissions() {
    permissionLauncher.launch(neededPermissions())
  }

  /** After "Don't allow" twice Android stops showing the question; then only settings can fix it. */
  private fun permanentlyRefused(): Boolean {
    if (!askedPermissionOnce) return false
    return listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
      .any { !granted(it) && !shouldShowRequestPermissionRationale(it) }
  }

  private fun refreshPermissionPanel() {
    val ok = hasPermissions()
    b.permPanel.isVisible = !ok
    if (!ok) {
      val blocked = permanentlyRefused()
      b.permText.setText(if (blocked) R.string.perm_settings_text else R.string.perm_text)
      b.permButton.setText(if (blocked) R.string.perm_open_settings else R.string.perm_button)
    }
  }

  private fun onPermissionButton() {
    if (permanentlyRefused()) {
      startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    } else requestPermissions()
  }

  // ---------------------------------------------------------------- camera

  private fun startCamera() {
    if (!LiveEngine.prepare()) {
      show(R.string.err_title, getString(R.string.err_camera))
      return
    }
    if (b.preview.holder.surface.isValid) LiveEngine.attachPreview(b.preview)
  }

  override fun surfaceCreated(holder: SurfaceHolder) {
    if (hasPermissions() && LiveEngine.isPrepared) LiveEngine.attachPreview(b.preview)
  }

  override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
    LiveEngine.previewSizeChanged(width, height)
  }

  override fun surfaceDestroyed(holder: SurfaceHolder) {
    LiveEngine.detachPreview()
  }

  // ---------------------------------------------------------------- actions

  private fun onCardClicked(p: Platform) {
    when (LiveEngine.phase) {
      Phase.IDLE -> {
        if (prefs.isOn(p)) {
          prefs.setOn(p, false)
        } else if (prefs.isConfigured(p)) {
          prefs.setOn(p, true)
        } else if (p == Platform.INSTAGRAM) {
          openInstagram()
        } else {
          askSetup(p)
        }
        render()
      }
      Phase.LIVE -> showDetail(p)
      else -> {}
    }
  }

  private fun onGoClicked() {
    when (LiveEngine.phase) {
      Phase.LIVE, Phase.STARTING -> askStop()
      Phase.STOPPING -> {}
      Phase.IDLE -> tryGoLive()
    }
  }

  private fun tryGoLive(skipInstagram: Boolean = false) {
    if (preparingLive) return
    if (!hasPermissions()) {
      refreshPermissionPanel()
      return
    }
    var chosen = Platform.entries.filter { prefs.isOn(it) }
    if (skipInstagram) chosen = chosen - Platform.INSTAGRAM
    if (chosen.isEmpty()) {
      show(R.string.dlg_none_title, getString(R.string.dlg_none_text))
      return
    }
    if (Platform.INSTAGRAM in chosen && !prefs.isConfigured(Platform.INSTAGRAM)) {
      val builder = MaterialAlertDialogBuilder(this)
        .setTitle(R.string.dlg_ig_title)
        .setMessage(R.string.dlg_ig_text)
        .setPositiveButton(R.string.dlg_ig_get) { _, _ -> openInstagram() }
        .setNeutralButton(R.string.cancel, null)
      if (chosen.size > 1) builder.setNegativeButton(R.string.dlg_ig_skip) { _, _ -> tryGoLive(skipInstagram = true) }
      showDialog(builder)
      return
    }
    val missing = chosen.firstOrNull { !prefs.isConfigured(it) }
    if (missing != null) {
      askSetup(missing)
      return
    }
    if (!isOnline()) {
      show(R.string.dlg_no_net_title, getString(R.string.dlg_no_net_text))
      return
    }
    if (Platform.YOUTUBE in chosen && prefs.ytLogin) {
      // Google gives a fresh pass for the channel; normally silent, sometimes it asks to sign in.
      preparingLive = true
      render()
      ytAuth.token(prefs.ytAccount) { token ->
        if (isFinishing || isDestroyed) return@token
        if (token == null) {
          preparingLive = false
          render()
          if (chosen.size == 1) show(R.string.err_title, getString(R.string.err_yt_login))
          else offerPlanned(chosen, null, null)
          return@token
        }
        // Is a live planned for about now? Then offer it, so its link and title are used.
        val known = prefs.planned.map { it.yt }.filter { it.isNotEmpty() }
        worker.execute {
          val waiting = runCatching { LiveEngine.ytApi.upcoming(token, known) }.getOrNull()
          runOnUiThread {
            preparingLive = false
            if (isFinishing || isDestroyed) return@runOnUiThread
            render()
            offerPlanned(chosen, token, waiting)
          }
        }
      }
      return
    }
    offerPlanned(chosen, null, null)
  }

  /** [ytWaiting]: what YouTube lists as planned, null when it was not asked or did not answer. */
  private fun offerPlanned(chosen: List<Platform>, ytToken: String?, ytWaiting: List<YtApi.Upcoming>?) {
    val wantFb = Platform.FACEBOOK in chosen && prefs.fbAuto && !prefs.fbTest
    val planned = Planned.choices(ytWaiting, prefs.planned, System.currentTimeMillis(), ytToken != null, wantFb)
    if (planned.isEmpty()) {
      withTitle(chosen) { launchLive(chosen, ytToken) }
      return
    }
    val names = ArrayList<String>()
    names.add(getString(R.string.pick_new))
    planned.forEach { names.add("${it.title}\n${formatWhen(it.startMillis)}") }
    showDialog(MaterialAlertDialogBuilder(this)
      .setTitle(R.string.pick_title)
      .setItems(names.toTypedArray()) { _, which ->
        if (which == 0) withTitle(chosen) { launchLive(chosen, ytToken) }
        else {
          val live = planned[which - 1]
          // Where it was not planned, a new live is made there with the same title.
          prefs.liveTitle = YtApi.cleanTitle(live.title)
          launchLive(chosen, ytToken, live.yt, live.fb)
        }
      }
      .setNegativeButton(R.string.cancel, null))
  }

  private fun withTitle(chosen: List<Platform>, then: () -> Unit) {
    if (prefs.usesTitle(chosen)) askTitle(then) else then()
  }

  private fun formatWhen(millis: Long): String =
    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
      .format(java.util.Date(millis))

  private fun launchLive(chosen: List<Platform>, ytToken: String?, ytPlanned: String = "", fbPlanned: String = "") {
    if (LiveEngine.isBusy) return
    igPromptShown = false
    LiveEngine.start(chosen, ytToken, ytPlanned, fbPlanned)
    if (LiveEngine.isBusy) LiveService.start(this)
    render()
  }

  // ---------------------------------------------------------------- plan a live for later

  private fun canPlanYouTube() = prefs.ytLogin
  private fun canPlanFacebook() = prefs.fbAuto && !prefs.fbTest && prefs.isConfigured(Platform.FACEBOOK)

  private fun askSchedule() {
    if (LiveEngine.isBusy || preparingLive || !(canPlanYouTube() || canPlanFacebook())) return
    val view = layoutInflater.inflate(R.layout.dialog_schedule, null)
    val input = view.findViewById<android.widget.EditText>(R.id.titleInput)
    val dateButton = view.findViewById<android.widget.Button>(R.id.dateButton)
    val timeButton = view.findViewById<android.widget.Button>(R.id.timeButton)
    input.setText(prefs.liveTitle.ifBlank { getString(R.string.default_title) })
    // Start with the next full hour.
    val cal = java.util.Calendar.getInstance().apply {
      add(java.util.Calendar.HOUR_OF_DAY, 1)
      set(java.util.Calendar.MINUTE, 0)
      set(java.util.Calendar.SECOND, 0)
      set(java.util.Calendar.MILLISECOND, 0)
    }
    fun showWhen() {
      dateButton.text = java.text.DateFormat.getDateInstance(java.text.DateFormat.FULL).format(cal.time)
      timeButton.text = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(cal.time)
    }
    showWhen()
    dateButton.setOnClickListener {
      android.app.DatePickerDialog(this, { _, y, m, d ->
        cal.set(y, m, d)
        showWhen()
      }, cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH), cal.get(java.util.Calendar.DAY_OF_MONTH))
        .apply {
          datePicker.minDate = System.currentTimeMillis() - 1000
          datePicker.maxDate = System.currentTimeMillis() + PLAN_MAX_MS
        }
        .show()
    }
    timeButton.setOnClickListener {
      android.app.TimePickerDialog(this, { _, h, min ->
        cal.set(java.util.Calendar.HOUR_OF_DAY, h)
        cal.set(java.util.Calendar.MINUTE, min)
        showWhen()
      }, cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE), false).show()
    }
    showDialog(MaterialAlertDialogBuilder(this)
      .setTitle(R.string.sch_title)
      .setView(view)
      .setPositiveButton(R.string.sch_create) { _, _ ->
        val title = YtApi.cleanTitle(input.text.toString().ifBlank { getString(R.string.default_title) })
        val ahead = cal.timeInMillis - System.currentTimeMillis()
        if (ahead < PLAN_MIN_MS || ahead > PLAN_MAX_MS) show(R.string.err_title, getString(R.string.sch_past))
        else createSchedule(title, cal.timeInMillis)
      }
      .setNegativeButton(R.string.cancel, null))
  }

  private fun createSchedule(title: String, startMillis: Long) {
    if (!isOnline()) {
      show(R.string.dlg_no_net_title, getString(R.string.dlg_no_net_text))
      return
    }
    preparingLive = true
    render()
    if (canPlanYouTube()) {
      ytAuth.token(prefs.ytAccount) { token ->
        if (isFinishing || isDestroyed) return@token
        if (token == null && !canPlanFacebook()) {
          preparingLive = false
          render()
          show(R.string.err_title, getString(R.string.err_yt_login))
        } else planOnPlatforms(title, startMillis, token)
      }
    } else planOnPlatforms(title, startMillis, null)
  }

  private fun planOnPlatforms(title: String, startMillis: Long, ytToken: String?) {
    val unlisted = prefs.ytUnlisted
    val wantYt = canPlanYouTube()
    val wantFb = canPlanFacebook()
    val pageId = prefs.fbPageId
    val fbToken = prefs.fbToken
    worker.execute {
      val yt = if (!wantYt) null
        else if (ytToken == null) Result.failure(java.io.IOException(getString(R.string.err_yt_login)))
        else runCatching { LiveEngine.ytApi.schedule(ytToken, title, unlisted, startMillis) }
      val fb = if (wantFb) runCatching { LiveEngine.fbApi.schedule(pageId, fbToken, title, startMillis) } else null
      runOnUiThread {
        preparingLive = false
        if (isFinishing || isDestroyed) return@runOnUiThread
        render()
        val ytMade = yt?.getOrNull()
        val fbMade = fb?.getOrNull()
        val lines = ArrayList<String>()
        val links = ArrayList<String>()
        fun failed(p: Platform, e: Throwable?) =
          lines.add(getString(R.string.sch_part_failed, name(p), "${e?.javaClass?.simpleName}: ${e?.message}".take(200)))
        if (yt != null) {
          if (ytMade != null) { lines.add("${name(Platform.YOUTUBE)}: ${ytMade.link}"); links.add(ytMade.link) }
          else failed(Platform.YOUTUBE, yt.exceptionOrNull())
        }
        if (fb != null) {
          if (fbMade != null) {
            lines.add("${name(Platform.FACEBOOK)}: ${fbMade.link.ifEmpty { getString(R.string.sch_fb_on_page) }}")
            if (fbMade.link.isNotEmpty()) links.add(fbMade.link)
          } else failed(Platform.FACEBOOK, fb.exceptionOrNull())
        }
        if (ytMade == null && fbMade == null) {
          show(R.string.err_title, getString(R.string.sch_failed) + "\n\n" + lines.joinToString("\n\n"))
          return@runOnUiThread
        }
        val now = System.currentTimeMillis()
        prefs.planned = Planned.stillUseful(
          prefs.planned + Planned(title, startMillis, ytMade?.id.orEmpty(), fbMade?.id.orEmpty()), now)
        val whenText = formatWhen(startMillis)
        val builder = MaterialAlertDialogBuilder(this)
          .setTitle(R.string.sch_done_title)
          .setMessage(getString(R.string.sch_done_text, title, whenText, lines.joinToString("\n\n")))
          .setNegativeButton(R.string.ok, null)
        if (links.isNotEmpty()) builder.setPositiveButton(R.string.sch_share) { _, _ ->
          val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, getString(R.string.sch_share_text, title, whenText, links.joinToString("\n")))
          runCatching { startActivity(Intent.createChooser(send, getString(R.string.sch_share))) }
        }
        showDialog(builder)
      }
    }
  }

  /** "Today's title" box. The last title is filled in, so often it is just one tap. */
  private fun askTitle(then: () -> Unit) {
    val view = layoutInflater.inflate(R.layout.dialog_title, null)
    val input = view.findViewById<android.widget.EditText>(R.id.titleInput)
    input.setText(prefs.liveTitle.ifBlank { getString(R.string.default_title) })
    input.setSelection(input.text.length)
    showDialog(MaterialAlertDialogBuilder(this)
      .setTitle(R.string.dlg_title_title)
      .setView(view)
      .setPositiveButton(R.string.go_live) { _, _ ->
        prefs.liveTitle = YtApi.cleanTitle(input.text.toString().ifBlank { getString(R.string.default_title) })
        then()
      }
      .setNegativeButton(R.string.cancel, null))
  }

  private fun askStop() {
    showDialog(MaterialAlertDialogBuilder(this)
      .setTitle(R.string.dlg_stop_title)
      .setMessage(R.string.dlg_stop_text)
      .setPositiveButton(R.string.dlg_stop_yes) { _, _ -> LiveEngine.stop() }
      .setNegativeButton(R.string.dlg_stop_no, null))
  }

  private fun askSetup(p: Platform) {
    showDialog(MaterialAlertDialogBuilder(this)
      .setTitle(getString(R.string.dlg_setup_title, name(p)))
      .setMessage(getString(R.string.dlg_setup_text, name(p)))
      .setPositiveButton(R.string.open_settings) { _, _ -> startActivity(Intent(this, SettingsActivity::class.java)) }
      .setNegativeButton(R.string.cancel, null))
  }

  private fun askOpenSettings() {
    if (LiveEngine.isBusy) return
    showDialog(MaterialAlertDialogBuilder(this)
      .setTitle(R.string.dlg_settings_title)
      .setMessage(R.string.dlg_settings_text)
      .setPositiveButton(R.string.open_settings) { _, _ -> startActivity(Intent(this, SettingsActivity::class.java)) }
      .setNegativeButton(R.string.cancel, null))
  }

  private fun openInstagram() {
    startActivity(Intent(this, InstaActivity::class.java))
  }

  private fun showDetail(p: Platform) {
    val st = LiveEngine.state(p)
    if (st.status == DestStatus.OFF) return
    val n = name(p)
    val known = when (st.reason) {
      "fb_token" -> R.string.err_fb_token
      "fb_api" -> R.string.err_fb_api
      "fb_scheduled_gone" -> R.string.err_yt_scheduled_gone
      "yt_login" -> R.string.err_yt_login
      "yt_not_enabled" -> R.string.err_yt_not_enabled
      "yt_api" -> R.string.err_yt_api
      "yt_scheduled_gone" -> R.string.err_yt_scheduled_gone
      "no_key" -> R.string.err_no_key
      else -> 0
    }
    var text = when {
      known != 0 -> getString(known)
      st.status == DestStatus.LIVE -> getString(R.string.detail_live, n)
      st.status == DestStatus.CONNECTING -> getString(R.string.detail_connecting, n)
      keyLooksWrong(st) -> getString(R.string.detail_key_wrong, n)
      st.status == DestStatus.RECONNECTING -> getString(R.string.detail_reconnecting, n)
      else -> getString(R.string.detail_failed, n)
    }
    if (known == 0 && st.reason.isNotEmpty() && st.status != DestStatus.LIVE) {
      text += "\n\n" + getString(R.string.detail_reason, st.reason.take(160))
    }
    if (st.detail.isNotBlank() && st.status != DestStatus.LIVE) {
      text += "\n\n" + getString(R.string.detail_reason, st.detail.take(300))
    }
    val builder = MaterialAlertDialogBuilder(this).setTitle(n).setMessage(text)
      .setPositiveButton(R.string.ok, null)
    if (p == Platform.INSTAGRAM) builder.setNeutralButton(R.string.dlg_ig_open) { _, _ -> openInstagram() }
    showDialog(builder)
  }

  private fun show(title: Int, message: String) {
    showDialog(MaterialAlertDialogBuilder(this).setTitle(title).setMessage(message)
      .setPositiveButton(R.string.ok, null))
  }

  private fun showDialog(builder: MaterialAlertDialogBuilder) {
    if (isFinishing || isDestroyed) return
    dialog?.dismiss()
    dialog = builder.show()
  }

  private fun isOnline(): Boolean {
    val cm = getSystemService(ConnectivityManager::class.java) ?: return true
    val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
  }

  // ---------------------------------------------------------------- drawing the state

  override fun onLiveChanged() {
    val phase = LiveEngine.phase
    if (phase == Phase.IDLE && lastPhase != Phase.IDLE) {
      // A dialog about the live that just ended makes no sense any more.
      dialog?.dismiss()
      LiveEngine.startError?.let { code ->
        LiveEngine.startError = null
        val msg = when (code) {
          "camera" -> R.string.err_camera
          "fb_token" -> R.string.err_fb_token
          "fb_api" -> R.string.err_fb_api
          "fb_scheduled_gone" -> R.string.err_yt_scheduled_gone
          "yt_login" -> R.string.err_yt_login
          "yt_not_enabled" -> R.string.err_yt_not_enabled
          "yt_api" -> R.string.err_yt_api
          "yt_scheduled_gone" -> R.string.err_yt_scheduled_gone
          else -> R.string.err_no_key
        }
        val detail = LiveEngine.startErrorDetail
        LiveEngine.startErrorDetail = ""
        var text = getString(msg)
        if (detail.isNotBlank()) text += "\n\n" + getString(R.string.detail_reason, detail.take(300))
        show(R.string.err_title, text)
      }
      // The live may have released a broken stream; get the preview back.
      if (hasPermissions()) startCamera()
    }
    if (phase == Phase.LIVE && !igPromptShown &&
      LiveEngine.state(Platform.INSTAGRAM).status == DestStatus.LIVE) {
      igPromptShown = true
      showDialog(MaterialAlertDialogBuilder(this)
        .setTitle(R.string.dlg_ig_golive_title)
        .setMessage(R.string.dlg_ig_golive_text)
        .setPositiveButton(R.string.dlg_ig_open) { _, _ -> openInstagram() }
        .setNegativeButton(R.string.later, null))
    }
    lastPhase = phase
    render()
  }

  private fun gaveUp(st: DestState) = st.status == DestStatus.FAILED || keyLooksWrong(st)

  private fun keyLooksWrong(st: DestState) =
    !st.everConnected && st.fails >= 3 && !Endpoints.isNetworkProblem(st.reason) || st.reason == "auth"

  private fun render() {
    val phase = LiveEngine.phase
    val idle = phase == Phase.IDLE
    val white = ContextCompat.getColor(this, R.color.text_on_dark)
    val dimWhite = ContextCompat.getColor(this, R.color.text_dim_on_dark)
    val dark = ContextCompat.getColor(this, R.color.text_dark)

    for (p in Platform.entries) {
      val card = cards[p] ?: continue
      val status = card.findViewById<TextView>(R.id.status)
      val nameView = card.findViewById<TextView>(R.id.name)
      val st = LiveEngine.state(p)
      val on: Boolean
      val text: Int
      var color = 0
      if (idle) {
        on = prefs.isOn(p) && prefs.isConfigured(p)
        text = when {
          on -> R.string.st_ready
          !prefs.isConfigured(p) && p == Platform.INSTAGRAM -> R.string.st_need_key
          !prefs.isConfigured(p) -> R.string.st_setup
          else -> R.string.st_off
        }
        if (on) color = ContextCompat.getColor(this, R.color.ok_green)
      } else {
        on = st.status != DestStatus.OFF
        text = when (st.status) {
          DestStatus.OFF -> R.string.st_off
          DestStatus.CONNECTING -> R.string.st_connecting
          DestStatus.LIVE -> R.string.st_live
          DestStatus.RECONNECTING -> if (keyLooksWrong(st)) R.string.st_failed else R.string.st_reconnecting
          DestStatus.FAILED -> R.string.st_failed
        }
        color = ContextCompat.getColor(this, when (st.status) {
          DestStatus.LIVE -> R.color.ok_green
          DestStatus.FAILED -> R.color.live_red
          DestStatus.RECONNECTING -> if (keyLooksWrong(st)) R.color.live_red else R.color.brand
          else -> R.color.brand
        })
      }
      card.isSelected = on
      card.alpha = if (on || idle) 1f else 0.55f
      nameView.setTextColor(if (on) dark else white)
      status.setText(text)
      status.setTextColor(if (!on) dimWhite else color)
      card.contentDescription = "${name(p)}, ${getString(text)}"
    }

    b.go.setText(when (phase) {
      Phase.IDLE -> if (preparingLive) R.string.starting else R.string.go_live
      Phase.STARTING -> R.string.starting
      Phase.LIVE -> R.string.stop_live
      Phase.STOPPING -> R.string.stopping
    })
    b.go.isEnabled = phase != Phase.STOPPING && !preparingLive
    b.go.backgroundTintList = ContextCompat.getColorStateList(
      this, if (phase == Phase.LIVE) R.color.text_dark else R.color.live_red)
    b.go.strokeWidth = if (phase == Phase.LIVE) dp(2) else 0
    b.go.strokeColor = ContextCompat.getColorStateList(this, R.color.text_on_dark)

    b.settings.isVisible = idle
    b.schedule.isVisible = idle && (canPlanYouTube() || canPlanFacebook())
    renderComments(phase)
    b.mic.setImageResource(if (LiveEngine.isMuted) R.drawable.ic_mic_off else R.drawable.ic_mic)
    b.mic.setBackgroundResource(if (LiveEngine.isMuted) R.drawable.pill_live_round else R.drawable.round_btn)

    val isLive = LiveEngine.liveSince != 0L && phase == Phase.LIVE
    b.liveBadge.isVisible = isLive
    b.timer.isVisible = isLive
    b.appTitle.isVisible = !isLive
    renderTimer()
    b.hint.text = hintText(phase)
  }

  /** What viewers write, newest at the bottom, over the lower part of the camera picture. */
  private fun renderComments(phase: Phase) {
    val all = LiveEngine.comments
    b.commentsScroll.isVisible = phase == Phase.LIVE && all.isNotEmpty()
    if (shownComments == LiveEngine.commentsVersion) return
    shownComments = LiveEngine.commentsVersion
    b.commentsList.removeAllViews()
    for (c in all.takeLast(40)) {
      val mark = when (c.platform) {
        Platform.YOUTUBE -> "▶ "
        Platform.FACEBOOK -> "f "
        Platform.INSTAGRAM -> "◎ "
      }
      val head = mark + c.author.ifBlank { name(c.platform) }
      val line = android.text.SpannableString("$head  ${c.text}")
      line.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, head.length, 0)
      val row = TextView(this)
      row.text = line
      row.textSize = 16f
      row.setTextColor(ContextCompat.getColor(this, R.color.text_on_dark))
      row.setBackgroundResource(R.drawable.pill_scrim)
      row.setPadding(dp(12), dp(6), dp(12), dp(6))
      val lp = android.widget.LinearLayout.LayoutParams(
        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
      lp.topMargin = dp(4)
      b.commentsList.addView(row, lp)
    }
    b.commentsScroll.post { b.commentsScroll.fullScroll(View.FOCUS_DOWN) }
  }

  private fun hintText(phase: Phase): String {
    if (LiveEngine.isMuted && phase != Phase.STOPPING) return getString(R.string.hint_mic_off)
    return when (phase) {
      Phase.IDLE -> {
        val ready = Platform.entries.filter { prefs.isOn(it) && prefs.isConfigured(it) }
        if (ready.isEmpty()) getString(R.string.hint_choose)
        else getString(R.string.hint_ready, ready.joinToString(", ") { name(it) })
      }
      Phase.STARTING -> getString(R.string.hint_connecting)
      Phase.STOPPING -> getString(R.string.stopping)
      Phase.LIVE -> {
        val active = LiveEngine.activePlatforms()
        val live = active.filter { LiveEngine.state(it).status == DestStatus.LIVE }
        val rest = active - live.toSet()
        when {
          live.isEmpty() && rest.any { LiveEngine.state(it).status == DestStatus.CONNECTING } ->
            getString(R.string.hint_connecting)
          live.isEmpty() && rest.all { gaveUp(LiveEngine.state(it)) } -> getString(R.string.hint_key_problem)
          live.isEmpty() -> getString(R.string.hint_net_problem)
          rest.isEmpty() -> getString(R.string.hint_live_all)
          rest.all { gaveUp(LiveEngine.state(it)) } -> getString(R.string.hint_live_failed,
            live.joinToString(", ") { name(it) }, rest.joinToString(", ") { name(it) })
          else -> getString(R.string.hint_live_some,
            live.joinToString(", ") { name(it) }, rest.joinToString(", ") { name(it) })
        }
      }
    }
  }

  private fun renderTimer() {
    val since = LiveEngine.liveSince
    if (since == 0L) return
    b.timer.text = DateUtils.formatElapsedTime((SystemClock.elapsedRealtime() - since) / 1000)
  }

  private val ticker = object : Runnable {
    override fun run() {
      renderTimer()
      handler.postDelayed(this, 1000)
    }
  }

  private fun name(p: Platform) = getString(when (p) {
    Platform.FACEBOOK -> R.string.facebook
    Platform.YOUTUBE -> R.string.youtube
    Platform.INSTAGRAM -> R.string.instagram
  })

  private companion object {
    /** Facebook wants a planned live at least 10 minutes and at most 7 days ahead. */
    const val PLAN_MIN_MS = 15 * 60_000L
    const val PLAN_MAX_MS = 7 * 24 * 3_600_000L - 3_600_000L
  }

  private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
