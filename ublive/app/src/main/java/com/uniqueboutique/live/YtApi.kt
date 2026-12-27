package com.uniqueboutique.live

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * YouTube "login mode": the app itself creates the live on the channel with the title that was
 * typed, and gets the address to send video to. Blocking calls, run them off the main thread.
 */
class YtApi(private val base: String = "https://www.googleapis.com/youtube/v3") {

  /** [streamId]: remember it and hand it back next time, so YouTube need not be asked for the list. */
  data class Live(
    val broadcastId: String,
    val streamUrl: String,
    val streamId: String = "",
    /** Where this live's comments are read from ("" = unknown). */
    val chatId: String = "",
    /** False for a live that was scheduled earlier: never delete that one when a start fails. */
    val own: Boolean = true
  )

  /** A live that is planned for later and not started yet. */
  data class Upcoming(val id: String, val title: String, val startMillis: Long) {
    val link: String get() = "https://youtube.com/live/$id"
  }

  data class ChatMessage(val id: String, val author: String, val text: String)
  /** [next]: hand it back on the following call. [waitMs]: YouTube's wish for the pause until then. */
  data class ChatPage(val messages: List<ChatMessage>, val next: String, val waitMs: Long)

  class YtException(message: String, val httpCode: Int = 0, val reason: String = "") : IOException(message) {
    /** The Google sign-in is missing, expired or was removed: sign in again. */
    val isLoginProblem: Boolean get() = httpCode == 401 || reason in LOGIN_REASONS
    /** The channel is not allowed to go live (yet). Has to be fixed on YouTube, not here. */
    val isLiveNotEnabled: Boolean get() = reason in NOT_ENABLED_REASONS
  }

  /** Name of the signed-in account's channel. Throws when the account has no channel. */
  fun channelTitle(token: String): String {
    val json = call("GET", "$base/channels?part=snippet&mine=true", token, null)
    val items = json.optJSONArray("items")
    if (items == null || items.length() == 0) throw YtException("This Google account has no YouTube channel", 404, "channelNotFound")
    return items.getJSONObject(0).optJSONObject("snippet")?.optString("title").orEmpty()
  }

  /** Create a live that starts by itself when video arrives and ends when it stops. */
  fun createLive(token: String, title: String, unlisted: Boolean, knownStreamId: String = ""): Live {
    val (streamId, streamUrl) = step("stream") { reusableStream(token, knownStreamId) }
    val body = JSONObject()
      .put("snippet", JSONObject()
        .put("title", cleanTitle(title))
        .put("scheduledStartTime", isoNow()))
      .put("status", JSONObject()
        .put("privacyStatus", if (unlisted) "unlisted" else "public")
        .put("selfDeclaredMadeForKids", false))
      .put("contentDetails", JSONObject()
        .put("enableAutoStart", true)
        .put("enableAutoStop", true))
    val broadcast = step("broadcast") {
      call("POST", "$base/liveBroadcasts?part=snippet,status,contentDetails", token, body)
    }
    val id = broadcast.optString("id")
    if (id.isEmpty()) throw YtException("YouTube did not create the live")
    try {
      step("bind") {
        call("POST", "$base/liveBroadcasts/bind?part=id,contentDetails&id=${enc(id)}&streamId=${enc(streamId)}", token, null)
      }
    } catch (e: IOException) {
      runCatching { discard(token, id) }
      throw e
    }
    return Live(id, streamUrl, streamId, chatIdOf(broadcast))
  }

  /** Plan a live for later. It is not tied to the video pipe yet; [startScheduled] does that. */
  fun schedule(token: String, title: String, unlisted: Boolean, startMillis: Long): Upcoming {
    val body = JSONObject()
      .put("snippet", JSONObject()
        .put("title", cleanTitle(title))
        .put("scheduledStartTime", isoNow(Date(startMillis))))
      .put("status", JSONObject()
        .put("privacyStatus", if (unlisted) "unlisted" else "public")
        .put("selfDeclaredMadeForKids", false))
      .put("contentDetails", JSONObject()
        .put("enableAutoStart", true)
        .put("enableAutoStop", true))
    val made = step("schedule") {
      call("POST", "$base/liveBroadcasts?part=snippet,status,contentDetails", token, body)
    }
    val id = made.optString("id")
    if (id.isEmpty()) throw YtException("YouTube did not create the live")
    return Upcoming(id, cleanTitle(title), startMillis)
  }

  /**
   * Lives that are planned and not started. On channels where YouTube refuses the list, the
   * ones this app planned itself ([knownIds]) are asked for one by one instead.
   */
  fun upcoming(token: String, knownIds: List<String> = emptyList()): List<Upcoming> {
    val listed = try {
      call("GET", "$base/liveBroadcasts?part=snippet,status&broadcastStatus=upcoming&broadcastType=all&maxResults=50", token, null)
    } catch (e: YtException) {
      if (e.isLoginProblem) throw e
      null
    }
    val json = listed ?: run {
      val ids = knownIds.filter { it.isNotBlank() }
      if (ids.isEmpty()) return emptyList()
      call("GET", "$base/liveBroadcasts?part=snippet,status&id=${enc(ids.joinToString(","))}", token, null)
    }
    val items = json.optJSONArray("items") ?: return emptyList()
    val out = ArrayList<Upcoming>()
    for (i in 0 until items.length()) {
      val item = items.getJSONObject(i)
      val life = item.optJSONObject("status")?.optString("lifeCycleStatus").orEmpty()
      if (life.isNotEmpty() && life !in NOT_STARTED) continue
      val snippet = item.optJSONObject("snippet") ?: continue
      val start = parseTime(snippet.optString("scheduledStartTime")) ?: continue
      out.add(Upcoming(item.optString("id"), snippet.optString("title"), start))
    }
    return out
  }

  /** Send today's video into a live that was planned earlier (here or on YouTube itself). */
  fun startScheduled(token: String, broadcastId: String, knownStreamId: String = ""): Live {
    val (streamId, streamUrl) = step("stream") { reusableStream(token, knownStreamId) }
    val found = step("find") {
      call("GET", "$base/liveBroadcasts?part=snippet,status,contentDetails&id=${enc(broadcastId)}", token, null)
    }.optJSONArray("items")
    var item: JSONObject? = null
    if (found != null) for (i in 0 until found.length()) {
      if (found.getJSONObject(i).optString("id") == broadcastId) item = found.getJSONObject(i)
    }
    if (item == null) throw YtException("[find] The planned live is not on the channel any more", 404, "scheduledGone")
    val life = item.optJSONObject("status")?.optString("lifeCycleStatus").orEmpty()
    if (life.isNotEmpty() && life !in NOT_STARTED) {
      throw YtException("[find] The planned live was already used ($life)", 409, "scheduledGone")
    }
    val details = item.optJSONObject("contentDetails") ?: JSONObject()
    if (!details.optBoolean("enableAutoStart", false)) {
      // Planned on YouTube itself: there it waits for a button press. Make it start with the video.
      val monitor = details.optJSONObject("monitorStream") ?: JSONObject()
      val body = JSONObject().put("id", broadcastId).put("contentDetails", JSONObject()
        .put("enableAutoStart", true)
        .put("enableAutoStop", true)
        .put("enableDvr", details.optBoolean("enableDvr", true))
        .put("enableEmbed", details.optBoolean("enableEmbed", true))
        .put("enableContentEncryption", details.optBoolean("enableContentEncryption", false))
        .put("recordFromStart", details.optBoolean("recordFromStart", true))
        .put("startWithSlate", details.optBoolean("startWithSlate", false))
        .put("monitorStream", JSONObject()
          .put("enableMonitorStream", monitor.optBoolean("enableMonitorStream", false))
          .put("broadcastStreamDelayMs", monitor.optInt("broadcastStreamDelayMs", 0))))
      step("autostart") { call("PUT", "$base/liveBroadcasts?part=contentDetails", token, body) }
    }
    step("bind") {
      call("POST", "$base/liveBroadcasts/bind?part=id,contentDetails&id=${enc(broadcastId)}&streamId=${enc(streamId)}", token, null)
    }
    return Live(broadcastId, streamUrl, streamId, chatIdOf(item), own = false)
  }

  /** New comments of a live since [pageToken] ("" = from the beginning). */
  fun chat(token: String, chatId: String, pageToken: String = ""): ChatPage {
    var url = "$base/liveChat/messages?part=snippet,authorDetails&maxResults=200&liveChatId=${enc(chatId)}"
    if (pageToken.isNotEmpty()) url += "&pageToken=${enc(pageToken)}"
    val json = call("GET", url, token, null)
    val items = json.optJSONArray("items")
    val out = ArrayList<ChatMessage>()
    if (items != null) for (i in 0 until items.length()) {
      val item = items.getJSONObject(i)
      val text = item.optJSONObject("snippet")?.optString("displayMessage").orEmpty().trim()
      if (text.isEmpty()) continue
      val author = item.optJSONObject("authorDetails")?.optString("displayName").orEmpty().trim()
      out.add(ChatMessage(item.optString("id"), author, text))
    }
    return ChatPage(out, json.optString("nextPageToken"), json.optLong("pollingIntervalMillis", 0))
  }

  /** Mark the live as finished. Fine to fail: YouTube also ends it by itself. */
  fun complete(token: String, broadcastId: String) {
    call("POST", "$base/liveBroadcasts/transition?part=status&broadcastStatus=complete&id=${enc(broadcastId)}", token, null)
  }

  /** Remove a live that was created but never used. */
  fun discard(token: String, broadcastId: String) {
    call("DELETE", "$base/liveBroadcasts?id=${enc(broadcastId)}", token, null)
  }

  /** One video "pipe" on the channel that we use for every live, made on first use. */
  private fun reusableStream(token: String, knownId: String = ""): Pair<String, String> {
    // 1. The stream we used last time, asked for by its id.
    if (knownId.isNotBlank()) {
      val found = runCatching {
        call("GET", "$base/liveStreams?part=id,snippet,cdn&id=${enc(knownId)}", token, null)
      }.getOrNull()?.optJSONArray("items")
      if (found != null) {
        for (i in 0 until found.length()) {
          val item = found.getJSONObject(i)
          if (item.optString("id") != knownId) continue
          val url = ingestUrl(item) ?: continue
          return knownId to url
        }
      }
    }
    // 2. Look through the channel's streams. On some channels YouTube answers this list with
    //    "500 Internal error" every time; then we skip it and make a new stream instead.
    val list = try {
      step("list") { call("GET", "$base/liveStreams?part=id,snippet,cdn&mine=true&maxResults=50", token, null) }
    } catch (e: YtException) {
      if (e.httpCode < 500) throw e
      null
    }
    val items = list?.optJSONArray("items")
    if (items != null) {
      for (i in 0 until items.length()) {
        val item = items.getJSONObject(i)
        if (item.optJSONObject("snippet")?.optString("title") != STREAM_NAME) continue
        val url = ingestUrl(item) ?: continue
        return item.optString("id") to url
      }
    }
    // 3. Make one.
    val body = JSONObject()
      .put("snippet", JSONObject().put("title", STREAM_NAME))
      .put("cdn", JSONObject().put("ingestionType", "rtmp").put("resolution", "variable").put("frameRate", "variable"))
      .put("contentDetails", JSONObject().put("isReusable", true))
    val made = step("new") { call("POST", "$base/liveStreams?part=snippet,cdn,contentDetails", token, body) }
    val url = ingestUrl(made) ?: throw YtException("YouTube did not give a stream address")
    return made.optString("id") to url
  }

  /** Names the step in the error text, so a vague YouTube answer can still be traced. */
  private fun <T> step(name: String, block: () -> T): T = try {
    block()
  } catch (e: YtException) {
    throw YtException("[$name] ${e.message} (http ${e.httpCode} ${e.reason})".trim(), e.httpCode, e.reason)
  } catch (e: IOException) {
    throw IOException("[$name] ${e.javaClass.simpleName}: ${e.message}", e)
  }

  private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

  private fun call(method: String, url: String, token: String, body: JSONObject?): JSONObject {
    val con = URL(url).openConnection() as HttpURLConnection
    try {
      con.requestMethod = method
      con.connectTimeout = 15000
      con.readTimeout = 20000
      con.setRequestProperty("Authorization", "Bearer $token")
      con.setRequestProperty("Accept", "application/json")
      if (method == "POST" || method == "PUT") {
        val bytes = (body?.toString() ?: "").toByteArray()
        con.doOutput = true
        con.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        con.setFixedLengthStreamingMode(bytes.size)
        con.outputStream.use { it.write(bytes) }
      }
      val code = con.responseCode
      val text = (if (code in 200..299) con.inputStream else con.errorStream)
        ?.bufferedReader()?.use { it.readText() } ?: ""
      return parse(code, text)
    } finally {
      con.disconnect()
    }
  }

  companion object {
    const val STREAM_NAME = "UB Live"
    const val MAX_TITLE = 100
    private val LOGIN_REASONS = setOf("authError", "insufficientPermissions", "youtubeSignupRequired", "channelNotFound")
    private val NOT_ENABLED_REASONS = setOf(
      "liveStreamingNotEnabled", "livePermissionBlocked", "insufficientLivePermissions", "liveBroadcastNotFound")

    private val NOT_STARTED = setOf("created", "ready")

    private fun chatIdOf(broadcast: JSONObject): String =
      broadcast.optJSONObject("snippet")?.optString("liveChatId").orEmpty()

    /** "2026-10-04T09:00:00Z", with or without fractions of a second. Null when unreadable. */
    fun parseTime(text: String): Long? {
      val t = text.trim().replace(Regex("\\.\\d+"), "")
      if (t.isEmpty()) return null
      return try {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).parse(t)?.time
      } catch (_: Exception) { null }
    }

    /** YouTube refuses empty titles, titles over 100 characters, and the characters < and >. */
    fun cleanTitle(title: String): String {
      val t = title.replace('<', ' ').replace('>', ' ').replace(Regex("\\s+"), " ").trim()
      return t.take(MAX_TITLE).trim().ifEmpty { "Live" }
    }

    fun isoNow(now: Date = Date()): String =
      SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(now)

    /** Full address (server + stream name) out of a liveStream answer, or null. */
    fun ingestUrl(stream: JSONObject): String? {
      val info = stream.optJSONObject("cdn")?.optJSONObject("ingestionInfo") ?: return null
      val server = info.optString("rtmpsIngestionAddress").ifEmpty { info.optString("ingestionAddress") }
      return Endpoints.build(server, info.optString("streamName"))
    }

    /** Visible for tests. */
    fun parse(httpCode: Int, text: String): JSONObject {
      val json = try { JSONObject(text) } catch (_: Exception) { null }
      val error = json?.optJSONObject("error")
      if (error != null) {
        val reason = error.optJSONArray("errors")?.optJSONObject(0)?.optString("reason").orEmpty()
        throw YtException(error.optString("message", "YouTube error"), error.optInt("code", httpCode), reason)
      }
      if (httpCode !in 200..299) throw YtException("YouTube error (HTTP $httpCode)", httpCode)
      return json ?: JSONObject()
    }
  }
}
