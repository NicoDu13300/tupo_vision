package com.keonyrus.tupovision

import android.location.Location
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

/**
 * Nearby public transport stops, from OpenStreetMap's free Overpass service. No key and no
 * account. It gives the stop names, how far they are and, when the map has it, the lines that
 * stop there. It does not give live departure times.
 */
object Transit {

  /** Stops within [radius] metres of [here], nearest first. Never throws. */
  fun nearbyStops(here: Location, radius: Int = 400): JSONObject {
    val lat = here.latitude
    val lon = here.longitude
    val query =
        "[out:json][timeout:20];(" +
            "node(around:$radius,$lat,$lon)[highway=bus_stop];" +
            "node(around:$radius,$lat,$lon)[railway~\"^(tram_stop|station|halt)$\"];" +
            "node(around:$radius,$lat,$lon)[public_transport=platform];" +
            ");out body 60;"
    val body =
        try {
          val url = URL("https://overpass-api.de/api/interpreter?data=" + URLEncoder.encode(query, "UTF-8"))
          val conn = url.openConnection() as HttpURLConnection
          conn.connectTimeout = 10000
          conn.readTimeout = 20000
          conn.setRequestProperty("User-Agent", "TupoVision/1.0")
          conn.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
          return JSONObject().put("error", "could not reach the stop map; there may be no internet")
        }

    val found = HashMap<String, JSONObject>()
    try {
      val elements = JSONObject(body).optJSONArray("elements") ?: JSONArray()
      for (i in 0 until elements.length()) {
        val node = elements.optJSONObject(i) ?: continue
        val tags = node.optJSONObject("tags") ?: continue
        val name = tags.optString("name")
        if (name.isBlank()) continue
        val out = FloatArray(1)
        Location.distanceBetween(lat, lon, node.optDouble("lat"), node.optDouble("lon"), out)
        val metres = out[0].toInt()
        val kind =
            when {
              tags.optString("railway") == "tram_stop" -> "tram"
              tags.optString("railway").isNotEmpty() -> "train"
              tags.optString("highway") == "bus_stop" -> "bus"
              else -> tags.optString("public_transport").ifBlank { "stop" }
            }
        val lines = tags.optString("route_ref").replace(";", ", ")
        // The same stop appears once per platform; keep the nearest one of each name.
        val previous = found[name]
        if (previous != null && previous.optInt("metres") <= metres) continue
        val entry =
            JSONObject().put("name", name).put("metres", metres).put("kind", kind)
        if (lines.isNotEmpty()) entry.put("lines", lines)
        found[name] = entry
      }
    } catch (e: Exception) {
      return JSONObject().put("error", "the stop map could not be read")
    }

    if (found.isEmpty()) {
      return JSONObject()
          .put("stops", JSONArray())
          .put("note", "No stop was found within $radius metres on the map.")
    }
    val sorted = found.values.sortedBy { it.optInt("metres") }.take(6)
    val array = JSONArray()
    sorted.forEach { array.put(it) }
    return JSONObject()
        .put("stops", array)
        .put(
            "note",
            "These come from the OpenStreetMap map, so a stop may be missing and the lines may " +
                "be out of date. There are no departure times here: read the sign or the " +
                "display at the stop, or ask someone.",
        )
  }
}
