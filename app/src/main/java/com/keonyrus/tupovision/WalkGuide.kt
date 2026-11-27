package com.keonyrus.tupovision

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/**
 * Street-by-street walking guidance. The route comes from the public OpenStreetMap foot router (no
 * key); the phone's GPS then says each turn when the user gets near it.
 */
object WalkGuide {
  private class Step(val text: String, val metres: Int, val lat: Double, val lon: Double)

  private var steps: List<Step> = emptyList()
  private var next = 1
  private var announcedNear = false
  private var manager: LocationManager? = null
  private var appContext: Context? = null
  private val listener = LocationListener { onLocation(it) }

  private fun error(message: String) = JSONObject().put("error", message)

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

  @SuppressLint("MissingPermission")
  @Synchronized
  fun start(context: Context, place: String, lat: Double, lon: Double): JSONObject {
    val app = context.applicationContext
    val here = Places.here(app) ?: return error("the phone has no location yet; wait a moment and try again")
    stop()
    val url =
        "https://routing.openstreetmap.de/routed-foot/route/v1/foot/" +
            "${here.longitude},${here.latitude};$lon,$lat?steps=true&overview=false"
    val body =
        try {
          val conn = URL(url).openConnection() as HttpURLConnection
          conn.connectTimeout = 8000
          conn.readTimeout = 8000
          conn.setRequestProperty("User-Agent", "TupoVision/1.0")
          conn.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
          return error("could not get a walking route; there may be no internet")
        }
    val list = mutableListOf<Step>()
    var totalMetres = 0
    var totalMinutes = 0
    try {
      val route = JSONObject(body).getJSONArray("routes").getJSONObject(0)
      totalMetres = route.optDouble("distance").toInt()
      totalMinutes = (route.optDouble("duration") / 60).toInt().coerceAtLeast(1)
      val raw = route.getJSONArray("legs").getJSONObject(0).getJSONArray("steps")
      for (i in 0 until raw.length()) {
        val s = raw.getJSONObject(i)
        val m = s.getJSONObject("maneuver")
        val loc = m.getJSONArray("location")
        list.add(
            Step(
                describe(m.optString("type"), m.optString("modifier"), s.optString("name")),
                s.optDouble("distance").toInt(),
                loc.getDouble(1),
                loc.getDouble(0),
            )
        )
      }
    } catch (e: Exception) {
      return error("the walking route could not be read")
    }
    if (list.isEmpty()) return error("no walking route was found")

    val lm = app.getSystemService(LocationManager::class.java) ?: return error("no location service")
    var started = false
    for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
      try {
        if (lm.isProviderEnabled(provider)) {
          lm.requestLocationUpdates(provider, 2000L, 0f, listener, Looper.getMainLooper())
          started = true
        }
      } catch (e: Exception) {
        // The other provider may still work.
      }
    }
    if (!started) return error("location is turned off on the phone; ask the user to turn on GPS")

    steps = list
    next = 1
    announcedNear = false
    manager = lm
    appContext = app
    val first = JSONArray()
    list.take(14).forEach { first.put("${it.text}, then continue ${it.metres} metres") }
    val from = Places.streetAt(app, here.latitude, here.longitude)
    val answer =
        JSONObject()
            .put("result", "guiding")
            .put("destination", place)
            .put("total_metres", totalMetres)
            .put("total_minutes", totalMinutes)
            .put("steps", first)
    if (from.isNotEmpty()) answer.put("from_street", from)
    return answer.put(
        "note",
        "Say this now, without being asked: the street they are starting from, how long it " +
            "takes and how far it is, and then read the whole route step by step, slowly, " +
            "in their language, so they know what is coming. Then go quiet. The phone sends " +
            "an [AUTO] message shortly before each turn and again at the turn; pass those " +
            "on, short and clear. Warn about crossings, kerbs and obstacles you see on the " +
            "camera. Say that the route comes from a map, so it can be wrong, and that it " +
            "does not know about roadworks.",
    )
  }

  @Synchronized
  fun stop(): JSONObject {
    manager?.removeUpdates(listener)
    manager = null
    steps = emptyList()
    return JSONObject().put("result", "stopped")
  }

  @Synchronized
  private fun onLocation(location: Location) {
    if (next >= steps.size) return
    val target = steps[next]
    val out = FloatArray(1)
    Location.distanceBetween(location.latitude, location.longitude, target.lat, target.lon, out)
    val distance = out[0]
    val last = next == steps.size - 1
    val after = if (last) "" else " Then continue ${target.metres} metres."
    if (distance < 25) {
      buzz()
      val text = "${target.text}.$after"
      next += 1
      announcedNear = false
      val finished = next >= steps.size
      if (finished) stop()
      Engine.tripAlert(text)
    } else if (distance < 70 && !announcedNear) {
      announcedNear = true
      Engine.tripAlert("In about ${(distance / 10).toInt() * 10} metres: ${target.text}.")
    }
  }

  private fun buzz() {
    val vibrator = appContext?.getSystemService(Vibrator::class.java) ?: return
    runCatching { vibrator.vibrate(VibrationEffect.createOneShot(250, VibrationEffect.DEFAULT_AMPLITUDE)) }
  }
}
