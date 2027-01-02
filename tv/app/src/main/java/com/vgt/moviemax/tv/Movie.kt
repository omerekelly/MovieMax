package com.vgt.moviemax.tv

import java.io.Serializable

/**
 * Movie class represents video entity with title, description, image thumbs and video url.
 */
data class Movie(
    var id: Long = 0,
    var title: String? = null,
    var description: String? = null,
    var backgroundImageUrl: String? = null,
    var cardImageUrl: String? = null,
    var videoUrl: String? = null,
    var studio: String? = null,
    var detailPath: String? = null,
    var releaseDate: String? = null,
    var durationSeconds: Int? = null,
    var rating: Double? = null,
    var countryName: String? = null,
    var trailerUrl: String? = null,
    var subjectId: String? = null,
    var subjectType: Int? = null,
    var firstSeason: Int? = null,
    var firstSeasonEpisodeCount: Int? = null,
    var seasons: ArrayList<MovieSeason> = arrayListOf(),
    var currentSeason: Int = 0,
    var currentEpisode: Int = 0,
    var currentSeasonEpisodeCount: Int? = null,
    var streamHeaders: HashMap<String, String>? = null,
    var videoSources: ArrayList<MovieVideoSource> = arrayListOf(),
    var captions: ArrayList<MovieCaption> = arrayListOf(),
    var audioTracks: ArrayList<MovieAudioTrack> = arrayListOf(),
    var isLiveStream: Boolean = false,
    var isAuthAction: Boolean = false,
    var isLiveSearchAction: Boolean = false,
    var isSubscriptionRequired: Boolean = false,
    var isSignInRequired: Boolean = false,
    var watchProgressSeconds: Int = 0,
    var watchDurationSeconds: Int = 0,
    var lastWatchedAt: String? = null,
    var genres: ArrayList<String> = arrayListOf(),
    var castNames: ArrayList<String> = arrayListOf(),
    var logoUrl: String? = null,
    var tagline: String? = null,
    var tmdbId: Int? = null
) : Serializable {

    val isSeries: Boolean
        get() = (subjectType ?: 1) != 1 && (seasons.isNotEmpty() || (tmdbId != null && (subjectType ?: 1) == 2))

    val seasonCount: Int
        get() = seasons.size

    /** True when there is meaningful progress left to resume (not >90% finished). */
    val isResumable: Boolean
        get() {
            if (watchProgressSeconds <= RESUME_MIN_SECONDS) return false
            val duration = watchDurationSeconds
            if (duration > 0 && watchProgressSeconds.toFloat() >= duration * RESUME_MAX_RATIO) {
                return false
            }
            return true
        }

    override fun toString(): String {
        return "Movie{" +
                "id=" + id +
                ", title='" + title + '\'' +
                ", videoUrl='" + videoUrl + '\'' +
                ", backgroundImageUrl='" + backgroundImageUrl + '\'' +
                ", cardImageUrl='" + cardImageUrl + '\'' +
                '}'
    }

    companion object {
        internal const val serialVersionUID = 727566175075960653L
        const val RESUME_MIN_SECONDS = 60
        const val RESUME_MAX_RATIO = 0.9f
    }
}

data class MovieVideoSource(
    val url: String,
    val resolution: String,
    val size: Long = 0,
    val isM3u8: Boolean = false,
    val headers: HashMap<String, String>? = null,
    val provider: String = "",
) : Serializable {
    fun qualityHeight(): Int? {
        if (resolution.equals("auto", ignoreCase = true)) return null
        val lower = resolution.lowercase()
        if (lower.contains("4k") || lower.contains("uhd")) return 2160
        return resolution.toIntOrNull()
            ?: Regex("(\\d{3,4})").find(resolution)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    fun qualityOnlyLabel(): String {
        if (resolution.equals("auto", ignoreCase = true)) return "Auto"
        val height = qualityHeight()
        return when {
            height != null && height >= 2160 -> "4K"
            height != null -> "${height}p"
            else -> resolution
        }
    }

    fun providerDisplayName(): String? = displayCode(provider)

    fun qualityLabel(): String {
        val name = providerDisplayName()
        return if (name != null) "${qualityOnlyLabel()} · $name" else qualityOnlyLabel()
    }

    companion object {
        const val PROVIDER_SHEGU = "shegu"
        const val PROVIDER_VIXSRC = "vixsrc"
        const val PROVIDER_VIDNEST = "vidnest"
        const val PROVIDER_DULO = "dulo"
        const val PROVIDER_MOVIEBOX = "moviebox"

        fun displayCode(provider: String): String? = when (provider.lowercase()) {
            PROVIDER_SHEGU -> "CJ"
            PROVIDER_VIXSRC -> "VX"
            PROVIDER_VIDNEST -> "VN"
            PROVIDER_MOVIEBOX -> "MB"
            PROVIDER_DULO -> "DL"
            else -> null
        }

        /** Picker order: VX → MB → CJ → VN. */
        fun providerRank(provider: String): Int = when (provider.lowercase()) {
            PROVIDER_VIXSRC -> 0
            PROVIDER_MOVIEBOX -> 1
            PROVIDER_SHEGU -> 2
            PROVIDER_VIDNEST -> 3
            PROVIDER_DULO -> 9
            else -> 9
        }
    }
}

data class MovieCaption(
    val url: String,
    val language: String,
    val languageName: String,
    val provider: String = "",
) : Serializable {
    fun providerDisplayName(): String? = MovieVideoSource.displayCode(provider)
}

data class MovieAudioTrack(
    val language: String,
    val languageName: String,
    val isDefault: Boolean = false,
    val provider: String = "",
) : Serializable

data class MovieSeason(
    val season: Int,
    val episodeCount: Int,
    val episodes: ArrayList<MovieEpisode> = arrayListOf()
) : Serializable {
    fun episode(number: Int): MovieEpisode? = episodes.firstOrNull { it.episode == number }
}

data class MovieEpisode(
    val episode: Int,
    val name: String? = null,
    val overview: String? = null,
    val stillUrl: String? = null
) : Serializable
