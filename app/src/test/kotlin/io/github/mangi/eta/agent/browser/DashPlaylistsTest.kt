package io.github.mangi.eta.agent.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class DashPlaylistsTest {

    private val base = "https://cdn.example.com/vod/manifest.mpd"

    @Test
    fun `picks the highest representation and expands number templates`() {
        val parsed = DashPlaylists.parse(
            """
            <MPD type="static" mediaPresentationDuration="PT8S">
              <BaseURL>https://cdn.example.com/vod/</BaseURL>
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <SegmentTemplate timescale="1" duration="4" startNumber="1"
                      initialization="${'$'}RepresentationID${'$'}/init.mp4"
                      media="${'$'}RepresentationID${'$'}/seg-${'$'}Number%05d${'$'}.m4s"/>
                  <Representation id="low" bandwidth="500000"/>
                  <Representation id="high" bandwidth="2000000"/>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4">
                  <SegmentTemplate timescale="1" duration="4" startNumber="1"
                      initialization="aud/init.mp4" media="aud/seg-${'$'}Number${'$'}.m4s"/>
                  <Representation id="a1" bandwidth="128000"/>
                </AdaptationSet>
              </Period>
            </MPD>
            """.trimIndent(),
            base,
        )

        assertEquals(2_000_000L, parsed.video.bandwidth)
        assertEquals("https://cdn.example.com/vod/high/init.mp4", parsed.video.initUrl)
        assertEquals(
            listOf(
                "https://cdn.example.com/vod/high/seg-00001.m4s",
                "https://cdn.example.com/vod/high/seg-00002.m4s",
            ),
            parsed.video.segments.map { it.url },
        )
        assertEquals(4.0, parsed.video.segments.first().durationSeconds, 0.001)
        val audio = parsed.audio!!
        assertEquals("https://cdn.example.com/vod/aud/init.mp4", audio.initUrl)
        assertEquals("https://cdn.example.com/vod/aud/seg-1.m4s", audio.segments.first().url)
        assertTrue(parsed.warning.isEmpty())
    }

    @Test
    fun `segment timeline expands repeats and carries time forward`() {
        val parsed = DashPlaylists.parse(
            """
            <MPD mediaPresentationDuration="PT12S">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <SegmentTemplate timescale="1000" media="v/${'$'}Time${'$'}.m4s" initialization="v/init.mp4">
                    <SegmentTimeline>
                      <S t="0" d="4000" r="1"/>
                      <S d="4000"/>
                    </SegmentTimeline>
                  </SegmentTemplate>
                  <Representation id="v" bandwidth="1000"/>
                </AdaptationSet>
              </Period>
            </MPD>
            """.trimIndent(),
            base,
        )

        assertEquals(
            listOf(
                "https://cdn.example.com/vod/v/0.m4s",
                "https://cdn.example.com/vod/v/4000.m4s",
                "https://cdn.example.com/vod/v/8000.m4s",
            ),
            parsed.video.segments.map { it.url },
        )
        assertEquals(3, parsed.video.segments.size)
        assertEquals(4.0, parsed.video.segments.last().durationSeconds, 0.001)
    }

    @Test
    fun `segment list uses initialization and media urls`() {
        val parsed = DashPlaylists.parse(
            """
            <MPD mediaPresentationDuration="PT8S">
              <Period>
                <AdaptationSet contentType="audio" mimeType="audio/mp4">
                  <Representation id="a" bandwidth="64000">
                    <SegmentList timescale="10" duration="40">
                      <Initialization sourceURL="init.mp4"/>
                      <SegmentURL media="s1.m4s"/>
                      <SegmentURL media="s2.m4s"/>
                    </SegmentList>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
            """.trimIndent(),
            base,
        )

        assertEquals("https://cdn.example.com/vod/init.mp4", parsed.video.initUrl)
        assertEquals(listOf(4.0, 4.0), parsed.video.segments.map { it.durationSeconds })
        assertNull(parsed.audio)
    }

    @Test
    fun `representation base url is treated as one whole file`() {
        val parsed = DashPlaylists.parse(
            """
            <MPD mediaPresentationDuration="PT60S">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v" bandwidth="1000">
                    <BaseURL>movie.mp4</BaseURL>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
            """.trimIndent(),
            base,
        )

        assertEquals(listOf("https://cdn.example.com/vod/movie.mp4"), parsed.video.segments.map { it.url })
    }

    @Test
    fun `drm protected streams are rejected before any url is produced`() {
        val failure = runCatching {
            DashPlaylists.parse(
                """
                <MPD mediaPresentationDuration="PT8S">
                  <Period>
                    <AdaptationSet contentType="video" mimeType="video/mp4">
                      <ContentProtection schemeIdUri="urn:uuid:EDEF8BA9-79D6-4ACE-A3C8-27DCD51D21ED"/>
                      <Representation id="v" bandwidth="1000">
                        <BaseURL>movie.mp4</BaseURL>
                      </Representation>
                    </AdaptationSet>
                  </Period>
                </MPD>
                """.trimIndent(),
                base,
            )
        }.exceptionOrNull() as? DashPlaylists.Failure

        assertEquals("MEDIA_ENCRYPTED", failure?.code)
    }

    @Test
    fun `multiple periods keep the first one and say so`() {
        val parsed = DashPlaylists.parse(
            """
            <MPD mediaPresentationDuration="PT16S">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v" bandwidth="1000"><BaseURL>one.mp4</BaseURL></Representation>
                </AdaptationSet>
              </Period>
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v" bandwidth="1000"><BaseURL>two.mp4</BaseURL></Representation>
                </AdaptationSet>
              </Period>
            </MPD>
            """.trimIndent(),
            base,
        )

        assertEquals("https://cdn.example.com/vod/one.mp4", parsed.video.segments.single().url)
        assertTrue(parsed.warning.contains("2 个 Period"))
    }

    @Test
    fun `dynamic duration templates cover the recent window`() {
        val start = Instant.ofEpochMilli(System.currentTimeMillis() - 10_000)
        val parsed = DashPlaylists.parse(
            """
            <MPD type="dynamic" availabilityStartTime="$start" timeShiftBufferDepth="PT4S">
              <Period start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <SegmentTemplate timescale="1" duration="2" startNumber="1" media="live/${'$'}Number${'$'}.m4s"/>
                  <Representation id="v" bandwidth="1000"/>
                </AdaptationSet>
              </Period>
            </MPD>
            """.trimIndent(),
            base,
        )

        assertTrue(parsed.dynamic)
        assertEquals(2, parsed.video.segments.size)
        assertEquals(
            listOf(
                "https://cdn.example.com/vod/live/4.m4s",
                "https://cdn.example.com/vod/live/5.m4s",
            ),
            parsed.video.segments.map { it.url },
        )
    }
}
