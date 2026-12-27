package com.uniqueboutique.live

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import com.pedro.common.ConnectChecker
import com.pedro.common.StreamingStatsReport
import com.pedro.encoder.input.video.CameraHelper
import java.util.EnumMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

enum class Phase { IDLE, STARTING, LIVE, STOPPING }

enum class DestStatus { OFF, CONNECTING, LIVE, RECONNECTING, FAILED }

data class DestState(
  val status: DestStatus = DestStatus.OFF,
  /** Did it work at least once in this live? If not and it keeps failing, the key is probably wrong. */
  val everConnected: Boolean = false,
  val fails: Int = 0,
  val reason: String = "",
  /** What YouTube / Facebook itself answered, for the detail box. Never holds a key or token. */
  val detail: String = ""
)

/** One line of what viewers wrote during the live. */
data class Comment(val platform: Platform, val author: String, val text: String)

/**
 * Owns the camera, the encoder and the connections. Lives as long as the app process, so the
 * live keeps running when the screen is closed or another app is opened.
 * Every method must be called on the main thread.
 */
@SuppressLint("StaticFieldLeak") // only the application context is kept
object LiveEngine {
  private const val TAG = "UBLive"
  private const val CHAT_EVERY_MS = 10_000L
  private const val MAX_COMMENTS = 200

  fun interface Listener { fun onLiveChanged() }

  private lateinit var app: Context
  lateinit var prefs: Prefs
    private set
  private val main = Handler(Looper.getMainLooper())
  private val io = Executors.newSingleThreadExecutor()
  private val listeners = CopyOnWriteArraySet<Listener>()

  private var stream: MultiRtmpStream? = null
  private var preparedQuality: Quality? = null
  private var preparedFront = false

  var phase = Phase.IDLE
    private set
  private val dests = EnumMap<Platform, DestState>(Platform::class.java)
  private val urls = EnumMap<Platform, String>(Platform::class.java)
  private val statusSince = EnumMap<Platform, Long>(Platform::class.java)
  private val congestion = EnumMap<Platform, Float>(Platform::class.java)

  /** elapsedRealtime of the first successful connection, 0 while nobody can see the live yet. */
  var liveSince = 0L
    private set
  /** Why the last start did not work at all (shown once to the user). */
  var startError: String? = null
  /** What the platform itself answered when [startError] was set. No keys or tokens. */
  var startErrorDetail: String = ""
  var isMuted = false
    private set

  private var policy = BitratePolicy(0, 0)
  /** Goes up with every start, so a slow answer from an earlier start can be recognised. */
  private var session = 0

  /** Used by tests to point the Facebook calls somewhere else. */
  var fbApi = FbApi()
  var ytApi = YtApi()
  /** The YouTube live we created for this session (login mode), to finish or remove it later. */
  private var ytBroadcastId = ""
  private var ytAccessToken = ""
  /** False when the live was planned earlier: such a live is never deleted by us. */
  private var ytOwn = true
  private var ytChatId = ""
  private var ytChatPage = ""
  private var ytChatFails = 0
  /** False when the Facebook live was planned earlier: it is not closed if no video reached it. */
  private var fbOwn = true
  /** A planned Facebook live still has to be told "show it now" once video arrives. */
  private var fbNeedsGoLive = false
  private var fbChatFails = 0
  private val fbSeen = HashSet<String>()

  /** Viewer comments of the running live, oldest first. Read on the main thread only. */
  private val commentList = ArrayList<Comment>()
  val comments: List<Comment> get() = commentList
  /** Goes up whenever [comments] changes. */
  var commentsVersion = 0
    private set
  private val chatIo = Executors.newSingleThreadExecutor()

  fun init(context: Context) {
    if (::app.isInitialized) return
    app = context.applicationContext
    prefs = Prefs(app)
    Platform.entries.forEach { dests[it] = DestState() }
  }

  fun addListener(l: Listener) = listeners.add(l)
  fun removeListener(l: Listener) = listeners.remove(l)
  private fun changed() = listeners.forEach { it.onLiveChanged() }

  fun state(p: Platform): DestState = dests[p] ?: DestState()
  fun activePlatforms(): List<Platform> = Platform.entries.filter { state(it).status != DestStatus.OFF }
  val isBusy: Boolean get() = phase != Phase.IDLE
  val isFrontCamera: Boolean get() = stream?.camera?.getCameraFacing() == CameraHelper.Facing.FRONT
  val currentBitrate: Int get() = policy.bitrate

  // ---------------------------------------------------------------- camera / preview

  /**
   * Get the camera and encoders ready. Needs camera + microphone permission.
   * @return false if this phone refused every video size we tried.
   */
  fun prepare(): Boolean {
    val wanted = prefs.quality
    val wantFront = prefs.frontCamera
    stream?.let {
      if (isBusy || (preparedQuality == wanted && preparedFront == wantFront)) return true
      release()
    }
    val s = MultiRtmpStream(app, Platform.entries.map { checker(it) })
    if (wantFront) s.camera.switchCamera()
    val sizes = listOf(wanted.width to wanted.height, 1280 to 720, 640 to 480).distinct()
    var ok = false
    for ((w, h) in sizes) {
      ok = try {
        s.prepareVideo(w, h, wanted.videoBitrate, 30, 2, 90)
      } catch (e: Exception) {
        Log.w(TAG, "video ${w}x$h refused: ${e.message}")
        false
      }
      if (ok) break
    }
    if (ok) {
      ok = false
      for (stereo in listOf(true, false)) {
        ok = try {
          s.prepareAudio(44100, stereo, if (stereo) 128_000 else 96_000)
        } catch (e: Exception) {
          Log.w(TAG, "audio (stereo=$stereo) refused: ${e.message}")
          false
        }
        if (ok) break
      }
    }
    if (!ok) {
      runCatching { s.release() }
      return false
    }
    s.clients.forEach {
      it.setReTries(1_000_000)
      it.setLogs(false)
    }
    stream = s
    preparedQuality = wanted
    preparedFront = wantFront
    isMuted = false
    policy = BitratePolicy(wanted.videoBitrate, wanted.minBitrate)
    return true
  }

  val isPrepared: Boolean get() = stream != null

  fun attachPreview(view: SurfaceView) {
    val s = stream ?: return
    if (!view.holder.surface.isValid) return
    runCatching {
      if (s.isOnPreview) s.stopPreview()
      s.startPreview(view)
      s.getGlInterface().setPreviewResolution(view.width, view.height)
    }.onFailure { Log.e(TAG, "preview failed", it) }
  }

  fun previewSizeChanged(width: Int, height: Int) {
    stream?.getGlInterface()?.setPreviewResolution(width, height)
  }

  fun detachPreview() {
    val s = stream ?: return
    runCatching { if (s.isOnPreview) s.stopPreview() }
  }

  /** Free the camera completely. Ignored during a live. */
  fun release() {
    if (isBusy) return
    stream?.let { s -> runCatching { s.release() } }
    stream = null
    preparedQuality = null
  }

  fun switchCamera() {
    val s = stream ?: return
    runCatching { s.camera.switchCamera() }.onFailure { Log.e(TAG, "switch camera failed", it) }
    prefs.frontCamera = isFrontCamera
    preparedFront = prefs.frontCamera
    changed()
  }

  fun toggleMute() {
    val s = stream ?: return
    if (isMuted) s.microphone.unMute() else s.microphone.mute()
    isMuted = s.microphone.isMuted()
    changed()
  }

  // ---------------------------------------------------------------- go live

  /**
   * Start the live on these platforms. Result arrives through the listeners:
   * phase becomes LIVE, or back to IDLE with [startError] set.
   */
  fun start(
    platforms: List<Platform>, ytToken: String? = null, ytScheduledId: String = "", fbScheduledId: String = ""
  ) {
    if (isBusy || platforms.isEmpty()) return
    startError = null
    val mySession = ++session
    phase = Phase.STARTING
    liveSince = 0
    urls.clear()
    congestion.clear()
    ytBroadcastId = ""
    ytAccessToken = ""
    ytOwn = true
    ytChatId = ""
    ytChatPage = ""
    ytChatFails = 0
    fbOwn = true
    fbNeedsGoLive = false
    fbChatFails = 0
    fbSeen.clear()
    main.removeCallbacks(chatPoll)
    commentList.clear()
    commentsVersion++
    Platform.entries.forEach { dests[it] = DestState() }
    val title = prefs.liveTitle
    // Platforms where we first have to ask the platform to create the live.
    val asking = ArrayList<Platform>()
    for (p in platforms) {
      if (p == Platform.FACEBOOK && prefs.fbAuto) {
        asking.add(p)
        setState(p, DestState(DestStatus.CONNECTING))
        continue
      }
      if (p == Platform.YOUTUBE && prefs.ytLogin) {
        if (ytToken.isNullOrEmpty()) setState(p, DestState(DestStatus.FAILED, reason = "yt_login"))
        else {
          asking.add(p)
          setState(p, DestState(DestStatus.CONNECTING))
        }
        continue
      }
      val url = Endpoints.build(prefs.serverUrl(p), prefs.key(p))
      if (url == null) setState(p, DestState(DestStatus.FAILED, reason = "no_key"))
      else {
        urls[p] = url
        setState(p, DestState(DestStatus.CONNECTING))
      }
    }
    changed()
    if (asking.isEmpty()) {
      begin()
      return
    }
    var waiting = asking.size
    fun answered() {
      waiting--
      if (waiting == 0) begin()
    }
    fun stillWanted() = mySession == session && phase == Phase.STARTING

    if (Platform.FACEBOOK in asking) {
      val pageId = prefs.fbPageId
      val token = prefs.fbToken
      val test = prefs.fbTest
      io.execute {
        val planned = fbScheduledId.isNotEmpty()
        val result = runCatching {
          if (planned) fbApi.scheduledStream(fbScheduledId, token)
          else fbApi.createLive(pageId, token, title, test)
        }
        main.post {
          val created = result.getOrNull()
          if (!stillWanted()) {
            // Stop was pressed while we were asking Facebook: close the live post it just made.
            if (created != null && !planned) endFacebookLive(created.id)
            return@post
          }
          if (created != null) {
            prefs.fbOpenLiveId = created.id
            fbOwn = !planned
            fbNeedsGoLive = planned
            Log.i(TAG, "fb live ${if (planned) "planned one opened" else "created"} test=$test link=${created.link}")
            urls[Platform.FACEBOOK] = created.streamUrl
          } else {
            val e = result.exceptionOrNull()
            Log.w(TAG, "facebook create failed: ${e?.message}")
            val reason = when {
              e is FbApi.FbException && e.gone -> "fb_scheduled_gone"
              e is FbApi.FbException && e.isTokenProblem -> "fb_token"
              else -> "fb_api"
            }
            setState(Platform.FACEBOOK, DestState(DestStatus.FAILED, reason = reason,
              detail = e?.let { "${it.javaClass.simpleName}: ${it.message}" }.orEmpty()))
          }
          answered()
        }
      }
    }

    if (Platform.YOUTUBE in asking) {
      val token = ytToken.orEmpty()
      val unlisted = prefs.ytUnlisted
      val knownStream = prefs.ytStreamId
      io.execute {
        val result = runCatching {
          if (ytScheduledId.isEmpty()) ytApi.createLive(token, title, unlisted, knownStream)
          else ytApi.startScheduled(token, ytScheduledId, knownStream)
        }
        main.post {
          val created = result.getOrNull()
          if (!stillWanted()) {
            if (created != null && created.own) io.execute { runCatching { ytApi.discard(token, created.broadcastId) } }
            return@post
          }
          if (created != null) {
            ytBroadcastId = created.broadcastId
            ytOwn = created.own
            ytChatId = created.chatId
            if (created.streamId.isNotEmpty()) prefs.ytStreamId = created.streamId
            ytAccessToken = token
            urls[Platform.YOUTUBE] = created.streamUrl
          } else {
            val e = result.exceptionOrNull()
            Log.w(TAG, "youtube create failed: ${e?.message}")
            val reason = when {
              e is YtApi.YtException && e.reason == "scheduledGone" -> "yt_scheduled_gone"
              e is YtApi.YtException && e.isLiveNotEnabled -> "yt_not_enabled"
              e is YtApi.YtException && e.isLoginProblem -> "yt_login"
              else -> "yt_api"
            }
            setState(Platform.YOUTUBE, DestState(DestStatus.FAILED, reason = reason,
              detail = e?.let { "${it.javaClass.simpleName}: ${it.message}" }.orEmpty()))
          }
          answered()
        }
      }
    }
  }

  private fun begin() {
    if (urls.isEmpty()) {
      val failed = Platform.entries.map { state(it) }.firstOrNull { it.reason.isNotEmpty() }
      startError = failed?.reason ?: "no_key"
      startErrorDetail = failed?.detail.orEmpty()
      phase = Phase.IDLE
      Platform.entries.forEach { dests[it] = DestState() }
      changed()
      return
    }
    if (!prepare()) {
      startError = "camera"
      phase = Phase.IDLE
      Platform.entries.forEach { dests[it] = DestState() }
      if (prefs.fbOpenLiveId.isNotEmpty()) {
        if (fbOwn) endFacebookLive() else prefs.fbOpenLiveId = ""
      }
      finishYouTubeLive(neverStarted = true)
      changed()
      return
    }
    val s = stream!!
    policy.reset(SystemClock.elapsedRealtime())
    runCatching { s.setVideoBitrateOnFly(policy.bitrate) }
    phase = Phase.LIVE
    try {
      for ((p, url) in urls) {
        s.connect(p.ordinal, url)
        statusSince[p] = SystemClock.elapsedRealtime()
      }
    } catch (e: Exception) {
      Log.e(TAG, "start failed", e)
      startError = "camera"
      stop()
      return
    }
    main.removeCallbacks(watchdog)
    main.postDelayed(watchdog, 5000)
    main.removeCallbacks(chatPoll)
    if (ytChatId.isNotEmpty() || prefs.fbOpenLiveId.isNotEmpty()) main.postDelayed(chatPoll, CHAT_EVERY_MS)
    changed()
  }

  /**
   * Fetch new comments now and then. Each YouTube fetch uses a little of the channel's daily
   * YouTube allowance, so it is not done more often than every [CHAT_EVERY_MS].
   * Comments are a nice-to-have: a platform that refuses several times is no longer asked.
   */
  private val chatPoll = object : Runnable {
    override fun run() {
      if (phase != Phase.LIVE) return
      val mySession = session
      val ytToken = ytAccessToken
      val chatId = ytChatId
      val page = ytChatPage
      val askYt = chatId.isNotEmpty() && ytToken.isNotEmpty() && ytChatFails < 5
      val fbId = prefs.fbOpenLiveId
      val fbToken = prefs.fbToken
      val askFb = fbId.isNotEmpty() && fbToken.isNotEmpty() && fbChatFails < 5 &&
        state(Platform.FACEBOOK).everConnected
      if (!askYt && !askFb) {
        // Facebook is only asked once it is connected; look again later.
        if (ytChatFails < 5 || fbChatFails < 5) main.postDelayed(this, CHAT_EVERY_MS)
        return
      }
      chatIo.execute {
        val yt = if (askYt) runCatching { ytApi.chat(ytToken, chatId, page) } else null
        val fb = if (askFb) runCatching { fbApi.comments(fbId, fbToken) } else null
        main.post {
          if (mySession != session || phase != Phase.LIVE) return@post
          var wait = CHAT_EVERY_MS
          val fresh = ArrayList<Comment>()
          if (yt != null) {
            val got = yt.getOrNull()
            if (got != null) {
              ytChatFails = 0
              if (got.next.isNotEmpty()) ytChatPage = got.next
              got.messages.forEach { fresh.add(Comment(Platform.YOUTUBE, it.author, it.text)) }
              wait = maxOf(wait, got.waitMs)
            } else {
              ytChatFails++
              Log.i(TAG, "youtube comments skipped ($ytChatFails): ${yt.exceptionOrNull()?.message}")
            }
          }
          if (fb != null) {
            val got = fb.getOrNull()
            if (got != null) {
              fbChatFails = 0
              for (c in got) if (fbSeen.add(c.id)) fresh.add(Comment(Platform.FACEBOOK, c.author, c.text))
            } else {
              fbChatFails++
              Log.i(TAG, "facebook comments skipped ($fbChatFails): ${fb.exceptionOrNull()?.message}")
            }
          }
          if (fresh.isNotEmpty()) {
            commentList.addAll(fresh)
            while (commentList.size > MAX_COMMENTS) commentList.removeAt(0)
            commentsVersion++
            changed()
          }
          main.postDelayed(this, wait)
        }
      }
    }
  }

  /** A planned Facebook live is shown to viewers only after this; Facebook wants video first. */
  private fun showPlannedFacebookLive(attempt: Int = 1) {
    val id = prefs.fbOpenLiveId
    val token = prefs.fbToken
    val mySession = session
    if (!fbNeedsGoLive || id.isEmpty() || token.isEmpty()) return
    io.execute {
      val result = runCatching { fbApi.goLiveNow(id, token) }
      main.post {
        if (mySession != session || phase != Phase.LIVE || !fbNeedsGoLive) return@post
        if (result.isSuccess) {
          fbNeedsGoLive = false
          Log.i(TAG, "fb planned live is now shown")
        } else {
          Log.w(TAG, "fb planned live not shown yet ($attempt): ${result.exceptionOrNull()?.message}")
          if (attempt < 8) main.postDelayed({ showPlannedFacebookLive(attempt + 1) }, 5000)
        }
      }
    }
  }

  fun stop() {
    if (phase == Phase.IDLE || phase == Phase.STOPPING) return
    val wasStarting = phase == Phase.STARTING
    phase = Phase.STOPPING
    main.removeCallbacks(watchdog)
    main.removeCallbacks(chatPoll)
    val s = stream
    if (s != null && !wasStarting) {
      val stillPrepared = runCatching { s.stopStream() }.getOrDefault(false)
      if (!stillPrepared) preparedQuality = null // forces a fresh prepare next time
    }
    if (prefs.fbOpenLiveId.isNotEmpty()) {
      // A planned live that got no video stays on the Page for another try.
      if (!fbOwn && !state(Platform.FACEBOOK).everConnected) prefs.fbOpenLiveId = ""
      else endFacebookLive()
    }
    fbNeedsGoLive = false
    finishYouTubeLive(neverStarted = !state(Platform.YOUTUBE).everConnected)
    if (urls.containsKey(Platform.INSTAGRAM) && !wasStarting) {
      // An Instagram key works for one live only.
      prefs.setKey(Platform.INSTAGRAM, "")
      prefs.setOn(Platform.INSTAGRAM, false)
    }
    changed()
    waitForDisconnect(SystemClock.elapsedRealtime() + 4000)
  }

  /** Connections close in the background; do not allow a new live until they are really closed. */
  private fun waitForDisconnect(deadline: Long) {
    val open = stream?.clients?.any { it.isStreaming } ?: false
    if (open && SystemClock.elapsedRealtime() < deadline) {
      main.postDelayed({ waitForDisconnect(deadline) }, 150)
      return
    }
    if (open || preparedQuality == null) {
      // Something did not close cleanly: throw the stream away, a new one is made on next use.
      stream?.let { s -> runCatching { s.release() } }
      stream = null
      preparedQuality = null
    }
    phase = Phase.IDLE
    liveSince = 0
    urls.clear()
    Platform.entries.forEach { dests[it] = DestState() }
    changed()
  }

  /**
   * Login mode: tell YouTube the live is over, or remove it when no video ever reached it
   * (otherwise an empty "upcoming" live would stay on the channel).
   */
  private fun finishYouTubeLive(neverStarted: Boolean) {
    val id = ytBroadcastId
    val token = ytAccessToken
    val own = ytOwn
    ytBroadcastId = ""
    ytAccessToken = ""
    ytChatId = ""
    if (id.isEmpty() || token.isEmpty()) return
    // A live that was planned earlier and got no video stays on the channel for another try.
    if (neverStarted && !own) return
    io.execute {
      runCatching { if (neverStarted) ytApi.discard(token, id) else ytApi.complete(token, id) }
        .onFailure { Log.i(TAG, "youtube finish skipped: ${it.message}") }
    }
  }

  private fun endFacebookLive(id: String = prefs.fbOpenLiveId) {
    val token = prefs.fbToken
    if (id.isEmpty() || token.isEmpty()) return
    io.execute {
      val ok = runCatching { fbApi.endLive(id, token) }.isSuccess
      main.post { if (ok && prefs.fbOpenLiveId == id) prefs.fbOpenLiveId = "" }
    }
  }

  /** If the app died during a Facebook live, close that live post now. */
  fun finishLeftoverFacebookLive() {
    if (!isBusy && prefs.fbOpenLiveId.isNotEmpty()) endFacebookLive()
  }

  // ---------------------------------------------------------------- connection events

  private fun setState(p: Platform, s: DestState) {
    if (dests[p]?.status != s.status) statusSince[p] = SystemClock.elapsedRealtime()
    dests[p] = s
  }

  private fun checker(p: Platform) = object : ConnectChecker {
    override fun onConnectionStarted(url: String) {}

    override fun onConnectionSuccess() {
      if (phase != Phase.LIVE || !urls.containsKey(p)) return
      Log.i(TAG, "${p.id} connected")
      setState(p, DestState(DestStatus.LIVE, everConnected = true))
      if (liveSince == 0L) liveSince = SystemClock.elapsedRealtime()
      stream?.requestKeyframe()
      if (p == Platform.FACEBOOK && fbNeedsGoLive) main.postDelayed({ showPlannedFacebookLive() }, 3000)
      changed()
    }

    override fun onConnectionFailed(reason: String) {
      if (phase != Phase.LIVE || !urls.containsKey(p)) return
      val old = state(p)
      val fails = old.fails + 1
      Log.w(TAG, "${p.id} failed ($fails): $reason")
      congestion.remove(p)
      val delay = when {
        fails <= 2 -> 2000L
        fails <= 6 -> 5000L
        else -> 10000L
      }
      val retrying = runCatching { stream?.retry(p.ordinal, delay, reason) ?: false }.getOrDefault(false)
      setState(p, old.copy(
        status = if (retrying) DestStatus.RECONNECTING else DestStatus.FAILED,
        fails = fails, reason = reason))
      changed()
    }

    override fun onDisconnect() {}

    override fun onAuthError() {
      if (phase != Phase.LIVE || !urls.containsKey(p)) return
      runCatching { stream?.disconnect(p.ordinal) }
      setState(p, state(p).copy(status = DestStatus.FAILED, reason = "auth"))
      changed()
    }

    override fun onAuthSuccess() {}

    override fun onStreamingStats(report: StreamingStatsReport) {
      if (phase != Phase.LIVE || state(p).status != DestStatus.LIVE) return
      congestion[p] = report.queueCongestionPercent
      adaptBitrate()
    }
  }

  /** The slowest platform decides, because all of them get the same video. */
  private fun adaptBitrate() {
    val s = stream ?: return
    val worst = congestion.values.maxOrNull() ?: return
    val changed = policy.onCongestion(worst, SystemClock.elapsedRealtime()) ?: return
    runCatching { s.setVideoBitrateOnFly(changed) }
    Log.i(TAG, "video bitrate now $changed (line ${worst.toInt()}% full)")
  }

  /** Safety net: a destination that is neither connected nor trying gets connected again. */
  private val watchdog = object : Runnable {
    override fun run() {
      if (phase != Phase.LIVE) return
      val s = stream ?: return
      val now = SystemClock.elapsedRealtime()
      for ((p, url) in urls) {
        val st = state(p)
        val waiting = st.status == DestStatus.CONNECTING || st.status == DestStatus.RECONNECTING
        if (waiting && !s.clients[p.ordinal].isStreaming && now - (statusSince[p] ?: now) > 20000) {
          Log.w(TAG, "${p.id} was stuck, connecting again")
          statusSince[p] = now
          runCatching { s.connect(p.ordinal, url) }
        }
      }
      main.postDelayed(this, 5000)
    }
  }
}
