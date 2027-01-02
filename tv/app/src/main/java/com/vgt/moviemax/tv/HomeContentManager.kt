package com.vgt.moviemax.tv

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

object HomeContentManager {
    private const val TAG = "HomeContentManager"
    private const val HOME_CACHE_TTL_MS = 10 * 60_000L
    private const val LIVE_MATCHES_CACHE_TTL_MS = 45_000L

    private var cachedLiveMatches: List<Movie>? = null
    private var cachedLiveMatchesAtMs = 0L

    private var cachedHomeResponse: HomeResponse? = null
    private var cachedHomeAtMs = 0L

    suspend fun fetchHomeContent(forceRefresh: Boolean = false): HomeResponse? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cachedHomeResponse?.takeIf { now - cachedHomeAtMs < HOME_CACHE_TTL_MS }?.let {
                Log.d(TAG, "Home cache hit")
                return@withContext it
            }
        }
        if (!TmdbBrowseClient.isConfigured()) {
            Log.e(TAG, "TMDB API key missing — set it in Profile → TMDB API key")
            return@withContext null
        }
        val response = TmdbBrowseClient.fetchHomeResponse()
        if (response == null) {
            Log.e(TAG, "TMDB homepage failed — not using MovieMax API for home")
            return@withContext null
        }
        cachedHomeResponse = response
        cachedHomeAtMs = now
        response
    }

    suspend fun fetchFreshHomeSnapshot(context: Context): HomeSnapshot = coroutineScope {
        val homeDeferred = async { fetchHomeContent(forceRefresh = true) }
        val liveDeferred = async { fetchLiveMatches(context, forceRefresh = true) }
        val continueDeferred = async { LocalContentStore.fetchContinueWatching(context) }
        val historyDeferred = async { LocalContentStore.fetchWatchHistory(context) }
        HomeSnapshot(
            homeResponse = homeDeferred.await(),
            liveMatches = liveDeferred.await(),
            continueWatching = continueDeferred.await(),
            watchHistory = historyDeferred.await(),
            savedAtMs = System.currentTimeMillis(),
        )
    }

    fun seedMemoryCache(snapshot: HomeSnapshot) {
        snapshot.homeResponse?.let {
            cachedHomeResponse = it
            cachedHomeAtMs = snapshot.savedAtMs
        }
        if (snapshot.liveMatches.isNotEmpty()) {
            cachedLiveMatches = snapshot.liveMatches
            cachedLiveMatchesAtMs = snapshot.savedAtMs
        }
    }

    fun clearHomeCache(context: Context) {
        cachedHomeResponse = null
        cachedHomeAtMs = 0L
        try {
            HomeCacheStore.clear(context)
        } catch (error: Exception) {
            Log.w(TAG, "Home cache clear failed", error)
        }
    }

    suspend fun fetchLiveMatches(context: Context, forceRefresh: Boolean = false): List<Movie> =
        withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cachedLiveMatches?.takeIf { now - cachedLiveMatchesAtMs < LIVE_MATCHES_CACHE_TTL_MS }?.let {
                Log.d(TAG, "Live matches cache hit")
                return@withContext it
            }
        }

        val deviceMatches = try {
            LiveSportsClient.fetchMatches(context)
        } catch (error: Exception) {
            Log.w(TAG, "Direct live sports fetch failed", error)
            emptyList()
        }
        if (deviceMatches.isEmpty()) {
            cachedLiveMatches = emptyList()
            cachedLiveMatchesAtMs = now
            return@withContext emptyList()
        }
        cacheLiveMatches(now, deviceMatches)
    }

    private fun cacheLiveMatches(fetchedAtMs: Long, responses: List<LiveMatchResponse>): List<Movie> {
        val movies = responses
            .asSequence()
            .filter { !it.streamUrl.isNullOrBlank() }
            .map { mapLiveMatchToMovie(it) }
            .toList()
        cachedLiveMatches = movies
        cachedLiveMatchesAtMs = fetchedAtMs
        Log.i(TAG, "Live matches on device: ${movies.size}")
        return movies
    }

    /** In-memory detail cache — cleared when the app process exits. */
    private val detailsCache = ConcurrentHashMap<String, Movie>()
    private val moreLikeThisCache = ConcurrentHashMap<String, List<Movie>>()

    fun peekCachedDetails(movie: Movie): Movie? {
        val key = cacheKey(movie) ?: return null
        return detailsCache[key]?.let { mergeCachedDetails(it, movie) }
    }

    fun peekCachedMoreLikeThis(movie: Movie): List<Movie>? {
        val key = cacheKey(movie) ?: return null
        return moreLikeThisCache[key]
    }

    suspend fun fetchDetails(movie: Movie): Movie? = withContext(Dispatchers.IO) {
        cacheKey(movie)?.let { key ->
            detailsCache[key]?.let { cached ->
                Log.d(TAG, "Details cache hit: ${movie.subjectId ?: movie.detailPath}")
                return@withContext mergeCachedDetails(cached, movie)
            }
        }

        val tmdbId = movie.tmdbId ?: parseTmdbSubjectId(movie.subjectId)
        if (tmdbId != null) {
            val isTv = (movie.subjectType ?: 1) != 1
            TmdbBrowseClient.fetchDetailsResponse(tmdbId, isTv)?.let { response ->
                val detailed = mapDetailsToMovie(movie, response)
                if (detailed != null) {
                    cacheKey(detailed)?.let { detailsCache[it] = detailed }
                    return@withContext detailed
                }
            }
        }
        null
    }

    /**
     * Fills episode titles / stills / overviews for one season when details only had counts
     * (common for TMDB show-level responses).
     */
    suspend fun enrichSeasonEpisodes(movie: Movie, seasonNumber: Int): Movie = withContext(Dispatchers.IO) {
        val season = movie.seasons.firstOrNull { it.season == seasonNumber } ?: return@withContext movie
        if (season.episodes.any { !it.name.isNullOrBlank() || !it.stillUrl.isNullOrBlank() }) {
            return@withContext movie
        }
        val tmdbId = movie.tmdbId ?: parseTmdbSubjectId(movie.subjectId) ?: return@withContext movie
        val episodes = TmdbBrowseClient.fetchSeasonEpisodes(tmdbId, seasonNumber)
        if (episodes.isEmpty()) return@withContext movie

        val updatedSeasons = ArrayList(
            movie.seasons.map { existing ->
                if (existing.season != seasonNumber) existing
                else existing.copy(
                    episodeCount = maxOf(existing.episodeCount, episodes.size),
                    episodes = ArrayList(episodes),
                )
            },
        )
        val updated = movie.copy(seasons = updatedSeasons)
        cacheKey(updated)?.let { detailsCache[it] = updated }
        updated
    }

    data class AlternatePlaybackSources(
        val sources: List<MovieVideoSource> = emptyList(),
        val captions: List<MovieCaption> = emptyList(),
    )

    suspend fun fetchPlayableMovie(
        context: Context,
        movie: Movie,
        preferredProvider: String? = null,
    ): Movie? = withContext(Dispatchers.IO) {
        try {
            val request = playbackRequest(movie) ?: return@withContext null
            val preferred = preferredProvider?.trim()?.lowercase()?.takeIf { it.isNotBlank() }

            if (request.tmdbId == null) {
                return@withContext fetchMovieBoxMovie(context, movie, request)
                    ?.withSelectedSource(preferred)
            }

            suspend fun shegu() = fetchSheguMovie(movie, request)
            suspend fun vixSrc() = fetchVixSrcMovie(movie, request)
            suspend fun vidNest() = fetchVidNestMovie(movie, request)
            suspend fun movieBox() = fetchMovieBoxMovie(context, movie, request)

            val loaded = when (preferred) {
                MovieVideoSource.PROVIDER_SHEGU -> {
                    shegu() ?: vixSrc() ?: vidNest() ?: movieBox()
                }
                MovieVideoSource.PROVIDER_MOVIEBOX -> {
                    movieBox() ?: supervisorScope {
                        val sheguDeferred = async { runCatching { shegu() }.getOrNull() }
                        val vixDeferred = async { runCatching { vixSrc() }.getOrNull() }
                        val vidNestDeferred = async { runCatching { vidNest() }.getOrNull() }
                        mergePlaybackMovies(
                            vidNestDeferred.await(),
                            mergePlaybackMovies(vixDeferred.await(), sheguDeferred.await()),
                        )
                    }
                }
                MovieVideoSource.PROVIDER_VIXSRC -> {
                    vixSrc() ?: vidNest() ?: movieBox() ?: shegu()
                }
                MovieVideoSource.PROVIDER_VIDNEST -> {
                    vidNest() ?: vixSrc() ?: movieBox() ?: shegu()
                }
                else -> {
                    // VX first (fast), then VidNest, MovieBox, CJ last.
                    vixSrc() ?: vidNest() ?: movieBox() ?: shegu()
                }
            }
            loaded?.withSelectedSource(preferred)
        } catch (e: Exception) {
            Log.e(TAG, "fetchPlayableMovie failed", e)
            null
        }
    }

    /**
     * Extra provider qualities for the picker. Does not change the playing URL.
     * Each provider is fetched independently; [onPartial] is invoked as soon as each
     * provider returns so the UI can update without waiting for the slowest one.
     */
    suspend fun fetchAlternateSources(
        context: Context,
        movie: Movie,
        onPartial: (suspend (AlternatePlaybackSources) -> Unit)? = null,
    ): AlternatePlaybackSources =
        withContext(Dispatchers.IO) {
            val request = playbackRequest(movie) ?: return@withContext AlternatePlaybackSources()
            val hasShegu = movie.hasProvider(MovieVideoSource.PROVIDER_SHEGU)
            val hasVixSrc = movie.hasProvider(MovieVideoSource.PROVIDER_VIXSRC)
            val hasVidNest = movie.hasProvider(MovieVideoSource.PROVIDER_VIDNEST)
            val hasMovieBox = movie.hasProvider(MovieVideoSource.PROVIDER_MOVIEBOX)
            if (hasShegu && hasVixSrc && hasVidNest && hasMovieBox && movie.captions.isNotEmpty()) {
                return@withContext AlternatePlaybackSources()
            }

            val existingUrls = movie.videoSources.map { it.url }.toMutableSet()
            val collectedSources = mutableListOf<MovieVideoSource>()
            val collectedCaptions = mutableListOf<MovieCaption>()
            val gate = Any()

            suspend fun ingest(extra: Movie?) {
                if (extra == null) return
                val batch = synchronized(gate) {
                    val sources = extra.videoSources.filter { existingUrls.add(it.url) }
                    val captions = extra.captions
                    if (sources.isEmpty() && captions.isEmpty()) return
                    collectedSources += sources
                    val mergedCaps = mergeCaptions(collectedCaptions, captions)
                    collectedCaptions.clear()
                    collectedCaptions.addAll(mergedCaps)
                    AlternatePlaybackSources(sources = sources, captions = captions)
                }
                onPartial?.invoke(batch)
            }

            supervisorScope {
                val jobs = buildList {
                    if (hasShegu && movie.captions.isEmpty() && request.tmdbId != null) {
                        add(
                            async {
                                val caps = runCatching {
                                    SheguClient.fetchCaptions(
                                        tmdbId = request.tmdbId,
                                        tv = !request.isMovie,
                                        season = request.season,
                                        episode = request.episode,
                                    )
                                }.getOrDefault(emptyList())
                                if (caps.isEmpty()) return@async
                                val batch = AlternatePlaybackSources(
                                    captions = caps.map { track ->
                                        MovieCaption(
                                            url = track.url,
                                            language = track.language,
                                            languageName = track.languageName,
                                            provider = MovieVideoSource.PROVIDER_SHEGU,
                                        )
                                    },
                                )
                                synchronized(gate) {
                                    val mergedCaps = mergeCaptions(collectedCaptions, batch.captions)
                                    collectedCaptions.clear()
                                    collectedCaptions.addAll(mergedCaps)
                                }
                                onPartial?.invoke(batch)
                            },
                        )
                    }
                    if (!hasShegu) {
                        add(async { ingest(runCatching { fetchSheguMovie(movie, request) }.getOrNull()) })
                    }
                    if (!hasVixSrc) {
                        add(async { ingest(runCatching { fetchVixSrcMovie(movie, request) }.getOrNull()) })
                    }
                    if (!hasVidNest) {
                        add(async { ingest(runCatching { fetchVidNestMovie(movie, request) }.getOrNull()) })
                    }
                    if (!hasMovieBox) {
                        add(
                            async {
                                ingest(
                                    runCatching { fetchMovieBoxMovie(context, movie, request) }
                                        .getOrNull(),
                                )
                            },
                        )
                    }
                }
                jobs.forEach { it.await() }
            }

            val result = synchronized(gate) {
                AlternatePlaybackSources(
                    sources = collectedSources.distinctBy { it.url },
                    captions = collectedCaptions.toList(),
                )
            }
            Log.i(
                TAG,
                "alternate sources tmdb=${request.tmdbId} added=${result.sources.size} " +
                    "captions=${result.captions.size}",
            )
            result
        }

    fun selectPreferredSource(
        sources: List<MovieVideoSource>,
        preferredProvider: String? = null,
        preferredResolution: String? = null,
    ): MovieVideoSource? {
        if (sources.isEmpty()) return null
        val provider = preferredProvider?.trim()?.takeIf { it.isNotBlank() }
        val fromProvider = if (provider != null) {
            sources.filter { it.provider.equals(provider, ignoreCase = true) }
        } else {
            emptyList()
        }
        val pool = fromProvider.ifEmpty { sources }
        val byResolution = preferredResolution?.trim()?.takeIf { it.isNotBlank() }?.let { resolution ->
            pool.firstOrNull { it.resolution.equals(resolution, ignoreCase = true) }
        }
        return byResolution
            ?: pool.maxByOrNull { scorePlaybackSource(it) }
            ?: pool.firstOrNull()
    }

    /** Prefer VX, then MB; CJ is the fallback. Favor 720–1080 HLS. */
    private fun scorePlaybackSource(source: MovieVideoSource): Int {
        var value = when (source.provider.lowercase()) {
            MovieVideoSource.PROVIDER_VIXSRC -> 1_000
            MovieVideoSource.PROVIDER_VIDNEST -> 950
            MovieVideoSource.PROVIDER_MOVIEBOX -> 900
            MovieVideoSource.PROVIDER_SHEGU -> 200
            else -> 100
        }
        if (source.isM3u8) {
            value += if (source.provider.equals(MovieVideoSource.PROVIDER_MOVIEBOX, true)) 40 else 300
        } else if (source.provider.equals(MovieVideoSource.PROVIDER_MOVIEBOX, true)) {
            value += 280
        }
        val height = source.qualityHeight() ?: 720
        value += when {
            height in 720..1080 -> 140
            height in 1 until 720 -> 80
            height > 1080 -> if (source.provider.equals(MovieVideoSource.PROVIDER_MOVIEBOX, true)) -40 else 40
            else -> 0
        }
        if (source.resolution.equals("auto", ignoreCase = true)) value += 120
        return value
    }

    private fun movieFromVixSrc(
        movie: Movie,
        playlist: VixSrcClient.PlaylistResult,
        season: Int,
        episode: Int,
        isMovie: Boolean,
    ): Movie {
        val headers = hashMapOf(
            "Referer" to playlist.referer,
            "User-Agent" to VixSrcClient.USER_AGENT,
        )
        // Always play the master playlist — variant URLs are video-only renditions without audio.
        val masterUrl = playlist.playlistUrl
        val sources = if (playlist.variants.isNotEmpty()) {
            playlist.variants.map { variant ->
                MovieVideoSource(
                    url = masterUrl,
                    resolution = variant.resolution,
                    size = variant.bandwidth,
                    isM3u8 = true,
                    headers = HashMap(headers),
                    provider = MovieVideoSource.PROVIDER_VIXSRC,
                )
            }
        } else {
            listOf(
                MovieVideoSource(
                    url = masterUrl,
                    resolution = "auto",
                    size = 0L,
                    isM3u8 = true,
                    headers = HashMap(headers),
                    provider = MovieVideoSource.PROVIDER_VIXSRC,
                )
            )
        }
        val captions = playlist.captions.map { track ->
            MovieCaption(
                url = track.url,
                language = track.language,
                languageName = track.languageName,
                provider = MovieVideoSource.PROVIDER_VIXSRC,
            )
        }
        val audioTracks = playlist.audioTracks.map { track ->
            MovieAudioTrack(
                language = track.language,
                languageName = track.languageName,
                isDefault = track.isDefault,
                provider = MovieVideoSource.PROVIDER_VIXSRC,
            )
        }
        return movie.copy(
            videoUrl = masterUrl,
            streamHeaders = HashMap(headers),
            videoSources = ArrayList(sources),
            captions = ArrayList(captions),
            audioTracks = ArrayList(audioTracks),
            currentSeason = season,
            currentEpisode = episode,
            currentSeasonEpisodeCount = if (isMovie) null else movie.currentSeasonEpisodeCount
                ?: movie.seasons.firstOrNull { it.season == season }?.episodeCount
                ?: movie.firstSeasonEpisodeCount,
        )
    }

    private data class PlaybackRequest(
        val subjectId: String?,
        val tmdbId: Int?,
        val isMovie: Boolean,
        val season: Int,
        val episode: Int,
    )

    private fun playbackRequest(movie: Movie): PlaybackRequest? {
        val subjectId = movie.subjectId ?: movie.id.takeIf { it > 0 }?.toString()
        val tmdbId = movie.tmdbId ?: parseTmdbSubjectId(subjectId)
        if (subjectId.isNullOrBlank() && tmdbId == null) return null
        val isMovie = movie.subjectType == null || movie.subjectType == 1
        val season = if (isMovie) 0 else movie.currentSeason.takeIf { it > 0 } ?: movie.firstSeason ?: 1
        val episode = if (isMovie) 0 else movie.currentEpisode.takeIf { it > 0 } ?: 1
        return PlaybackRequest(
            subjectId = subjectId ?: tmdbId?.let { "tmdb:$it" },
            tmdbId = tmdbId,
            isMovie = isMovie,
            season = season,
            episode = episode,
        )
    }

    private fun fetchVixSrcMovie(movie: Movie, request: PlaybackRequest): Movie? {
        val tmdbId = request.tmdbId ?: return null
        val playlist = VixSrcClient.fetchPlaylist(
            tmdbId = tmdbId,
            tv = !request.isMovie,
            season = request.season,
            episode = request.episode,
        ) ?: return null
        return movieFromVixSrc(
            movie = movie,
            playlist = playlist,
            season = request.season,
            episode = request.episode,
            isMovie = request.isMovie,
        )
    }

    private fun fetchSheguMovie(movie: Movie, request: PlaybackRequest): Movie? {
        val tmdbId = request.tmdbId ?: return null
        val playlist = SheguClient.fetchPlaylist(
            tmdbId = tmdbId,
            tv = !request.isMovie,
            season = request.season,
            episode = request.episode,
        ) ?: return null
        return movieFromShegu(
            movie = movie,
            playlist = playlist,
            season = request.season,
            episode = request.episode,
            isMovie = request.isMovie,
        )
    }

    private fun movieFromShegu(
        movie: Movie,
        playlist: SheguClient.Playlist,
        season: Int,
        episode: Int,
        isMovie: Boolean,
    ): Movie {
        val headers = HashMap(SheguClient.playbackHeaders(playlist.referer))
        val masterUrl = playlist.playlistUrl
        val sources = buildList {
            add(
                MovieVideoSource(
                    url = masterUrl,
                    resolution = "auto",
                    size = 0L,
                    isM3u8 = true,
                    headers = HashMap(headers),
                    provider = MovieVideoSource.PROVIDER_SHEGU,
                ),
            )
            playlist.variants.forEach { variant ->
                add(
                    MovieVideoSource(
                        url = masterUrl,
                        resolution = variant.resolution,
                        size = variant.bandwidth,
                        isM3u8 = true,
                        headers = HashMap(headers),
                        provider = MovieVideoSource.PROVIDER_SHEGU,
                    ),
                )
            }
        }
        val captions = playlist.captions.map { track ->
            MovieCaption(
                url = track.url,
                language = track.language,
                languageName = track.languageName,
                provider = MovieVideoSource.PROVIDER_SHEGU,
            )
        }
        return movie.copy(
            videoUrl = masterUrl,
            streamHeaders = HashMap(headers),
            videoSources = ArrayList(sources),
            captions = ArrayList(captions),
            audioTracks = arrayListOf(),
            currentSeason = season,
            currentEpisode = episode,
            currentSeasonEpisodeCount = if (isMovie) null else movie.currentSeasonEpisodeCount
                ?: movie.seasons.firstOrNull { it.season == season }?.episodeCount
                ?: movie.firstSeasonEpisodeCount,
        )
    }

    private fun fetchVidNestMovie(movie: Movie, request: PlaybackRequest): Movie? {
        val tmdbId = request.tmdbId ?: return null
        val playlist = VidNestClient.fetchPlaylist(
            tmdbId = tmdbId,
            tv = !request.isMovie,
            season = request.season,
            episode = request.episode,
        ) ?: return null
        return movieFromVidNest(
            movie = movie,
            playlist = playlist,
            season = request.season,
            episode = request.episode,
            isMovie = request.isMovie,
        )
    }

    private fun movieFromVidNest(
        movie: Movie,
        playlist: VidNestClient.Playlist,
        season: Int,
        episode: Int,
        isMovie: Boolean,
    ): Movie {
        val headers = HashMap(VidNestClient.playbackHeaders())
        val masterUrl = playlist.playlistUrl
        val sources = buildList {
            add(
                MovieVideoSource(
                    url = masterUrl,
                    resolution = "auto",
                    size = 0L,
                    isM3u8 = true,
                    headers = HashMap(headers),
                    provider = MovieVideoSource.PROVIDER_VIDNEST,
                ),
            )
            playlist.variants.forEach { variant ->
                add(
                    MovieVideoSource(
                        url = masterUrl,
                        resolution = variant.resolution,
                        size = variant.bandwidth,
                        isM3u8 = true,
                        headers = HashMap(headers),
                        provider = MovieVideoSource.PROVIDER_VIDNEST,
                    ),
                )
            }
        }
        val captions = playlist.captions.map { track ->
            MovieCaption(
                url = track.url,
                language = track.language,
                languageName = track.languageName,
                provider = MovieVideoSource.PROVIDER_VIDNEST,
            )
        }
        return movie.copy(
            videoUrl = masterUrl,
            streamHeaders = HashMap(headers),
            videoSources = ArrayList(sources),
            captions = ArrayList(captions),
            audioTracks = arrayListOf(),
            currentSeason = season,
            currentEpisode = episode,
            currentSeasonEpisodeCount = if (isMovie) null else movie.currentSeasonEpisodeCount
                ?: movie.seasons.firstOrNull { it.season == season }?.episodeCount
                ?: movie.firstSeasonEpisodeCount,
        )
    }

    private suspend fun fetchMovieBoxMovie(
        context: Context,
        movie: Movie,
        request: PlaybackRequest,
    ): Movie? {
        val result = MovieBoxClient.fetchMediaFiles(
            subjectId = request.subjectId,
            tmdbId = request.tmdbId,
            tv = !request.isMovie,
            season = request.season,
            episode = request.episode,
        ) ?: return null
        val sources = result.sources
        val defaultSource = selectDefaultVideoSource(sources) ?: return null
        return movie.copy(
            videoUrl = defaultSource.url,
            streamHeaders = defaultSource.headers?.let { headers -> HashMap(headers) },
            videoSources = ArrayList(sources),
            captions = ArrayList(result.captions),
            audioTracks = arrayListOf(),
            currentSeason = request.season,
            currentEpisode = request.episode,
            currentSeasonEpisodeCount = if (request.isMovie) {
                null
            } else {
                movie.currentSeasonEpisodeCount
                    ?: movie.seasons.firstOrNull { it.season == request.season }?.episodeCount
                    ?: movie.firstSeasonEpisodeCount
            },
        )
    }

    private fun Movie.withSelectedSource(
        preferredProvider: String?,
        preferredResolution: String? = null,
    ): Movie {
        val source = selectPreferredSource(videoSources, preferredProvider, preferredResolution)
            ?: return this
        return copy(
            videoUrl = source.url,
            streamHeaders = source.headers?.let { headers -> HashMap(headers) },
        )
    }

    private fun Movie.hasProvider(provider: String): Boolean {
        return videoSources.any { it.provider.equals(provider, ignoreCase = true) }
    }

    private fun mergePlaybackMovies(primary: Movie?, extra: Movie?): Movie? {
        if (primary == null) return extra
        if (extra == null) return primary

        val urls = primary.videoSources.map { it.url }.toSet()
        val sources = ArrayList(primary.videoSources)
        extra.videoSources.filter { it.url !in urls }.forEach { sources.add(it) }
        return primary.copy(
            videoSources = sources,
            captions = mergeCaptions(primary.captions, extra.captions),
        )
    }

    private fun mergeCaptions(
        primary: List<MovieCaption>,
        extra: List<MovieCaption>,
    ): ArrayList<MovieCaption> {
        val merged = ArrayList<MovieCaption>()
        val seen = mutableSetOf<String>()
        (primary + extra).forEach { caption ->
            val key = caption.url.ifBlank {
                "${caption.language.lowercase()}|${caption.languageName.lowercase()}"
            }
            if (seen.add(key)) merged.add(caption)
        }
        return merged
    }

    private fun selectDefaultVideoSource(sources: List<MovieVideoSource>): MovieVideoSource? {
        if (sources.isEmpty()) return null

        // Prefer progressive over HLS when both exist, then pick the highest quality.
        val progressive = sources.filter { source -> !source.isM3u8 }
        val candidates = progressive.ifEmpty { sources }

        return candidates.maxWithOrNull(
            compareBy<MovieVideoSource> { it.qualityRank() }
                .thenBy { it.size }
        ) ?: sources.first()
    }

    private fun MovieVideoSource.qualityRank(): Int {
        return resolution.toIntOrNull()
            ?: Regex("\\d+").find(resolution)?.value?.toIntOrNull()
            ?: 0
    }

    suspend fun fetchFilteredContent(
        channelId: Int,
        page: Int = 1,
        perPage: Int = 24,
        genre: String? = null,
        country: String? = null,
        year: String? = null,
    ): FilterPageResult = withContext(Dispatchers.IO) {
        TmdbBrowseClient.fetchFilterPageResult(
            channelId = channelId,
            page = page,
            perPage = perPage,
            genre = genre,
            country = country,
            year = year,
        ) ?: FilterPageResult(items = emptyList(), hasMore = false)
    }

    suspend fun fetchMoreLikeThis(movie: Movie): List<Movie> = withContext(Dispatchers.IO) {
        cacheKey(movie)?.let { key ->
            moreLikeThisCache[key]?.let { cached ->
                Log.d(TAG, "More-like-this cache hit: $key")
                return@withContext cached
            }
        }

        val tmdbId = movie.tmdbId ?: parseTmdbSubjectId(movie.subjectId)
            ?: return@withContext emptyList()
        val isTv = (movie.subjectType ?: 1) != 1
        val result = TmdbBrowseClient.fetchSimilar(tmdbId, isTv)
            .filter { it.subjectId != movie.subjectId }
        cacheKey(movie)?.let { moreLikeThisCache[it] = result }
        result
    }

    suspend fun searchMovies(
        query: String,
        page: Int = 1,
        perPage: Int = 24,
    ): List<Movie> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return@withContext emptyList()
        TmdbBrowseClient.searchMovies(cleanQuery, page, perPage) ?: emptyList()
    }

    /** Autocomplete titles — TMDB multi-search. */
    suspend fun fetchSearchSuggestions(
        keyword: String,
        perPage: Int = 10,
    ): List<String> = withContext(Dispatchers.IO) {
        TmdbBrowseClient.searchSuggestionTitles(keyword, perPage) ?: emptyList()
    }

    /** Idle-state popular titles — TMDB trending. */
    suspend fun fetchPopularSearches(): List<String> = withContext(Dispatchers.IO) {
        TmdbBrowseClient.fetchTrendingSearchTitles() ?: emptyList()
    }

    fun mapToMovie(subject: Subject): Movie {
        return Movie().apply {
            id = subject.subjectId?.toLongOrNull() ?: (subject.title ?: "").hashCode().toLong()
            subjectId = subject.subjectId
            tmdbId = subject.tmdbId ?: parseTmdbSubjectId(subject.subjectId)
            title = TitleUtils.cleanTitle(subject.title) ?: "No Title"
            description = subject.description
            cardImageUrl = subject.cover?.url
            backgroundImageUrl = subject.cover?.url
            studio = subject.genre?.joinToString(", ")
            detailPath = subject.detailPath
            releaseDate = subject.releaseDate
            durationSeconds = subject.durationSeconds ?: subject.duration
            rating = subject.imdbRatingValue ?: subject.imdbRate
            countryName = subject.countryName
            subjectType = subject.subjectType
            videoUrl = null
        }
    }

    fun mapBannerToMovie(bannerItem: BannerItem): Movie {
        val movie = bannerItem.subject?.let { mapToMovie(it) } ?: Movie()
        return movie.apply {
            subjectId = subjectId ?: bannerItem.subjectId
            title = TitleUtils.cleanTitle(bannerItem.title) ?: TitleUtils.cleanTitle(title) ?: title
            cardImageUrl = bannerItem.image?.url ?: cardImageUrl
            backgroundImageUrl = bannerItem.image?.url ?: backgroundImageUrl
            detailPath = detailPath ?: bannerItem.detailPath
        }
    }

    private fun parseTmdbSubjectId(subjectId: String?): Int? {
        val trimmed = subjectId?.trim().orEmpty()
        if (!trimmed.startsWith("tmdb:", ignoreCase = true)) return null
        return trimmed.substringAfter(':').toIntOrNull()
    }

    private fun mapLiveMatchToMovie(match: LiveMatchResponse): Movie {
        val headers = hashMapOf<String, String>().apply {
            match.referrer?.takeIf { it.isNotBlank() }?.let { put("Referer", it) }
            match.origin?.takeIf { it.isNotBlank() }?.let { put("Origin", it) }
            match.userAgent?.takeIf { it.isNotBlank() }?.let { put("User-Agent", it) }
            match.cookie?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
        }
        val title = match.title?.takeIf { it.isNotBlank() } ?: "Live Sports"
        return Movie(
            id = match.id?.hashCode()?.toLong() ?: title.hashCode().toLong(),
            subjectId = match.id,
            title = title,
            description = listOfNotNull(
                match.league?.takeIf { it.isNotBlank() },
                match.time?.takeIf { it.isNotBlank() },
                match.scheduledTime?.takeIf { it.isNotBlank() }
            ).joinToString(" | ").ifBlank { "Live Sports" },
            backgroundImageUrl = match.thumbnail,
            cardImageUrl = match.thumbnail,
            videoUrl = match.streamUrl.orEmpty(),
            studio = match.league,
            streamHeaders = headers.takeIf { it.isNotEmpty() },
            isLiveStream = true
        )
    }

    private fun mapDetailsToMovie(existingMovie: Movie, response: DetailsResponse?): Movie? {
        val subject = response?.resData?.subject ?: return null
        val metadata = response.resData.metadata
        val seasons = response.resData.resource?.seasons
            ?.mapNotNull {
                val season = it.season ?: return@mapNotNull null
                val episodeCount = it.episodeCount ?: return@mapNotNull null
                if (episodeCount <= 0) return@mapNotNull null
                val mappedEpisodes = ArrayList(
                    (it.episodes ?: emptyList()).mapNotNull { episode ->
                        val number = episode.episode ?: return@mapNotNull null
                        MovieEpisode(
                            episode = number,
                            name = episode.name,
                            overview = episode.overview,
                            stillUrl = episode.stillUrl ?: episode.still?.url,
                        )
                    }
                )
                MovieSeason(season, episodeCount, mappedEpisodes)
            }
            ?.sortedBy { it.season }
            ?: emptyList()
        val firstSeason = seasons.firstOrNull()
        val firstSeasonNumber = firstSeason?.season
        val firstSeasonEpisodeCount = firstSeason?.episodeCount
        val currentSeason = existingMovie.currentSeason.takeIf { it > 0 } ?: firstSeasonNumber ?: 0
        val currentSeasonEpisodeCount = seasons.firstOrNull { it.season == currentSeason }?.episodeCount

        val castNames = response.resData.stars
            ?.mapNotNull { it.name?.takeIf(String::isNotBlank) }
            ?: emptyList()
        val genres = subject.genre?.filter { it.isNotBlank() } ?: emptyList()

        return existingMovie.copy(
            id = subject.subjectId?.toLongOrNull() ?: existingMovie.id,
            subjectId = subject.subjectId ?: existingMovie.subjectId,
            title = TitleUtils.cleanTitle(subject.title ?: metadata?.title)
                ?: TitleUtils.cleanTitle(existingMovie.title)
                ?: existingMovie.title,
            description = subject.description ?: metadata?.description ?: existingMovie.description,
            // Keep browse covers when details returns CDN poster URLs that often 404 on TV.
            cardImageUrl = ImageRequests.preferImageUrl(
                existingMovie.cardImageUrl,
                subject.cover?.url,
                metadata?.image,
            ),
            backgroundImageUrl = ImageRequests.preferImageUrl(
                subject.backdrop?.url,
                existingMovie.backgroundImageUrl,
                existingMovie.cardImageUrl,
                subject.cover?.url,
                metadata?.image,
            ),
            logoUrl = subject.logo?.url ?: existingMovie.logoUrl,
            tagline = subject.tagline ?: existingMovie.tagline,
            studio = genres.joinToString(", ").takeIf { it.isNotBlank() } ?: existingMovie.studio,
            genres = if (genres.isNotEmpty()) ArrayList(genres) else existingMovie.genres,
            castNames = if (castNames.isNotEmpty()) ArrayList(castNames) else existingMovie.castNames,
            detailPath = subject.detailPath ?: existingMovie.detailPath,
            releaseDate = subject.releaseDate ?: existingMovie.releaseDate,
            durationSeconds = subject.durationSeconds ?: subject.duration ?: existingMovie.durationSeconds,
            rating = subject.imdbRatingValue ?: subject.imdbRate ?: existingMovie.rating,
            countryName = subject.countryName ?: existingMovie.countryName,
            trailerUrl = subject.trailer?.videoAddress?.url ?: existingMovie.trailerUrl,
            subjectType = subject.subjectType ?: existingMovie.subjectType,
            tmdbId = subject.tmdbId ?: parseTmdbSubjectId(subject.subjectId) ?: existingMovie.tmdbId,
            firstSeason = firstSeasonNumber ?: existingMovie.firstSeason,
            firstSeasonEpisodeCount = firstSeasonEpisodeCount ?: existingMovie.firstSeasonEpisodeCount,
            seasons = if (seasons.isNotEmpty()) ArrayList(seasons) else existingMovie.seasons,
            currentSeason = currentSeason,
            currentEpisode = existingMovie.currentEpisode.takeIf { it > 0 } ?: if (firstSeasonNumber != null) 1 else 0,
            currentSeasonEpisodeCount = currentSeasonEpisodeCount
                ?: firstSeasonEpisodeCount
                ?: existingMovie.currentSeasonEpisodeCount
        )
    }

    private fun cacheKey(movie: Movie): String? {
        val subjectId = movie.subjectId?.takeIf { it.isNotBlank() }
        val detailPath = movie.detailPath?.takeIf { it.isNotBlank() }
        return when {
            subjectId != null && detailPath != null -> "$subjectId|$detailPath"
            detailPath != null -> detailPath
            else -> subjectId
        }
    }

    private fun mergeCachedDetails(cached: Movie, existing: Movie): Movie {
        return cached.copy(
            watchProgressSeconds = existing.watchProgressSeconds.takeIf { it > 0 }
                ?: cached.watchProgressSeconds,
            watchDurationSeconds = existing.watchDurationSeconds.takeIf { it > 0 }
                ?: cached.watchDurationSeconds,
            lastWatchedAt = existing.lastWatchedAt ?: cached.lastWatchedAt,
            currentSeason = existing.currentSeason.takeIf { it > 0 } ?: cached.currentSeason,
            currentEpisode = existing.currentEpisode.takeIf { it > 0 } ?: cached.currentEpisode,
            cardImageUrl = existing.cardImageUrl ?: cached.cardImageUrl,
            backgroundImageUrl = cached.backgroundImageUrl ?: existing.backgroundImageUrl,
            logoUrl = cached.logoUrl ?: existing.logoUrl,
            tagline = cached.tagline ?: existing.tagline,
        )
    }

}
