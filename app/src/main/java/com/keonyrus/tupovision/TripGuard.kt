package com.keonyrus.tupovision

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import java.util.Locale
import org.json.JSONObject

/**
 * Watches the phone's GPS while the user rides and raises an alert at 800, 300 and 100 metres from
 * the place they asked for. The place is found with the phone's own geocoder (Google's on most
 * phones), so no key and no account are needed.
 */
object TripGuard {
  private val thresholds = intArrayOf(800, 300, 100)

  private var manager: LocationManager? = null
  private var appContext: Context? = null
  private var target: Location? = null
  private var placeName = ""
  private var stage = 0
  private var alert: ((String) -> Unit)? = null

  private val listener = LocationListener { location -> onLocation(location) }

  private fun error(message: String) = JSONObject().put("error", message)

  @SuppressLint("MissingPermission")
  @Synchronized
  fun start(context: Context, place: String, onAlert: (String) -> Unit): JSONObject {
    val app = context.applicationContext
    if (place.isBlank()) return error("no place was given")
    val fine = app.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
    val coarse = app.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
    if (fine != PackageManager.PERMISSION_GRANTED && coarse != PackageManager.PERMISSION_GRANTED) {
      return error("location permission is missing; the user must allow location for the app")
    }
    if (!Geocoder.isPresent()) return error("this phone cannot look up places")
    val lm = app.getSystemService(LocationManager::class.java) ?: return error("no location service")
    stop()

    val here = lastKnown(lm)
    val geocoder = Geocoder(app, Locale.getDefault())
    @Suppress("DEPRECATION")
    val matches =
        try {
          if (here != null) {
            geocoder.getFromLocationName(
                place,
                5,
                here.latitude - 0.5,
                here.longitude - 0.5,
                here.latitude + 0.5,
                here.longitude + 0.5,
            )
          } else {
            geocoder.getFromLocationName(place, 5)
          }
        } catch (e: Exception) {
          null
        }
    val best =
        matches?.minByOrNull { a ->
          if (here == null) 0f
          else {
            val out = FloatArray(1)
            Location.distanceBetween(here.latitude, here.longitude, a.latitude, a.longitude, out)
            out[0]
          }
        } ?: return error("could not find that place; ask the user for a more exact name")

    val goal = Location("trip")
    goal.latitude = best.latitude
    goal.longitude = best.longitude
    var started = false
    for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
      try {
        if (lm.isProviderEnabled(provider)) {
          lm.requestLocationUpdates(provider, 3000L, 0f, listener, Looper.getMainLooper())
          started = true
        }
      } catch (e: Exception) {
        // This provider is not usable; the other one may be.
      }
    }
    if (!started) return error("location is turned off on the phone; ask the user to turn on GPS")

    manager = lm
    appContext = app
    target = goal
    placeName = place
    stage = 0
    alert = onAlert
    val result =
        JSONObject()
            .put("result", "watching")
            .put("place", place)
            .put("address", best.getAddressLine(0) ?: "")
    if (here != null) result.put("metres_from_here", here.distanceTo(goal).toInt())
    return result
  }

  @Synchronized
  fun stop(): JSONObject {
    manager?.removeUpdates(listener)
    manager = null
    target = null
    alert = null
    stage = 0
    return JSONObject().put("result", "stopped")
  }

  @SuppressLint("MissingPermission")
  private fun lastKnown(lm: LocationManager): Location? =
      listOf(
              LocationManager.GPS_PROVIDER,
              LocationManager.NETWORK_PROVIDER,
              LocationManager.PASSIVE_PROVIDER,
          )
          .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
          .maxByOrNull { it.time }

  @Synchronized
  private fun onLocation(location: Location) {
    val goal = target ?: return
    val distance = location.distanceTo(goal)
    var reached = -1
    while (stage < thresholds.size && distance < thresholds[stage]) {
      reached = stage
      stage += 1
    }
    if (reached < 0) return
    val metres = (distance / 10).toInt() * 10
    val text =
        when (reached) {
          0 -> "The user is about $metres metres from $placeName. Tell them to get ready."
          1 -> "The user is about $metres metres from $placeName. Tell them to get ready to get off."
          else -> "The user is about $metres metres from $placeName. Tell them it is time to get off."
        }
    buzz(reached)
    val callback = alert
    if (reached == thresholds.size - 1) stop()
    callback?.invoke(text)
  }

  private fun buzz(level: Int) {
    val vibrator = appContext?.getSystemService(Vibrator::class.java) ?: return
    val pattern =
        when (level) {
          0 -> longArrayOf(0, 300)
          1 -> longArrayOf(0, 300, 150, 300)
          else -> longArrayOf(0, 500, 150, 500, 150, 500)
        }
    runCatching { vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1)) }
  }
}
