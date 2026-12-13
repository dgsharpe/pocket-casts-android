package au.com.shiftyjelly.pocketcasts.repositories.mimi

import android.content.Context
import au.com.shiftyjelly.pocketcasts.models.entity.BaseEpisode
import au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.model.MimiSkipButtonMode
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import timber.log.Timber

/**
 * Ads, self-promotion and opening / closing credits that mimi-hub found in an episode's transcript
 * (neural_audio/hub/segments.py), for PlaybackManager to skip. Cached on disk so downloaded episodes skip them offline
 * too. The credits come in a file of their own (`.credits.json`), a little after the ads.
 *
 * The times are on the timeline of the hub's `.mimi`, so they only apply while that is what plays: a fresh copy
 * of the original enclosure can carry different dynamically inserted ads.
 */
@Singleton
class MimiSegments @Inject constructor(
    @ApplicationContext context: Context,
    private val settings: Settings,
    private val mimiHub: MimiHub,
) {
    enum class Kind { Ad, Promo, OpeningCredits, ClosingCredits }

    /** [autoSkip]: false for credits the hub marked "long" without confirming them (shown, never skipped). */
    data class Segment(val startMs: Long, val endMs: Long, val kind: Kind, val label: String, val autoSkip: Boolean = true)

    /** What to jump past in [episodeUuid]: one segment, or several back to back ([kinds]: theirs). */
    data class Skip(val startMs: Long, val endMs: Long, val kinds: Set<Kind>, val label: String, val episodeUuid: String = "")

    private val dir = File(context.filesDir, "mimi_segments")
    private val cache = ConcurrentHashMap<String, List<Segment>>()
    private val credits = ConcurrentHashMap<String, List<Segment>>()
    private val noCredits = ConcurrentHashMap.newKeySet<String>() // the hub said none are coming (this session)
    private val lastAttempt = ConcurrentHashMap<String, Long>()
    private val lastCreditsAttempt = ConcurrentHashMap<String, Long>()
    private val summaryChecked = ConcurrentHashMap<String, Long>()
    private val refreshed = ConcurrentHashMap.newKeySet<String>() // cached files from before SPANS, asked for again
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var lastUuid: String? = null

    @Volatile private var lastPositionMs = -1L

    @Volatile private var runStartMs = -1L // where playback last jumped to by a seek; -1: since it started on this episode

    private val _manualSkip = MutableStateFlow<Skip?>(null)

    /**
     * The "Skip …" button the player and the notification offer ([offeredSkip]), kept up to date by PlaybackManager
     * ([updateManualSkip]). Check its [Skip.episodeUuid] against what's playing: it can lag an episode change.
     */
    val manualSkip: StateFlow<Skip?> = _manualSkip.asStateFlow()

    /**
     * The segments for [uuid] (ads and self-promotion, then credits once they're here too), sorted by start, if
     * known; otherwise null and they're fetched in the background.
     */
    fun get(uuid: String): List<Segment>? {
        val ads = ads(uuid) ?: return null
        val credits = credits(uuid)
        return if (credits.isEmpty()) ads else (ads + credits).sortedBy { it.startMs }
    }

    private fun ads(uuid: String): List<Segment>? {
        cache[uuid]?.let { return it }
        val file = File(dir, "$uuid.json")
        if (file.exists()) {
            val text = file.readText()
            parse(text)?.let { segments ->
                cache[uuid] = segments
                if (isOld(text) && refreshed.add(uuid)) fetchAsync(uuid) // (kept until a newer one is here)
                return segments
            }
        }
        fetchAsync(uuid)
        return null
    }

    /** [uuid]'s credits; empty until they're here (fetched in the background after the ads, which come first). */
    private fun credits(uuid: String): List<Segment> {
        credits[uuid]?.let { return it }
        val file = File(dir, "$uuid.credits.json")
        if (file.exists()) {
            val text = file.readText()
            parse(text, credits = true)?.let { segments ->
                credits[uuid] = segments
                if (isOld(text) && refreshed.add("$uuid.credits")) fetchCreditsAsync(uuid) // (kept until replaced)
                return segments
            }
        }
        fetchCreditsAsync(uuid)
        return emptyList()
    }

    /**
     * Called about once a second while [uuid] plays. Once its ad marks are here (the hub summarises right after
     * finding them), asks the hub about its summary at most every [SUMMARY_CHECK_MS] until it's fetched or the hub
     * says none is coming ([MimiHub.checkSummary]). Before then it costs nothing: no requests.
     */
    fun onPlaying(uuid: String) {
        if (!mimiHub.isSummariesEnabled) return
        val now = System.currentTimeMillis()
        val previous = summaryChecked[uuid]
        if (previous != null && now - previous < SUMMARY_CHECK_MS) return
        summaryChecked[uuid] = now
        scope.launch {
            if (cache.containsKey(uuid) || File(dir, "$uuid.json").exists()) mimiHub.checkSummary(uuid)
        }
    }

    private fun fetchAsync(uuid: String) {
        if (!mimiHub.isEnabled) return
        val now = System.currentTimeMillis()
        val previous = lastAttempt.put(uuid, now)
        if (previous != null && now - previous < RETRY_MS) {
            lastAttempt[uuid] = previous
            return
        }
        scope.launch {
            // null until the hub has run detection (it does so right after transcribing)
            val text = mimiHub.segmentsJson(uuid) ?: return@launch
            val segments = parse(text) ?: return@launch
            try {
                dir.mkdirs()
                File(dir, "$uuid.json").writeText(text)
            } catch (e: Exception) {
                Timber.w(e, "mimi: could not cache segments of %s", uuid)
            }
            cache[uuid] = segments
            Timber.i("mimi: %d skippable segments for %s", segments.size, uuid)
        }
    }

    /**
     * Credits, a minute or so after the ads: asked for at most every [CREDITS_RETRY_MS] while the episode is in use,
     * until they're here or the hub says none are coming (credits off there, failed, or not for this episode).
     */
    private fun fetchCreditsAsync(uuid: String) {
        if (!mimiHub.isEnabled || uuid in noCredits) return
        val now = System.currentTimeMillis()
        val previous = lastCreditsAttempt.put(uuid, now)
        if (previous != null && now - previous < CREDITS_RETRY_MS) {
            lastCreditsAttempt[uuid] = previous
            return
        }
        scope.launch {
            val text = mimiHub.creditsJson(uuid)
            if (text == null) {
                val state = mimiHub.status(uuid)?.optString("credits_state")
                if (state != null && state != "pending") noCredits.add(uuid) // (null: the hub is unreachable)
                return@launch
            }
            val segments = parse(text, credits = true) ?: return@launch
            try {
                dir.mkdirs()
                File(dir, "$uuid.credits.json").writeText(text)
            } catch (e: Exception) {
                Timber.w(e, "mimi: could not cache credits of %s", uuid)
            }
            credits[uuid] = segments
            Timber.i("mimi: %d credits segments for %s", segments.size, uuid)
        }
    }

    /**
     * A file from before the hub's current rule for where skips start ([SPANS]: just after the words before them,
     * not at their first word). The hub has brought its copies up to date, so a cached one is fetched again once.
     */
    private fun isOld(text: String) = try {
        JSONObject(text).optInt("spans", 1) < SPANS
    } catch (e: Exception) {
        false
    }

    /** [credits]: a `.credits.json` (kinds "opening" / "closing"; others dropped), else a `.segments.json` (any kind
     * but "promo" is an ad). */
    private fun parse(text: String, credits: Boolean = false): List<Segment>? = try {
        val array = JSONObject(text).getJSONArray("segments")
        (0 until array.length()).mapNotNull { k ->
            val s = array.getJSONObject(k)
            val kind = when (s.optString("kind")) {
                "promo" -> if (credits) null else Kind.Promo
                "opening" -> if (credits) Kind.OpeningCredits else Kind.Ad
                "closing" -> if (credits) Kind.ClosingCredits else Kind.Ad
                else -> if (credits) null else Kind.Ad
            } ?: return@mapNotNull null
            Segment(
                startMs = (s.getDouble("start") * 1000).toLong(),
                endMs = (s.getDouble("end") * 1000).toLong(),
                kind = kind,
                label = s.optString("label"),
                autoSkip = !s.optBoolean("long") || s.optBoolean("confirmed"),
            )
        }
    } catch (e: Exception) {
        Timber.w(e, "mimi: bad segments JSON")
        null
    }

    /** The kinds being skipped for [podcastUuid]'s episodes (its own settings over the global ones); null: not a
     * podcast's episode (a user file), the global settings. */
    fun skipKinds(podcastUuid: String?): Set<Kind> = buildSet {
        if (podcastUuid?.let { mimiHub.skipsAdsPodcast(it) } ?: settings.mimiSkipAds.value) add(Kind.Ad)
        if (settings.mimiSkipPromos.value) add(Kind.Promo)
        if (podcastUuid?.let { mimiHub.skipsOpeningPodcast(it) } ?: settings.mimiSkipOpeningCredits.value) add(Kind.OpeningCredits)
        if (podcastUuid?.let { mimiHub.skipsClosingPodcast(it) } ?: settings.mimiSkipClosingCredits.value) add(Kind.ClosingCredits)
    }

    private fun BaseEpisode.podcastUuidOrNull() = (this as? PodcastEpisode)?.podcastUuid

    /**
     * What [episode]'s seek bar shows: all its segments, and as cuts the kinds being skipped when "Trim skipped
     * segments" is on. Null unless the hub's `.mimi` is what plays (other files' times don't line up) and segments
     * are known.
     */
    fun timelineFor(episode: BaseEpisode): MimiTimeline? {
        if (!isPlayingMimi(episode)) return null
        val segments = get(episode.uuid)?.takeIf { it.isNotEmpty() } ?: return null
        val cuts = if (settings.mimiTrimTimeline.value) {
            val kinds = skipKinds(episode.podcastUuidOrNull())
            segments.filter { it.autoSkip && it.kind in kinds }
        } else {
            emptyList()
        }
        return MimiTimeline(segments, cuts)
    }

    /**
     * Segments to fold in [uuid]'s mimi-hub transcript: the kinds being skipped, when "Trim skipped segments" is on.
     * Hub transcripts are on the `.mimi` timeline, so this doesn't depend on what is playing.
     */
    fun transcriptCuts(uuid: String, podcastUuid: String? = null): List<Segment> {
        if (!settings.mimiTrimTimeline.value) return emptyList()
        val kinds = skipKinds(podcastUuid?.takeIf { it.isNotEmpty() })
        return get(uuid).orEmpty().filter { it.autoSkip && it.kind in kinds }
    }

    /** The hub's audio is playing (its .mimi, or the original it kept: the segments' timeline) and the podcast
     * wants the server's ad marks. */
    private fun isPlayingMimi(episode: BaseEpisode): Boolean {
        if (episode is PodcastEpisode && !mimiHub.transcribes(episode)) return false
        return if (episode.isDownloaded) {
            episode.downloadedFilePath?.endsWith(".mimi") == true || mimiHub.isHubSource(episode.uuid)
        } else {
            mimiHub.isStreamingHub(episode.uuid)
        }
    }

    /**
     * Called with the playback position about once a second. Returns what to jump past when playback is in a segment
     * it ran into: one it started in (a pre-roll, or resuming mid-ad) counts, even if its marks only arrive once it's
     * playing. Seeking into a segment doesn't trigger a skip, so seeking back into an ad plays it ([onSeek], and jumps
     * in the position for seeks it wasn't told of). Skippable segments that touch or overlap it (closing credits,
     * then a post-roll ad break) are jumped past with it, in one go.
     */
    @Synchronized
    fun toSkip(episode: BaseEpisode, positionMs: Long): Skip? {
        if (episode.uuid != lastUuid) {
            runStartMs = -1L
        } else if (lastPositionMs - positionMs > MAX_STEP_BACK_MS || positionMs - lastPositionMs > MAX_TICK_MS) {
            runStartMs = positionMs // a seek
        }
        lastUuid = episode.uuid
        lastPositionMs = positionMs
        val kinds = skipKinds(episode.podcastUuidOrNull())
        if (kinds.isEmpty()) return null
        if (!isPlayingMimi(episode)) return null
        val skippable = get(episode.uuid)?.filter { it.autoSkip && it.kind in kinds && it.startMs > runStartMs } ?: return null
        val first = skippable.firstOrNull { s -> s.startMs <= positionMs && positionMs < s.endMs - MIN_LEFT_MS } ?: return null
        val skip = chain(episode.uuid, first, skippable)
        lastPositionMs = skip.endMs
        return skip
    }

    /** [first] and the [candidates] (sorted by start) that touch or overlap it, one after another, as one [Skip]. */
    private fun chain(uuid: String, first: Segment, candidates: List<Segment>): Skip {
        var endMs = first.endMs
        val chained = mutableListOf(first)
        for (s in candidates) {
            if (s !== first && s.startMs <= endMs + CHAIN_GAP_MS && s.endMs > endMs) {
                endMs = s.endMs
                chained += s
            }
        }
        return Skip(first.startMs, endMs, chained.mapTo(mutableSetOf()) { it.kind }, chained.joinToString("; ") { it.label }, uuid)
    }

    /**
     * The section a "Skip …" button should offer to jump past at [positionMs], per Settings › Advanced › Mimi › Skip
     * button ([MimiSkipButtonMode]), or null. Only segments auto-skip leaves alone are offered, so it never races
     * [toSkip]: of the kinds skipped for the show, ones seeking landed in ([onSeek]) and unconfirmed long ones; with
     * [MimiSkipButtonMode.Ads] also any ad break, and with [MimiSkipButtonMode.AllMarked] any segment. Segments that
     * would be offered or auto-skipped and touch it are jumped past with it. Changes nothing.
     */
    @Synchronized
    fun offeredSkip(episode: BaseEpisode, positionMs: Long): Skip? {
        val mode = settings.mimiSkipButton.value
        if (mode == MimiSkipButtonMode.Off || !isPlayingMimi(episode)) return null
        val segments = get(episode.uuid)?.takeIf { it.isNotEmpty() } ?: return null
        val kinds = skipKinds(episode.podcastUuidOrNull())
        val runStart = if (episode.uuid == lastUuid) runStartMs else -1L
        fun autoSkipped(s: Segment) = s.autoSkip && s.kind in kinds && s.startMs > runStart
        fun offered(s: Segment) = !autoSkipped(s) && when (mode) {
            MimiSkipButtonMode.Off -> false
            MimiSkipButtonMode.AutoSkipKinds -> s.kind in kinds
            MimiSkipButtonMode.Ads -> s.kind in kinds || s.kind == Kind.Ad
            MimiSkipButtonMode.AllMarked -> true
        }
        val first = segments.firstOrNull { offered(it) && it.startMs <= positionMs && positionMs < it.endMs - MIN_LEFT_MS }
            ?: return null
        return chain(episode.uuid, first, segments.filter { offered(it) || autoSkipped(it) })
    }

    /**
     * Sets [manualSkip] to what [offeredSkip] says for [episode] at [positionMs]; none for no episode or while
     * casting ([remote]: the cast device plays another timeline). Can read cached files: not on the main thread.
     */
    @Synchronized
    fun updateManualSkip(episode: BaseEpisode?, positionMs: Long, remote: Boolean) {
        _manualSkip.value = if (episode == null || remote || positionMs < 0) null else offeredSkip(episode, positionMs)
    }

    /** A "Skip …" button jumped [episodeUuid] to [endMs]: not a seek, so what follows is still run into. */
    @Synchronized
    fun onManualSkip(episodeUuid: String, endMs: Long) {
        if (episodeUuid == lastUuid) lastPositionMs = endMs
    }

    /**
     * Where the next skip [toSkip] would make starts, if playback from [positionMs] reaches it within [withinMs] of
     * playback (before the next position tick), so PlaybackManager can ask [toSkip] again right then instead of up to
     * a tick late. Null if none is due by then. Changes nothing: [toSkip] still decides, with the position then.
     */
    @Synchronized
    fun nextSkipStartMs(episode: BaseEpisode, positionMs: Long, withinMs: Long): Long? {
        if (episode.uuid != lastUuid) return null // ([toSkip] hasn't seen it yet: the next tick will)
        val kinds = skipKinds(episode.podcastUuidOrNull())
        if (kinds.isEmpty() || !isPlayingMimi(episode)) return null
        return get(episode.uuid)?.firstOrNull {
            it.autoSkip && it.kind in kinds && it.startMs > runStartMs && it.startMs > positionMs && it.startMs <= positionMs + withinMs
        }?.startMs
    }

    /** A seek to [positionMs] of [episodeUuid]: told apart from resuming there, which the position alone can't do when
     * it's the first thing to happen to the episode (a seek while paused, right after the app started). */
    @Synchronized
    fun onSeek(episodeUuid: String, positionMs: Long) {
        lastUuid = episodeUuid
        lastPositionMs = positionMs
        runStartMs = positionMs
    }

    private companion object {
        const val RETRY_MS = 15_000L // the hub has them ~15 s after the transcript text; one tiny request
        const val CREDITS_RETRY_MS = 60_000L // a pass of their own, after the ads: a minute or so later
        const val CHAIN_GAP_MS = 2_000L // segments this close are jumped past together
        const val SUMMARY_CHECK_MS = 30_000L // the summary follows the ad marks by a few minutes
        const val MAX_TICK_MS = 6_000L // 1 s ticks at up to 5x speed
        const val MAX_STEP_BACK_MS = 1_000L // less isn't a seek (those come by onSeek)
        const val MIN_LEFT_MS = 1_000L
        const val SPANS = 2 // the hub's "spans": its rule for where skips start (neural_audio/hub/segments.py)
    }
}
