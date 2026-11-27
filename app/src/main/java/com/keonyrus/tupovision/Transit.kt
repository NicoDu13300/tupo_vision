package com.keonyrus.tupovision

import android.location.Location
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import org.json.JSONArray
import org.json.JSONObject

/**
 * Public transport around the user.
 *
 * The stops come from OpenStreetMap through the free Overpass service. The minutes until the next
 * bus, tram or metro come from OVapi, the open Dutch transport feed, which needs no key. OVapi
 * does not carry trains, so for a railway station the app has nothing to say about times.
 */
object Transit {
  private val DUTCH_TIME = ZoneId.of("Europe/Amsterdam")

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

  /** Stops within [radius] metres of [here], nearest first, with the next departures. */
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
        get(
            "https://overpass-api.de/api/interpreter?data=" + URLEncoder.encode(query, "UTF-8")
        ) ?: return JSONObject().put("error", "could not reach the stop map; there may be no internet")

    val found = HashMap<String, JSONObject>()
    val codes = LinkedHashMap<String, String>()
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
              else -> {
                val sort = tags.optString("public_transport")
                if (sort.isBlank()) "stop" else sort
              }
            }
        val lines = tags.optString("route_ref").replace(";", ", ")
        // The Dutch stop code lives in the map as NL:Q:12345678; OVapi calls it a timing point.
        val reference = tags.optString("ref:IFOPT")
        val code = if (reference.startsWith("NL:Q:")) reference.removePrefix("NL:Q:") else ""
        val previous = found[name]
        if (previous != null && previous.optInt("metres") <= metres) continue
        val entry = JSONObject().put("name", name).put("metres", metres).put("kind", kind)
        if (lines.isNotEmpty()) entry.put("lines", lines)
        found[name] = entry
        if (code.isNotEmpty()) codes[name] = code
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
    val wanted = sorted.mapNotNull { stop -> codes[stop.optString("name")] }.take(6)
    if (wanted.isNotEmpty()) addDepartures(sorted, codes, wanted)

    val array = JSONArray()
    sorted.forEach { array.put(it) }
    return JSONObject()
        .put("stops", array)
        .put(
            "note",
            "The stops come from a map made by volunteers, so one may be missing and the lines " +
                "may be out of date. The minutes are live, from the Dutch open transport feed, " +
                "and cover bus, tram and metro but not trains: for a railway station tell them " +
                "to read the departure board or ask you to read it with the camera. Read the " +
                "nearest stops out loud, one by one, with the distance, the line, where it is " +
                "going and in how many minutes.",
        )
  }

  /** Asks OVapi for every stop code at once and files the answers under each stop. */
  private fun addDepartures(
      stops: List<JSONObject>,
      codes: Map<String, String>,
      wanted: List<String>,
  ) {
    val path = "/tpc/" + wanted.joinToString(",")
    val body = get("https://v0.ovapi.nl$path") ?: get("http://v0.ovapi.nl$path") ?: return
    val answer = runCatching { JSONObject(body) }.getOrNull() ?: return
    for (stop in stops) {
      val code = codes[stop.optString("name")] ?: continue
      val passes = answer.optJSONObject(code)?.optJSONObject("Passes") ?: continue
      val rows = mutableListOf<Pair<Int, JSONObject>>()
      for (key in passes.keys()) {
        val pass = passes.optJSONObject(key) ?: continue
        val expected =
            pass.optString("ExpectedDepartureTime").ifBlank { pass.optString("TargetDepartureTime") }
        val minutes = minutesUntil(expected) ?: continue
        if (minutes < -1 || minutes > 90) continue
        rows.add(
            minutes to
                JSONObject()
                    .put("line", pass.optString("LinePublicNumber"))
                    .put("towards", pass.optString("DestinationName50"))
                    .put("minutes", if (minutes < 0) 0 else minutes)
                    .put("kind", pass.optString("TransportType").lowercase())
        )
      }
      if (rows.isEmpty()) continue
      val next = JSONArray()
      rows.sortedBy { it.first }.take(5).forEach { next.put(it.second) }
      stop.put("departures", next)
    }
  }

  /** OVapi writes local Dutch time with no time zone on the end. */
  private fun minutesUntil(stamp: String): Int? =
      try {
        val local = LocalDateTime.parse(stamp.take(19))
        Duration.between(ZonedDateTime.now(DUTCH_TIME), local.atZone(DUTCH_TIME)).toMinutes().toInt()
      } catch (e: Exception) {
        null
      }
}
