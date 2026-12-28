package org.squidify.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.squidify.android.data.KhiHtmlParser

class KhiHtmlParserTest {
    @Test
    fun parsesOriginalArchiveAlbumSearchResults() {
        val html = """
            <html><body>
              <div id="pageContent">
                <p>Found 1 matching albums.</p>
                <table class="albumList">
                  <tr><th>Album</th><th>Title</th></tr>
                  <tr>
                    <td>1</td>
                    <td><a href="/game-soundtracks/album/the-legend-of-zelda-ocarina-of-time">The Legend of Zelda: Ocarina of Time</a></td>
                    <td><img src="https://vgmtreasurechest.com/covers/ocarina.jpg"></td>
                    <td>1998</td>
                  </tr>
                </table>
              </div>
            </body></html>
        """.trimIndent()

        val result = KhiHtmlParser.parseSearch(
            html,
            "https://downloads.khinsider.com/search?search=ocarina",
        )

        assertEquals(1, result.totalMatches)
        assertEquals(1, result.items.size)
        assertEquals("The Legend of Zelda: Ocarina of Time", result.items.single().title)
        assertEquals(
            "https://downloads.khinsider.com/game-soundtracks/album/the-legend-of-zelda-ocarina-of-time",
            result.items.single().url,
        )
        assertTrue(result.tracks.isEmpty())
    }

    @Test
    fun parsesDedicatedSongSearchResults() {
        val html = """
            <html><body>
              <div id="pageContent">
                <p>Found 1 matching songs.</p>
                <table class="albumList">
                  <tr><th>Album</th><th>Song</th></tr>
                  <tr>
                    <td>1</td>
                    <td><a href="/game-soundtracks/album/ocarina-of-time/01-title-theme">Title Theme</a></td>
                    <td>2:18</td>
                  </tr>
                </table>
              </div>
            </body></html>
        """.trimIndent()

        val result = KhiHtmlParser.parseSearch(
            html,
            "https://downloads.khinsider.com/search?search=title&type=song",
            "song",
        )

        assertEquals(1, result.totalMatches)
        assertEquals(1, result.totalTrackMatches)
        assertEquals(1, result.tracks.size)
        assertEquals("Title Theme", result.tracks.single().title)
        assertEquals("Ocarina Of Time", result.tracks.single().albumName)
        assertTrue(result.tracks.single().url.endsWith("/01-title-theme"))
    }

    @Test
    fun parsesOriginalArchiveAlbumTrackTableAndFormats() {
        val html = """
            <html><body>
              <div id="pageContent">
                <h2>The Legend of Zelda: Ocarina of Time</h2>
                <p>Year: 1998 Catalog Number: N/A Published by: Nintendo</p>
                <p>Total Filesize: 80 MB Date Added: 2011-01-01 Album type: Soundtrack</p>
                <table>
                  <tr><td><a href="https://vgmtreasurechest.com/covers/ocarina.jpg"><img src="cover.jpg"></a></td></tr>
                </table>
                <table id="songlist">
                  <tr><th>Track</th><th>Song Name</th><th>MP3</th><th>FLAC</th></tr>
                  <tr>
                    <td>01</td>
                    <td><a href="/game-soundtracks/album/the-legend-of-zelda-ocarina-of-time/01-title-theme">Title Theme</a></td>
                    <td>3 MB</td><td>12 MB</td>
                  </tr>
                </table>
              </div>
            </body></html>
        """.trimIndent()

        val album = KhiHtmlParser.parseAlbum(
            html,
            "https://downloads.khinsider.com/game-soundtracks/album/the-legend-of-zelda-ocarina-of-time",
        )

        assertEquals("The Legend of Zelda: Ocarina of Time", album.name)
        assertEquals("1998", album.year)
        assertEquals(listOf("mp3", "flac"), album.availableFormats)
        assertEquals(1, album.tracks.size)
        assertEquals("Title Theme", album.tracks.single().title)
        assertEquals("01", album.tracks.single().number.toString().padStart(2, '0'))
        assertTrue(album.tracks.single().url.endsWith("/01-title-theme"))
        assertNotNull(album.coverUrl)
    }

    @Test
    fun extractsDirectMp3AndFlacLinksFromTrackPage() {
        val html = """
            <html><body>
              <div id="pageContent">
                <a href="https://jetta.vgmtreasurechest.com/soundtracks/ocarina-title.mp3">Download MP3 (3 MB)</a>
                <a href="https://jetta.vgmtreasurechest.com/soundtracks/ocarina-title.flac">Download FLAC (12 MB)</a>
              </div>
            </body></html>
        """.trimIndent()

        val result = KhiHtmlParser.parseTrack(
            html,
            "https://downloads.khinsider.com/game-soundtracks/album/ocarina/01-title-theme",
        )

        assertEquals("https://jetta.vgmtreasurechest.com/soundtracks/ocarina-title.mp3", result.mp3)
        assertEquals("https://jetta.vgmtreasurechest.com/soundtracks/ocarina-title.flac", result.flac)
        assertEquals(result.flac, result.urlFor("flac"))
        assertEquals(result.mp3, result.urlFor("mp3"))
    }

    @Test
    fun rejectsAntiBotChallengeInsteadOfTreatingItAsEmptySearch() {
        val html = """
            <html><head><title>Just a moment...</title></head>
            <body><p>Checking your browser before accessing downloads.khinsider.com</p></body></html>
        """.trimIndent()

        val error = runCatching {
            KhiHtmlParser.parseSearch(html, "https://downloads.khinsider.com/search?search=zelda")
        }.exceptionOrNull()

        assertNotNull(error)
        assertTrue(error!!.message.orEmpty().contains("anti-bot challenge"))
    }
}
