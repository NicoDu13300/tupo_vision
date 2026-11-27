package com.keonyrus.tupovision

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * A small notebook kept only on the phone. Gemini calls it through two tools: one to save a
 * note (a price, a place, anything the user wants remembered) and one to look notes up.
 */
object Notes {
  private const val PREFS = "notes"
  private const val KEY = "items"
  private const val MAX_NOTES = 500
  private const val MAX_RESULTS = 10

  private fun text(description: String) =
      JSONObject().put("type", "STRING").put("description", description)

  /** The tool list sent to the model when the conversation starts. */
  val declarations: JSONArray
    get() =
        JSONArray()
            .put(
                JSONObject()
                    .put("name", "save_note")
                    .put(
                        "description",
                        "Saves a note for the user, for example the price of a product in a " +
                            "shop. Call it only after the user has confirmed what to save.",
                    )
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("topic", text("What the note is about, e.g. the product"))
                                    .put("details", text("Brand, size, unit or anything else"))
                                    .put("store", text("Shop or place, if any"))
                                    .put(
                                        "price",
                                        JSONObject()
                                            .put("type", "NUMBER")
                                            .put("description", "Price in euros, if any"),
                                    ),
                            )
                            .put("required", JSONArray().put("topic")),
                    ),
            )
            .put(
                JSONObject()
                    .put("name", "search_notes")
                    .put(
                        "description",
                        "Looks up the user's saved notes by words. Use it to answer what the " +
                            "user noted or to compare prices. An empty query gives the newest.",
                    )
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("query", text("Words to look for")))
                            .put("required", JSONArray()),
                    ),
            )

  fun handle(context: Context, name: String, args: JSONObject): JSONObject =
      when (name) {
        "save_note" -> save(context, args)
        "search_notes" -> search(context, args.optString("query"))
        else -> JSONObject().put("error", "unknown tool $name")
      }

  private fun load(context: Context): JSONArray {
    val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
    return runCatching { JSONArray(raw ?: "[]") }.getOrDefault(JSONArray())
  }

  @Synchronized
  private fun save(context: Context, args: JSONObject): JSONObject {
    val topic = args.optString("topic").trim()
    if (topic.isEmpty()) return JSONObject().put("error", "the note needs a topic")
    val note =
        JSONObject()
            .put("topic", topic)
            .put("details", args.optString("details").trim())
            .put("store", args.optString("store").trim())
            .put("time", System.currentTimeMillis())
    if (args.has("price") && !args.isNull("price")) note.put("price", args.optDouble("price"))
    val all = load(context)
    all.put(note)
    val kept = JSONArray()
    val from = maxOf(0, all.length() - MAX_NOTES)
    for (i in from until all.length()) kept.put(all.get(i))
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit()
        .putString(KEY, kept.toString())
        .apply()
    return JSONObject().put("result", "saved")
  }

  @Synchronized
  private fun search(context: Context, query: String): JSONObject {
    val words = query.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.length > 1 }
    val all = load(context)
    val format = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    val found = JSONArray()
    var i = all.length() - 1
    while (i >= 0 && found.length() < MAX_RESULTS) {
      val note = all.getJSONObject(i)
      val haystack =
          (note.optString("topic") + " " + note.optString("details") + " " + note.optString("store"))
              .lowercase(Locale.ROOT)
      if (words.isEmpty() || words.any { haystack.contains(it) }) {
        val item =
            JSONObject()
                .put("topic", note.optString("topic"))
                .put("details", note.optString("details"))
                .put("store", note.optString("store"))
                .put("date", format.format(Date(note.optLong("time"))))
        if (note.has("price")) item.put("price", note.optDouble("price"))
        found.put(item)
      }
      i -= 1
    }
    return JSONObject().put("notes", found)
  }
}
