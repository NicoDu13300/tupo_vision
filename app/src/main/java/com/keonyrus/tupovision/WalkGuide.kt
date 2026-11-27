package com.keonyrus.tupovision

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/**
 * Street-by-street walking guidance. The route comes from the public OpenStreetMap foot router (no
 * key); the phone's GPS then says each turn when the user gets near it. If the user leaves the
 * route, a new one is worked out from where they are.
 */
object WalkGuide {
  /** How far off the line counts as leaving the route. GPS in a city wanders by tens of metres. */
  private const val OFF_ROUTE_M = 35f
  /** Consecutive readings off the line before believing it. */
  private const val OFF_ROUTE_HITS = 3
  /** Never ask the free router more often than this. */
  private const val RECALC_GAP_MS = 30_000L

  private class Step(val text: String, val metres: Int, val lat: Double, val lon: Double)

  private class Route(
      val steps: List<Step>,
      val line: List<DoubleArray>,
      val metres: Int,
      val minutes: Int,
  )

  private var steps: List<Step> = emptyList()
  private var line: List<DoubleArray> = emptyList()
  private var next = 1
  private var announcedNear = false
  private var offCount = 0
  private var lastRecalcAt = 0L
  @Volatile private var recalculating = false
  private var destLat = 0.0
  private var destLon = 0.0
  private var destName = ""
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

  /** Asks the free foot router for a route. Does network, so never call it on the main thread. */
  private fun fetchRoute(
      fromLat: Double,
      fromLon: Double,
      toLat: Double,
      toLon: Double,
  ): Route? {
    val url =
        "https://routing.openstreetmap.de/routed-foot/route/v1/foot/" +
            "$fromLon,$fromLat;$toLon,$toLat?steps=true&overview=full&geometries=geojson"
    val body =
        try {
          val conn = URL(url).openConnection() as HttpURLConnection
          conn.connectTimeout = 10000
          conn.readTimeout = 15000
          conn.setRequestProperty("User-Agent", "TupoVision/1.0")
          conn.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
          return null
        }
    return try {
      val route = JSONObject(body).getJSONArray("routes").getJSONObject(0)
      val list = mutableListOf<Step>()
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
      if (list.isEmpty()) return null
      val points = mutableListOf<DoubleArray>()
      val coordinates = route.optJSONObject("geometry")?.optJSONArray("coordinates") ?: JSONArray()
      for (i in 0 until coordinates.length()) {
        val point = coordinates.optJSONArray(i) ?: continue
        points.add(doubleArrayOf(point.getDouble(1), point.getDouble(0)))
      }
      Route(
          list,
          points,
          route.optDouble("distance").toInt(),
          (route.optDouble("duration") / 60).toInt().coerceAtLeast(1),
      )
    } catch (e: Exception) {
      null
    }
  }

  @Synchronized
  private fun apply(route: Route) {
    steps = route.steps
    line = route.line
    next = if (route.steps.size > 1) 1 else 0
    announcedNear = false
    offCount = 0
  }

  @SuppressLint("MissingPermission")
  @Synchronized
  fun start(context: Context, place: String, lat: Double, lon: Double): JSONObject {
    val app = context.applicationContext
    val here =
        Places.here(app) ?: return error("the phone has no location yet; wait a moment and try again")
    stop()
    val route =
        fetchRoute(here.latitude, here.longitude, lat, lon)
            ?: return error("could not get a walking route; there may be no internet")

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

    apply(route)
    destLat = lat
    destLon = lon
    destName = place
    manager = lm
    appContext = app
    recalculating = false
    lastRecalcAt = SystemClock.elapsedRealtime()

    val first = JSONArray()
    route.steps.take(14).forEach { first.put("${it.text}, then continue ${it.metres} metres") }
    val from = Places.streetAt(app, here.latitude, here.longitude)
    val answer =
        JSONObject()
            .put("result", "guiding")
            .put("destination", place)
            .put("total_metres", route.metres)
            .put("total_minutes", route.minutes)
            .put("steps", first)
    if (from.isNotEmpty()) answer.put("from_street", from)
    return answer.put(
        "note",
        "Say this now, without being asked: the street they are starting from, how long it " +
            "takes and how far it is, and then read the whole route step by step, slowly, " +
            "in their language, so they know what is coming. Then go quiet. The phone sends " +
            "an [AUTO] message shortly before each turn and again at the turn, and also if " +
            "they leave the route; pass those on, short and clear. Warn about crossings, " +
            "kerbs and obstacles you see on the camera. Say that the route comes from a map, " +
            "so it can be wrong, and that it does not know about roadworks.",
    )
  }

  @Synchronized
  fun stop(): JSONObject {
    manager?.removeUpdates(listener)
    manager = null
    steps = emptyList()
    line = emptyList()
    offCount = 0
    recalculating = false
    return JSONObject().put("result", "stopped")
  }

  @Synchronized
  private fun onLocation(location: Location) {
    if (steps.isEmpty() || next >= steps.size) return
    if (leftTheRoute(location)) return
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
      if (next >= steps.size) stop()
      Engine.tripAlert(text)
    } else if (distance < 70 && !announcedNear) {
      announcedNear = true
      Engine.tripAlert("In about ${(distance / 10).toInt() * 10} metres: ${target.text}.")
    }
  }

  /** How far the phone is from the drawn route. Returns true when a new route is being worked out. */
  private fun leftTheRoute(location: Location): Boolean {
    if (recalculating || line.isEmpty()) return false
    var best = Float.MAX_VALUE
    val out = FloatArray(1)
    for (point in line) {
      Location.distanceBetween(location.latitude, location.longitude, point[0], point[1], out)
      if (out[0] < best) best = out[0]
    }
    if (best <= OFF_ROUTE_M) {
      offCount = 0
      return false
    }
    offCount += 1
    if (offCount < OFF_ROUTE_HITS) return false
    val now = SystemClock.elapsedRealtime()
    if (now - lastRecalcAt < RECALC_GAP_MS) return false
    lastRecalcAt = now
    offCount = 0
    recalculating = true
    val metres = best.toInt()
    val fromLat = location.latitude
    val fromLon = location.longitude
    Engine.tripAlert(
        "They are about $metres metres away from the route. Tell them so and say you are " +
            "working out a new way; ask them to stop walking for a moment."
    )
    Thread {
          val route = fetchRoute(fromLat, fromLon, destLat, destLon)
          recalculating = false
          if (route == null) {
            Engine.tripAlert(
                "A new route could not be worked out, perhaps for lack of signal. Say so, and " +
                    "say they can wait a moment, ask someone, or ask you to start again."
            )
          } else {
            apply(route)
            val step = route.steps.getOrNull(1) ?: route.steps[0]
            Engine.tripAlert(
                "New route to $destName: ${route.metres} metres, about ${route.minutes} " +
                    "minutes. The next instruction is: ${step.text}, then continue " +
                    "${step.metres} metres. Say it now."
            )
          }
        }
        .apply {
          isDaemon = true
          start()
        }
    return true
  }

  private fun buzz() {
    val vibrator = appContext?.getSystemService(Vibrator::class.java) ?: return
    runCatching {
      vibrator.vibrate(VibrationEffect.createOneShot(250, VibrationEffect.DEFAULT_AMPLITUDE))
    }
  }
}
