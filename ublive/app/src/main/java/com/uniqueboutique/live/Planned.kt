package com.uniqueboutique.live

import org.json.JSONArray
import org.json.JSONObject

/**
 * A live that was planned for later. [yt] / [fb] are the ids on YouTube and Facebook,
 * "" when it was not planned there.
 */
data class Planned(val title: String, val startMillis: Long, val yt: String = "", val fb: String = "") {

  companion object {
    private const val HOUR = 3_600_000L
    private const val BEFORE = 12 * HOUR
    private const val AFTER = 36 * HOUR

    fun toJson(list: List<Planned>): String {
      val arr = JSONArray()
      for (p in list) arr.put(JSONObject().put("t", p.title).put("s", p.startMillis).put("yt", p.yt).put("fb", p.fb))
      return arr.toString()
    }

    fun fromJson(text: String): List<Planned> {
      val arr = try { JSONArray(text) } catch (_: Exception) { return emptyList() }
      val out = ArrayList<Planned>()
      for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        out.add(Planned(o.optString("t"), o.optLong("s"), o.optString("yt"), o.optString("fb")))
      }
      return out
    }

    /** Drop what is long over, so the list on the phone does not grow for ever. */
    fun stillUseful(list: List<Planned>, now: Long): List<Planned> =
      list.filter { it.startMillis >= now - 48 * HOUR }.takeLast(20)

    /**
     * What to offer when GO LIVE is pressed: lives meant for about now, nearest first.
     * [youtube] is what YouTube itself lists as waiting (null = YouTube was not asked or did
     * not answer), [remembered] is what was planned from this phone.
     */
    fun choices(
      youtube: List<YtApi.Upcoming>?, remembered: List<Planned>, now: Long, wantYt: Boolean, wantFb: Boolean
    ): List<Planned> {
      val out = ArrayList<Planned>()
      val usedFb = HashSet<String>()
      if (wantYt && youtube != null) {
        for (u in youtube) {
          if (u.id.isEmpty()) continue
          val fb = if (wantFb) remembered.firstOrNull { it.yt == u.id }?.fb.orEmpty() else ""
          if (fb.isNotEmpty()) usedFb.add(fb)
          out.add(Planned(u.title, u.startMillis, u.id, fb))
        }
      }
      if (wantFb) {
        // Planned on Facebook only, or its YouTube half is not waiting any more.
        for (p in remembered) {
          if (p.fb.isEmpty() || p.fb in usedFb) continue
          usedFb.add(p.fb)
          out.add(Planned(p.title, p.startMillis, "", p.fb))
        }
      }
      return out.filter { it.startMillis >= now - BEFORE && it.startMillis <= now + AFTER }
        .sortedBy { kotlin.math.abs(it.startMillis - now) }
        .take(4)
    }
  }
}
