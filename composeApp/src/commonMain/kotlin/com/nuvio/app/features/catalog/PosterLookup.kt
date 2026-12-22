package com.nuvio.app.features.catalog

import com.nuvio.app.features.addons.fetchAddonResponseText
import com.nuvio.app.features.home.HomeCatalogParser
import com.nuvio.app.features.home.MetaPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private const val CINEMETA = "https://v3-cinemeta.strem.io/manifest.json"
private val releaseTags = Regex(
    """(?i)\b(s\d{1,2}(e\d{1,3})?|season\s*\d+|(19|20)\d{2}|2160p|1080p|720p|480p|web([ -]?dl|rip)?|blu-?ray|bdrip|hdtv|remux)\b|[(\[]""",
)
private val seriesTag = Regex("""(?i)\b(s\d{1,2}(e\d{1,3})?|season\s*\d+)\b""")
private val lookups = Semaphore(6)

/**
 * Debrid and download catalogs send file names with no artwork, so the poster is looked up by
 * title on Cinemeta. Only an exact title match is used: no picture is better than the wrong one.
 */
internal suspend fun List<MetaPreview>.withLookedUpPosters(): List<MetaPreview> = coroutineScope {
    map { item ->
        async {
            if (!item.poster.isNullOrBlank()) return@async item
            val poster = lookups.withPermit { findPoster(item.name) } ?: return@async item
            item.copy(poster = poster)
        }
    }.awaitAll()
}

private suspend fun findPoster(fileName: String): String? {
    val name = fileName.replace('.', ' ').replace('_', ' ').trim()
    // Searching from 1 keeps titles that are themselves a year, such as "1917".
    val title = releaseTags.find(name, startIndex = 1.coerceAtMost(name.length))
        ?.let { name.substring(0, it.range.first) }
        .orEmpty()
        .ifBlank { name }
        .trim(' ', '-')
    val wanted = title.matchKey()
    if (wanted.isEmpty()) return null
    val types = if (seriesTag.containsMatchIn(name)) listOf("series") else listOf("movie", "series")
    return types.firstNotNullOfOrNull { type ->
        try {
            val url = buildCatalogUrl(CINEMETA, type, "top", genre = null, search = title, skip = null)
            HomeCatalogParser.parseCatalog(fetchAddonResponseText(url = url, forceRefresh = false))
                .firstOrNull { it.name.matchKey() == wanted }
                ?.poster
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
}

private fun String.matchKey() = lowercase().filter { it.isLetterOrDigit() }
