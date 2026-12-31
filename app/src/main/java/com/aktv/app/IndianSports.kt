package com.aktv.app

import java.util.Locale

/**
 * Finds, filters, and sorts every Indian sports channel across all live TV providers
 * (JioTV, maxTV, Fusion, StarShare, SonyLIV, TATA, TG TV, Allinone).
 *
 * Explicitly excludes English-language feeds (e.g. "Star Sports 1 English", "Sony Ten 1 Eng")
 * and foreign sports networks (Sky Sports, TNT, BT Sport, ESPN US/UK, Fox Sports, beIN, DAZN,
 * TSN, Sportsnet, Optus, SuperSport, NFL/NBA/MLB/NHL, etc.) so only Indian sports channels remain.
 */
internal object IndianSports {

    private val SPORTS_RX = Regex(
        """\b(?:sports?|sportz|cricket|cric|ipl|wpl|bcci|icc|kabaddi|pkl|isl|fancode|fan\s*code|ten\s*[1-5]|sony\s*(?:six|ten|sports)|star\s*sports|dd\s*sports|eurosport|ptc\s*sports|sports\s*18|sports18|jiocinema\s*sports|jio\s*sports|khel|willow|astro\s*cricket|neo\s*sports|dsport|d\s*sport|badminton|hockey\s*india|wrestling|wwe|ufc|football|tennis|motogp|formula\s*1|f1\s*live)\b""",
        RegexOption.IGNORE_CASE
    )

    // Exclude non-sports channels that happen to contain ambiguous words (e.g. news, movies, kids)
    private val NON_SPORTS_RX = Regex(
        """\b(?:movies?|cinema|music|news\s*18|aaj\s*tak|ndtv|abp\s*news|zeenews|zee\s*news|cartoon|pogo|nick|disney|hungama|cooking|fashion|devotional|bhakti|aastha|sanskar|discovery\s*kids|comedy|romedy|b4u|mtv|zing|9xm|big\s*boss)\b""",
        RegexOption.IGNORE_CASE
    )

    // Strict foreign / international English sports networks to drop
    private val FOREIGN_SPORTS_RX = Regex(
        """\b(?:sky\s*sports?|tnt\s*sports?|bt\s*sport|bein\s*sports?|be\s*in\s*sports?|fox\s*sports?|nbc\s*sports?|cbs\s*sports?|abc\s*sports?|espn\s*(?:\+|plus|u|2|3|4|5|news|classic|usa|uk|au|nz|deportes|brasil|sur|latam|caribbean|argentina|colombia|mexico)?\b|tsn\s*[1-5]?|sportsnet|dazn|optus\s*sport|supersport|super\s*sport|premier\s*sports?|arena\s*sport|setanta|eleven\s*sports?|ziggo\s*sport|canal\s*\+|movistar|viaplay|eurosport\s*(?:1|2|uk|fr|de|es|it|nl|pl|ro|ru|se|no|dk|fi|int|player|4k\s*uk)\b|gol\s*tv|tyc\s*sports?|sportv|band\s*sports?|sport\s*tv|nova\s*sports?|cosmote\s*sport|match\s*tv|khl|nfl|nba|mlb|nhl|mls|ncaa|nascar|golf\s*channel|tennis\s*channel|mutv|lfctv|chelsea\s*tv|real\s*madrid\s*tv|barca\s*tv|man\s*utd|racing\s*tv|at\s*the\s*races|boxnation|ptv\s*sports?|a\s*sports?|ten\s*sports?\s*(?:pk|pak|pakistan)|geo\s*super|geo\s*sports?|t\s*sports?|gazi\s*tv|gtv\s*bd|star\s*sports?\s*pk|astro\s*(?:arena|supersport|super\s*sport)|now\s*sports?|hub\s*sports?|mio\s*sports?|singtel|spotv|kbs\s*sports?|sbs\s*sports?|cctv\s*5|j\s*sports?|ssc\s*[1-5]|ad\s*sports?|dubai\s*sports?|alkass|on\s*time\s*sports?|kass|kuwait\s*sport|bahrain\s*sport|oman\s*sport|iraq\s*sport|sharjah\s*sport|saudi\s*sport)\b""",
        RegexOption.IGNORE_CASE
    )

    // Foreign country prefixes commonly found on IPTV panels (e.g. "UK| Star Sports", "PK: Ten Sports", "US - ESPN")
    private val FOREIGN_PREFIX_RX = Regex(
        """^(?:\|?\s*(?:UK|US|USA|CA|CAN|AU|AUS|NZ|PK|PAK|BD|BAN|SL|LK|NP|AF|AR|AE|UAE|SA|QA|TR|FR|DE|ES|PT|BR|IT|NL|PL|RU|UA|RO|GR|AL|ZA|MY|SG|ID|TH|VN|PH|CN|HK|TW|JP|KR|EU|INT|GLOBAL|WORLD)\s*[|:\-–—/])""",
        RegexOption.IGNORE_CASE
    )

    // Foreign country markers inside category names (avoid matching standalone "in" / "en")
    private val FOREIGN_CAT_RX = Regex(
        """(?:^|[|\[(\s:\-/])(?:UK|USA?|UNITED\s*STATES|UNITED\s*KINGDOM|BRITAIN|CANADA|AUSTRALIA|NZ|PAK(?:ISTAN)?|BANGLADESH|BD|SRI\s*LANKA|NEPAL|ARAB(?:IC)?|UAE|QATAR|SAUDI|FRANCE|FRENCH|GERMAN(?:Y)?|SPAIN|SPANISH|LATINO|LATAM|ITALY|ITALIAN|PORTUGAL|PORTUGUESE|BRAZIL|NETHERLANDS|DUTCH|POLAND|RUSSIA|TURKEY|TURKISH|AFRICA|DSTV|NORDIC|SWEDEN|NORWAY|DENMARK|FINLAND|GREECE|ROMANIA|ALBANIA|EX[- ]?YU|MALAYSIA|ASTRO|SINGAPORE|INDONESIA|PHILIPPINES|THAILAND|VIETNAM|CHINA|JAPAN|KOREA|CARIBBEAN|PPVs?\s*UK|EFL|SPFL)(?:$|[|\])\s:\-/])""",
        RegexOption.IGNORE_CASE
    )

    // Explicit English-feed markers on channel name or category (also catches glued "StarSports1ENG", "ENGHD", "Eng." without hitting "England"/"Bengal")
    private val ENGLISH_TAG_RX = Regex(
        """(?i)(?:english|(?:^|[|\[(\s:\-/,_0-9])eng(?=$|[|\])\s:\-/,_.]|(?:hd|fhd|sd|uhd|4k)(?=$|[^a-z])))"""
    )

    // Star Sports Select feeds are English-only in India unless explicitly tagged Hindi/regional
    private val STAR_SPORTS_SELECT_RX = Regex(
        """(?i)(?:^|[^a-z])star\s*sports?(?:\s*[12])?\s*select(?=$|[^a-z])"""
    )

    // Explicit Indian language markers (non-English); avoid ASCII \b around Devanagari "हिंदी" or digit-glued names like "StarSports1Hindi".
    private val HINDI_TAG_RX = Regex(
        """(?i)(?:(?:^|[^a-z])(?:hindi|hin)(?=$|[^a-z])|हिंदी)"""
    )

    private val REGIONAL_INDIAN_TAG_RX = Regex(
        """(?i)(?:^|[^a-z])(?:tamil|tamizh|tam|telugu|telgu|tel|kannada|kan|malayalam|malyalam|mal|bengali|bangla|ben|marathi|mar|gujarati|gujrati|guj|punjabi|pun|odia|oriya|assamese|assam|bhojpuri|rajasthani|haryanvi)(?=$|[^a-z])"""
    )

    // Confirmed Indian sports broadcasters / properties (never Willow — Willow is US/Canada English cricket)
    private val INDIAN_SPORTS_BRAND_RX = Regex(
        """(?i)(?:(?:^|[^a-z])star\s*sports?(?=$|[^a-z]|(?:select|khel|first|hindi|hin|tamil|telugu|kannada|malayalam|bengali|bangla|marathi|gujarati|punjabi|odia|hd|fhd|sd|uhd|4k))|\b(?:SPORTS\s*18|SPORTS18|SONY\s*(?:SPORTS|TEN|SIX)|TEN\s*[1-5]|DD\s*SPORTS|EUROSPORT\s*INDIA|JIOCINEMA|JIO\s*(?:TV|SPORTS|HOTSTAR)|HOTSTAR|FANCODE|FAN\s*CODE|PRO\s*KABADDI|PKL|IPL|WPL|BCCI|ISL|INDIAN\s*SUPER\s*LEAGUE|KHEL|STAR\s*SPORTS\s*FIRST|VIACOM\s*18|COLORS\s*KHEL|DISCOVERY\s*SPORT\s*INDIA|DSPORT\s*INDIA|SONYLIV|SONY\s*LIV|SPN)\b)"""
    )

    // Case-sensitive for short country codes ("IN"/"IND") so English preposition "in" ("Live in HD Sports") never matches!
    private val INDIA_CONTEXT_CODE_RX = Regex(
        """(?:^|[|\[(\s:\-/])(?:IN|IND)(?:$|[|\])\s:\-/])"""
    )

    private val INDIA_CONTEXT_RX = Regex(
        """(?:^|[|\[(\s:\-/])(?:INDIA|INDIAN|BHARAT|HINDI|HIN|TAMIL|TELUGU|KANNADA|MALAYALAM|BENGALI|MARATHI|GUJARATI|PUNJABI|ODIA|BHOJPURI|TATA\s*PLAY|TATA\s*SKY|JIOTV|JIO|AIRTEL|DISH\s*TV|D2H|DOORDARSHAN|SONYLIV|SONY\s*LIV|HOTSTAR|FANCODE)(?:$|[|\])\s:\-/])""",
        RegexOption.IGNORE_CASE
    )

    private val STRICT_FOREIGN_RX = Regex(
        """\b(?:SKY\s*SPORTS?|TNT\s*SPORTS?|BT\s*SPORT|BEIN\s*SPORTS?|FOX\s*SPORTS?|TSN|SPORTSNET|DAZN|OPTUS|SUPERSPORT|PTV\s*SPORTS?|A\s*SPORTS?|GEO\s*SUPER|T\s*SPORTS?|ASTRO\s*CRICKET|WILLOW(?:\s*(?:USA|CA|HD|CRICKET|TV|EXTRA|2))?|TEN\s*SPORTS?\s*(?:\d\s*)?(?:(?:UHD|FHD|HD|SD|4K)\s*)?(?:PK|PAK|PAKISTAN)|STAR\s*SPORTS?\s*(?:\d\s*)?(?:(?:UHD|FHD|HD|SD|4K)\s*)?(?:PK|PAK|PAKISTAN|UK|BD|SL)|ESPN\s*INDIA\s*ENGLISH)\b""",
        RegexOption.IGNORE_CASE
    )

    // Explicit India match/event marker for live Sports3 feeds (e.g. "India vs ...", "IPL", "ISL", "PKL")
    private val INDIA_EVENT_RX = Regex(
        """\b(?:INDIA|IND\b|IPL|WPL|RANJI|DULEEP|SYED\s*MUSHTAQ|VIJAY\s*HAZARE|PRO\s*KABADDI|PKL|ISL|INDIAN\s*SUPER\s*LEAGUE|SAFF|BCCI|WOMEN'S\s*PREMIER|MUMBAI\s*INDIANS|CHENNAI\s*SUPER|ROYAL\s*CHALLENGERS|KOLKATA\s*KNIGHT|SUNRISERS|RAJASTHAN\s*ROYALS|DELHI\s*CAPITALS|PUNJAB\s*KINGS|GUJARAT\s*TITANS|LUCKNOW\s*SUPER)\b""",
        RegexOption.IGNORE_CASE
    )

    private val CHANNEL_NUM_RX = Regex("""\b([1-9])\b""")
    private val TEN_NUM_RX = Regex("""\bten\s*[1-5]\b""")
    private val SPORTS_18_RX = Regex("""\bsports\s*18\b""", RegexOption.IGNORE_CASE)
    private val CH_NUM_NOISE_RX = Regex("""\b4k\b|\b1080p?\b|\b720p?\b|\b24\s*x?\s*7\b""", RegexOption.IGNORE_CASE)
    private val NON_ALNUM_RX = Regex("""[^a-z0-9]+""")

    /** True when the entry looks like a sports channel or live sports event. */
    fun isSportsChannel(name: String, category: String = ""): Boolean {
        val n = name.trim()
        if (n.isEmpty()) return false
        val c = category.trim()
        val matchesSports = SPORTS_RX.containsMatchIn(n) ||
            (c.isNotEmpty() && (SPORTS_RX.containsMatchIn(c) || SPORTS_RX.containsMatchIn("$n $c")))
        if (!matchesSports) return false
        // Reject entertainment/news/movie channels whose category/name merely contains something unrelated
        if (NON_SPORTS_RX.containsMatchIn(n) && !INDIAN_SPORTS_BRAND_RX.containsMatchIn(n)) return false
        return true
    }

    /** True when the entry is explicitly English-language OR belongs to a foreign sports network. */
    fun isEnglishOrForeignSports(name: String, category: String = ""): Boolean {
        val n = name.trim()
        val c = category.trim()
        val hasHindi = HINDI_TAG_RX.containsMatchIn(n)
        val hasRegional = REGIONAL_INDIAN_TAG_RX.containsMatchIn(n)
        val hasIndianLang = hasHindi || hasRegional

        // Explicitly English channel name (e.g. "Star Sports 1 English", "Sony Sports Ten 1 Eng", "Sports18 1 ENG")
        // Drop even if category says India — the user specifically asked: "no english".
        if (ENGLISH_TAG_RX.containsMatchIn(n) && !hasIndianLang) return true

        // Star Sports Select (1/2 HD) are English-only feeds in India unless explicitly tagged Hindi/regional
        if ((STAR_SPORTS_SELECT_RX.containsMatchIn(n) || STAR_SPORTS_SELECT_RX.containsMatchIn(c)) && !hasIndianLang) return true

        // Foreign country prefix on channel name (e.g. "UK| Star Sports", "PK: Ten Sports", "US - ESPN")
        if (FOREIGN_PREFIX_RX.containsMatchIn(n) && !hasIndianLang) return true

        // Foreign sports networks (Sky Sports, BT/TNT, ESPN, Fox Sports, beIN, TSN, PTV, Geo, Astro, etc.)
        if (FOREIGN_SPORTS_RX.containsMatchIn(n) && !hasIndianLang && !INDIAN_SPORTS_BRAND_RX.containsMatchIn(n)) {
            return true
        }
        // Special case: Sky/TNT/BT/beIN/Fox/TSN/DAZN/PTV/Astro Cricket/Willow/PK/UK variants even if tagged with India category
        if (STRICT_FOREIGN_RX.containsMatchIn(n)) {
            return true
        }
        // Foreign category (e.g. "UK SPORTS", "PAK SPORTS", "US SPORTS") unless the channel itself names an Indian language
        if (FOREIGN_CAT_RX.containsMatchIn(c) && !hasIndianLang && !INDIA_CONTEXT_RX.containsMatchIn(n) && !INDIA_CONTEXT_CODE_RX.containsMatchIn(n)) {
            return true
        }
        // If category explicitly says English and name has no Hindi/regional tag, drop it
        if (ENGLISH_TAG_RX.containsMatchIn(c) && !hasIndianLang) return true

        return false
    }

    /**
     * True when the channel is an **Indian** sports channel and NOT an English/foreign feed.
     */
    fun isIndianSportsChannel(name: String, category: String = "", subtitle: String = ""): Boolean {
        val n = name.trim()
        val c = category.trim()
        if (!isSportsChannel(n, c)) return false
        if (isEnglishOrForeignSports(n, c)) return false

        // Sony Ten / Star Sports / Sports18 / DD Sports / Eurosport India / Khel / FanCode / Kabaddi / ISL
        if (INDIAN_SPORTS_BRAND_RX.containsMatchIn(n)) return true

        // Explicit India / Indian-language context in channel name, category, or subtitle
        if (INDIA_CONTEXT_RX.containsMatchIn(n) || INDIA_CONTEXT_RX.containsMatchIn(c) ||
            INDIA_CONTEXT_CODE_RX.containsMatchIn(n) || INDIA_CONTEXT_CODE_RX.containsMatchIn(c)
        ) return true
        if (INDIA_EVENT_RX.containsMatchIn("$n $subtitle")) return true

        // "Sports" channel inside a "Live Sports · Cricket" feed with no foreign marker
        if (c.startsWith("Live Sports", ignoreCase = true) || c.startsWith("Sports ·", ignoreCase = true)) {
            val combined = "$n $subtitle"
            if (INDIA_EVENT_RX.containsMatchIn(combined) || INDIAN_SPORTS_BRAND_RX.containsMatchIn(combined) || HINDI_TAG_RX.containsMatchIn(combined)) {
                return true
            }
        }
        return false
    }

    /** Network/brand bucket for structured Indian Sports sorting. */
    enum class Group(val rank: Int, val label: String) {
        LIVE_EVENT(0, "Live Indian Sports"),
        HINDI_STAR(1, "Star Sports · Hindi"),
        HINDI_SONY(2, "Sony Sports · Hindi"),
        HINDI_SPORTS18(3, "Sports18 & Jio · Hindi"),
        STAR_SPORTS(4, "Star Sports"),
        SONY_SPORTS(5, "Sony Sports Ten"),
        SPORTS18_JIO(6, "Sports18 & Jio"),
        DD_KHEL_OTHER(7, "DD Sports · Khel · More"),
        REGIONAL(8, "Indian Regional Sports")
    }

    fun groupOf(name: String, category: String = ""): Group {
        val n = name.trim()
        val c = category.trim()
        val lower = n.lowercase(Locale.ROOT)
        if (c.startsWith("Live Sports", ignoreCase = true) || lower.startsWith("live ·")) {
            return Group.LIVE_EVENT
        }
        val isHindi = HINDI_TAG_RX.containsMatchIn(n) || HINDI_TAG_RX.containsMatchIn(c)
        val isRegional = REGIONAL_INDIAN_TAG_RX.containsMatchIn(n) || REGIONAL_INDIAN_TAG_RX.containsMatchIn(c)
        if (isRegional && !isHindi) return Group.REGIONAL
        return when {
            "star sports" in lower || "starsports" in lower ->
                if (isHindi) Group.HINDI_STAR else Group.STAR_SPORTS
            "sony" in lower && ("ten" in lower || "sport" in lower || "six" in lower) || TEN_NUM_RX.containsMatchIn(lower) ->
                if (isHindi) Group.HINDI_SONY else Group.SONY_SPORTS
            "sports18" in lower || "sports 18" in lower || "jio" in lower ->
                if (isHindi) Group.HINDI_SPORTS18 else Group.SPORTS18_JIO
            else -> Group.DD_KHEL_OTHER
        }
    }

    /** Quality priority: 4K UHD (0) > FHD (1) > HD (2) > SD (3). */
    fun qualityRank(qualityTag: String, name: String): Int {
        val q = qualityTag.ifBlank { ChannelBranding.qualityDesignation(name, "Sports") }.uppercase(Locale.ROOT)
        return when {
            "4K" in q || "UHD" in q -> 0
            "FHD" in q -> 1
            "HD" in q -> 2
            else -> 3
        }
    }

    /** Extracts the primary channel number (1..9) so Star Sports 1 comes before Star Sports 2, Ten 1 before Ten 3, etc. */
    fun channelNumber(name: String): Int {
        val stripped = name
            .replace(SPORTS_18_RX, "sports18")
            .replace(CH_NUM_NOISE_RX, "")
        return CHANNEL_NUM_RX.find(stripped)?.groupValues?.get(1)?.toIntOrNull() ?: 99
    }

    /** Normalizes a channel name for cross-provider deduplication inside a single provider list. */
    fun dedupeKey(name: String): String = name.lowercase(Locale.ROOT)
        .replace(NON_ALNUM_RX, "")

    /** Comparator that sorts Indian sports channels by group -> language (Hindi first) -> channel number -> quality -> name. */
    fun compareEntries(
        nameA: String, catA: String, qualityA: String,
        nameB: String, catB: String, qualityB: String
    ): Int {
        val gA = groupOf(nameA, catA).rank
        val gB = groupOf(nameB, catB).rank
        if (gA != gB) return gA.compareTo(gB)

        val hA = if (HINDI_TAG_RX.containsMatchIn("$nameA $catA")) 0 else 1
        val hB = if (HINDI_TAG_RX.containsMatchIn("$nameB $catB")) 0 else 1
        if (hA != hB) return hA.compareTo(hB)

        val numA = channelNumber(nameA)
        val numB = channelNumber(nameB)
        if (numA != numB) return numA.compareTo(numB)

        val qA = qualityRank(qualityA, nameA)
        val qB = qualityRank(qualityB, nameB)
        if (qA != qB) return qA.compareTo(qB)

        return nameA.lowercase(Locale.ROOT).compareTo(nameB.lowercase(Locale.ROOT))
    }

    /** Returns every matching Indian sports channel (zero English/foreign feeds), sorted cleanly. */
    fun <T> filterAndSort(
        items: List<T>,
        nameOf: (T) -> String,
        categoryOf: (T) -> String,
        qualityOf: (T) -> String = { "" },
        subtitleOf: (T) -> String = { "" },
        dedupeBy: ((T) -> String)? = null
    ): List<T> {
        val matched = items.filter { item ->
            isIndianSportsChannel(nameOf(item), categoryOf(item), subtitleOf(item))
        }
        val sorted = matched.sortedWith { a, b ->
            compareEntries(
                nameOf(a), categoryOf(a), qualityOf(a),
                nameOf(b), categoryOf(b), qualityOf(b)
            )
        }
        if (dedupeBy == null) return sorted
        val seen = HashSet<String>(sorted.size)
        return sorted.filter { seen.add(dedupeBy(it)) }
    }
}
