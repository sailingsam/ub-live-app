package com.uniqueboutique.live

/**
 * Slow internet: make the video lighter instead of letting it freeze. Fast again: go back up.
 * "Congestion" is how full the waiting line of unsent video is, 0-100.
 */
class BitratePolicy(val max: Int, val min: Int) {
  var bitrate = max
    private set
  private var lastChange = 0L
  private var calmSince = 0L

  fun reset(now: Long) {
    bitrate = max
    lastChange = now
    calmSince = 0
  }

  /** @return the new bitrate when it should change now, otherwise null. */
  fun onCongestion(worstPercent: Float, now: Long): Int? {
    if (worstPercent > HIGH) {
      calmSince = 0
      if (now - lastChange >= DOWN_WAIT_MS && bitrate > min) {
        bitrate = (bitrate * 0.75).toInt().coerceAtLeast(min)
        lastChange = now
        return bitrate
      }
    } else if (worstPercent < LOW) {
      if (calmSince == 0L) calmSince = now
      if (now - calmSince >= UP_WAIT_MS && now - lastChange >= UP_WAIT_MS && bitrate < max) {
        bitrate = (bitrate * 1.15).toInt().coerceAtMost(max)
        lastChange = now
        return bitrate
      }
    } else calmSince = 0
    return null
  }

  companion object {
    const val HIGH = 30f
    const val LOW = 5f
    const val DOWN_WAIT_MS = 2000L
    const val UP_WAIT_MS = 8000L
  }
}
