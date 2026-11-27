package com.keonyrus.tupovision

import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONArray
import org.json.JSONObject

/**
 * Door to door public transport, from Transitous: a free community service that routes with open
 * timetables, anywhere it has them. It gives the walk to the stop, the line to take, where to get
 * off and the changes. The times are the timetable, not where the vehicle is right now.
 */
object Journey {
  private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")

  private fun get(url: String): String? =
      try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 20000
        conn.setRequestProperty("User-Agent", "TupoVision/1.0")
        conn.inputStream.bufferedReader().use { it.readText() }
      } catch (e: Exception) {
        null
      }

  private fun clock(stamp: String?): String =
      try {
        if (stamp.isNullOrBlank()) ""
        else CLOCK.format(Instant.parse(stamp).atZone(ZoneId.systemDefault()))
      } catch (e: Exception) {
        ""
      }

  /** Does network, so never call it on the main thread. */
  fun plan(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): JSONObject {
    val body =
        get(
            "https://api.transitous.org/api/v1/plan?fromPlace=$fromLat,$fromLon" +
                "&toPlace=$toLat,$toLon&numItineraries=3"
        ) ?: return JSONObject().put("error", "could not reach the journey planner")
    return try {
      val found = JSONObject(body).optJSONArray("itineraries") ?: JSONArray()
      val options = JSONArray()
      for (i in 0 until minOf(found.length(), 3)) {
        val option = found.optJSONObject(i) ?: continue
        val legs = option.optJSONArray("legs") ?: JSONArray()
        val steps = JSONArray()
        var live = false
        for (j in 0 until legs.length()) {
          val leg = legs.optJSONObject(j) ?: continue
          val mode = leg.optString("mode").lowercase()
          val minutes = (leg.optDouble("duration", 0.0) / 60).toInt()
          val step = JSONObject().put("mode", mode).put("minutes", minutes)
          if (mode == "walk") {
            step.put("metres", leg.optDouble("distance", 0.0).toInt())
            step.put("to", leg.optJSONObject("to")?.optString("name") ?: "")
          } else {
            if (leg.optBoolean("realTime")) live = true
            step
                .put("line", leg.optString("routeShortName"))
                .put("towards", leg.optString("headsign"))
                .put("operator", leg.optString("agencyName"))
                .put("board_at", leg.optJSONObject("from")?.optString("name") ?: "")
                .put("get_off_at", leg.optJSONObject("to")?.optString("name") ?: "")
                .put("departs", clock(leg.optString("startTime")))
                .put("arrives", clock(leg.optString("endTime")))
          }
          steps.put(step)
        }
        if (steps.length() == 0) continue
        options.put(
            JSONObject()
                .put("total_minutes", (option.optDouble("duration", 0.0) / 60).toInt())
                .put("changes", option.optInt("transfers"))
                .put("live_times", live)
                .put("steps", steps)
        )
      }
      if (options.length() == 0) {
        JSONObject()
            .put("error", "no public transport route was found for this place")
            .put("note", "Say so, and offer to walk there instead with walk_to.")
      } else {
        JSONObject()
            .put("options", options)
            .put(
                "note",
                "Read the best option out loud, step by step: how far to walk and to which " +
                    "stop, then the line, where it is going, at what time it leaves and where " +
                    "to get off, and any change. Then say how long the whole trip takes and " +
                    "offer the other options. Unless live_times is true these are timetable " +
                    "times, not where the vehicle is right now; say that plainly once.",
            )
      }
    } catch (e: Exception) {
      JSONObject().put("error", "the journey could not be read")
    }
  }
}
