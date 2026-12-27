package com.uniqueboutique.live

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Facebook "automatic mode": ask Facebook to create a live post on the Page and give us the
 * address to stream to. Blocking calls, run them off the main thread.
 */
class FbApi(private val base: String = "https://graph.facebook.com") {

  /** [link] = page address of the live post ("" if Facebook did not say). Not a secret. */
  data class Created(val id: String, val streamUrl: String, val link: String = "")

  data class FbComment(val id: String, val author: String, val text: String)

  class FbException(message: String, val code: Int = 0, val gone: Boolean = false) : IOException(message) {
    /** Token expired / revoked / wrong: someone has to paste a new token. */
    val isTokenProblem: Boolean get() = code == 190 || code == 102 || code == 10 || code == 200
  }

  /** [test] = unpublished broadcast: only people who manage the Page can see it. */
  fun createLive(pageId: String, token: String, title: String, test: Boolean = false): Created {
    val status = if (test) "UNPUBLISHED" else "LIVE_NOW"
    val params = linkedMapOf(
      "status" to status,
      "fields" to "id,stream_url,secure_stream_url,permalink_url",
      "access_token" to token,
    )
    if (title.isNotBlank()) {
      params["title"] = title
      params["description"] = title
    }
    val json = post("$base/${enc(pageId)}/live_videos", params)
    val id = json.optString("id")
    val url = json.optString("secure_stream_url").ifEmpty { json.optString("stream_url") }
    if (id.isEmpty() || !Endpoints.isValid(url)) throw FbException("Facebook did not give a stream address")
    val link = json.optString("permalink_url").let {
      if (it.startsWith("/")) "https://www.facebook.com$it" else it
    }
    return Created(id, url, link)
  }

  /**
   * Plan a live for later: Facebook puts an announcement on the Page. Facebook wants the time
   * to be at least 10 minutes and at most 7 days away.
   */
  fun schedule(pageId: String, token: String, title: String, startMillis: Long): Created {
    val params = linkedMapOf(
      "status" to "SCHEDULED_UNPUBLISHED",
      "planned_start_time" to (startMillis / 1000).toString(),
      "fields" to "id,permalink_url",
      "access_token" to token,
    )
    if (title.isNotBlank()) {
      params["title"] = title
      params["description"] = title
    }
    val json = post("$base/${enc(pageId)}/live_videos", params)
    val id = json.optString("id")
    if (id.isEmpty()) throw FbException("Facebook did not plan the live")
    return Created(id, "", linkOf(json))
  }

  /** Address to send video to for a live that was planned earlier. */
  fun scheduledStream(liveId: String, token: String): Created {
    val json = get("$base/${enc(liveId)}?fields=id,status,stream_url,secure_stream_url,permalink_url", token)
    val status = json.optString("status")
    if (status in OVER) throw FbException("The planned Facebook live is already over ($status)", gone = true)
    val url = json.optString("secure_stream_url").ifEmpty { json.optString("stream_url") }
    if (!Endpoints.isValid(url)) throw FbException("Facebook did not give a stream address", gone = true)
    return Created(json.optString("id").ifEmpty { liveId }, url, linkOf(json))
  }

  /** Show a planned live to viewers now. Facebook only accepts this once video is arriving. */
  fun goLiveNow(liveId: String, token: String) {
    post("$base/${enc(liveId)}", mapOf("status" to "LIVE_NOW", "access_token" to token))
  }

  /** The newest comments of a live, oldest first. Ask again and again and skip ids already seen. */
  fun comments(liveId: String, token: String): List<FbComment> {
    val json = get("$base/${enc(liveId)}/comments?filter=stream&live_filter=no_filter" +
      "&order=reverse_chronological&limit=50&fields=${enc("id,message,from{name}")}", token)
    val data = json.optJSONArray("data") ?: return emptyList()
    val out = ArrayList<FbComment>()
    for (i in 0 until data.length()) {
      val item = data.getJSONObject(i)
      val text = item.optString("message").trim()
      val id = item.optString("id")
      if (text.isEmpty() || id.isEmpty()) continue
      out.add(FbComment(id, item.optJSONObject("from")?.optString("name").orEmpty().trim(), text))
    }
    out.reverse()
    return out
  }

  private fun linkOf(json: JSONObject): String = json.optString("permalink_url").let {
    if (it.startsWith("/")) "https://www.facebook.com$it" else it
  }

  private fun get(url: String, token: String): JSONObject {
    val con = URL(url).openConnection() as HttpURLConnection
    try {
      con.requestMethod = "GET"
      con.connectTimeout = 15000
      con.readTimeout = 20000
      // In a header, not in the address, so the token never shows up in an address log.
      con.setRequestProperty("Authorization", "Bearer $token")
      val code = con.responseCode
      val text = (if (code in 200..299) con.inputStream else con.errorStream)
        ?.bufferedReader()?.use { it.readText() } ?: ""
      return parse(code, text)
    } finally {
      con.disconnect()
    }
  }

  fun endLive(liveId: String, token: String) {
    post("$base/${enc(liveId)}", mapOf("end_live_video" to "true", "access_token" to token))
  }

  private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

  private fun post(url: String, params: Map<String, String>): JSONObject {
    val body = params.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }.toByteArray()
    val con = URL(url).openConnection() as HttpURLConnection
    try {
      con.requestMethod = "POST"
      con.connectTimeout = 15000
      con.readTimeout = 20000
      con.doOutput = true
      con.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
      con.outputStream.use { it.write(body) }
      val code = con.responseCode
      val text = (if (code in 200..299) con.inputStream else con.errorStream)
        ?.bufferedReader()?.use { it.readText() } ?: ""
      return parse(code, text)
    } finally {
      con.disconnect()
    }
  }

  companion object {
    private val OVER = setOf("VOD", "PROCESSING", "LIVE_STOPPED", "SCHEDULED_EXPIRED", "SCHEDULED_CANCELED")

    /** Visible for tests. */
    fun parse(httpCode: Int, text: String): JSONObject {
      val json = try { JSONObject(text) } catch (_: Exception) { null }
      val error = json?.optJSONObject("error")
      if (error != null) {
        throw FbException(error.optString("message", "Facebook error"), error.optInt("code", 0))
      }
      if (httpCode !in 200..299 || json == null) throw FbException("Facebook error (HTTP $httpCode)")
      return json
    }
  }
}
