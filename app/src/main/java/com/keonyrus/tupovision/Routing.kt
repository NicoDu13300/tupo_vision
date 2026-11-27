package com.keonyrus.tupovision

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

/**
 * Walking routes.
 *
 * Valhalla is asked first, because it writes the instructions itself, in the user's own language
 * and in words meant to be read aloud ("Gire a la derecha por la calle X. Continúe 100 metros").
 * If it cannot be reached, the older OpenStreetMap router answers, in English, and the model
 * translates. Both are free public services, so neither is guaranteed to be there.
 */
object Routing {

  /** One instruction. [alert] warns that it is coming, [spoken] is said at the turn. */
  class Step(
      val alert: String,
      val spoken: String,
      val after: String,
      val metres: Int,
      val lat: Double,
      val lon: Double,
  )

  class Route(
      val steps: List<Step>,
      val line: List<DoubleArray>,
      val metres: Int,
      val minutes: Int,
      val spoken: Boolean,
  )

  private fun get(url: String): String? =
      try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 15000
        conn.setRequestProperty("User-Agent", "TupoVision/1.0")
        conn.inputStream.bufferedReader().use { it.readText() }
      } catch (e: Exception) {
        null
      }

  /** Does network, so never call it on the main thread. */
  fun route(
      fromLat: Double,
      fromLon: Double,
      toLat: Double,
      toLon: Double,
      language: String,
  ): Route? =
      valhalla(fromLat, fromLon, toLat, toLon, language)
          ?: osrm(fromLat, fromLon, toLat, toLon)

  // ---- Valhalla: instructions already written in the user's language ----

  private fun valhalla(
      fromLat: Double,
      fromLon: Double,
      toLat: Double,
      toLon: Double,
      language: String,
  ): Route? {
    val request =
        JSONObject()
            .put(
                "locations",
                JSONArray()
                    .put(JSONObject().put("lat", fromLat).put("lon", fromLon))
                    .put(JSONObject().put("lat", toLat).put("lon", toLon)),
            )
            .put("costing", "pedestrian")
            .put("units", "kilometers")
            .put("language", language)
    val body =
        get(
            "https://valhalla1.openstreetmap.de/route?json=" +
                URLEncoder.encode(request.toString(), "UTF-8")
        ) ?: return null
    return try {
      val trip = JSONObject(body).getJSONObject("trip")
      val leg = trip.getJSONArray("legs").getJSONObject(0)
      val line = decode(leg.getString("shape"))
      if (line.isEmpty()) return null
      val maneuvers = leg.getJSONArray("maneuvers")
      val steps = mutableListOf<Step>()
      for (i in 0 until maneuvers.length()) {
        val move = maneuvers.getJSONObject(i)
        val at = line.getOrNull(move.optInt("begin_shape_index")) ?: continue
        val written = move.optString("instruction")
        val alert = move.optString("verbal_transition_alert_instruction")
        val spoken = move.optString("verbal_pre_transition_instruction")
        steps.add(
            Step(
                alert = if (alert.isNotBlank()) alert else written,
                spoken = if (spoken.isNotBlank()) spoken else written,
                after = move.optString("verbal_post_transition_instruction"),
                metres = (move.optDouble("length", 0.0) * 1000).toInt(),
                lat = at[0],
                lon = at[1],
            )
        )
      }
      if (steps.isEmpty()) return null
      val summary = trip.optJSONObject("summary") ?: JSONObject()
      Route(
          steps,
          line,
          (summary.optDouble("length", 0.0) * 1000).toInt(),
          (summary.optDouble("time", 0.0) / 60).toInt().coerceAtLeast(1),
          spoken = true,
      )
    } catch (e: Exception) {
      null
    }
  }

  /** Valhalla draws the route as a polyline with six decimals, not the usual five. */
  private fun decode(encoded: String): List<DoubleArray> {
    val points = mutableListOf<DoubleArray>()
    var index = 0
    var lat = 0
    var lon = 0
    try {
      while (index < encoded.length) {
        var result = 0
        var shift = 0
        var byte: Int
        do {
          byte = encoded[index++].code - 63
          result = result or ((byte and 0x1f) shl shift)
          shift += 5
        } while (byte >= 0x20)
        lat += if (result and 1 != 0) (result shr 1).inv() else result shr 1
        result = 0
        shift = 0
        do {
          byte = encoded[index++].code - 63
          result = result or ((byte and 0x1f) shl shift)
          shift += 5
        } while (byte >= 0x20)
        lon += if (result and 1 != 0) (result shr 1).inv() else result shr 1
        points.add(doubleArrayOf(lat / 1e6, lon / 1e6))
      }
    } catch (e: Exception) {
      return points
    }
    return points
  }

  // ---- The older router, as a fallback. Its wording is English and plain. ----

  private fun describe(type: String, modifier: String, street: String): String {
    val onto = if (street.isBlank()) "" else " onto $street"
    return when (type) {
      "depart" -> if (street.isBlank()) "Start walking" else "Start walking along $street"
      "arrive" -> "You have arrived"
      "roundabout",
      "rotary" -> "At the roundabout take the exit$onto"
      "turn",
      "end of road",
      "fork",
      "on ramp",
      "off ramp" ->
          if (modifier == "straight" || modifier.isBlank()) "Continue straight$onto"
          else "Turn $modifier$onto"
      else -> "Continue$onto"
    }
  }

  private fun osrm(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): Route? {
    val body =
        get(
            "https://routing.openstreetmap.de/routed-foot/route/v1/foot/" +
                "$fromLon,$fromLat;$toLon,$toLat?steps=true&overview=full&geometries=geojson"
        ) ?: return null
    return try {
      val route = JSONObject(body).getJSONArray("routes").getJSONObject(0)
      val steps = mutableListOf<Step>()
      val raw = route.getJSONArray("legs").getJSONObject(0).getJSONArray("steps")
      for (i in 0 until raw.length()) {
        val step = raw.getJSONObject(i)
        val move = step.getJSONObject("maneuver")
        val at = move.getJSONArray("location")
        val text = describe(move.optString("type"), move.optString("modifier"), step.optString("name"))
        val metres = step.optDouble("distance").toInt()
        steps.add(
            Step(
                alert = text,
                spoken = text,
                after = "Continue $metres metres.",
                metres = metres,
                lat = at.getDouble(1),
                lon = at.getDouble(0),
            )
        )
      }
      if (steps.isEmpty()) return null
      val line = mutableListOf<DoubleArray>()
      val coordinates = route.optJSONObject("geometry")?.optJSONArray("coordinates") ?: JSONArray()
      for (i in 0 until coordinates.length()) {
        val point = coordinates.optJSONArray(i) ?: continue
        line.add(doubleArrayOf(point.getDouble(1), point.getDouble(0)))
      }
      Route(
          steps,
          line,
          route.optDouble("distance").toInt(),
          (route.optDouble("duration") / 60).toInt().coerceAtLeast(1),
          spoken = false,
      )
    } catch (e: Exception) {
      null
    }
  }
}
