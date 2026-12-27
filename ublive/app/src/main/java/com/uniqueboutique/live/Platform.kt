package com.uniqueboutique.live

/** The three places we can go live. Order here is the order shown on screen. */
enum class Platform(val id: String, val defaultUrl: String) {
  FACEBOOK("fb", "rtmps://live-api-s.facebook.com:443/rtmp/"),
  YOUTUBE("yt", "rtmps://a.rtmps.youtube.com:443/live2/"),
  INSTAGRAM("ig", "rtmps://edge-chat.instagram.com:443/rtmp/");

  companion object {
    fun byId(id: String?): Platform? = entries.firstOrNull { it.id == id }
  }
}

enum class Quality(
  val id: String, val width: Int, val height: Int,
  /** Best case: what is sent when the internet is good. */
  val videoBitrate: Int,
  /** Never let the automatic adjustment go below this. */
  val minBitrate: Int
) {
  /** Starts as sharp as HIGH and may go as light as NORMAL does on a weak connection. */
  AUTO("auto", 1280, 720, 2_500_000, 450_000),
  HIGH("high", 1280, 720, 2_500_000, 750_000),
  NORMAL("normal", 1280, 720, 1_500_000, 450_000),
  LOW("low", 640, 480, 700_000, 210_000);

  companion object {
    fun byId(id: String?): Quality = entries.firstOrNull { it.id == id } ?: AUTO
  }
}
