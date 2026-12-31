package com.aktv.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Shared persistent Watchlist store used by TV, Mobile, Cinema, and DetailActivity.
 */
object CinemaWatchlist {
    private const val PREF_NAME = "streamr_cinema_watchlist"
    private const val KEY_ITEMS = "items_json"
    private const val MAX_ITEMS = 120

    private val lock = Any()
    @Volatile private var cachedRawJson: String? = null
    @Volatile private var cachedItems: List<Movies.Title> = emptyList()
    @Volatile private var cachedKeys: Set<String> = emptySet()

    private fun keyOf(title: Movies.Title): String = "${title.type}:${title.tmdb}"

    fun load(context: Context): List<Movies.Title> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ITEMS, null).orEmpty()
        if (raw == cachedRawJson) return cachedItems
        synchronized(lock) {
            if (raw == cachedRawJson) return cachedItems
            val parsed = if (raw.isBlank()) {
                emptyList()
            } else {
                runCatching {
                    val arr = JSONArray(raw)
                    buildList {
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val tmdb = o.optInt("tmdb", 0)
                            val type = o.optString("type", "movie").ifBlank { "movie" }
                            val name = o.optString("name", "").trim()
                            if (tmdb <= 0 || name.isBlank()) continue
                            val genresArr = o.optJSONArray("genres")
                            val genres = buildList {
                                if (genresArr != null) {
                                    for (g in 0 until genresArr.length()) {
                                        val label = genresArr.optString(g).trim()
                                        if (label.isNotBlank()) add(label)
                                    }
                                }
                            }
                            add(
                                Movies.Title(
                                    imdb = o.optString("imdb", ""),
                                    tmdb = tmdb,
                                    type = type,
                                    name = name,
                                    poster = o.optString("poster", ""),
                                    background = o.optString("background", ""),
                                    logo = o.optString("logo", ""),
                                    year = o.optString("year", ""),
                                    rating = o.optString("rating", ""),
                                    genres = genres,
                                    description = o.optString("description", ""),
                                    runtime = o.optString("runtime", "")
                                )
                            )
                        }
                    }
                }.getOrDefault(emptyList())
            }
            cachedItems = parsed
            cachedKeys = parsed.mapTo(HashSet(parsed.size * 2 + 1)) { keyOf(it) }
            cachedRawJson = raw
            return parsed
        }
    }

    fun contains(context: Context, title: Movies.Title): Boolean {
        load(context)
        return keyOf(title) in cachedKeys
    }

    fun toggle(context: Context, title: Movies.Title): Boolean {
        val current = load(context).toMutableList()
        val idx = current.indexOfFirst { keyOf(it) == keyOf(title) }
        val added = if (idx >= 0) {
            current.removeAt(idx)
            false
        } else {
            current.add(0, title)
            if (current.size > MAX_ITEMS) {
                current.subList(MAX_ITEMS, current.size).clear()
            }
            true
        }
        save(context, current)
        return added
    }

    fun clear(context: Context) {
        synchronized(lock) {
            cachedItems = emptyList()
            cachedKeys = emptySet()
            cachedRawJson = ""
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun save(context: Context, items: List<Movies.Title>) {
        val arr = JSONArray()
        for (t in items) {
            arr.put(JSONObject().apply {
                put("imdb", t.imdb)
                put("tmdb", t.tmdb)
                put("type", t.type)
                put("name", t.name)
                put("poster", t.poster)
                put("background", t.background)
                put("logo", t.logo)
                put("year", t.year)
                put("rating", t.rating)
                put("genres", JSONArray(t.genres))
                put("description", t.description)
                put("runtime", t.runtime)
            })
        }
        val serialized = arr.toString()
        synchronized(lock) {
            cachedItems = items.toList()
            cachedKeys = items.mapTo(HashSet(items.size * 2 + 1)) { keyOf(it) }
            cachedRawJson = serialized
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_ITEMS, serialized).apply()
    }
}
