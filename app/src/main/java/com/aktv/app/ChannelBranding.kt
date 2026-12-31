package com.aktv.app

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Canonical channel naming, quality designation, category cleanup, and verified official logo
 * resolution across StarShare (Xtream), maxTV, Fusion / Fusion Max (Stalker), JioTV, and M3U.
 *
 * Strips promotional `"4K"` / panel-spam prefixes on standard SD/HD broadcasts so channels only
 * carry `"4K UHD"` when they are genuine 4K/UHD feeds, replaces placeholder `"4k.png"` panel
 * icons with real network logos, and provides crisp fallbacks.
 */
internal object ChannelBranding {
    private val TRUE_4K_RX = Regex(
        """(?i)\b(?:2160p?|4k\s*uhd|uhd\s*4k|ultra\s*hd|travelxp\s*4k|astro\s*(?:super\s*sport\s*)?uhd|bt\s*sport\s*ultimate|sky\s*sports\s*main\s*event\s*uhd|star\s*sports\s*4k|jiocinema\s*4k|eurosport\s*4k|love\s*nature\s*4k|nasa\s*(?:tv\s*)?uhd|fashion\s*(?:tv|4k)|museum\s*4k|festival\s*4k)\b"""
    )
    private val LEADING_NOISE_RX = Regex("""^\s*(?:\|+[A-Za-z0-9]{1,8}\|+\s*|[A-Za-z0-9]{1,8}\s*(?:\|+|:)\s*|[A-Za-z0-9]{2,5}\s+[\-/·]\s+)+""")
    private val LEADING_QUALITY_SPAM_RX = Regex("""^(?:\[?(?:4K|UHD|FHD|HD|HEVC|RAW|VIP|BACKUP|H265)\]?[\s:|/\-·]+)+""", RegexOption.IGNORE_CASE)
    private val TRAILING_PARENS_QUALITY_RX = Regex("""\s*[\[(](?:4K|UHD|FHD|HEVC|RAW|VIP|MULTI|DUAL)[\])]\.?\s*""", RegexOption.IGNORE_CASE)
    private val TRAILING_FAKE_4K_RX = Regex("""(?i)[\s\-·|]+4k\b(?:\s*(?:uhd|vip|hdr|raw))*\s*$""")
    private val PANEL_NOISE_CATEGORY_RX = Regex("""(?i)\b(?:IN|IND|INDIA|ASIA|UK|US|USA|VIP|RAW|HEVC|4K(?:\s*UHD|\s*HDR)?|UHD|FHD|BACKUP|STARSHARE|FUSION(?:\s*MAX)?|MAXTV)\b""")
    private val PLACEHOLDER_LOGO_RX = Regex("""(?i)/(?:4k|uhd|starshare|maxtv|fusion|fusion4k|default|no[-_]?logo|placeholder|blank|live)\.(?:png|jpg|jpeg|webp)$""")
    private val MULTI_SPACE_RX = Regex("""\s+""")
    private val INLINE_4K_RX = Regex("""\s+4K\s+""", RegexOption.IGNORE_CASE)
    private val FHD_RX = Regex("""\b(?:FHD|1080P?|FULL\s*HD)\b""", RegexOption.IGNORE_CASE)
    private val HD_RX = Regex("""\bHD\b|HD\+""", RegexOption.IGNORE_CASE)
    private val CATEGORY_SEP_RX = Regex("""[|/:]+""")
    private val TRAILING_LANG_QUAL_RX = Regex("(?:hindi|english|tamil|telugu|bengali|marathi|kannada|malayalam|hd|sd|fhd)$")

    private val cleanCategoryCache = ConcurrentHashMap<String, String>(512)
    private val verifiedLogoCache = ConcurrentHashMap<String, String>(1024)

    private const val JIO_ICON = "https://jiotv.catchup.cdn.jio.com/dare_images/images/"

    /** Official, verified JioTV/broadcast PNG logos indexed by normalized channel name. */
    private val VERIFIED_LOGOS: Map<String, String> = mapOf(
        // Hindi GEC
        "starplus" to "${JIO_ICON}StarPlusHD1.png",
        "starplushd" to "${JIO_ICON}StarPlusHD1.png",
        "starbharat" to "${JIO_ICON}StarBharatHD1.png",
        "starbharathd" to "${JIO_ICON}StarBharatHD1.png",
        "starutsav" to "${JIO_ICON}StarUtsav1.png",
        "starpravah" to "${JIO_ICON}StarPravahHD1.png",
        "starjalsha" to "${JIO_ICON}StarJalshaHD1.png",
        "set" to "${JIO_ICON}Sony_HD.png",
        "sethd" to "${JIO_ICON}Sony_HD.png",
        "sonyentertainmenttelevision" to "${JIO_ICON}Sony_HD.png",
        "sonysab" to "${JIO_ICON}SonySAB.png",
        "sonysabhd" to "${JIO_ICON}SonySAB.png",
        "sab" to "${JIO_ICON}Sony_SAB.png",
        "sonypal" to "${JIO_ICON}SonyPAL.png",
        "colors" to "${JIO_ICON}ColorsHD1.png",
        "colorshd" to "${JIO_ICON}ColorsHD1.png",
        "colorstv" to "${JIO_ICON}ColorsHD1.png",
        "colorsrishtey" to "${JIO_ICON}ColorsRishtey1.png",
        "colorstamil" to "${JIO_ICON}ColorsTamilHD1.png",
        "colorsgujarati" to "${JIO_ICON}ColorsGujarati.png",
        "zeetv" to "${JIO_ICON}ZeeTVHD.png",
        "zeetvhd" to "${JIO_ICON}ZeeTVHD.png",
        "zeeanmol" to "${JIO_ICON}ZeeAnmol.png",
        "zeeyuva" to "${JIO_ICON}ZeeYuva.png",
        "zeemarathi" to "${JIO_ICON}ZeeMarathi.png",
        "andtv" to "${JIO_ICON}AndTVHD.png",
        "andtvhd" to "${JIO_ICON}AndTVHD.png",
        // Movies
        "stargold" to "${JIO_ICON}StarGoldHD11.png",
        "stargoldhd" to "${JIO_ICON}StarGoldHD11.png",
        "stargold2" to "${JIO_ICON}StarGold2HD1.png",
        "stargold2hd" to "${JIO_ICON}StarGold2HD1.png",
        "stargoldselect" to "${JIO_ICON}StarGoldSelectHD1.png",
        "stargoldromance" to "${JIO_ICON}StarGoldRomance1.png",
        "stargoldthrills" to "${JIO_ICON}StarGoldThrills1.png",
        "starutsavmovies" to "${JIO_ICON}StarUtsavMovies1.png",
        "starmovies" to "${JIO_ICON}StarMoviesHD1.png",
        "starmovieshd" to "${JIO_ICON}StarMoviesHD1.png",
        "starmoviesselect" to "${JIO_ICON}StarMoviesSelectHD1.png",
        "sonymax" to "${JIO_ICON}SonyMAX.png",
        "sonymaxhd" to "${JIO_ICON}SonyMAX.png",
        "sonymaxsd" to "${JIO_ICON}Sony_Max_SD.png",
        "sonymax2" to "${JIO_ICON}SonyMAX2.png",
        "sonywah" to "${JIO_ICON}SonyWAH.png",
        "sonypix" to "${JIO_ICON}SonyPIX.png",
        "sonypixhd" to "${JIO_ICON}SonyPIX.png",
        "zeecinema" to "${JIO_ICON}ZeeCinemaHD.png",
        "zeecinemahd" to "${JIO_ICON}ZeeCinemaHD.png",
        "zeebollywood" to "${JIO_ICON}ZeeBollywood.png",
        "zeeaction" to "${JIO_ICON}ZeeAction.png",
        "zeeanmolcinema" to "${JIO_ICON}ZeeAnmolCinema.png",
        "zeetalkies" to "${JIO_ICON}ZeeTalkies.png",
        "andpictures" to "${JIO_ICON}AndPicturesHD.png",
        "andpictureshd" to "${JIO_ICON}AndPicturesHD.png",
        "andflix" to "${JIO_ICON}AndFlixHD.png",
        "andflixhd" to "${JIO_ICON}AndFlixHD.png",
        "colorscineplex" to "${JIO_ICON}ColorsCineplex1.png",
        "colorscineplexsuperhit" to "${JIO_ICON}ColorsCineplexSuperhit.png",
        "colorscineplexbollywood" to "${JIO_ICON}ColorsCineplexBollywood1.png",
        "moviesnow" to "${JIO_ICON}Movies_Now_HD.png",
        "moviesnowhd" to "${JIO_ICON}Movies_Now_HD.png",
        "mnx" to "${JIO_ICON}Movies_Now2_HD.png",
        "mnxhd" to "${JIO_ICON}Movies_Now2_HD.png",
        "romedynow" to "${JIO_ICON}Romedy_Now_HD.png",
        // Sports
        "starsports2" to "${JIO_ICON}StarSports2Hin.png",
        "starsports2hindi" to "${JIO_ICON}StarSportsHD2Hin.png",
        "starsports2hindihd" to "${JIO_ICON}StarSportsHD2Hin.png",
        "starsports2tamil" to "${JIO_ICON}StarSports2Tamil.png",
        "starsports2telugu" to "${JIO_ICON}StarSports2Telugu.png",
        "starsportskhel" to "${JIO_ICON}StarSportsKhel.png",
        "sonyten1" to "${JIO_ICON}Ten_HD.png",
        "sonyten1hd" to "${JIO_ICON}Ten_HD.png",
        "sonysportsten1" to "${JIO_ICON}Ten_HD.png",
        "sonysportsten1hd" to "${JIO_ICON}Ten_HD.png",
        "sonyten3" to "${JIO_ICON}Ten_3.png",
        "sonyten3hd" to "${JIO_ICON}Ten_3.png",
        "sonyten3hindi" to "${JIO_ICON}Ten_3.png",
        "sonyten3hindihd" to "${JIO_ICON}Ten_3.png",
        "sonysportsten3" to "${JIO_ICON}Ten_3.png",
        "sonysportsten3hd" to "${JIO_ICON}Ten_3.png",
        "sonysportsten3hindi" to "${JIO_ICON}Ten_3.png",
        "sonysportsten3hindihd" to "${JIO_ICON}Ten_3.png",
        "sonyten5" to "${JIO_ICON}Six_HD.png",
        "sonyten5hd" to "${JIO_ICON}Six_HD.png",
        "sonysportsten5" to "${JIO_ICON}Six_HD.png",
        "sonysportsten5hd" to "${JIO_ICON}Six_HD.png",
        "ddsports" to "${JIO_ICON}DD_Sports.png",
        // Kids
        "cn" to "${JIO_ICON}CNHindi1.png",
        "cnhd" to "${JIO_ICON}CNHDEnglish1.png",
        "cnhdplus" to "${JIO_ICON}CNHDHindi1.png",
        "cartoonnetwork" to "${JIO_ICON}CNHindi1.png",
        "cartoonnetworkhindi" to "${JIO_ICON}CNHindi1.png",
        "cartoonnetworkhdplus" to "${JIO_ICON}CNHDHindi1.png",
        "pogo" to "${JIO_ICON}Pogo_Hindi.png",
        "pogohindi" to "${JIO_ICON}Pogo_Hindi.png",
        "nick" to "${JIO_ICON}Nick_Hindi.png",
        "nickelodeon" to "${JIO_ICON}Nick_Hindi.png",
        "nickhindi" to "${JIO_ICON}Nick_Hindi.png",
        "nickjr" to "${JIO_ICON}Nickelodeon_Jr.png",
        "nickelodeonjr" to "${JIO_ICON}Nickelodeon_Jr.png",
        "sonic" to "${JIO_ICON}sonic_Hindi.png",
        "sonichindi" to "${JIO_ICON}sonic_Hindi.png",
        "sonyyay" to "${JIO_ICON}SonyYAYHin.png",
        "disney" to "${JIO_ICON}Disney_Channel_HD.png",
        "disneychannel" to "${JIO_ICON}Disney_Channel_HD.png",
        "disneyjunior" to "${JIO_ICON}Disney_Junior.png",
        "disneyinternational" to "${JIO_ICON}Disney_International_HD.png",
        "hungama" to "${JIO_ICON}Hungama.png",
        "superhungama" to "${JIO_ICON}Super_Hungama.png",
        "discoverykids" to "${JIO_ICON}DiscoveryKidsHin1.png",
        // Infotainment
        "discovery" to "${JIO_ICON}DiscoveryHDEng12.png",
        "discoverychannel" to "${JIO_ICON}DiscoveryHDEng12.png",
        "discoveryhindi" to "${JIO_ICON}DiscoveryHin1.png",
        "discoveryscience" to "${JIO_ICON}DiscoveryScienceEng.png",
        "discoveryturbo" to "${JIO_ICON}DiscoveryTurbo1.png",
        "animalplanet" to "${JIO_ICON}AnimalPlanetHDHin1.png",
        "nationalgeographic" to "${JIO_ICON}NationalGeographicHD1.png",
        "natgeo" to "${JIO_ICON}NationalGeographicHD1.png",
        "natgeowild" to "${JIO_ICON}NatGeoWildHD1.png",
        "historytv18" to "${JIO_ICON}History_HD.png",
        "history18" to "${JIO_ICON}History_HD.png",
        "sonybbcearth" to "${JIO_ICON}SonyBBCEarthHin.png",
        "tlc" to "${JIO_ICON}TLCHDEnglish.png",
        // News & Music
        "aajtak" to "${JIO_ICON}Aaj_Tak.png",
        "abpnews" to "${JIO_ICON}ABP_News_India.png",
        "abpananda" to "${JIO_ICON}ABP_Ananda_2.png",
        "abpmajha" to "${JIO_ICON}ABP_Majha.png",
        "ndtvindia" to "${JIO_ICON}NDTVIndia1.png",
        "ndtv24x7" to "${JIO_ICON}NDTV_24x7_1.png",
        "ndtv" to "${JIO_ICON}NDTV_24x7_1.png",
        "zeenews" to "${JIO_ICON}ZeeNews1.png",
        "cnbctv18prime" to "${JIO_ICON}CNBCTV18Prime1.png",
        "cnbctv18" to "${JIO_ICON}CNBCTV18Prime1.png",
        "bbcworldnews" to "${JIO_ICON}BBC_World_News.png",
        "sansadtv" to "${JIO_ICON}Loksabha_TV.png",
        "mtv" to "${JIO_ICON}MTV.png",
        "zing" to "${JIO_ICON}ZeeZing.png",
        "9xm" to "${JIO_ICON}9XM1.png"
    )

    fun isTrue4kChannel(rawName: String, rawCategory: String = ""): Boolean {
        if (TRUE_4K_RX.containsMatchIn(rawName)) return true
        if (rawCategory.isEmpty()) return false
        return TRUE_4K_RX.containsMatchIn("$rawName $rawCategory")
    }

    /**
     * Produces a clean broadcast channel name, stripping bogus `"4K"` spam prefixes/suffixes from
     * non-4K SD/HD feeds while retaining `"4K UHD"` for verified 4K/UHD feeds.
     */
    fun cleanChannelName(rawName: String, rawCategory: String = ""): String {
        val trimmed = normalizeSuperscripts(rawName).trim()
        if (trimmed.isEmpty()) return ""
        if (isTrue4kChannel(trimmed, rawCategory)) {
            return trimmed
                .replace(LEADING_NOISE_RX, "")
                .replace(MULTI_SPACE_RX, " ")
                .trim()
                .ifBlank { trimmed }
        }
        var cleaned = trimmed
            .replace(LEADING_NOISE_RX, "")
            .replace(LEADING_QUALITY_SPAM_RX, "")
            .replace(TRAILING_PARENS_QUALITY_RX, " ")
            .replace(TRAILING_FAKE_4K_RX, "")
            .replace(INLINE_4K_RX, " ")
            .replace('_', ' ')
            .replace(MULTI_SPACE_RX, " ")
            .trim()
            .trimEnd('.', '|', '-', ':')
            .trim()
        if (cleaned.length < 2) cleaned = trimmed
        return cleaned
    }

    private fun normalizeSuperscripts(input: String): String {
        var hasNonAscii = false
        for (i in 0 until input.length) {
            if (input[i].code > 0x7F) {
                hasNonAscii = true
                break
            }
        }
        if (!hasNonAscii) return input
        return input
            .replace("ᶠᴴᴰ", " FHD")
            .replace("ᵁᴴᴰ", " UHD")
            .replace("ᴴᴰ", " HD")
            .replace("⁴ᵏ", " 4K")
            .replace("⁴ᴷ", " 4K")
            .replace("ˢᴰ", " SD")
    }

    /** Accurate quality badge derived from verified broadcast capabilities rather than provider `"4K"` spam. */
    fun qualityDesignation(rawName: String, rawCategory: String = ""): String {
        if (isTrue4kChannel(rawName, rawCategory)) return "4K UHD"
        if (FHD_RX.containsMatchIn(rawName) || (rawCategory.isNotEmpty() && FHD_RX.containsMatchIn(rawCategory))) return "FHD"
        if (HD_RX.containsMatchIn(rawName) || (rawCategory.isNotEmpty() && HD_RX.containsMatchIn(rawCategory))) return "HD"
        return "SD"
    }

    fun cleanCategory(rawCategory: String, fallbackName: String = ""): String {
        if (rawCategory.isNotEmpty()) {
            cleanCategoryCache[rawCategory]?.let { return it }
        }
        val cleaned = rawCategory
            .replace(PANEL_NOISE_CATEGORY_RX, " ")
            .replace(CATEGORY_SEP_RX, " ")
            .replace(MULTI_SPACE_RX, " ")
            .trim()
        if (cleaned.length >= 2) {
            if (rawCategory.isNotEmpty() && cleanCategoryCache.size < 2048) {
                cleanCategoryCache[rawCategory] = cleaned
            }
            return cleaned
        }
        val low = fallbackName.lowercase(Locale.ROOT)
        return when {
            "sport" in low || "cricket" in low || "ten " in low -> "Sports"
            "news" in low || "aaj tak" in low || "ndtv" in low || "abp" in low -> "News"
            "cartoon" in low || "pogo" in low || "nick" in low || "disney" in low || "hungama" in low -> "Kids"
            "cinema" in low || "movie" in low || "max" in low || "pix" in low || "gold" in low -> "Movies"
            "discovery" in low || "nat geo" in low || "animal" in low || "history" in low -> "Infotainment"
            else -> "Live TV"
        }
    }

    /** Fast validation of explicit HTTP(S) channel icons without invoking EPG/verified-logo dictionary lookups. */
    fun sanitizeExplicitLogo(explicitLogo: String): String {
        val trimmed = explicitLogo.trim()
        if (trimmed.isEmpty()) return ""
        return if ((trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) &&
            !PLACEHOLDER_LOGO_RX.containsMatchIn(trimmed)
        ) trimmed else ""
    }

    /** Resolves an official channel icon, ignoring generic `"4k.png"` panel spam URLs. */
    fun resolveLogo(explicitLogo: String, channelId: String, channelName: String): String {
        val cleanExplicit = sanitizeExplicitLogo(explicitLogo)
        if (cleanExplicit.isNotEmpty()) return cleanExplicit
        return lookupVerifiedLogo(channelName)
            .ifBlank { ExternalEpg.logoFor(channelId, channelName) }
    }

    fun lookupVerifiedLogo(channelName: String): String {
        if (channelName.isEmpty()) return ""
        verifiedLogoCache[channelName]?.let { return it }
        val norm = ExternalEpg.normalize(channelName)
        if (norm.isBlank()) return ""
        val found = VERIFIED_LOGOS[norm]
            ?: (if (channelName.contains('+')) VERIFIED_LOGOS["${norm}plus"] else null)
            ?: norm.replace(TRAILING_LANG_QUAL_RX, "").takeIf { it.isNotBlank() }?.let { VERIFIED_LOGOS[it] }
            ?: ""
        if (verifiedLogoCache.size < 4096) {
            verifiedLogoCache[channelName] = found
        }
        return found
    }
}
