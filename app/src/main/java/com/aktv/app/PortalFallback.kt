package com.aktv.app

/**
 * Same-channel lookup across Stalker portals: when a Live TV tune exhausts its own sources, the
 * viewer gets the same channel from another working portal instead of a dead end.
 *
 * Matching is deliberately strict — a cleaned exact match, or the same ignoring a trailing quality
 * tag (`HD`, `4K`, …). Language stays part of the identity: `Star Sports 1 Hindi` never matches
 * `Star Sports 1 Tamil`.
 */
internal object PortalFallback {
    private val QUALITY = setOf("hd", "fhd", "uhd", "4k", "8k", "sd", "hq", "hevc", "h265", "50fps", "60fps", "vip", "raw")
    private val LANGUAGES = setOf(
        "hindi", "hin", "tamil", "tam", "telugu", "tel", "kannada", "kan",
        "malayalam", "mal", "bengali", "ben", "bangla", "marathi", "mar",
        "gujarati", "guj", "punjabi", "pun", "odia", "oriya", "assamese",
        "urdu", "english", "eng", "bhojpuri"
    )
    private val PANEL_PREFIX_RX = Regex("""^\s*(?:\|+[A-Za-z0-9]{1,8}\|+\s*|[A-Za-z0-9]{1,8}\s*(?:\|+|:)\s*)+""")
    private val TOKEN_SPLIT_RX = Regex("[^a-z0-9]+")

    private fun normalizeRaw(name: String): String = name
        .replace("ᶠᴴᴰ", " FHD")
        .replace("ᵁᴴᴰ", " UHD")
        .replace("ᴴᴰ", " HD")
        .replace("⁴ᵏ", " 4K")
        .replace("⁴ᴷ", " 4K")
        .replace("ˢᴰ", " SD")
        .replace(PANEL_PREFIX_RX, "")

    /** Lowercased alphanumeric identity: punctuation, spaces and case never distinguish channels. */
    fun key(name: String): String = name.lowercase().filter { it.isLetterOrDigit() }

    private fun canonicalTokens(rawTokens: List<String>): List<String> {
        if (rawTokens.isEmpty()) return rawTokens
        val mapped = rawTokens.map { tok ->
            when (tok) {
                "nickelodeon" -> "nick"
                else -> tok
            }
        }
        // Collapse "sony sports ten 1" -> "sony ten 1" and "sony entertainment television" -> "set"
        val out = ArrayList<String>(mapped.size)
        var i = 0
        while (i < mapped.size) {
            if (i + 2 < mapped.size && mapped[i] == "sony" && mapped[i + 1] == "sports" && mapped[i + 2] == "ten") {
                out += "sony"
                out += "ten"
                i += 3
            } else if (i + 2 < mapped.size && mapped[i] == "sony" && mapped[i + 1] == "entertainment" && mapped[i + 2] == "television") {
                out += "set"
                i += 3
            } else {
                out += mapped[i]
                i++
            }
        }
        return out
    }

    /** [key] without quality noise or panel prefixes, so `Star Sports 1 HD Hindi` matches `Star Sports 1 Hindi HD`. */
    fun baseKey(name: String): String {
        val tokens = canonicalTokens(
            normalizeRaw(name).lowercase().split(TOKEN_SPLIT_RX).filter { it.isNotEmpty() }
        )
        if (tokens.isEmpty()) return ""
        val stripped = tokens.filterIndexed { idx, tok -> idx == 0 || tok !in QUALITY }
        val effective = if (stripped.isNotEmpty()) stripped else tokens
        return effective.joinToString("")
    }

    private fun hasExplicitLanguage(name: String): Boolean =
        normalizeRaw(name).lowercase().split(TOKEN_SPLIT_RX).any { it in LANGUAGES }

    /**
     * Index into [names] of the same channel as [name], or -1. Exact cleaned matches win; quality
     * variants are second choice; unqualified Indian channels (e.g. `Nick`) match default `_Hindi`
     * feeds when no language was specified.
     */
    fun matchIndex(name: String, names: List<String>): Int {
        val want = key(name)
        if (want.isEmpty()) return -1
        names.forEachIndexed { index, candidate -> if (key(candidate) == want) return index }
        val wantBase = baseKey(name)
        if (wantBase.isNotEmpty()) {
            names.forEachIndexed { index, candidate -> if (baseKey(candidate) == wantBase) return index }
            if (!hasExplicitLanguage(name)) {
                names.forEachIndexed { index, candidate ->
                    val candBase = baseKey(candidate)
                    if (candBase == "${wantBase}hindi" || candBase == "${wantBase}hin") return index
                }
            }
        }
        return -1
    }

    /** Ephemeral "X Vs Y" event streams the feed prepends: gone tomorrow, matching no subscription. */
    fun isEventStream(id: String): Boolean = id.startsWith("ls-")

    /**
     * Ordered twin hunt across portal name-lists: one hit per pool, pools keeps their order, so the
     * caller plays the viewer's own subscription before the shared ones. Each hit is a pool index
     * together with the channel index inside that pool.
     */
    fun twinIndices(name: String, pools: List<List<String>>): List<Pair<Int, Int>> =
        pools.mapIndexedNotNull { poolIndex, names ->
            matchIndex(name, names).takeIf { it >= 0 }?.let { poolIndex to it }
        }

    /**
     * A portal is settled for tune time when waiting longer cannot surface a channel we have not
     * seen: unconfigured, already holding channels, or finished loading (successfully or after its
     * retry). Anything else means a first playlist is still on its way and a tap should wait for it.
     */
    fun portalSettled(configured: Boolean, hasChannels: Boolean, inFlight: Boolean, loaded: Boolean, retried: Boolean): Boolean {
        if (!configured) return true
        if (hasChannels) return true
        if (inFlight) return false
        return loaded || retried
    }
}
