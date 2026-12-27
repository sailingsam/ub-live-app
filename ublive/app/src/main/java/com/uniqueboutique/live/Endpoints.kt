package com.uniqueboutique.live

/** Pure helpers to turn what a person pasted into a usable RTMP address. */
object Endpoints {

  private val SCHEME = Regex("^rtmps?://", RegexOption.IGNORE_CASE)

  /** zero-width space, left-to-right / right-to-left marks, byte order mark */
  private val INVISIBLE = setOf(0x200B, 0x200E, 0x200F, 0xFEFF)

  /** Remove everything a copy/paste can add by mistake: spaces, new lines, invisible marks. */
  fun clean(text: String?): String {
    if (text == null) return ""
    return text.filterNot { it.isWhitespace() || it.code in INVISIBLE }
  }

  fun isRtmpUrl(text: String?): Boolean = SCHEME.containsMatchIn(clean(text))

  /**
   * @return full address to stream to, or null if it can not be built.
   * The key box also accepts a complete rtmp(s):// address, because people often paste that.
   */
  fun build(serverUrl: String?, key: String?): String? {
    val k = clean(key)
    if (k.isEmpty()) return null
    val full = if (isRtmpUrl(k)) k else {
      val base = clean(serverUrl)
      if (!isRtmpUrl(base)) return null
      base.trimEnd('/') + "/" + k.trimStart('/')
    }
    return if (isValid(full)) full else null
  }

  /** Needs scheme://host/app/stream-name */
  fun isValid(url: String?): Boolean {
    val u = clean(url)
    val m = SCHEME.find(u) ?: return false
    val rest = u.substring(m.range.last + 1)
    val parts = rest.split('/')
    if (parts.size < 3) return false
    val host = parts[0].substringBefore(':')
    if (host.isEmpty()) return false
    val port = parts[0].substringAfter(':', "")
    if (port.isNotEmpty() && port.toIntOrNull() == null) return false
    if (parts[1].isEmpty()) return false
    return parts.drop(2).joinToString("/").isNotEmpty()
  }

  /** Show a key without revealing it to someone looking at the screen. */
  fun mask(key: String?): String {
    val k = clean(key)
    if (k.isEmpty()) return ""
    if (k.length <= 8) return "••••"
    return k.take(4) + "••••" + k.takeLast(4)
  }

  private val NETWORK_WORDS = listOf(
    "failed to connect", "unable to resolve", "unknownhost", "no address associated", "timeout",
    "timed out", "econnrefused", "enetunreach", "ehostunreach", "network is unreachable",
    "no route to host", "broken pipe", "connection reset", "econnreset", "software caused connection abort")

  /**
   * Why did a connection fail: could not reach the server at all (internet problem), or the
   * server was reached and said no (almost always a wrong or old stream key)?
   */
  fun isNetworkProblem(reason: String?): Boolean {
    val r = reason?.lowercase() ?: return false
    return NETWORK_WORDS.any { r.contains(it) }
  }

  /** Does this look like an Instagram Live Producer stream key? */
  fun looksLikeInstagramKey(text: String?): Boolean {
    val k = clean(text)
    if (k.length < 20 || k.length > 600) return false
    if (isRtmpUrl(k)) return false
    if (k.startsWith("http", ignoreCase = true)) return false
    return k.contains("s_vt=ig") || Regex("^\\d{8,}\\?s_").containsMatchIn(k) ||
        (k.contains("?s_") && k.contains("&a="))
  }
}
