package au.com.shiftyjelly.pocketcasts.repositories.mimi

import au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode
import au.com.shiftyjelly.pocketcasts.models.type.EpisodeDownloadStatus
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.preferences.model.MimiSkipButtonMode
import java.io.File
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class MimiSegmentsTest {
    private val settings = mock<Settings>()
    private val mimiHub = mock<MimiHub>()
    private lateinit var segments: MimiSegments

    private val episode = PodcastEpisode(
        uuid = "e1",
        publishedDate = Date(),
        downloadStatus = EpisodeDownloadStatus.Downloaded,
        downloadedFilePath = "/somewhere/e1.mimi",
    )

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "mimi_segments").apply { mkdirs() }.resolve("e1.json").writeText(
            """{"model": "test", "segments": [
                {"start": 1.1, "end": 61.4, "kind": "ad", "label": "pre-roll"},
                {"start": 600.0, "end": 700.0, "kind": "ad", "label": "mid-roll"},
                {"start": 1000.0, "end": 1012.0, "kind": "promo", "label": "membership"}]}""",
        )
        whenever(mimiHub.transcribes(any())).thenReturn(true)
        whenever(mimiHub.skipsAds(any())).thenReturn(true)
        whenever(mimiHub.skipsAdsPodcast(any())).thenReturn(true)
        whenever(settings.mimiSkipAds).thenReturn(UserSetting.Mock(true, mock()))
        whenever(settings.mimiSkipPromos).thenReturn(UserSetting.Mock(false, mock()))
        whenever(settings.mimiSkipOpeningCredits).thenReturn(UserSetting.Mock(false, mock()))
        whenever(settings.mimiSkipClosingCredits).thenReturn(UserSetting.Mock(false, mock()))
        whenever(settings.mimiTrimTimeline).thenReturn(UserSetting.Mock(true, mock()))
        whenever(settings.mimiSkipButton).thenReturn(UserSetting.Mock(MimiSkipButtonMode.Off, mock()))
        segments = MimiSegments(context, settings, mimiHub)
    }

    private fun play(vararg positionsMs: Long) = positionsMs.map { segments.toSkip(episode, it)?.label }

    @Test
    fun `skips a pre-roll when playback starts`() {
        assertEquals(listOf(null, "pre-roll"), play(400, 1_400))
    }

    @Test
    fun `skips a pre-roll at 0_00 whose marks arrive once playback has started`() {
        val dir = File(RuntimeEnvironment.getApplication().filesDir, "mimi_segments")
        val e2 = episode.copy(uuid = "e2", downloadedFilePath = "/somewhere/e2.mimi")
        assertNull(segments.toSkip(e2, 300)) // no marks yet
        dir.resolve("e2.json").writeText("""{"segments": [{"start": 0.0, "end": 45.0, "kind": "ad", "label": "pre-roll"}]}""")
        assertEquals("pre-roll", segments.toSkip(e2, 1_300)?.label)
    }

    @Test
    fun `skips an ad that playback resumes in`() {
        assertEquals(listOf("pre-roll"), play(30_000))
    }

    @Test
    fun `plays an ad seeked into before playback started`() {
        segments.onSeek("e1", 610_000)
        assertEquals(listOf(null, null), play(610_300, 611_300))
    }

    @Test
    fun `plays an ad a short seek landed in`() {
        play(598_000, 599_000)
        segments.onSeek("e1", 601_000)
        assertEquals(listOf(null, null), play(601_300, 602_300))
    }

    @Test
    fun `a small step back in the position isn't a seek`() {
        val dir = File(RuntimeEnvironment.getApplication().filesDir, "mimi_segments")
        val e3 = episode.copy(uuid = "e3", downloadedFilePath = "/somewhere/e3.mimi")
        assertNull(segments.toSkip(e3, 1_300))
        assertNull(segments.toSkip(e3, 1_250))
        dir.resolve("e3.json").writeText("""{"segments": [{"start": 0.0, "end": 45.0, "kind": "ad", "label": "pre-roll"}]}""")
        assertEquals("pre-roll", segments.toSkip(e3, 2_250)?.label)
    }

    @Test
    fun `jumps past back-to-back segments in one go`() {
        val dir = File(RuntimeEnvironment.getApplication().filesDir, "mimi_segments")
        val e4 = episode.copy(uuid = "e4", downloadedFilePath = "/somewhere/e4.mimi")
        dir.resolve("e4.json").writeText(
            """{"segments": [{"start": 600.0, "end": 660.0, "kind": "ad", "label": "first"},
                {"start": 661.5, "end": 700.0, "kind": "ad", "label": "second"}]}""",
        )
        assertNull(segments.toSkip(e4, 599_500))
        val skip = segments.toSkip(e4, 600_200)
        assertEquals("first; second", skip?.label)
        assertEquals(700_000L, skip?.endMs)
        assertNull(segments.toSkip(e4, 700_300))
    }

    @Test
    fun `slow to land, a skip doesn't fire again`() {
        assertEquals(listOf(null, "mid-roll", null, null, null), play(599_500, 600_200, 601_200, 602_200, 700_100))
    }

    @Test
    fun `skips an ad that playback runs into`() {
        assertEquals(listOf(null, null, "mid-roll", null), play(598_000, 599_000, 600_200, 700_100))
    }

    @Test
    fun `plays an ad that was seeked into`() {
        assertEquals(listOf(null, null, null), play(300_000, 610_000, 611_000))
    }

    @Test
    fun `skips promos only when that setting is on`() {
        assertNull(play(999_500, 1_000_500).last())
        whenever(settings.mimiSkipPromos).thenReturn(UserSetting.Mock(true, mock()))
        assertEquals("membership", play(999_500, 1_000_500).last())
    }

    @Test
    fun `ignores segments when the original file plays`() {
        val original = episode.copy(downloadedFilePath = "/somewhere/e1.mp3")
        segments.toSkip(original, 599_000)
        assertNull(segments.toSkip(original, 600_200))
    }

    @Test
    fun `respects per-podcast ad skip override`() {
        whenever(mimiHub.skipsAdsPodcast(any())).thenReturn(false)
        assertEquals(listOf(null, null, null), play(598_000, 599_000, 600_200))

        whenever(mimiHub.skipsAdsPodcast(any())).thenReturn(true)
        assertEquals(listOf(null, null, "mid-roll"), play(598_000, 599_000, 600_200))
    }

    // credits: a file of their own (.credits.json), each kind skipped per podcast (over the global setting)

    private val withCredits = episode.copy(uuid = "c1", podcastUuid = "p1", downloadedFilePath = "/somewhere/c1.mimi")

    private fun credits(json: String) {
        val dir = File(RuntimeEnvironment.getApplication().filesDir, "mimi_segments")
        dir.resolve("c1.json").writeText(
            """{"segments": [{"start": 1500.0, "end": 1620.0, "kind": "ad", "label": "post-roll"}]}""",
        )
        dir.resolve("c1.credits.json").writeText(json)
    }

    private val usualCredits = """{"model": "m", "segments": [
        {"start": 4.0, "end": 30.0, "kind": "opening", "label": "theme", "long": false},
        {"start": 1440.0, "end": 1500.0, "kind": "closing", "label": "credits", "long": false}]}"""

    private fun playCredits(vararg positionsMs: Long) = positionsMs.map { segments.toSkip(withCredits, it)?.label }

    @Test
    fun `credits come sorted in with the ads, and only their own kinds`() {
        credits(
            """{"segments": [{"start": 1440.0, "end": 1500.0, "kind": "closing", "label": "credits"},
                {"start": 4.0, "end": 30.0, "kind": "opening", "label": "theme"},
                {"start": 600.0, "end": 660.0, "kind": "ad", "label": "not from this file"}]}""",
        )
        val got = segments.get("c1")!!
        assertEquals(listOf("theme", "credits", "post-roll"), got.map { it.label })
        assertEquals(
            listOf(MimiSegments.Kind.OpeningCredits, MimiSegments.Kind.ClosingCredits, MimiSegments.Kind.Ad),
            got.map { it.kind },
        )
    }

    @Test
    fun `credits aren't skipped unless asked for`() {
        credits(usualCredits)
        assertEquals(listOf(null, null), playCredits(4_500, 5_500))
        assertEquals(listOf(null, null), playCredits(1_440_200, 1_441_200))
    }

    @Test
    fun `opening and closing credits are skipped separately, per podcast`() {
        credits(usualCredits)
        whenever(mimiHub.skipsOpeningPodcast("p1")).thenReturn(true)
        assertEquals(listOf(null, "theme"), playCredits(3_500, 4_500))
        assertNull(playCredits(1_439_500, 1_440_500).last()) // closing: still off

        whenever(mimiHub.skipsOpeningPodcast("p1")).thenReturn(false)
        whenever(mimiHub.skipsClosingPodcast("p1")).thenReturn(true)
        assertNull(playCredits(3_000, 4_000, 5_000).last())
        whenever(mimiHub.skipsAdsPodcast("p1")).thenReturn(false)
        assertEquals("credits", playCredits(1_439_500, 1_440_500).last())
    }

    @Test
    fun `closing credits and the post-roll after them go in one jump`() {
        credits(usualCredits)
        whenever(mimiHub.skipsClosingPodcast("p1")).thenReturn(true)
        segments.toSkip(withCredits, 1_439_500)
        val skip = segments.toSkip(withCredits, 1_440_500)!!
        assertEquals(1_620_000L, skip.endMs)
        assertEquals(setOf(MimiSegments.Kind.ClosingCredits, MimiSegments.Kind.Ad), skip.kinds)
    }

    @Test
    fun `overlapping segments chain too`() {
        credits(
            """{"segments": [{"start": 1440.0, "end": 1505.0, "kind": "closing", "label": "credits"}]}""",
        )
        whenever(mimiHub.skipsClosingPodcast("p1")).thenReturn(true)
        segments.toSkip(withCredits, 1_439_500)
        assertEquals(1_620_000L, segments.toSkip(withCredits, 1_440_500)?.endMs)
    }

    @Test
    fun `long credits the hub couldn't confirm are shown but not skipped`() {
        credits(
            """{"segments": [{"start": 900.0, "end": 1500.0, "kind": "closing", "label": "maybe", "long": true, "confirmed": false},
                {"start": 4.0, "end": 30.0, "kind": "opening", "label": "theme", "long": true, "confirmed": true}]}""",
        )
        whenever(mimiHub.skipsOpeningPodcast("p1")).thenReturn(true)
        whenever(mimiHub.skipsClosingPodcast("p1")).thenReturn(true)
        whenever(mimiHub.skipsAdsPodcast("p1")).thenReturn(false)
        assertEquals(listOf(null, null), playCredits(899_500, 900_500)) // the unconfirmed one
        segments.onSeek("c1", 3_000)
        assertEquals("theme", playCredits(4_500).single()) // the confirmed one
        val timeline = segments.timelineFor(withCredits)!!
        assertEquals(3, timeline.segments.size) // all drawn
        assertEquals(listOf("theme"), timeline.cuts.map { it.label }) // only what's skipped is cut
    }

    @Test
    fun `seeking back into credits plays them`() {
        credits(usualCredits)
        whenever(mimiHub.skipsClosingPodcast("p1")).thenReturn(true)
        segments.onSeek("c1", 1_450_000)
        assertEquals(listOf(null, null), playCredits(1_450_300, 1_451_300))
    }

    @Test
    fun `a podcast's settings fall back to the global ones only for user files`() {
        whenever(settings.mimiSkipClosingCredits).thenReturn(UserSetting.Mock(true, mock()))
        assertEquals(setOf(MimiSegments.Kind.Ad, MimiSegments.Kind.ClosingCredits), segments.skipKinds(null))
        whenever(mimiHub.skipsClosingPodcast("p1")).thenReturn(false)
        assertEquals(setOf(MimiSegments.Kind.Ad), segments.skipKinds("p1"))
    }

    @Test
    fun `tells when a skip is due before the next tick, and it fires right at its start`() {
        play(598_500)
        assertNull(segments.nextSkipStartMs(episode, 598_500, 1_000)) // 1.5 s away: the next tick
        play(599_300)
        assertEquals(600_000L, segments.nextSkipStartMs(episode, 599_300, 1_000))
        assertNull(segments.nextSkipStartMs(episode, 599_300, 500)) // (faster playback: a wider window)
        assertEquals("mid-roll", segments.toSkip(episode, 600_000)?.label)
        assertNull(segments.toSkip(episode, 600_400)) // once
    }

    @Test
    fun `no skip is due for kinds not skipped, an episode not yet ticked, or a segment seeked past`() {
        play(999_300)
        assertNull(segments.nextSkipStartMs(episode, 999_300, 1_000)) // the promo: promos aren't skipped
        val e5 = episode.copy(uuid = "e5", downloadedFilePath = "/somewhere/e5.mimi")
        assertNull(segments.nextSkipStartMs(e5, 0, 1_000))
        segments.onSeek("e1", 600_500) // into the mid-roll: it plays
        assertNull(segments.nextSkipStartMs(episode, 600_500, 100_000))
    }

    @Test
    fun `a cached file from before the hub's current starts is used, and fetched again once`() {
        whenever(mimiHub.isEnabled).thenReturn(true)
        whenever(mimiHub.segmentsJson("e1")).thenReturn(
            """{"spans": 2, "segments": [{"start": 598.0, "end": 700.0, "kind": "ad", "label": "mid-roll, sooner"}]}""",
        )
        assertEquals(600_000L, segments.get("e1")?.first { it.label == "mid-roll" }?.startMs) // meanwhile: the old one
        val deadline = System.currentTimeMillis() + 5_000
        while (segments.get("e1")?.singleOrNull()?.label != "mid-roll, sooner" && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertEquals(598_000L, segments.get("e1")?.single()?.startMs)
        val cached = File(RuntimeEnvironment.getApplication().filesDir, "mimi_segments/e1.json").readText()
        assertEquals(true, cached.contains("mid-roll, sooner"))
        verify(mimiHub, times(1)).segmentsJson("e1")
    }

    @Test
    fun `a cached file with the hub's current starts isn't fetched again`() {
        val dir = File(RuntimeEnvironment.getApplication().filesDir, "mimi_segments")
        dir.resolve("e6.json").writeText("""{"spans": 2, "segments": [{"start": 10.0, "end": 40.0, "kind": "ad"}]}""")
        whenever(mimiHub.isEnabled).thenReturn(true)
        assertEquals(10_000L, segments.get("e6")?.single()?.startMs)
        Thread.sleep(200)
        verify(mimiHub, never()).segmentsJson("e6")
    }

    // the "Skip …" button (Settings › Advanced › Mimi › Skip button)

    private fun buttonMode(mode: MimiSkipButtonMode) {
        whenever(settings.mimiSkipButton).thenReturn(UserSetting.Mock(mode, mock()))
    }

    @Test
    fun `no button when it's off`() {
        segments.onSeek("e1", 610_000)
        assertNull(segments.offeredSkip(episode, 610_000))
    }

    @Test
    fun `offers to skip an ad a seek landed in, but not one playback runs into`() {
        buttonMode(MimiSkipButtonMode.AutoSkipKinds)
        play(598_000, 599_000)
        assertNull(segments.offeredSkip(episode, 600_200)) // auto-skip's
        segments.onSeek("e1", 610_000)
        val offer = segments.offeredSkip(episode, 610_000)!!
        assertEquals("mid-roll", offer.label)
        assertEquals(700_000L, offer.endMs)
        assertEquals("e1", offer.episodeUuid)
        assertNull(segments.toSkip(episode, 610_300)) // (and it plays meanwhile)
    }

    @Test
    fun `no button for kinds not skipped, unless the mode says always`() {
        segments.onSeek("e1", 1_000_500) // into the promo: promos aren't skipped
        buttonMode(MimiSkipButtonMode.AutoSkipKinds)
        assertNull(segments.offeredSkip(episode, 1_000_500))
        buttonMode(MimiSkipButtonMode.Ads)
        assertNull(segments.offeredSkip(episode, 1_000_500))
        buttonMode(MimiSkipButtonMode.AllMarked)
        assertEquals("membership", segments.offeredSkip(episode, 1_000_500)?.label)
    }

    @Test
    fun `ads mode offers every ad break, even with ad skipping off for the show`() {
        whenever(mimiHub.skipsAdsPodcast(any())).thenReturn(false)
        play(598_000, 599_000, 600_200) // ran into it: not skipped
        buttonMode(MimiSkipButtonMode.AutoSkipKinds)
        assertNull(segments.offeredSkip(episode, 600_200))
        buttonMode(MimiSkipButtonMode.Ads)
        assertEquals("mid-roll", segments.offeredSkip(episode, 600_200)?.label)
    }

    @Test
    fun `offers unconfirmed long credits of a skipped kind however playback got there`() {
        credits(
            """{"segments": [{"start": 900.0, "end": 1500.0, "kind": "closing", "label": "maybe", "long": true, "confirmed": false}]}""",
        )
        whenever(mimiHub.skipsClosingPodcast("p1")).thenReturn(true)
        buttonMode(MimiSkipButtonMode.AutoSkipKinds)
        playCredits(899_500, 900_500)
        val offer = segments.offeredSkip(withCredits, 900_500)!!
        assertEquals(1_620_000L, offer.endMs) // with the post-roll ad right after it
        assertEquals(setOf(MimiSegments.Kind.ClosingCredits, MimiSegments.Kind.Ad), offer.kinds)
    }

    @Test
    fun `chains into a segment that's offered but not auto-skipped`() {
        credits(usualCredits) // closing credits 1440-1500, then the post-roll ad
        whenever(mimiHub.skipsAdsPodcast("p1")).thenReturn(false)
        buttonMode(MimiSkipButtonMode.AllMarked)
        assertEquals(1_620_000L, segments.offeredSkip(withCredits, 1_450_000)?.endMs)
        buttonMode(MimiSkipButtonMode.Ads) // closing credits aren't offered: just the ad
        assertNull(segments.offeredSkip(withCredits, 1_450_000))
        assertEquals("post-roll", segments.offeredSkip(withCredits, 1_550_000)?.label)
    }

    @Test
    fun `no button in a segment's last second`() {
        buttonMode(MimiSkipButtonMode.AutoSkipKinds)
        segments.onSeek("e1", 650_000)
        assertEquals("mid-roll", segments.offeredSkip(episode, 698_900)?.label)
        assertNull(segments.offeredSkip(episode, 699_100))
    }

    @Test
    fun `no button while casting, nor for the original file`() {
        buttonMode(MimiSkipButtonMode.AllMarked)
        segments.onSeek("e1", 640_000)
        segments.updateManualSkip(episode, 650_000, remote = true)
        assertNull(segments.manualSkip.value)
        segments.updateManualSkip(episode, 650_000, remote = false)
        assertEquals("mid-roll", segments.manualSkip.value?.label)
        segments.updateManualSkip(episode.copy(downloadedFilePath = "/somewhere/e1.mp3"), 650_000, remote = false)
        assertNull(segments.manualSkip.value)
        segments.updateManualSkip(null, 650_000, remote = false)
        assertNull(segments.manualSkip.value)
    }

    @Test
    fun `a seek in another episode doesn't count for this one`() {
        buttonMode(MimiSkipButtonMode.AutoSkipKinds)
        segments.onSeek("other", 650_000)
        assertNull(segments.offeredSkip(episode, 650_000)) // as if it resumed there: auto-skip's
    }

    @Test
    fun `after a manual skip, playback runs into the next ad and it's skipped`() {
        val dir = File(RuntimeEnvironment.getApplication().filesDir, "mimi_segments")
        val e7 = episode.copy(uuid = "e7", downloadedFilePath = "/somewhere/e7.mimi")
        dir.resolve("e7.json").writeText(
            """{"spans": 2, "segments": [{"start": 600.0, "end": 660.0, "kind": "ad", "label": "first"},
                {"start": 663.0, "end": 700.0, "kind": "ad", "label": "second"}]}""",
        )
        buttonMode(MimiSkipButtonMode.AutoSkipKinds)
        segments.onSeek("e7", 610_000)
        assertEquals(660_000L, segments.offeredSkip(e7, 610_000)?.endMs)
        segments.onManualSkip("e7", 660_000)
        assertNull(segments.toSkip(e7, 660_200))
        assertNull(segments.toSkip(e7, 662_200))
        assertEquals("second", segments.toSkip(e7, 663_100)?.label)
    }
}
