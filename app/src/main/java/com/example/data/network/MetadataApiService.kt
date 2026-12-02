package com.example.data.network

import com.example.data.model.MetadataSearchEngine
import com.example.data.model.MetadataSuggestion
import com.squareup.moshi.Json
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

// ---- iTunes Search API DTOs ----

data class ItunesSearchResponse(
    val resultCount: Int = 0,
    val results: List<ItunesTrackDto> = emptyList()
)

data class ItunesTrackDto(
    val trackId: Long? = null,
    val trackName: String? = null,
    val artistName: String? = null,
    val collectionName: String? = null,
    val artworkUrl100: String? = null,
    val releaseDate: String? = null,
    val primaryGenreName: String? = null,
    val copyright: String? = null,
    val trackNumber: Int? = null
)

interface ItunesSearchApi {
    @GET("search")
    suspend fun searchTracks(
        @Query("term") term: String,
        @Query("media") media: String = "music",
        @Query("entity") entity: String = "song",
        @Query("limit") limit: Int = 12
    ): ItunesSearchResponse
}

// ---- MusicBrainz WS/2 API DTOs ----

data class MusicBrainzSearchResponse(
    val recordings: List<MbRecordingDto> = emptyList()
)

data class MbRecordingDto(
    val id: String = "",
    val title: String = "",
    val score: Int = 0,
    @Json(name = "first-release-date") val firstReleaseDate: String? = null,
    @Json(name = "artist-credit") val artistCredit: List<MbArtistCreditDto> = emptyList(),
    val releases: List<MbReleaseStubDto> = emptyList(),
    val tags: List<MbTagDto> = emptyList()
)

data class MbArtistCreditDto(
    val name: String? = null,
    val joinphrase: String? = null
)

data class MbReleaseStubDto(
    val id: String = "",
    val title: String? = null,
    val date: String? = null,
    val status: String? = null,
    val media: List<MbMediaStubDto> = emptyList()
)

data class MbMediaStubDto(
    val track: List<MbTrackStubDto> = emptyList()
)

data class MbTrackStubDto(
    val number: String? = null
)

data class MbTagDto(
    val name: String = "",
    val count: Int = 0
)

data class MbReleaseDetailDto(
    val id: String = "",
    val title: String? = null,
    val date: String? = null,
    @Json(name = "label-info") val labelInfo: List<MbLabelInfoDto> = emptyList()
)

data class MbLabelInfoDto(
    val label: MbLabelDto? = null
)

data class MbLabelDto(
    val name: String? = null
)

interface MusicBrainzApi {
    @GET("ws/2/recording")
    suspend fun searchRecordings(
        @Query("query") query: String,
        @Query("fmt") fmt: String = "json",
        @Query("limit") limit: Int = 8
    ): MusicBrainzSearchResponse

    @GET("ws/2/release/{releaseId}")
    suspend fun getReleaseDetails(
        @Path("releaseId") releaseId: String,
        @Query("inc") inc: String = "labels",
        @Query("fmt") fmt: String = "json"
    ): MbReleaseDetailDto
}

private data class ParsedWebCandidate(
    val title: String,
    val artist: String,
    val album: String? = null,
    val genre: String? = null,
    val publisher: String? = null,
    val releaseDate: String = "",
    val releaseYear: Int? = null,
    val artworkUrl: String? = null,
    val engineLabel: String
)

class MetadataAutoCompleteRepository {

    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request().newBuilder()
                .header("User-Agent", "PhotonAudioPlayer/1.0 (https://photonaudio.app)")
                .header("Accept", "application/json")
                .build()
            chain.proceed(request)
        }
        .build()

    private val webSearchClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(9, TimeUnit.SECONDS)
        .followRedirects(true)
        .addInterceptor { chain ->
            val request = chain.request().newBuilder()
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
                )
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()
            chain.proceed(request)
        }
        .build()

    private val itunesApi: ItunesSearchApi = Retrofit.Builder()
        .baseUrl("https://itunes.apple.com/")
        .client(okHttpClient)
        .addConverterFactory(MoshiConverterFactory.create(moshi))
        .build()
        .create(ItunesSearchApi::class.java)

    private val musicBrainzApi: MusicBrainzApi = Retrofit.Builder()
        .baseUrl("https://musicbrainz.org/")
        .client(okHttpClient)
        .addConverterFactory(MoshiConverterFactory.create(moshi))
        .build()
        .create(MusicBrainzApi::class.java)

    /**
     * Multi-engine metadata lookup supporting Google, Bing, Yandex, iTunes, and MusicBrainz.
     * Combines direct web search engine result parsing + query normalization + structured catalog
     * verification to maximize accurate track/artist/album/date/cover discovery.
     * No personal user data is collected or transmitted — only the song search text is queried.
     */
    suspend fun searchMetadata(
        rawQuery: String,
        hintTitle: String? = null,
        hintArtist: String? = null,
        engine: MetadataSearchEngine = MetadataSearchEngine.ALL
    ): List<MetadataSuggestion> = withContext(Dispatchers.IO) {
        val cleaned = cleanSearchQuery(rawQuery)
        if (cleaned.isBlank()) return@withContext emptyList()

        val mbQuery = buildFieldedMusicBrainzQuery(cleaned, hintTitle, hintArtist)

        coroutineScope {
            when (engine) {
                MetadataSearchEngine.MUSIC_CATALOGS -> {
                    val itunesDeferred = async {
                        withTimeoutOrNull(8_000L) {
                            runCatching { queryItunes(cleaned) }.getOrDefault(emptyList())
                        }.orEmpty()
                    }
                    val mbDeferred = async {
                        withTimeoutOrNull(8_000L) {
                            runCatching { queryMusicBrainz(mbQuery, fallbackQuery = cleaned) }.getOrDefault(emptyList())
                        }.orEmpty()
                    }
                    val merged = crossEnrichCatalogs(itunesDeferred.await(), mbDeferred.await())
                    dedupeAndRank(merged, cleaned, hintTitle, hintArtist, maxItems = 14)
                }

                MetadataSearchEngine.GOOGLE -> {
                    val googleResults = withTimeoutOrNull(9_000L) {
                        runCatching { queryGoogle(cleaned, hintTitle, hintArtist) }.getOrDefault(emptyList())
                    }.orEmpty()
                    dedupeAndRank(googleResults, cleaned, hintTitle, hintArtist, maxItems = 14)
                }

                MetadataSearchEngine.BING -> {
                    val bingResults = withTimeoutOrNull(9_000L) {
                        runCatching { queryBing(cleaned, hintTitle, hintArtist) }.getOrDefault(emptyList())
                    }.orEmpty()
                    dedupeAndRank(bingResults, cleaned, hintTitle, hintArtist, maxItems = 14)
                }

                MetadataSearchEngine.YANDEX -> {
                    val yandexResults = withTimeoutOrNull(9_000L) {
                        runCatching { queryYandex(cleaned, hintTitle, hintArtist) }.getOrDefault(emptyList())
                    }.orEmpty()
                    dedupeAndRank(yandexResults, cleaned, hintTitle, hintArtist, maxItems = 14)
                }

                MetadataSearchEngine.ALL -> {
                    val itunesDeferred = async {
                        withTimeoutOrNull(7_500L) {
                            runCatching { queryItunes(cleaned) }.getOrDefault(emptyList())
                        }.orEmpty()
                    }
                    val mbDeferred = async {
                        withTimeoutOrNull(7_500L) {
                            runCatching { queryMusicBrainz(mbQuery, fallbackQuery = cleaned) }.getOrDefault(emptyList())
                        }.orEmpty()
                    }
                    val googleDeferred = async {
                        withTimeoutOrNull(7_500L) {
                            runCatching { queryGoogle(cleaned, hintTitle, hintArtist) }.getOrDefault(emptyList())
                        }.orEmpty()
                    }
                    val bingDeferred = async {
                        withTimeoutOrNull(7_500L) {
                            runCatching { queryBing(cleaned, hintTitle, hintArtist) }.getOrDefault(emptyList())
                        }.orEmpty()
                    }
                    val yandexDeferred = async {
                        withTimeoutOrNull(7_500L) {
                            runCatching { queryYandex(cleaned, hintTitle, hintArtist) }.getOrDefault(emptyList())
                        }.orEmpty()
                    }

                    val catalogResults = crossEnrichCatalogs(itunesDeferred.await(), mbDeferred.await())
                    val webResults = googleDeferred.await() + bingDeferred.await() + yandexDeferred.await()
                    // Enrich web search hits with artwork/publisher from catalog hits where titles match
                    val enrichedWeb = webResults.map { web ->
                        val catalogMatch = catalogResults.firstOrNull { cat ->
                            normalizeCompare(cat.title) == normalizeCompare(web.title) &&
                                (normalizeCompare(cat.artist).contains(normalizeCompare(web.artist)) ||
                                    normalizeCompare(web.artist).contains(normalizeCompare(cat.artist)))
                        }
                        if (catalogMatch != null) {
                            web.copy(
                                album = web.album.takeIf { it.isNotBlank() && it != web.title } ?: catalogMatch.album,
                                genre = web.genre.takeIf { it.isNotBlank() && it != "Music" } ?: catalogMatch.genre,
                                publisher = web.publisher.takeIf { it.isNotBlank() && it != "Independent" } ?: catalogMatch.publisher,
                                releaseDate = pickMorePreciseDate(web.releaseDate, catalogMatch.releaseDate),
                                releaseYear = web.releaseYear ?: catalogMatch.releaseYear,
                                trackNumber = web.trackNumber ?: catalogMatch.trackNumber,
                                artworkUrl = web.artworkUrl ?: catalogMatch.artworkUrl
                            )
                        } else {
                            web
                        }
                    }

                    dedupeAndRank(catalogResults + enrichedWeb, cleaned, hintTitle, hintArtist, maxItems = 18)
                }
            }
        }
    }

    // ---- Google Search Engine Integration ----

    private suspend fun queryGoogle(
        cleanedQuery: String,
        hintTitle: String?,
        hintArtist: String?
    ): List<MetadataSuggestion> = coroutineScope {
        val htmlDeferred = async {
            runCatching { fetchGoogleWebCandidates(cleanedQuery, hintTitle, hintArtist) }
                .getOrDefault(emptyList())
        }
        val suggestDeferred = async {
            runCatching { fetchGoogleAutocompleteQueries(cleanedQuery) }
                .getOrDefault(emptyList())
        }

        val webCandidates = htmlDeferred.await()
        val suggestQueries = suggestDeferred.await()

        val resolved = mutableListOf<MetadataSuggestion>()

        // Convert direct parsed Google search results into MetadataSuggestions
        webCandidates.take(6).forEachIndexed { idx, candidate ->
            resolved.add(
                MetadataSuggestion(
                    id = "google_web_${idx}_${candidate.title.hashCode()}",
                    title = candidate.title,
                    artist = candidate.artist,
                    album = candidate.album?.takeIf { it.isNotBlank() } ?: candidate.title,
                    genre = candidate.genre?.takeIf { it.isNotBlank() } ?: "Music",
                    publisher = candidate.publisher?.takeIf { it.isNotBlank() } ?: "Independent",
                    releaseDate = candidate.releaseDate,
                    releaseYear = candidate.releaseYear,
                    artworkUrl = candidate.artworkUrl,
                    source = "Google Search"
                )
            )
        }

        // Cross-enrich top Google entity/autocomplete matches for exact artwork, album & release date
        val enrichmentTerms = buildList {
            webCandidates.firstOrNull()?.let { add("${it.artist} ${it.title}".trim()) }
            suggestQueries.take(2).forEach { add(it) }
            if (isEmpty()) add(cleanedQuery)
        }.distinct().take(2)

        for (term in enrichmentTerms) {
            val itunesHits = runCatching { queryItunes(term) }.getOrDefault(emptyList())
            val deezerHits = if (itunesHits.size < 3) {
                runCatching { fetchDeezerTracks(term, sourceTag = "Google Search · Verified") }.getOrDefault(emptyList())
            } else emptyList()

            itunesHits.take(4).forEachIndexed { idx, hit ->
                resolved.add(
                    hit.copy(
                        id = "google_cat_${idx}_${hit.id}",
                        source = if (webCandidates.isNotEmpty() || suggestQueries.isNotEmpty()) {
                            "Google Search · Verified"
                        } else {
                            "Google Search"
                        }
                    )
                )
            }
            resolved.addAll(deezerHits.take(3))
        }

        resolved
    }

    private fun fetchGoogleWebCandidates(
        query: String,
        hintTitle: String?,
        hintArtist: String?
    ): List<ParsedWebCandidate> {
        val encoded = URLEncoder.encode("$query song album artist", "UTF-8")
        val url = "https://www.google.com/search?q=$encoded&hl=en&gbv=1"
        val body = executeGetText(url) ?: return emptyList()
        if (body.contains("detected unusual traffic", ignoreCase = true) ||
            body.contains("captcha", ignoreCase = true)
        ) {
            return emptyList()
        }

        val results = mutableListOf<ParsedWebCandidate>()
        // Match Google basic/mobile HTML headings (h3) and nearby text blocks
        val headingRegex = Regex("<h3[^>]*>(.*?)</h3>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val matches = headingRegex.findAll(body).take(10).toList()

        for (m in matches) {
            val rawHeading = cleanHtmlText(m.groupValues[1])
            if (rawHeading.length < 3) continue
            val windowEnd = (m.range.last + 520).coerceAtMost(body.length)
            val snippet = cleanHtmlText(body.substring(m.range.last + 1, windowEnd))
            parseWebMusicCandidate(
                rawTitle = rawHeading,
                snippet = snippet,
                hintTitle = hintTitle,
                hintArtist = hintArtist,
                engineLabel = "Google Search"
            )?.let { results.add(it) }
        }
        return results
    }

    private fun fetchGoogleAutocompleteQueries(query: String): List<String> {
        val encoded = URLEncoder.encode("$query song", "UTF-8")
        val url = "https://suggestqueries.google.com/complete/search?client=firefox&q=$encoded"
        val body = executeGetText(url) ?: return emptyList()
        val arr = JSONArray(body)
        if (arr.length() < 2) return emptyList()
        val suggestions = arr.optJSONArray(1) ?: return emptyList()
        return buildList {
            for (i in 0 until suggestions.length().coerceAtMost(5)) {
                val cleaned = suggestions.optString(i)
                    .replace(Regex("\\b(lyrics|mp3|download|song|album|chords|meaning|video|youtube)\\b", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (cleaned.length >= 3) add(cleaned)
            }
        }.distinct()
    }

    // ---- Bing Search Engine Integration ----

    private suspend fun queryBing(
        cleanedQuery: String,
        hintTitle: String?,
        hintArtist: String?
    ): List<MetadataSuggestion> = coroutineScope {
        val rssDeferred = async {
            runCatching { fetchBingRssCandidates(cleanedQuery, hintTitle, hintArtist) }
                .getOrDefault(emptyList())
        }
        val suggestDeferred = async {
            runCatching { fetchBingSuggestQueries(cleanedQuery) }
                .getOrDefault(emptyList())
        }

        var webCandidates = rssDeferred.await()
        if (webCandidates.isEmpty()) {
            webCandidates = runCatching {
                fetchBingHtmlCandidates(cleanedQuery, hintTitle, hintArtist)
            }.getOrDefault(emptyList())
        }
        if (webCandidates.isEmpty()) {
            webCandidates = runCatching {
                fetchBingRssCandidates("$cleanedQuery discogs OR musicbrainz OR genius", hintTitle, hintArtist)
            }.getOrDefault(emptyList())
        }
        val suggestQueries = suggestDeferred.await()

        val resolved = mutableListOf<MetadataSuggestion>()

        webCandidates.take(6).forEachIndexed { idx, candidate ->
            resolved.add(
                MetadataSuggestion(
                    id = "bing_web_${idx}_${candidate.title.hashCode()}",
                    title = candidate.title,
                    artist = candidate.artist,
                    album = candidate.album?.takeIf { it.isNotBlank() } ?: candidate.title,
                    genre = candidate.genre?.takeIf { it.isNotBlank() } ?: "Music",
                    publisher = candidate.publisher?.takeIf { it.isNotBlank() } ?: "Independent",
                    releaseDate = candidate.releaseDate,
                    releaseYear = candidate.releaseYear,
                    artworkUrl = candidate.artworkUrl,
                    source = "Bing Search"
                )
            )
        }

        val enrichmentTerms = buildList {
            webCandidates.firstOrNull()?.let { add("${it.artist} ${it.title}".trim()) }
            suggestQueries.take(2).forEach { add(it) }
            if (isEmpty()) add(cleanedQuery)
        }.distinct().take(2)

        for (term in enrichmentTerms) {
            val itunesHits = runCatching { queryItunes(term) }.getOrDefault(emptyList())
            val deezerHits = if (itunesHits.size < 3) {
                runCatching { fetchDeezerTracks(term, sourceTag = "Bing Search · Verified") }.getOrDefault(emptyList())
            } else emptyList()

            itunesHits.take(4).forEachIndexed { idx, hit ->
                resolved.add(
                    hit.copy(
                        id = "bing_cat_${idx}_${hit.id}",
                        source = if (webCandidates.isNotEmpty() || suggestQueries.isNotEmpty()) {
                            "Bing Search · Verified"
                        } else {
                            "Bing Search"
                        }
                    )
                )
            }
            resolved.addAll(deezerHits.take(3))
        }

        resolved
    }

    private fun fetchBingRssCandidates(
        query: String,
        hintTitle: String?,
        hintArtist: String?
    ): List<ParsedWebCandidate> {
        val encoded = URLEncoder.encode("$query song album artist", "UTF-8")
        val url = "https://www.bing.com/search?q=$encoded&format=rss"
        val xml = executeGetText(url) ?: return emptyList()

        val itemRegex = Regex("<item>(.*?)</item>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val titleRegex = Regex("<title>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val descRegex = Regex("<description>(.*?)</description>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

        val results = mutableListOf<ParsedWebCandidate>()
        for (itemMatch in itemRegex.findAll(xml).take(10)) {
            val block = itemMatch.groupValues[1]
            val titleRaw = cleanHtmlText(titleRegex.find(block)?.groupValues?.getOrNull(1).orEmpty())
            val descRaw = cleanHtmlText(descRegex.find(block)?.groupValues?.getOrNull(1).orEmpty())
            if (titleRaw.length < 3) continue
            parseWebMusicCandidate(
                rawTitle = titleRaw,
                snippet = descRaw,
                hintTitle = hintTitle,
                hintArtist = hintArtist,
                engineLabel = "Bing Search"
            )?.let { results.add(it) }
        }
        return results
    }

    private fun fetchBingHtmlCandidates(
        query: String,
        hintTitle: String?,
        hintArtist: String?
    ): List<ParsedWebCandidate> {
        val encoded = URLEncoder.encode("$query song album artist", "UTF-8")
        val url = "https://www.bing.com/search?q=$encoded"
        val html = executeGetText(url) ?: return emptyList()

        val algoRegex = Regex("<li[^>]*class=\"[^\"]*b_algo[^\"]*\"[^>]*>(.*?)</li>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val h2Regex = Regex("<h2[^>]*>(.*?)</h2>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val pRegex = Regex("<p[^>]*>(.*?)</p>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

        val results = mutableListOf<ParsedWebCandidate>()
        for (algo in algoRegex.findAll(html).take(10)) {
            val block = algo.groupValues[1]
            val titleRaw = cleanHtmlText(h2Regex.find(block)?.groupValues?.getOrNull(1).orEmpty())
            val snippet = cleanHtmlText(pRegex.find(block)?.groupValues?.getOrNull(1).orEmpty())
            if (titleRaw.length < 3) continue
            parseWebMusicCandidate(
                rawTitle = titleRaw,
                snippet = snippet,
                hintTitle = hintTitle,
                hintArtist = hintArtist,
                engineLabel = "Bing Search"
            )?.let { results.add(it) }
        }
        return results
    }

    private fun fetchBingSuggestQueries(query: String): List<String> {
        val encoded = URLEncoder.encode("$query song", "UTF-8")
        val url = "https://api.bing.com/osjson.aspx?query=$encoded"
        val body = executeGetText(url) ?: return emptyList()
        val arr = JSONArray(body)
        if (arr.length() < 2) return emptyList()
        val suggestions = arr.optJSONArray(1) ?: return emptyList()
        return buildList {
            for (i in 0 until suggestions.length().coerceAtMost(5)) {
                val cleaned = suggestions.optString(i)
                    .replace(Regex("\\b(lyrics|mp3|download|song|album|chords|meaning|video)\\b", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (cleaned.length >= 3) add(cleaned)
            }
        }.distinct()
    }

    // ---- Yandex Search & Yandex Music Engine Integration ----

    private suspend fun queryYandex(
        cleanedQuery: String,
        hintTitle: String?,
        hintArtist: String?
    ): List<MetadataSuggestion> = coroutineScope {
        val yandexMusicDeferred = async {
            runCatching { fetchYandexMusicTracks(cleanedQuery) }
                .getOrDefault(emptyList())
        }
        val yandexWebDeferred = async {
            runCatching { fetchYandexWebCandidates(cleanedQuery, hintTitle, hintArtist) }
                .getOrDefault(emptyList())
        }
        val yandexSuggestDeferred = async {
            runCatching { fetchYandexSuggestQueries(cleanedQuery) }
                .getOrDefault(emptyList())
        }

        val musicTracks = yandexMusicDeferred.await()
        val webCandidates = yandexWebDeferred.await()
        val suggestQueries = yandexSuggestDeferred.await()

        val resolved = mutableListOf<MetadataSuggestion>()
        resolved.addAll(musicTracks)

        webCandidates.take(6).forEachIndexed { idx, candidate ->
            resolved.add(
                MetadataSuggestion(
                    id = "yandex_web_${idx}_${candidate.title.hashCode()}",
                    title = candidate.title,
                    artist = candidate.artist,
                    album = candidate.album?.takeIf { it.isNotBlank() } ?: candidate.title,
                    genre = candidate.genre?.takeIf { it.isNotBlank() } ?: "Music",
                    publisher = candidate.publisher?.takeIf { it.isNotBlank() } ?: "Independent",
                    releaseDate = candidate.releaseDate,
                    releaseYear = candidate.releaseYear,
                    artworkUrl = candidate.artworkUrl,
                    source = "Yandex Search"
                )
            )
        }

        if (musicTracks.size < 3) {
            val enrichmentTerms = buildList {
                webCandidates.firstOrNull()?.let { add("${it.artist} ${it.title}".trim()) }
                suggestQueries.take(2).forEach { add(it) }
                if (isEmpty()) add(cleanedQuery)
            }.distinct().take(2)

            for (term in enrichmentTerms) {
                val itunesHits = runCatching { queryItunes(term) }.getOrDefault(emptyList())
                val deezerHits = if (itunesHits.size < 3) {
                    runCatching { fetchDeezerTracks(term, sourceTag = "Yandex Search · Verified") }.getOrDefault(emptyList())
                } else emptyList()

                itunesHits.take(4).forEachIndexed { idx, hit ->
                    resolved.add(
                        hit.copy(
                            id = "yandex_cat_${idx}_${hit.id}",
                            source = if (webCandidates.isNotEmpty() || suggestQueries.isNotEmpty()) {
                                "Yandex Search · Verified"
                            } else {
                                "Yandex Search"
                            }
                        )
                    )
                }
                resolved.addAll(deezerHits.take(3))
            }
        }

        resolved
    }

    private fun fetchDeezerTracks(query: String, sourceTag: String): List<MetadataSuggestion> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://api.deezer.com/search?q=$encoded&limit=6"
        val body = executeGetText(url, extraHeaders = mapOf("Accept" to "application/json")) ?: return emptyList()
        if (!body.trimStart().startsWith("{")) return emptyList()
        val data = JSONObject(body).optJSONArray("data") ?: return emptyList()

        return buildList {
            for (i in 0 until data.length().coerceAtMost(6)) {
                val item = data.optJSONObject(i) ?: continue
                val title = item.optString("title").trim()
                if (title.isBlank()) continue
                val artist = item.optJSONObject("artist")?.optString("name")?.trim()?.ifBlank { "Unknown Artist" }
                    ?: "Unknown Artist"
                val albumObj = item.optJSONObject("album")
                val album = albumObj?.optString("title")?.trim()?.ifBlank { title } ?: title
                val coverUrl = albumObj?.optString("cover_xl")?.takeIf { it.isNotBlank() }
                    ?: albumObj?.optString("cover_big")?.takeIf { it.isNotBlank() }
                    ?: albumObj?.optString("cover_medium")?.takeIf { it.isNotBlank() }
                val trackNum = item.optInt("track_position", 0).takeIf { it > 0 }

                add(
                    MetadataSuggestion(
                        id = "dz_${item.optLong("id", title.hashCode().toLong())}_$i",
                        title = title,
                        artist = artist,
                        album = album,
                        genre = "Music",
                        publisher = "Independent",
                        releaseDate = "",
                        releaseYear = null,
                        trackNumber = trackNum,
                        artworkUrl = coverUrl,
                        source = sourceTag
                    )
                )
            }
        }
    }

    private fun fetchYandexMusicTracks(query: String): List<MetadataSuggestion> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://music.yandex.com/handlers/music-search.jsx?text=$encoded&type=tracks&page=0"
        val body = executeGetText(
            url = url,
            extraHeaders = mapOf(
                "Referer" to "https://music.yandex.com/",
                "X-Retpath-Y" to "https://music.yandex.com/search",
                "Accept" to "application/json, text/javascript, */*; q=0.01"
            )
        ) ?: return emptyList()
        if (!body.trimStart().startsWith("{")) return emptyList()

        val root = JSONObject(body)
        val items = root.optJSONObject("tracks")?.optJSONArray("items") ?: return emptyList()

        return buildList {
            for (i in 0 until items.length().coerceAtMost(8)) {
                val trackObj = items.optJSONObject(i) ?: continue
                val title = trackObj.optString("title").trim()
                if (title.isBlank()) continue

                val artistsArr = trackObj.optJSONArray("artists")
                val artistNames = buildList {
                    if (artistsArr != null) {
                        for (a in 0 until artistsArr.length()) {
                            artistsArr.optJSONObject(a)?.optString("name")?.trim()
                                ?.takeIf { it.isNotBlank() }?.let { add(it) }
                        }
                    }
                }
                val artist = artistNames.joinToString(", ").ifBlank { "Unknown Artist" }

                val firstAlbum = trackObj.optJSONArray("albums")?.optJSONObject(0)
                val albumTitle = firstAlbum?.optString("title")?.trim()?.ifBlank { title } ?: title
                val year = firstAlbum?.optInt("year", 0)?.takeIf { it in 1900..2100 }
                val releaseDate = firstAlbum?.optString("releaseDate")?.trim()?.take(10)
                    ?.takeIf { it.isNotBlank() }
                    ?: year?.toString().orEmpty()
                val rawGenre = firstAlbum?.optString("genre")?.trim().orEmpty()
                val genre = rawGenre.takeIf { it.isNotBlank() }
                    ?.replace("-", " ")
                    ?.split(" ")
                    ?.joinToString(" ") { part -> part.replaceFirstChar { it.uppercase() } }
                    ?: "Music"

                val labelName = firstAlbum?.optJSONArray("labels")
                    ?.optJSONObject(0)
                    ?.optString("name")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: "Independent"

                val trackNum = firstAlbum?.optJSONObject("trackPosition")?.optInt("index", 0)
                    ?.takeIf { it > 0 }

                val rawCover = trackObj.optString("coverUri").ifBlank {
                    firstAlbum?.optString("coverUri").orEmpty()
                }
                val coverUrl = rawCover.takeIf { it.isNotBlank() }?.let { uri ->
                    val normalized = uri.replace("%%", "600x600")
                    if (normalized.startsWith("http")) normalized else "https://$normalized"
                }

                add(
                    MetadataSuggestion(
                        id = "ym_${trackObj.optString("id").ifBlank { "${title.hashCode()}_$i" }}",
                        title = title,
                        artist = artist,
                        album = albumTitle,
                        genre = genre,
                        publisher = labelName,
                        releaseDate = releaseDate,
                        releaseYear = year ?: extractYear(releaseDate),
                        trackNumber = trackNum,
                        artworkUrl = coverUrl,
                        source = "Yandex Music"
                    )
                )
            }
        }
    }

    private fun fetchYandexWebCandidates(
        query: String,
        hintTitle: String?,
        hintArtist: String?
    ): List<ParsedWebCandidate> {
        val encoded = URLEncoder.encode("$query song album artist", "UTF-8")
        val url = "https://yandex.com/search/?text=$encoded&lr=213"
        val html = executeGetText(url) ?: return emptyList()
        if (html.contains("SmartCaptcha", ignoreCase = true) ||
            html.contains("showcaptcha", ignoreCase = true)
        ) {
            return emptyList()
        }

        val h2Regex = Regex("<h2[^>]*>(.*?)</h2>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val results = mutableListOf<ParsedWebCandidate>()
        for (m in h2Regex.findAll(html).take(10)) {
            val rawHeading = cleanHtmlText(m.groupValues[1])
            if (rawHeading.length < 3) continue
            val windowEnd = (m.range.last + 500).coerceAtMost(html.length)
            val snippet = cleanHtmlText(html.substring(m.range.last + 1, windowEnd))
            parseWebMusicCandidate(
                rawTitle = rawHeading,
                snippet = snippet,
                hintTitle = hintTitle,
                hintArtist = hintArtist,
                engineLabel = "Yandex Search"
            )?.let { results.add(it) }
        }
        return results
    }

    private fun fetchYandexSuggestQueries(query: String): List<String> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://suggest.yandex.com/suggest-ya.cgi?v=4&part=$encoded"
        val body = executeGetText(url) ?: return emptyList()
        val arr = JSONArray(body)
        if (arr.length() < 2) return emptyList()
        val suggestions = arr.optJSONArray(1) ?: return emptyList()
        return buildList {
            for (i in 0 until suggestions.length().coerceAtMost(5)) {
                val entry = suggestions.opt(i)
                val text = when (entry) {
                    is String -> entry
                    is JSONArray -> entry.optString(1).ifBlank { entry.optString(0) }
                    else -> ""
                }.replace(Regex("\\b(lyrics|mp3|download|song|скачать|текст|слушать)\\b", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (text.length >= 3) add(text)
            }
        }.distinct()
    }

    // ---- Shared Web Result Parsing & HTTP Helper ----

    private fun executeGetText(
        url: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): String? {
        val builder = Request.Builder().url(url).get()
        extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        return webSearchClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return null
            response.body?.string()
        }
    }

    private fun parseWebMusicCandidate(
        rawTitle: String,
        snippet: String,
        hintTitle: String?,
        hintArtist: String?,
        engineLabel: String
    ): ParsedWebCandidate? {
        // Strip common site suffixes ("| Spotify", "- Wikipedia", "- Apple Music", "| Genius", etc.)
        val stripped = rawTitle
            .replace(
                Regex(
                    "\\s*[|\\-–—·•]\\s*(Spotify|Apple Music|Wikipedia|Genius|Discogs|AllMusic|Last\\.fm|YouTube|YouTube Music|SoundCloud|Bandcamp|Deezer|Yandex Music|Shazam|Amazon Music|MusicBrainz|Lyrics|AZLyrics|Musixmatch).*$",
                    RegexOption.IGNORE_CASE
                ),
                ""
            )
            .replace(Regex("\\s*\\((Official\\s+Video|Official\\s+Audio|Lyrics|Music\\s+Video|Audio|HD|4K)\\)", RegexOption.IGNORE_CASE), "")
            .trim()

        if (stripped.length < 3) return null

        var parsedTitle = stripped
        var parsedArtist = hintArtist?.takeIf { !it.equals("Unknown Artist", ignoreCase = true) } ?: ""

        // Pattern 1: "Song Title - song and lyrics by Artist" or "Song Title by Artist"
        val songByRegex = Regex("^(.+?)\\s*(?:[-–—]\\s*(?:song(?:\\s+and\\s+lyrics)?\\s+)?by|\\s+by)\\s+(.+)$", RegexOption.IGNORE_CASE)
        val songByMatch = songByRegex.find(stripped)
        if (songByMatch != null) {
            parsedTitle = songByMatch.groupValues[1].trim(' ', '"', '\'', '“', '”', '-', '–', '—')
            parsedArtist = songByMatch.groupValues[2].trim(' ', '"', '\'', '“', '”', '|', '-')
        } else {
            // Pattern 2: "Artist - Track" or "Track - Artist"
            val dashParts = stripped.split(Regex("\\s+[-–—]\\s+"), limit = 2)
            if (dashParts.size == 2) {
                val left = dashParts[0].trim(' ', '"', '\'')
                val right = dashParts[1].trim(' ', '"', '\'')
                if (left.isNotBlank() && right.isNotBlank()) {
                    // If hintTitle matches left, then left is Title and right is Artist; otherwise default Artist - Title
                    val normHint = hintTitle?.let { normalizeCompare(it) }.orEmpty()
                    if (normHint.length >= 3 && normalizeCompare(left).contains(normHint)) {
                        parsedTitle = left
                        parsedArtist = right
                    } else {
                        parsedArtist = left
                        parsedTitle = right
                    }
                }
            }
        }

        if (parsedTitle.isBlank()) return null
        if (parsedArtist.isBlank()) {
            // Attempt to extract artist from snippet: "by Artist"
            val snippetArtist = Regex("\\bby\\s+([A-Z][^.,;|\\n]{2,36})").find(snippet)?.groupValues?.getOrNull(1)?.trim()
            parsedArtist = snippetArtist?.takeIf { it.isNotBlank() } ?: "Unknown Artist"
        }

        // Extract album from snippet if mentioned ("Album: X", "from the album X", "on album X")
        val albumFromSnippet = Regex(
            "(?:Album\\s*[:\\-]\\s*|from\\s+the\\s+album\\s+|from\\s+album\\s+)[\"“]?([^.,;|\\n\"”]{2,48})",
            RegexOption.IGNORE_CASE
        ).find(snippet)?.groupValues?.getOrNull(1)?.trim()

        // Extract release year / full date from snippet or title
        val fullDate = Regex("\\b((?:19|20)\\d{2}-\\d{2}-\\d{2})\\b").find(snippet)?.groupValues?.getOrNull(1).orEmpty()
        val year = extractYear(fullDate) ?: extractYear(snippet) ?: extractYear(rawTitle)

        // Extract label/publisher if mentioned ("Label: X", "Released by X")
        val publisher = Regex(
            "(?:Label\\s*[:\\-]\\s*|Record\\s+label\\s*[:\\-]\\s*|Released\\s+by\\s+)([^.,;|\\n]{2,40})",
            RegexOption.IGNORE_CASE
        ).find(snippet)?.groupValues?.getOrNull(1)?.trim()

        // Extract genre if mentioned ("Genre: X")
        val genre = Regex(
            "(?:Genre\\s*[:\\-]\\s*)([A-Za-z0-9 /&\\-]{2,28})",
            RegexOption.IGNORE_CASE
        ).find(snippet)?.groupValues?.getOrNull(1)?.trim()

        return ParsedWebCandidate(
            title = parsedTitle.take(100),
            artist = parsedArtist.take(80),
            album = albumFromSnippet,
            genre = genre,
            publisher = publisher,
            releaseDate = fullDate.ifBlank { year?.toString().orEmpty() },
            releaseYear = year,
            engineLabel = engineLabel
        )
    }

    private fun cleanHtmlText(raw: String): String {
        return raw
            .replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
            .replace("&#x27;", "'")
            .replace("&#8211;", "–")
            .replace("&#8212;", "—")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    // ---- Structured Catalog Providers (iTunes & MusicBrainz) ----

    private fun crossEnrichCatalogs(
        itunesResults: List<MetadataSuggestion>,
        mbResults: List<MetadataSuggestion>
    ): List<MetadataSuggestion> {
        val enrichedItunes = itunesResults.map { item ->
            val matchingMb = mbResults.firstOrNull { mb ->
                normalizeCompare(mb.title) == normalizeCompare(item.title) &&
                    (normalizeCompare(mb.artist).contains(normalizeCompare(item.artist)) ||
                        normalizeCompare(item.artist).contains(normalizeCompare(mb.artist)))
            }
            if (matchingMb != null) {
                val bestPublisher = matchingMb.publisher.takeIf { it.isNotBlank() && it != "Independent" }
                    ?: item.publisher
                val bestDate = pickMorePreciseDate(matchingMb.releaseDate, item.releaseDate)
                item.copy(
                    publisher = bestPublisher,
                    releaseDate = bestDate,
                    releaseYear = extractYear(bestDate) ?: item.releaseYear,
                    trackNumber = item.trackNumber ?: matchingMb.trackNumber,
                    source = "iTunes + MusicBrainz Verified"
                )
            } else {
                item
            }
        }
        return enrichedItunes + mbResults
    }

    private fun dedupeAndRank(
        items: List<MetadataSuggestion>,
        cleanedQuery: String,
        hintTitle: String?,
        hintArtist: String?,
        maxItems: Int
    ): List<MetadataSuggestion> {
        val seenKeys = mutableSetOf<String>()
        val merged = mutableListOf<MetadataSuggestion>()
        for (suggestion in items) {
            val key = "${normalizeCompare(suggestion.title)}|${normalizeCompare(suggestion.artist)}|${normalizeCompare(suggestion.album)}|${suggestion.source.substringBefore(" ")}"
            if (seenKeys.add(key)) {
                merged.add(suggestion)
            }
        }
        return merged
            .map { s ->
                val score = computeAccuracyScore(s, cleanedQuery, hintTitle, hintArtist)
                s.copy(confidencePercent = score)
            }
            .sortedByDescending { it.confidencePercent }
            .take(maxItems)
    }

    private suspend fun queryItunes(term: String): List<MetadataSuggestion> {
        val response = itunesApi.searchTracks(term = term)
        return response.results.mapNotNull { dto ->
            val title = dto.trackName?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val artist = dto.artistName?.trim()?.takeIf { it.isNotBlank() } ?: "Unknown Artist"
            val album = dto.collectionName?.trim()?.takeIf { it.isNotBlank() } ?: title
            val rawDate = dto.releaseDate.orEmpty().take(10)
            val year = extractYear(rawDate)
            val highResArt = dto.artworkUrl100?.replace("100x100bb", "600x600bb")
            val publisher = cleanCopyrightToPublisher(dto.copyright) ?: "Independent"
            val genre = dto.primaryGenreName?.trim()?.takeIf { it.isNotBlank() } ?: "Music"

            MetadataSuggestion(
                id = "itunes_${dto.trackId ?: title.hashCode()}",
                title = title,
                artist = artist,
                album = album,
                genre = genre,
                publisher = publisher,
                releaseDate = rawDate,
                releaseYear = year,
                trackNumber = dto.trackNumber,
                artworkUrl = highResArt,
                source = "iTunes Catalog"
            )
        }
    }

    private suspend fun queryMusicBrainz(fieldedQuery: String, fallbackQuery: String): List<MetadataSuggestion> {
        var response = musicBrainzApi.searchRecordings(query = fieldedQuery, limit = 7)
        if (response.recordings.isEmpty() && fieldedQuery != fallbackQuery) {
            response = musicBrainzApi.searchRecordings(query = fallbackQuery, limit = 7)
        }

        return response.recordings.take(5).mapNotNull { rec ->
            if (rec.title.isBlank()) return@mapNotNull null
            val artist = rec.artistCredit.joinToString("") { credit ->
                (credit.name.orEmpty()) + (credit.joinphrase.orEmpty())
            }.trim().ifBlank { "Unknown Artist" }

            // Prefer official releases with full YYYY-MM-DD dates over bootlegs/undated promos
            val primaryRelease = rec.releases
                .sortedWith(
                    compareByDescending<MbReleaseStubDto> { it.status.equals("Official", ignoreCase = true) }
                        .thenByDescending { (it.date?.length ?: 0) >= 10 }
                        .thenBy { it.date.orEmpty().ifBlank { "9999-99-99" } }
                )
                .firstOrNull()

            val album = primaryRelease?.title?.trim()?.ifBlank { rec.title } ?: rec.title
            val releaseDate = pickMorePreciseDate(primaryRelease?.date, rec.firstReleaseDate)
            val year = extractYear(releaseDate)
            val trackNum = primaryRelease?.media
                ?.firstOrNull()
                ?.track
                ?.firstOrNull()
                ?.number
                ?.toIntOrNull()

            val publisher = if (primaryRelease != null && primaryRelease.id.isNotBlank()) {
                runCatching {
                    val detail = musicBrainzApi.getReleaseDetails(primaryRelease.id)
                    detail.labelInfo.firstOrNull { !it.label?.name.isNullOrBlank() }?.label?.name?.trim()
                }.getOrNull().orEmpty().ifBlank { "Independent" }
            } else {
                "Independent"
            }

            val topGenre = rec.tags
                .filter { it.name.isNotBlank() }
                .maxByOrNull { it.count }
                ?.name
                ?.split(" ")
                ?.joinToString(" ") { part -> part.replaceFirstChar { it.uppercase() } }
                ?: "Music"

            val coverUrl = primaryRelease?.id?.takeIf { it.isNotBlank() }?.let {
                "https://coverartarchive.org/release/$it/front-500"
            }

            MetadataSuggestion(
                id = "mb_${rec.id}",
                title = rec.title.trim(),
                artist = artist,
                album = album,
                genre = topGenre,
                publisher = publisher,
                releaseDate = releaseDate,
                releaseYear = year,
                trackNumber = trackNum,
                artworkUrl = coverUrl,
                source = "MusicBrainz"
            )
        }
    }

    private fun buildFieldedMusicBrainzQuery(cleaned: String, hintTitle: String?, hintArtist: String?): String {
        val cleanTitle = hintTitle?.let { cleanSearchQuery(it) }?.takeIf { it.isNotBlank() }
        val cleanArtist = hintArtist?.trim()?.takeIf { it.isNotBlank() && !it.equals("Unknown Artist", ignoreCase = true) }
        return if (cleanTitle != null && cleanArtist != null && cleaned.contains(cleanTitle, ignoreCase = true)) {
            "recording:\"$cleanTitle\" AND artist:\"$cleanArtist\""
        } else {
            cleaned
        }
    }

    private fun computeAccuracyScore(
        suggestion: MetadataSuggestion,
        query: String,
        hintTitle: String?,
        hintArtist: String?
    ): Int {
        var score = 42
        val normQuery = normalizeCompare(query)
        val normTitle = normalizeCompare(suggestion.title)
        val normArtist = normalizeCompare(suggestion.artist)

        if (hintTitle != null && normalizeCompare(hintTitle) == normTitle) {
            score += 24
        } else if (normQuery.contains(normTitle) && normTitle.length >= 3) {
            score += 18
        }

        if (hintArtist != null && !hintArtist.equals("Unknown Artist", ignoreCase = true)) {
            val nhArtist = normalizeCompare(hintArtist)
            if (nhArtist == normArtist) score += 20
            else if (normArtist.contains(nhArtist) || nhArtist.contains(normArtist)) score += 12
        } else if (normQuery.contains(normArtist) && normArtist.length >= 3) {
            score += 14
        }

        if (!suggestion.artworkUrl.isNullOrBlank()) score += 6
        if (suggestion.publisher.isNotBlank() && suggestion.publisher != "Independent") score += 6
        if (suggestion.releaseDate.length >= 10) score += 5
        if (suggestion.source.contains("Verified") || suggestion.source.contains("Yandex Music")) score += 5

        return score.coerceIn(50, 99)
    }

    private fun pickMorePreciseDate(first: String?, second: String?): String {
        val a = first.orEmpty().trim()
        val b = second.orEmpty().trim()
        return when {
            a.length >= 10 -> a.take(10)
            b.length >= 10 -> b.take(10)
            a.length >= b.length -> a
            else -> b
        }
    }

    private fun normalizeCompare(value: String): String {
        return value.lowercase().replace(Regex("[^a-z0-9]"), "")
    }

    companion object {
        fun cleanSearchQuery(raw: String): String {
            return raw
                .replace(Regex("\\.(mp3|flac|wav|m4a|ogg|aac)$", RegexOption.IGNORE_CASE), "")
                .replace(Regex("^\\d{1,3}\\s*[-._]\\s*"), "")
                .replace(Regex("[_]+"), " ")
                .replace(Regex("\\s*\\((official|audio|hd|flac|wav|hq|remaster|lyrics).*?\\)", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s*\\[.*?]"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        fun extractYear(dateString: String?): Int? {
            if (dateString.isNullOrBlank()) return null
            return Regex("\\b(19\\d{2}|20\\d{2})\\b").find(dateString)?.value?.toIntOrNull()
        }

        private fun cleanCopyrightToPublisher(copyright: String?): String? {
            if (copyright.isNullOrBlank()) return null
            val cleaned = copyright
                .replace(Regex("^[℗©(P)(C)\\s\\d,-]+"), "")
                .trim()
            return cleaned.takeIf { it.isNotBlank() }
        }
    }
}
