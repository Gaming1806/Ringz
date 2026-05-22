package com.RingZ

import com.lagradost.api.Log
import com.lagradost.cloudstream3.APIHolder.capitalize
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.getQualityFromString
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

class RingZ : MainAPI() {
    override var mainUrl = base64Decode("aHR0cHM6Ly9kYXRhYXBpLnlvbW92aWVzYXBrLmNvbS8=")
    override var name = "RingZ"
    override val hasMainPage = true
    override var lang = "hi"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.Anime, TvType.Cartoon)

    companion object {
        val headers = mapOf(
            "cf-access-client-id" to base64Decode("ZTNhMTVhZDk5OWRhYjdmMzU5MmYzZDg1NWUwZWM2ZWQuYWNjZXNz"),
            "cf-access-client-secret" to base64Decode("OGEyMjUzNmUyZGFjODYzNjlhMmNhYTkxMWQ1NWE4OWExMDk5MzljYzY5ZTY2NDZlNTFiZjVkODUyN2ExZGNhNQ0K"),
            "user-agent" to "Dart/3.8 (dart:io)"
        )
    }

    data class MainCategory(
        val url: String,
        val title: String,
        val adult: Boolean? = false
    )

    private fun defaultMainPage() = mainPageOf(
        *listOfNotNull(
            "$mainUrl/Nwm.json" to "Movies",
            "$mainUrl/Nws.json" to "Web Series",
            "$mainUrl/lstanime.json" to "Anime",
            if (settingsForProvider.enableAdult) "$mainUrl/desihub.json" to "Adult (18+)" else null
        ).toTypedArray()
    )

    private suspend fun fetchMainPageFromGithub(): List<Pair<String, String>> {
        val jsonUrl = "https://raw.githubusercontent.com/phisher98/TVVVV/main/RingzCategories.json"
        val resp = app.get(jsonUrl)
        val body = resp.text

        val categories = try {
            AppUtils.parseJson<List<MainCategory>>(body)
        } catch (_: Throwable) {
            Log.e(name, "Failed to parse RingzCategories")
            null
        }

        return (categories ?: emptyList())
            .filter { settingsForProvider.enableAdult || it.adult != true }
            .map { cat -> "$mainUrl/${cat.url}" to cat.title }
    }

    override val mainPage = runBlocking {
        try {
            val pages = fetchMainPageFromGithub()
            if (pages.isNotEmpty()) mainPageOf(*pages.toTypedArray())
            else defaultMainPage()
        } catch (_: Throwable) {
            defaultMainPage()
        }
    }

    // ─────────────────────────────────────────────
    //  Batch helpers (web series / anime only)
    // ─────────────────────────────────────────────

    /**
     * Converts a URL (or server key) to a human-readable quality label.
     * Used both for grouping servers and for naming batch entries.
     */
    private fun inferQualityLabel(url: String, key: String = ""): String {
        val s = (url + " " + key).lowercase()
        return when {
            s.contains("2160") || s.contains("4k")  -> "4K"
            s.contains("1080")                       -> "1080p"
            s.contains("720")                        -> "720p"
            s.contains("480")                        -> "480p"
            s.contains("360")                        -> "360p"
            else                                     -> "SD"
        }
    }

    /**
     * How many episodes fit in one "batch" download entry, based on typical
     * per-episode file sizes and a ~12 GB target batch size.
     *
     *   4K    ≈ 4 GB / ep  →  3 eps  ≈ 12 GB
     *   1080p ≈ 1.5 GB/ ep →  8 eps  ≈ 12 GB
     *   720p  ≈ 700 MB/ ep → 15 eps  ≈ 10 GB
     *   480p  ≈ 300 MB/ ep → 25 eps  ≈  7.5 GB
     *   360p  ≈ 150 MB/ ep → 40 eps  ≈  6 GB
     *   SD    (unknown)    → 12 eps  (conservative)
     */
    private fun batchSizeForQuality(qualityLabel: String): Int = when (qualityLabel) {
        "4K"    -> 3
        "1080p" -> 8
        "720p"  -> 15
        "480p"  -> 25
        "360p"  -> 40
        else    -> 12
    }

    /**
     * Parses a series JSON object and returns batched Episode entries.
     *
     * Behaviour:
     *  - Groups eServer* / eTape keys by quality (inferred from the first URL
     *    in each server block).
     *  - Within each quality group, episodes are chunked according to
     *    [batchSizeForQuality]. If every chunk would contain all episodes
     *    (i.e. only one chunk), the entry is named "All Episodes (1-N)".
     *    Otherwise it is named "Ep X-Y (Part P of T)".
     *  - When multiple qualities are detected, the quality label is prepended:
     *    "[1080p] Ep 1-8 (Part 1 of 3)".
     *  - Movies are NOT routed through this function; they remain unchanged.
     */
    private fun parseEpisodesWithBatching(seriesObj: JSONObject): List<Episode> {

        // ── Step 1: gather server → { epNum → url } ──────────────────────────
        val serverData = linkedMapOf<String, MutableMap<String, String>>()
        val keysIter = seriesObj.keys()
        while (keysIter.hasNext()) {
            val key = keysIter.next()
            if (!key.startsWith("eServer") && key != "eTape") continue
            val block = seriesObj.optJSONObject(key) ?: continue
            val epMap = mutableMapOf<String, String>()
            val epIter = block.keys()
            while (epIter.hasNext()) {
                val epNum = epIter.next()
                epMap[epNum] = block.getString(epNum)
            }
            if (epMap.isNotEmpty()) serverData[key] = epMap
        }
        if (serverData.isEmpty()) return emptyList()

        // ── Step 2: group servers by quality ──────────────────────────────────
        // qualityGroups: qualityLabel → serverKey → { epNum → url }
        val qualityGroups = linkedMapOf<String, MutableMap<String, MutableMap<String, String>>>()
        for ((serverKey, epMap) in serverData) {
            val sampleUrl = epMap.values.firstOrNull() ?: ""
            val label     = inferQualityLabel(sampleUrl, serverKey)
            qualityGroups
                .getOrPut(label) { linkedMapOf() }[serverKey] = epMap
        }

        // total unique episode numbers across all servers
        val totalEpisodes = serverData.values
            .flatMap { it.keys }
            .mapNotNull { it.toIntOrNull() }
            .maxOrNull() ?: 0

        val multipleQualities = qualityGroups.size > 1

        // ── Step 3: build batched Episode list ────────────────────────────────
        val result = mutableListOf<Episode>()

        for ((qualityLabel, serversInGroup) in qualityGroups) {

            // Merge all servers in this quality group → epNum → list of link objects
            val epToLinks = mutableMapOf<String, MutableList<JSONObject>>()
            for ((serverKey, epMap) in serversInGroup) {
                for ((epNum, url) in epMap) {
                    epToLinks
                        .getOrPut(epNum) { mutableListOf() }
                        .add(JSONObject().apply {
                            put("source",  serverKey)
                            put("url",     url)
                            put("episode", epNum)
                            put("quality", qualityLabel)
                        })
                }
            }

            val sortedEps  = epToLinks.entries.sortedBy { it.key.toIntOrNull() ?: 0 }
            val chunkSize  = batchSizeForQuality(qualityLabel)
            val batches    = sortedEps.chunked(chunkSize)
            val qPrefix    = if (multipleQualities) "[$qualityLabel] " else ""

            batches.forEachIndexed { idx, chunk ->
                val links   = JSONArray(chunk.flatMap { it.value })
                val epStart = chunk.first().key
                val epEnd   = chunk.last().key

                val batchName = if (batches.size == 1) {
                    "${qPrefix}All Episodes (1-$totalEpisodes)"
                } else {
                    "${qPrefix}Ep $epStart-$epEnd  •  Part ${idx + 1} of ${batches.size}"
                }

                result += newEpisode(links.toString()) {
                    name    = batchName
                    episode = result.size + 1   // sequential numbering across quality groups
                }
            }
        }

        return result
    }

    // ─────────────────────────────────────────────
    //  Main page / search  (unchanged)
    // ─────────────────────────────────────────────

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url            = request.data
        val responseString = app.get(url, headers).text
        val json           = JSONObject(responseString)

        fun getJsonArray(vararg keys: String): JSONArray {
            for (key in keys) json.optJSONArray(key)?.let { return it }
            return JSONArray()
        }

        fun JSONObject.toLoadURL(type: String): LoadURL = LoadURL(
            url       = this.optString("l", url),
            title     = this.optString("mn"),
            id        = this.optString("id"),
            posterUrl = this.optString("IH"),
            trailer   = this.optString("trailer").takeIf { it != "FALSE" },
            quality   = this.optString("qlty").takeIf { it.isNotEmpty() },
            language  = this.optString("lng"),
            type      = type,
            category  = this.optString("cg"),
            genre     = this.optString("gn"),
            extra     = this.toString()
        )

        fun JSONArray.toSearchResponses(
            type: String,
            tvType: TvType,
            filterGenre: String? = null
        ): List<MovieSearchResponse> {
            val list = mutableListOf<MovieSearchResponse>()
            for (i in 0 until this.length()) {
                val item = this.getJSONObject(i)
                if (filterGenre != null && !item.optString("gn")
                        .contains(filterGenre, ignoreCase = true)) continue
                val loadUrl = item.toLoadURL(type)
                list += newMovieSearchResponse(item.optString("mn"), loadUrl.toJson(), tvType) {
                    this.posterUrl = item.optString("IH")
                    if (type == "Movies") this.quality =
                        getQualityFromString(item.optString("qlty").takeIf { it.isNotEmpty() })
                }
            }
            return list
        }

        return when {
            request.name.contains("Movies", ignoreCase = true) -> {
                val arr = getJsonArray("AllMovieDataList", "allMovieDataList")
                newHomePageResponse(
                    listOf(HomePageList(request.name.capitalize(),
                        arr.toSearchResponses("Movies", TvType.Movie),
                        isHorizontalImages = true)), hasNext = false)
            }
            request.name.contains("Anime", ignoreCase = true) -> {
                val arr = getJsonArray("webSeriesDataList")
                newHomePageResponse(
                    listOf(HomePageList(request.name.capitalize(),
                        arr.toSearchResponses("Anime", TvType.Anime, filterGenre = "Anime"),
                        isHorizontalImages = true)), hasNext = false)
            }
            request.name.contains("Adult", ignoreCase = true) ||
            request.name.contains("Web Series", ignoreCase = true) -> {
                val arr = getJsonArray("webSeriesDataList")
                newHomePageResponse(
                    listOf(HomePageList(request.name.capitalize(),
                        arr.toSearchResponses("Series", TvType.TvSeries),
                        isHorizontalImages = true)), hasNext = false)
            }
            else -> {
                val arr = getJsonArray("AllMovieDataList", "allMovieDataList")
                newHomePageResponse(
                    listOf(HomePageList(request.name.capitalize(),
                        arr.toSearchResponses("Movies", TvType.Movie),
                        isHorizontalImages = true)), hasNext = false)
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val urls = try {
            fetchMainPageFromGithub()
        } catch (_: Throwable) {
            listOfNotNull(
                "$mainUrl/Nwm.json"      to "Movies",
                "$mainUrl/Nws.json"      to "Web Series",
                "$mainUrl/lstanime.json" to "Anime",
                if (settingsForProvider.enableAdult)
                    "$mainUrl/desihub.json" to "Adult (18+)"
                else null
            )
        }

        val results = mutableListOf<SearchResponse>()

        suspend fun fetchJson(url: String) = JSONObject(app.get(url, headers).text)

        fun JSONObject.toLoadURL(type: String, fallbackUrl: String): LoadURL = LoadURL(
            url       = this.optString("l", fallbackUrl),
            title     = this.optString("mn"),
            id        = this.optString("id"),
            posterUrl = this.optString("IH"),
            trailer   = this.optString("trailer").takeIf { it != "FALSE" },
            quality   = this.optString("qlty").takeIf { it.isNotEmpty() },
            language  = this.optString("lng"),
            type      = type,
            category  = this.optString("cg"),
            genre     = this.optString("gn"),
            extra     = this.toString()
        )

        fun JSONArray.toSearchResponses(
            type: String,
            tvType: TvType,
            filterGenre: String? = null,
            fallback: String? = null
        ): List<SearchResponse> {
            val list = mutableListOf<SearchResponse>()
            for (i in 0 until this.length()) {
                val item = this.getJSONObject(i)
                val name = item.optString("mn")
                if (!name.contains(query, ignoreCase = true)) continue
                if (filterGenre != null && !item.optString("gn")
                        .contains(filterGenre, ignoreCase = true)) continue
                val loadUrl = item.toLoadURL(type, fallbackUrl = "$fallback")
                list += newMovieSearchResponse(name, loadUrl.toJson(), tvType) {
                    this.posterUrl = item.optString("IH")
                    if (tvType == TvType.Movie) this.quality =
                        getQualityFromString(item.optString("qlty").takeIf { it.isNotEmpty() })
                }
            }
            return list
        }

        for ((url, type) in urls) {
            val json       = fetchJson(url)
            val arrayKeys  = listOf("AllMovieDataList", "allMovieDataList", "webSeriesDataList")
            val jsonArray  = arrayKeys.firstNotNullOfOrNull { json.optJSONArray(it) } ?: JSONArray()
            val tvType     = when {
                type.contains("Movies", ignoreCase = true) -> TvType.Movie
                type.contains("Anime",  ignoreCase = true) -> TvType.Anime
                else                                       -> TvType.TvSeries
            }
            results += jsonArray.toSearchResponses(
                type, tvType,
                filterGenre = if (type == "Anime") "Anime" else null,
                url
            )
        }
        return results
    }

    // ─────────────────────────────────────────────
    //  load()  —  movies unchanged, series batched
    // ─────────────────────────────────────────────

    override suspend fun load(url: String): LoadResponse {
        val res   = tryParseJson<LoadURL>(url) ?: throw ErrorLoadingException("Invalid URL JSON")
        val title = res.title ?: "Unknown Title"
        val href  = res.url  ?: throw ErrorLoadingException("URL missing")
        val poster= res.posterUrl
        val genre = res.genre?.split(",")?.map { it.trim() }

        val tvTag = when {
            res.type?.contains("Series", ignoreCase = true) == true -> TvType.TvSeries
            res.type?.contains("Anime",  ignoreCase = true) == true -> TvType.Anime
            else                                                     -> TvType.Movie
        }

        suspend fun fetchJson(fullUrl: String) = JSONObject(app.get(fullUrl, headers).text)

        return when (tvTag) {

            // ── Web Series & Anime → batched ──────────────────────────────────
            TvType.TvSeries, TvType.Anime -> {
                val seriesResText  = fetchJson(
                    if (href.contains(mainUrl)) href else "$mainUrl/$href"
                )
                val webSeriesList  = seriesResText.getJSONArray("webSeriesDataList")
                val seriesObj      = (0 until webSeriesList.length())
                    .map { webSeriesList.getJSONObject(it) }
                    .firstOrNull { it.getString("id") == res.id }

                // Use batching for series/anime; emptyList fallback if missing
                val batchedEpisodes = seriesObj?.let { parseEpisodesWithBatching(it) } ?: emptyList()

                if (tvTag == TvType.TvSeries) {
                    newTvSeriesLoadResponse(title, url, TvType.TvSeries, batchedEpisodes) {
                        this.posterUrl = poster
                        this.tags      = genre
                    }
                } else {
                    newAnimeLoadResponse(title, url, TvType.Anime) {
                        this.posterUrl = poster
                        this.tags      = genre
                        addEpisodes(DubStatus.Subbed, batchedEpisodes)
                    }
                }
            }

            // ── Movies → completely unchanged ─────────────────────────────────
            else -> {
                val movieResText     = fetchJson("$mainUrl/$href")
                val allMovieDataList = movieResText.getJSONArray("AllMovieDataList")
                val movie            = (0 until allMovieDataList.length())
                    .map { allMovieDataList.getJSONObject(it) }
                    .firstOrNull { it.optString("id") == res.id }

                if (movie != null) {
                    val linksArray = JSONArray()
                    val keysIter   = movie.keys()
                    while (keysIter.hasNext()) {
                        val key   = keysIter.next()
                        val value = movie.optString(key)
                        if (key == "hf") continue
                        val entry = JSONObject()
                        entry.put("key",   key)
                        entry.put("value", value)
                        if (value.startsWith("http", ignoreCase = true)) entry.put("url", value)
                        linksArray.put(entry)
                    }
                    newMovieLoadResponse(movie.optString("mn"), url, TvType.Movie, linksArray.toString()) {
                        this.posterUrl = poster
                        this.tags      = genre
                    }
                } else {
                    newMovieLoadResponse(title, url, TvType.Movie, url) {
                        this.posterUrl = poster
                        this.tags      = genre
                    }
                }
            }
        }
    }

    // ─────────────────────────────────────────────
    //  loadLinks  —  improved naming for batches
    // ─────────────────────────────────────────────

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d("Phisher", data)

        val urlsArray = try {
            JSONArray(data)
        } catch (_: Exception) {
            JSONArray().apply { put(data) }
        }

        for (i in 0 until urlsArray.length()) {
            val item = urlsArray.get(i)

            var urlStr    : String? = null
            var keyName   : String? = null
            var valueStr  : String? = null
            var epLabel   : String  = ""
            var qualLabel : String  = ""

            when (item) {
                is JSONObject -> {
                    if (item.has("url"))     urlStr   = item.optString("url").ifEmpty { null }
                    if (item.has("value"))   valueStr = item.optString("value").ifEmpty { null }
                    if (item.has("key"))     keyName  = item.optString("key").ifEmpty { null }
                    // Batch-specific fields
                    if (item.has("episode")) epLabel   = "Ep${item.optString("episode")} "
                    if (item.has("quality")) qualLabel = "[${item.optString("quality")}] "
                }
                is String -> {
                    val trimmed = item.trim()
                    if ((trimmed.startsWith("{") && trimmed.endsWith("}")) ||
                        (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
                        try {
                            val maybeObj = JSONObject(trimmed)
                            if (maybeObj.has("url")) {
                                urlStr    = maybeObj.optString("url").ifEmpty { null }
                                keyName   = maybeObj.optString("key").ifEmpty { null }
                                valueStr  = maybeObj.optString("value").ifEmpty { null }
                                if (maybeObj.has("episode")) epLabel   = "Ep${maybeObj.optString("episode")} "
                                if (maybeObj.has("quality")) qualLabel = "[${maybeObj.optString("quality")}] "
                            } else {
                                urlStr = item
                            }
                        } catch (_: Exception) {
                            urlStr = item
                        }
                    } else {
                        urlStr = item
                    }
                }
                else -> urlStr = item.toString()
            }

            if (urlStr.isNullOrEmpty() && !valueStr.isNullOrEmpty() &&
                valueStr.startsWith("http", ignoreCase = true)) {
                urlStr = valueStr
            }

            val finalUrl = urlStr ?: continue

            // e.g. "[1080p] Ep3 Server 4"  or  "Server 4" for movies
            val serverName = "${qualLabel}${epLabel}Server ${i + 1}"

            val quality = inferQuality(finalUrl, keyName, valueStr)

            callback.invoke(
                newExtractorLink(serverName, serverName, url = finalUrl, INFER_TYPE) {
                    this.referer = ""
                    this.quality = quality
                }
            )
        }
        return true
    }

    // ─────────────────────────────────────────────
    //  Quality inference helper  (unchanged)
    // ─────────────────────────────────────────────

    fun inferQuality(url: String?, key: String?, value: String?): Int {
        fun matchQualityFromString(s: String?): Int {
            if (s == null) return Qualities.Unknown.value
            val lower = s.lowercase()
            return when {
                lower.contains("2160") || lower.contains("4k")               -> Qualities.P2160.value
                lower.contains("1080")                                        -> Qualities.P1080.value
                lower.contains("720")                                         -> Qualities.P720.value
                lower.contains("480")                                         -> Qualities.P480.value
                lower.contains("360")                                         -> Qualities.P360.value
                lower.contains("hd") && lower.contains("1080")               -> Qualities.P1080.value
                lower.contains("hd") && lower.contains("720")                -> Qualities.P720.value
                else                                                          -> Qualities.Unknown.value
            }
        }
        val qFromUrl   = matchQualityFromString(url)
        if (qFromUrl   != Qualities.Unknown.value) return qFromUrl
        val qFromKey   = matchQualityFromString(key)
        if (qFromKey   != Qualities.Unknown.value) return qFromKey
        val qFromValue = matchQualityFromString(value)
        if (qFromValue != Qualities.Unknown.value) return qFromValue
        return Qualities.Unknown.value
    }
}