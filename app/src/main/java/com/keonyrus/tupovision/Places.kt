package com.keonyrus.tupovision

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Saved places (the two homes, plus anything the user asks to remember) and the "take me home"
 * tools: walking guidance street by street, and public transport through Google Maps with an
 * alert when the destination is close.
 */
object Places {
  private const val PREFS = "places"
  private const val KEY = "list"

  class Spot(val name: String, val address: String, val lat: Double, val lon: Double, val home: Boolean)

  private fun text(description: String) =
      JSONObject().put("type", "STRING").put("description", description)

  private fun fn(name: String, description: String, vararg params: Pair<String, String>): JSONObject {
    val obj = JSONObject().put("name", name).put("description", description)
    if (params.isNotEmpty()) {
      val props = JSONObject()
      val required = JSONArray()
      for ((key, desc) in params) {
        props.put(key, text(desc))
        required.put(key)
      }
      obj.put(
          "parameters",
          JSONObject().put("type", "OBJECT").put("properties", props).put("required", required),
      )
    }
    return obj
  }

  val declarations: JSONArray
    get() =
        JSONArray()
            .put(
                fn(
                    "go_home",
                    "Call this when the user says take me home or similar. It returns which home " +
                        "is nearest, how far it is and a suggested way to get there. Then ask " +
                        "how they want to go (walking, public transport) or recommend the " +
                        "quickest, and wait for the answer.",
                )
            )
            .put(
                fn(
                    "walk_to",
                    "Starts walking guidance, street by street, to a place. Use place \"home\" " +
                        "for the user's home. The phone speaks each turn when they get near it.",
                    "place" to "home, a saved place name, or an address with the city",
                )
            )
            .put(
                fn(
                    "transit_to",
                    "Public transport to a place. Opens Google Maps with the transit route and " +
                        "starts the arrival alerts. Use place \"home\" for the user's home.",
                    "place" to "home, a saved place name, or an address with the city",
                )
            )
            .put(
                fn(
                    "save_place",
                    "Remembers a place under a name, for example work or the doctor.",
                    "name" to "Short name",
                    "address" to "Address with the city",
                )
            )
            .put(fn("list_places", "Lists the saved places."))
            .put(
                fn(
                    "nearby_stops",
                    "Public transport stops near the user right now, with the lines that stop " +
                        "there when the map knows them. Call it whenever the user asks about " +
                        "buses, trams, trains or which stop to take, and after transit_to.",
                )
            )

  private fun prefs(context: Context) =
      context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  private fun toJson(s: Spot) =
      JSONObject()
          .put("name", s.name)
          .put("address", s.address)
          .put("lat", s.lat)
          .put("lon", s.lon)
          .put("home", s.home)

  private fun load(context: Context): MutableList<Spot> {
    val raw = prefs(context).getString(KEY, null)
    if (raw == null) {
      val seed =
          mutableListOf(
              Spot(
                  "Casa en Países Bajos",
                  "De Veste 17, Lelystad, Países Bajos",
                  52.51769,
                  5.4767485,
                  true,
              ),
              Spot(
                  "Casa en Las Palmas",
                  "Calle María Amador 9, 35016 Las Palmas de Gran Canaria, España",
                  28.069988,
                  -15.4194907,
                  true,
              ),
          )
      save(context, seed)
      return seed
    }
    val out = mutableListOf<Spot>()
    val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
    for (i in 0 until arr.length()) {
      val o = arr.optJSONObject(i) ?: continue
      out.add(
          Spot(
              o.optString("name"),
              o.optString("address"),
              o.optDouble("lat"),
              o.optDouble("lon"),
              o.optBoolean("home"),
          )
      )
    }
    return out
  }

  private fun save(context: Context, list: List<Spot>) {
    val arr = JSONArray()
    list.forEach { arr.put(toJson(it)) }
    prefs(context).edit().putString(KEY, arr.toString()).apply()
  }

  @SuppressLint("MissingPermission")
  fun here(context: Context): Location? {
    val lm = context.applicationContext.getSystemService(LocationManager::class.java) ?: return null
    return listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER,
        )
        .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
        .maxByOrNull { it.time }
  }

  private fun distance(here: Location, s: Spot): Float {
    val out = FloatArray(1)
    Location.distanceBetween(here.latitude, here.longitude, s.lat, s.lon, out)
    return out[0]
  }

  private fun nearestHome(context: Context): Spot? {
    val homes = load(context).filter { it.home }
    val here = here(context) ?: return homes.firstOrNull()
    return homes.minByOrNull { distance(here, it) }
  }

  @Suppress("DEPRECATION")
  private fun geocode(context: Context, query: String): Spot? {
    if (!Geocoder.isPresent()) return null
    val here = here(context)
    val geocoder = Geocoder(context.applicationContext, Locale.getDefault())
    val matches =
        runCatching {
              if (here != null) {
                geocoder.getFromLocationName(
                    query,
                    5,
                    here.latitude - 0.5,
                    here.longitude - 0.5,
                    here.latitude + 0.5,
                    here.longitude + 0.5,
                )
              } else {
                geocoder.getFromLocationName(query, 5)
              }
            }
            .getOrNull()
    val best =
        matches?.minByOrNull { a ->
          if (here == null) 0f
          else {
            val out = FloatArray(1)
            Location.distanceBetween(here.latitude, here.longitude, a.latitude, a.longitude, out)
            out[0]
          }
        } ?: return null
    return Spot(query, best.getAddressLine(0) ?: query, best.latitude, best.longitude, false)
  }

  private fun resolve(context: Context, query: String): Spot? {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return null
    val homeWords = listOf("home", "casa", "mi casa", "hogar", "thuis", "naar huis")
    if (homeWords.any { q == it || q.endsWith(" $it") }) return nearestHome(context)
    val saved = load(context).firstOrNull { it.name.lowercase().let { n -> n.contains(q) || q.contains(n) } }
    return saved ?: geocode(context, query)
  }

  private fun error(message: String) = JSONObject().put("error", message)

  /** Returns null when the tool name is not one of ours. */
  fun handle(context: Context, name: String, args: JSONObject): JSONObject? =
      when (name) {
        "go_home" -> goHome(context)
        "walk_to" -> walkTo(context, args.optString("place"))
        "transit_to" -> transitTo(context, args.optString("place"))
        "save_place" -> savePlace(context, args.optString("name"), args.optString("address"))
        "nearby_stops" -> {
          val spot = here(context)
          if (spot == null) error("the phone has no location yet; wait a moment and try again")
          else Transit.nearbyStops(spot)
        }
        "list_places" -> {
          val arr = JSONArray()
          load(context).forEach { arr.put(JSONObject().put("name", it.name).put("address", it.address)) }
          JSONObject().put("places", arr)
        }
        else -> null
      }

  private fun goHome(context: Context): JSONObject {
    val home = nearestHome(context) ?: return error("no home is saved")
    val here = here(context)
    val result = JSONObject().put("home", home.name).put("address", home.address)
    if (here == null) {
      return result.put(
          "note",
          "The phone has no location yet. Ask the user how they want to go and say it may take a moment.",
      )
    }
    val metres = distance(here, home).toInt()
    // A walker covers about 75 metres a minute, and streets are longer than the straight line.
    val walkMinutes = (metres * 1.3 / 75).toInt().coerceAtLeast(1)
    result.put("metres_in_straight_line", metres).put("walking_minutes_estimate", walkMinutes)
    val advice =
        when {
          metres > 60000 -> "Far away: this is another city or island, so the user is probably not close enough to travel there now. Check with them."
          walkMinutes <= 25 -> "Walking is probably quickest."
          else -> "Public transport is probably quicker than walking."
        }
    return result.put("suggestion", advice)
  }

  private fun walkTo(context: Context, place: String): JSONObject {
    val wanted = place.ifBlank { "home" }
    val spot = resolve(context, wanted) ?: return error("could not find that place; ask for a more exact name")
    return WalkGuide.start(context, spot.name, spot.lat, spot.lon)
  }

  private fun transitTo(context: Context, place: String): JSONObject {
    val wanted = place.ifBlank { "home" }
    val spot = resolve(context, wanted) ?: return error("could not find that place; ask for a more exact name")
    val watch = TripGuard.start(context, spot.address) { Engine.tripAlert(it) }
    val uri =
        Uri.parse(
            "https://www.google.com/maps/dir/?api=1&destination=" +
                spot.lat +
                "," +
                spot.lon +
                "&travelmode=transit",
        )
    val intent =
        Intent(Intent.ACTION_VIEW, uri)
            .setPackage("com.google.android.apps.maps")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val opened = runCatching { context.startActivity(intent) }.isSuccess
    return JSONObject()
        .put("destination", spot.name)
        .put("address", spot.address)
        .put("maps_opened", opened)
        .put("arrival_alerts", if (watch.has("error")) watch.optString("error") else "on")
        .put("nearby_stops", here(context)?.let { Transit.nearbyStops(it) } ?: JSONObject())
        .put(
            "note",
            "Say this now, without waiting to be asked: the destination, and then the nearest " +
                "stops with their distance and lines from nearby_stops, one by one, slowly. " +
                "Then ask which one they want. This app cannot read the minutes until the " +
                "next departure: those are only on the Google Maps screen or on the display " +
                "at the stop, so say so plainly and offer to read the display with the " +
                "camera when they get there.",
        )
  }

  private fun savePlace(context: Context, name: String, address: String): JSONObject {
    if (name.isBlank() || address.isBlank()) return error("a name and an address are needed")
    val spot = geocode(context, address) ?: return error("could not find that address")
    val list = load(context)
    list.removeAll { it.name.equals(name, ignoreCase = true) && !it.home }
    list.add(Spot(name, spot.address, spot.lat, spot.lon, false))
    save(context, list)
    return JSONObject().put("result", "saved").put("name", name).put("address", spot.address)
  }
}
