package org.squidify.android.data

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URL

/**
 * Parser for the public, server-rendered downloads.khinsider.com archive.
 * The parser intentionally does not depend on the companion site's private API.
 */
internal object KhiHtmlParser {
    const val ORIGINAL_BASE = "https://downloads.khinsider.com"
    private const val ALBUM_MARKER = "/game-soundtracks/album/"

    private val yearPattern = Regex("\\b(?:19|20)\\d{2}\\b")
    private val durationPattern = Regex("\\b(?:\\d{1,2}:)?\\d{1,2}:\\d{2}\\b")
    private val sizePattern = Regex("\\b\\d+(?:[.,]\\d+)?\\s*(?:B|KB|MB|GB)\\b", RegexOption.IGNORE_CASE)
    private val albumCountPattern = Regex("Found\\s+(\\d+)\\s+matching\\s+albums?", RegexOption.IGNORE_CASE)
    private val songCountPattern = Regex("Found\\s+(\\d+)\\s+matching\\s+songs?", RegexOption.IGNORE_CASE)

    fun parseSearch(html: String, pageUrl: String, type: String = "album"): KhiSearch {
        val doc = Jsoup.parse(html, pageUrl)
        ensureNotChallenge(doc)
        val content = doc.selectFirst("#pageContent") ?: doc.body()
        val pageText = content.text()
        val albums = linkedMapOf<String, KhiAlbumSummary>()
        val tracks = linkedMapOf<String, KhiTrackSummary>()

        doc.select("table.albumList").forEach { table ->
            table.select("tr").forEach rowLoop@{ row ->
                if (row.selectFirst("th") != null) return@rowLoop
                val cells = row.select("td")
                if (cells.isEmpty()) return@rowLoop

                val titleCell = cells.getOrNull(1) ?: cells.last()
                val anchor = titleCell.selectFirst("a[href]")
                    ?: row.selectFirst("a[href]")
                    ?: return@rowLoop
                val target = absolute(anchor.attr("href"), pageUrl)
                val pathParts = albumPathParts(target) ?: return@rowLoop
                val title = anchor.text().trim().ifBlank { slugTitle(pathParts.first()) }
                val icon = row.selectFirst("img")?.let { imageUrl(it, pageUrl) }
                val rowText = row.text()
                val year = yearPattern.find(rowText)?.value
                val albumType = listOf("Gamerip", "Soundtrack", "Single", "Arrangement", "Remix", "Compilation")
                    .firstOrNull { rowText.contains(it, ignoreCase = true) }

                if (pathParts.size == 1) {
                    albums[target] = KhiAlbumSummary(
                        title = title,
                        id = pathParts.first(),
                        icon = icon,
                        url = target,
                        albumId = pathParts.first(),
                        albumType = albumType,
                        year = year,
                    )
                } else {
                    val albumUrl = ORIGINAL_BASE + ALBUM_MARKER + pathParts.first()
                    val parentAlbumLink = row.select("a[href]").firstOrNull {
                        (albumPathParts(absolute(it.attr("href"), pageUrl))?.size ?: 0) == 1
                    }
                    val albumName = parentAlbumLink?.text()?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?: slugTitle(pathParts.first())
                    tracks[target] = KhiTrackSummary(
                        title = cleanTrackTitle(title),
                        url = target,
                        albumName = albumName,
                        albumUrl = albumUrl,
                        duration = durationPattern.find(rowText)?.value,
                        coverUrl = icon,
                    )
                }
            }
        }

        if (albums.isEmpty() && tracks.isEmpty()) {
            val lower = pageText.lowercase()
            val empty = listOf(
                "no matching albums", "no matching songs", "no results found", "no albums found",
                "search term is too short", "please enter a search term",
            ).any { lower.contains(it) }
            if (empty) return KhiSearch()
            throw IllegalStateException(
                "Original KHInsider search returned no recognised result table (" +
                    doc.title().ifBlank { "untitled page" } + ")."
            )
        }

        return KhiSearch(
            items = albums.values.toList(),
            totalMatches = (if (type.equals("song", ignoreCase = true)) songCountPattern else albumCountPattern)
                .find(pageText)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: if (type.equals("song", ignoreCase = true)) tracks.size else albums.size,
            tracks = tracks.values.toList(),
            totalTrackMatches = songCountPattern.find(pageText)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: tracks.size.takeIf { it > 0 },
        )
    }

    fun parseAlbum(html: String, albumUrl: String): KhiAlbum {
        val doc = Jsoup.parse(html, albumUrl)
        ensureNotChallenge(doc)
        val content = doc.selectFirst("#pageContent") ?: doc.body()
        val pageText = content.text()
        val title = content.selectFirst("h2")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Original KHInsider album page has no title.")
        val table = content.selectFirst("table#songlist")
            ?: throw IllegalStateException("Original KHInsider album page has no track table.")

        val formats = table.selectFirst("tr")?.select("th, td")
            ?.map { it.text().trim().lowercase() }
            ?.filter { it in setOf("mp3", "flac", "ogg", "wav", "aac", "m4a") }
            ?.distinct()
            .orEmpty()
            .ifEmpty {
                buildList {
                    if (Regex("\\bMP3\\b", RegexOption.IGNORE_CASE).containsMatchIn(pageText)) add("mp3")
                    if (Regex("\\bFLAC\\b", RegexOption.IGNORE_CASE).containsMatchIn(pageText)) add("flac")
                }.ifEmpty { listOf("mp3") }
            }

        val tracks = table.select("tr").mapIndexedNotNull { index, row ->
            if (row.selectFirst("th") != null) return@mapIndexedNotNull null
            val cells = row.select("td")
            if (cells.isEmpty()) return@mapIndexedNotNull null
            val anchor = cells.getOrNull(1)?.selectFirst("a[href]")
                ?: row.selectFirst("a[href]")
                ?: return@mapIndexedNotNull null
            val url = absolute(anchor.attr("href"), albumUrl)
            val pathParts = albumPathParts(url) ?: return@mapIndexedNotNull null
            if (pathParts.size < 2) return@mapIndexedNotNull null
            val rowText = row.text()
            val rawTitle = anchor.text().trim().ifBlank { "Track " + index }
            KhiTrack(
                number = cells.firstOrNull()?.text()?.filter(Char::isDigit)?.toIntOrNull() ?: index,
                title = cleanTrackTitle(rawTitle),
                duration = durationPattern.find(rowText)?.value,
                fileSize = sizePattern.findAll(rowText).firstOrNull()?.value,
                url = url,
            )
        }

        if (tracks.isEmpty()) {
            throw IllegalStateException("Original KHInsider album page contained no recognised tracks.")
        }

        val images = content.select("a[href] img")
            .mapNotNull { image ->
                val parent = image.parent() ?: return@mapNotNull null
                absolute(parent.attr("href"), albumUrl)
            }
            .distinct()
        val cover = images.firstOrNull()
            ?: content.selectFirst("meta[property=og:image]")?.attr("content")?.let { absolute(it, albumUrl) }
            ?: content.selectFirst("img")?.let { imageUrl(it, albumUrl) }

        return KhiAlbum(
            name = title,
            year = labelValue(pageText, "Year")?.let { yearPattern.find(it)?.value },
            albumType = labelValue(pageText, "Album type"),
            coverUrl = cover,
            albumImages = images,
            totalFilesize = labelValue(pageText, "Total Filesize"),
            availableFormats = formats,
            tracks = tracks,
            publisher = labelValue(pageText, "Published by"),
            catalogNumber = labelValue(pageText, "Catalog Number"),
            description = doc.selectFirst("meta[name=description]")?.attr("content"),
            platforms = content.select("a[href]")
                .filter { it.attr("href").contains("platform", ignoreCase = true) }
                .map { it.text().trim() }
                .filter { it.isNotBlank() }
                .distinct(),
            dateAdded = labelValue(pageText, "Date Added"),
        )
    }

    fun parseTrack(html: String, trackUrl: String): KhiResolve {
        val doc = Jsoup.parse(html, trackUrl)
        ensureNotChallenge(doc)
        val candidates = doc.select("a[href], audio[src], source[src]")
            .mapNotNull { element ->
                val raw = if (element.hasAttr("href")) element.attr("href") else element.attr("src")
                if (raw.isBlank()) return@mapNotNull null
                val url = absolute(raw, trackUrl)
                val ext = fileExtension(url) ?: return@mapNotNull null
                if (ext != "mp3" && ext != "flac") return@mapNotNull null
                url to element
            }
            .distinctBy { it.first }

        val mp3 = candidates.firstOrNull { fileExtension(it.first) == "mp3" }?.first
        val flac = candidates.firstOrNull { fileExtension(it.first) == "flac" }?.first
        if (mp3 == null && flac == null) {
            throw IllegalStateException("Original KHInsider track page contains no MP3 or FLAC download links.")
        }

        val selected = mp3 ?: flac!!
        val sizeText = candidates.firstOrNull { it.first == selected }?.second?.text().orEmpty()
        val size = sizePattern.find(sizeText)?.value?.let { parseSizeBytes(it) }
        return KhiResolve(
            mp3 = mp3,
            flac = flac,
            directUrl = mp3 ?: flac,
            size = size?.toString(),
            type = fileExtension(selected),
        )
    }

    private fun ensureNotChallenge(doc: org.jsoup.nodes.Document) {
        val title = doc.title().lowercase()
        val text = doc.body()?.text()?.take(1200)?.lowercase().orEmpty()
        if (
            title.contains("just a moment") ||
            title.contains("attention required") ||
            text.contains("verify you are human") ||
            text.contains("checking your browser") ||
            doc.selectFirst("form#challenge-form, #cf-challenge-running, .cf-browser-verification") != null
        ) {
            throw IllegalStateException("KHInsider returned an anti-bot challenge instead of the archive page.")
        }
    }

    private fun labelValue(text: String, label: String): String? {
        val escaped = Regex.escape(label)
        val match = Regex(
            escaped + ":\\s*(.+?)(?=\\s+(?:Year|Date Added|Album type|Uploaded by|Total Filesize|Number of Files|Published by|Catalog Number):|$)",
            RegexOption.IGNORE_CASE,
        ).find(text) ?: return null
        return match.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun imageUrl(image: Element, baseUrl: String): String? {
        val raw = sequenceOf("src", "data-src", "data-original")
            .map { image.attr(it) }
            .firstOrNull { it.isNotBlank() }
            ?: return null
        return absolute(raw, baseUrl)
    }

    private fun absolute(raw: String, baseUrl: String): String =
        try {
            URL(URL(baseUrl), raw).toString()
        } catch (_: Exception) {
            raw
        }

    private fun albumPathParts(url: String): List<String>? {
        val path = try { URI(url).rawPath ?: return null } catch (_: Exception) { return null }
        val index = path.indexOf(ALBUM_MARKER)
        if (index < 0) return null
        return path.substring(index + ALBUM_MARKER.length)
            .trim('/')
            .split('/')
            .filter { it.isNotBlank() }
            .takeIf { it.isNotEmpty() }
    }

    private fun fileExtension(url: String): String? {
        val path = try { URI(url).rawPath ?: return null } catch (_: Exception) { return null }
        return path.substringAfterLast('.', "").lowercase()
            .takeIf { it == "mp3" || it == "flac" }
    }

    private fun cleanTrackTitle(value: String): String =
        value.replace(durationPattern, "").trim().trim('-', '·', '—')

    private fun slugTitle(slug: String): String =
        slug.replace('-', ' ').replace('_', ' ').trim()
            .split(Regex("\\s+"))
            .joinToString(" ") { word ->
                word.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            }

    private fun parseSizeBytes(value: String): Long? {
        val match = Regex("(\\d+(?:[.,]\\d+)?)\\s*(B|KB|MB|GB)", RegexOption.IGNORE_CASE)
            .find(value) ?: return null
        val amount = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val multiplier = when (match.groupValues[2].uppercase()) {
            "GB" -> 1024.0 * 1024.0 * 1024.0
            "MB" -> 1024.0 * 1024.0
            "KB" -> 1024.0
            else -> 1.0
        }
        return (amount * multiplier).toLong()
    }
}
