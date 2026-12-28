// AnimeSource.kt — shared contract for the pluggable anime providers.
// Each provider (AnimeWitcher, Anime3rb, Witanime) implements AnimeSource and owns
// its own HTTP client and cookie jar, so one provider failing never touches another.
package com.amine.anime3rbtest.sources

data class SourceSearchItem(
    val title: String,
    val url: String,
    val posterUrl: String?,
    val note: String? = null
)

data class SourceEpisode(
    val number: Int?,
    val title: String,
    // Opaque, provider-specific payload that links() understands.
    val data: String
)

data class SourceAnimeDetails(
    val title: String,
    val url: String,
    val posterUrl: String?,
    val plot: String,
    val tags: List<String>,
    val year: Int?,
    val status: String?,
    val episodes: List<SourceEpisode>
)

enum class PlayKind {
    // Progressive file (mp4/mkv/webm...) playable by ExoPlayer.
    DIRECT,
    // HLS playlist playable by ExoPlayer.
    HLS,
    // A web page / embedded player. Opened in a WebView, not parsed further.
    EMBED
}

data class SourcePlayLink(
    val label: String,
    val url: String,
    val kind: PlayKind,
    val quality: Int?,
    val headers: Map<String, String>,
    // Short server code when the provider has one (AnimeWitcher: PD, MF, MF2, GF...).
    val serverCode: String? = null,
    // The server's own link as the provider published it; what the "copy" button puts on the clipboard.
    val copyUrl: String? = null
)

// A provider can return partial results: links that resolved plus notes for
// the parts that did not (rate limit, one dead server, premium-only entries...).
data class SourceLinksResult(
    val links: List<SourcePlayLink>,
    val notes: List<String>
)

interface AnimeSource {
    val id: String
    val displayName: String

    suspend fun search(query: String): List<SourceSearchItem>
    suspend fun details(url: String): SourceAnimeDetails
    suspend fun links(episode: SourceEpisode): SourceLinksResult
}

open class SourceException(message: String, cause: Throwable? = null) : Exception(message, cause)

// The site answered with a bot-protection challenge. The app does not try to solve it.
class SourceBlockedException(message: String) : SourceException(message)

object SourceRegistry {
    // Exactly three providers. Order is the order shown in the picker.
    val all: List<AnimeSource> by lazy {
        listOf(AnimeWitcherSource(), Anime3rbSource(), WitanimeSource())
    }
}

internal fun classifyUrl(url: String): PlayKind {
    val path = url.substringBefore('?').substringBefore('#').lowercase()
    return when {
        path.endsWith(".m3u8") -> PlayKind.HLS
        path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm") ||
            path.endsWith(".m4v") || path.endsWith(".mov") -> PlayKind.DIRECT
        else -> PlayKind.EMBED
    }
}

internal fun qualityFromLabel(label: String?): Int? =
    label?.filter { it.isDigit() }?.takeIf { it.isNotEmpty() }?.toIntOrNull()