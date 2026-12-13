package au.com.shiftyjelly.pocketcasts.podcasts.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import au.com.shiftyjelly.pocketcasts.analytics.SourceView
import au.com.shiftyjelly.pocketcasts.models.entity.Podcast
import au.com.shiftyjelly.pocketcasts.models.to.AutoArchiveAfterPlaying
import au.com.shiftyjelly.pocketcasts.models.to.AutoArchiveInactive
import au.com.shiftyjelly.pocketcasts.models.to.AutoArchiveLimit
import au.com.shiftyjelly.pocketcasts.models.type.EpisodeDownloadStatus
import au.com.shiftyjelly.pocketcasts.models.type.SmartRules.PodcastsRule
import au.com.shiftyjelly.pocketcasts.models.type.TrimMode
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.mimi.MimiConversion
import au.com.shiftyjelly.pocketcasts.repositories.mimi.MimiHub
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager
import au.com.shiftyjelly.pocketcasts.repositories.playlist.PlaylistManager
import au.com.shiftyjelly.pocketcasts.repositories.playlist.SmartPlaylistPreview
import au.com.shiftyjelly.pocketcasts.repositories.podcast.PodcastManager
import au.com.shiftyjelly.pocketcasts.utils.extensions.decrementByOrRound
import au.com.shiftyjelly.pocketcasts.utils.extensions.incrementByOrRound
import au.com.shiftyjelly.pocketcasts.utils.extensions.roundedSpeed
import com.automattic.eventhorizon.EventHorizon
import com.automattic.eventhorizon.PlaybackContentType
import com.automattic.eventhorizon.PlaybackEffectSpeedChangedEvent
import com.automattic.eventhorizon.PlaybackEffectTrimSilenceAmountChangedEvent
import com.automattic.eventhorizon.PlaybackEffectTrimSilenceToggledEvent
import com.automattic.eventhorizon.PlaybackEffectVolumeBoostToggledEvent
import com.automattic.eventhorizon.PodcastSettingsAutoAddUpNextPositionOptionChangedEvent
import com.automattic.eventhorizon.PodcastSettingsAutoAddUpNextToggledEvent
import com.automattic.eventhorizon.PodcastSettingsAutoArchiveEpisodeLimitChangedEvent
import com.automattic.eventhorizon.PodcastSettingsAutoArchiveInactiveChangedEvent
import com.automattic.eventhorizon.PodcastSettingsAutoArchivePlayedChangedEvent
import com.automattic.eventhorizon.PodcastSettingsAutoArchiveToggledEvent
import com.automattic.eventhorizon.PodcastSettingsAutoDownloadToggledEvent
import com.automattic.eventhorizon.PodcastSettingsCustomPlaybackEffectsToggledEvent
import com.automattic.eventhorizon.PodcastSettingsNotificationsToggledEvent
import com.automattic.eventhorizon.PodcastSettingsSkipFirstChangedEvent
import com.automattic.eventhorizon.PodcastSettingsSkipLastChangedEvent
import com.automattic.eventhorizon.PodcastUnsubscribedEvent
import com.automattic.eventhorizon.SettingType
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel(assistedFactory = PodcastSettingsViewModel.Factory::class)
class PodcastSettingsViewModel @AssistedInject constructor(
    private val podcastManager: PodcastManager,
    private val playlistManager: PlaylistManager,
    private val playbackManager: PlaybackManager,
    private val settings: Settings,
    private val eventHorizon: EventHorizon,
    private val mimiHub: MimiHub,
    @Assisted private val podcastUuid: String,
) : ViewModel() {
    private val podcastFlow = MutableStateFlow<Podcast?>(null)
    private val mimiCompressionFlow = MutableStateFlow(mimiHub.compressionFor(podcastUuid))
    private val mimiTranscriptionFlow = MutableStateFlow(mimiHub.transcriptionFor(podcastUuid))
    private val mimiSkipAdsFlow = MutableStateFlow(mimiHub.skipAdsFor(podcastUuid))
    private val mimiSkipOpeningFlow = MutableStateFlow(mimiHub.skipOpeningFor(podcastUuid))
    private val mimiSkipClosingFlow = MutableStateFlow(mimiHub.skipClosingFor(podcastUuid))
    private val mimiBacklogFlow = MutableStateFlow<MimiHub.BacklogJob?>(null)

    /** This podcast's backlog job on the server: now, then every 10 s while one runs (the dialog calls it too). */
    fun refreshMimiBacklog() {
        if (!mimiHub.isEnabled) return
        backlogRefresh?.cancel()
        backlogRefresh = viewModelScope.launch(Dispatchers.IO) {
            do {
                mimiBacklogFlow.value = mimiHub.backlogFor(podcastUuid)
                if (mimiBacklogFlow.value?.active != true) break
                delay(10_000)
            } while (true)
        }
    }

    private var backlogRefresh: Job? = null

    /** What converting [range] of this podcast on the Mimi server would do (null: the server can't say). */
    suspend fun previewMimiBacklog(range: MimiHub.BacklogRange): MimiHub.BacklogPlan? = withContext(Dispatchers.IO) {
        mimiHub.previewBacklog(podcastUuid, range)
    }

    fun startMimiBacklog(range: MimiHub.BacklogRange) {
        viewModelScope.launch(Dispatchers.IO) {
            mimiHub.startBacklog(podcastUuid, range)?.let { mimiBacklogFlow.value = it }
            refreshMimiBacklog()
        }
    }

    fun cancelMimiBacklog() {
        val id = mimiBacklogFlow.value?.id ?: return
        viewModelScope.launch(Dispatchers.IO) {
            mimiHub.cancelBacklog(id)
            refreshMimiBacklog()
        }
    }
    private val playlistsFlow = MutableStateFlow<List<SmartPlaylistPreview>?>(null)

    init {
        viewModelScope.launch {
            podcastFlow.value = podcastManager.findPodcastByUuid(podcastUuid)
        }
        refreshMimiBacklog()
        viewModelScope.launch {
            playlistsFlow.value = playlistManager.playlistPreviewsFlow()
                .first()
                .filterIsInstance<SmartPlaylistPreview>()
                .filter { playlist ->
                    when (playlist.smartRules.podcasts) {
                        is PodcastsRule.Any -> false
                        is PodcastsRule.Selected -> true
                    }
                }
        }
    }

    val uiState = combine(
        podcastFlow,
        playlistsFlow,
        settings.autoAddUpNextLimit.flow,
        settings.autoDownloadNewEpisodes.flow.map { it == Podcast.AUTO_DOWNLOAD_NEW_EPISODES },
        combine(
            combine(
                mimiCompressionFlow,
                settings.mimiConvertByDefault.flow,
                mimiTranscriptionFlow,
                settings.mimiTranscribeByDefault.flow,
            ) { compression, compressesByDefault, transcription, transcribesByDefault ->
                MimiChoices(
                    compression = compression,
                    compressesByDefault = compressesByDefault,
                    transcription = transcription,
                    transcribesByDefault = transcribesByDefault,
                )
            },
            mimiSkipAdsFlow,
            settings.mimiSkipAds.flow,
            mimiBacklogFlow,
            combine(
                mimiSkipOpeningFlow,
                settings.mimiSkipOpeningCredits.flow,
                mimiSkipClosingFlow,
                settings.mimiSkipClosingCredits.flow,
            ) { opening, opensByDefault, closing, closesByDefault ->
                { m: MimiChoices ->
                    m.copy(skipOpening = opening, skipsOpeningByDefault = opensByDefault, skipClosing = closing, skipsClosingByDefault = closesByDefault)
                }
            },
        ) { mimi, skipAds, skipsAdsByDefault, backlog, withCredits ->
            withCredits(mimi).copy(
                skipAds = skipAds,
                skipsAdsByDefault = skipsAdsByDefault,
                hubEnabled = mimiHub.isEnabled,
                backlog = backlog,
            )
        },
    ) { podcast, playlists, upNextLimit, isGlobalAutoDownloadEnabled, mimi ->
        if (podcast != null && playlists != null) {
            UiState(podcast, playlists, upNextLimit, isGlobalAutoDownloadEnabled, mimi)
        } else {
            null
        }
    }.stateIn(viewModelScope, started = SharingStarted.Eagerly, initialValue = null)

    fun getArtworkUuidsFlow(playlistUuid: String): StateFlow<List<String>?> {
        return playlistManager.getArtworkUuidsFlow(playlistUuid)
    }

    suspend fun refreshArtworkUuids(playlistUuid: String) {
        playlistManager.refreshArtworkUuids(playlistUuid)
    }

    fun changeNotifications(enable: Boolean) {
        viewModelScope.launch {
            eventHorizon.track(
                PodcastSettingsNotificationsToggledEvent(
                    enabled = enable,
                ),
            )
            podcastFlow.update { it?.copy(isShowNotifications = enable) }
            podcastManager.updateShowNotifications(podcastUuid, show = enable)
        }
    }

    fun changeAutoDownload(enable: Boolean) {
        val podcast = podcastFlow.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            eventHorizon.track(
                PodcastSettingsAutoDownloadToggledEvent(
                    enabled = enable,
                ),
            )
            val status = if (enable) Podcast.AUTO_DOWNLOAD_NEW_EPISODES else Podcast.AUTO_DOWNLOAD_OFF
            podcastFlow.update { it?.copy(autoDownloadStatus = status) }
            podcastManager.updateAutoDownloadStatusBlocking(podcast, status)
        }
    }

    fun changeAddToUpNext(enable: Boolean) {
        val podcast = podcastFlow.value ?: return
        val mode = if (enable) Podcast.AutoAddUpNext.PLAY_LAST else Podcast.AutoAddUpNext.OFF
        viewModelScope.launch {
            eventHorizon.track(
                PodcastSettingsAutoAddUpNextToggledEvent(
                    enabled = enable,
                ),
            )
            podcastFlow.update { it?.copy(autoAddToUpNext = mode) }
            podcastManager.updateAutoAddToUpNext(podcast, mode)
        }
    }

    fun changeMimiCompression(value: MimiConversion) {
        mimiHub.setCompression(podcastUuid, value)
        mimiCompressionFlow.value = value
    }

    fun changeMimiTranscription(value: MimiConversion) {
        mimiHub.setTranscription(podcastUuid, value)
        mimiTranscriptionFlow.value = value
    }

    fun changeMimiSkipAds(value: MimiConversion) {
        mimiHub.setSkipAds(podcastUuid, value)
        mimiSkipAdsFlow.value = value
    }

    fun changeMimiSkipOpening(value: MimiConversion) {
        mimiHub.setSkipOpening(podcastUuid, value)
        mimiSkipOpeningFlow.value = value
    }

    fun changeMimiSkipClosing(value: MimiConversion) {
        mimiHub.setSkipClosing(podcastUuid, value)
        mimiSkipClosingFlow.value = value
    }

    fun changeAddToUpNext(mode: Podcast.AutoAddUpNext) {
        val podcast = podcastFlow.value ?: return
        viewModelScope.launch {
            eventHorizon.track(
                PodcastSettingsAutoAddUpNextPositionOptionChangedEvent(
                    value = mode.analyticsValue,
                ),
            )
            podcastFlow.update { it?.copy(autoAddToUpNext = mode) }
            podcastManager.updateAutoAddToUpNext(podcast, mode)
        }
    }

    fun changeAutoArchive(enable: Boolean) {
        viewModelScope.launch {
            eventHorizon.track(
                PodcastSettingsAutoArchiveToggledEvent(
                    enabled = enable,
                ),
            )

            podcastFlow.update {
                it?.copy(
                    overrideGlobalArchive = enable,
                    rawAutoArchiveAfterPlaying = settings.autoArchiveAfterPlaying.value,
                    rawAutoArchiveInactive = settings.autoArchiveInactive.value,
                )
            }
            podcastManager.updateArchiveSettings(
                uuid = podcastUuid,
                enable = enable,
                afterPlaying = settings.autoArchiveAfterPlaying.value,
                inactive = settings.autoArchiveInactive.value,
            )
        }
    }

    fun changeAutoArchiveAfterPlaying(mode: AutoArchiveAfterPlaying) {
        viewModelScope.launch {
            eventHorizon.track(
                PodcastSettingsAutoArchivePlayedChangedEvent(
                    value = mode.analyticsValue,
                ),
            )
            podcastFlow.update { it?.copy(rawAutoArchiveAfterPlaying = mode) }
            podcastManager.updateArchiveAfterPlaying(podcastUuid, mode)
        }
    }

    fun changeAutoArchiveAfterInactive(mode: AutoArchiveInactive) {
        viewModelScope.launch {
            eventHorizon.track(
                PodcastSettingsAutoArchiveInactiveChangedEvent(
                    value = mode.analyticsValue,
                ),
            )
            podcastFlow.update { it?.copy(rawAutoArchiveInactive = mode) }
            podcastManager.updateArchiveAfterInactive(podcastUuid, mode)
        }
    }

    fun changeAutoArchiveLimit(limit: AutoArchiveLimit) {
        viewModelScope.launch {
            eventHorizon.track(
                PodcastSettingsAutoArchiveEpisodeLimitChangedEvent(
                    value = limit.value?.toLong() ?: 0,
                ),
            )
            podcastFlow.update { it?.copy(rawAutoArchiveEpisodeLimit = limit) }
            podcastManager.updateArchiveEpisodeLimit(podcastUuid, limit)
        }
    }

    fun changePlaybackEffects(enable: Boolean) {
        val podcast = podcastFlow.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            eventHorizon.track(
                PodcastSettingsCustomPlaybackEffectsToggledEvent(
                    enabled = enable,
                ),
            )
            podcastFlow.update { it?.copy(overrideGlobalEffects = enable) }
            podcastManager.updateOverrideGlobalEffectsBlocking(podcast, enable)
        }
    }

    fun decrementPlaybackSpeed() {
        val podcast = podcastFlow.value ?: return
        changePlaybackSpeed(podcast, change = -0.1)
    }

    fun incrementPlaybackSpeed() {
        val podcast = podcastFlow.value ?: return
        changePlaybackSpeed(podcast, change = 0.1)
    }

    private fun changePlaybackSpeed(podcast: Podcast, change: Double) {
        val newPlaybackSpeed = (podcast.playbackSpeed + change).roundedSpeed()
        viewModelScope.launch(Dispatchers.IO) {
            eventHorizon.track(
                PlaybackEffectSpeedChangedEvent(
                    speed = newPlaybackSpeed,
                    settings = SettingType.Local,
                    source = SourceView.PODCAST_SETTINGS.analyticsValue,
                    contentType = PlaybackContentType.Audio,
                ),
            )

            podcastFlow.update { it?.copy(playbackSpeed = newPlaybackSpeed) }
            updatePlayerEffects()
            podcastManager.updatePlaybackSpeedBlocking(podcast, newPlaybackSpeed)
        }
    }

    fun changeTrimMode(enable: Boolean) {
        val podcast = podcastFlow.value ?: return
        val mode = if (enable) TrimMode.LOW else TrimMode.OFF
        viewModelScope.launch(Dispatchers.IO) {
            eventHorizon.track(
                PlaybackEffectTrimSilenceToggledEvent(
                    enabled = enable,
                    settings = SettingType.Local,
                    source = SourceView.PODCAST_SETTINGS.analyticsValue,
                    contentType = PlaybackContentType.Audio,
                ),
            )

            podcastFlow.update { it?.copy(trimMode = mode) }
            updatePlayerEffects()
            podcastManager.updateTrimMode(podcast, mode)
        }
    }

    fun changeTrimMode(mode: TrimMode) {
        val podcast = podcastFlow.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            eventHorizon.track(
                PlaybackEffectTrimSilenceAmountChangedEvent(
                    amount = mode.analyticsValue,
                    settings = SettingType.Local,
                    source = SourceView.PODCAST_SETTINGS.analyticsValue,
                    contentType = PlaybackContentType.Audio,
                ),
            )

            podcastFlow.update { it?.copy(trimMode = mode) }
            updatePlayerEffects()
            podcastManager.updateTrimMode(podcast, mode)
        }
    }

    fun changeVolumeBoost(enable: Boolean) {
        val podcast = podcastFlow.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            eventHorizon.track(
                PlaybackEffectVolumeBoostToggledEvent(
                    enabled = enable,
                    settings = SettingType.Local,
                    source = SourceView.PODCAST_SETTINGS.analyticsValue,
                    contentType = PlaybackContentType.Audio,
                ),
            )

            podcastFlow.update { it?.copy(isVolumeBoosted = enable) }
            updatePlayerEffects()
            podcastManager.updateVolumeBoostedBlocking(podcast, enable)
        }
    }

    fun decrementSkipFirst() {
        changeSkipFirst { value -> value.decrementByOrRound(5).coerceAtLeast(0) }
    }

    fun incrementSkipFirst() {
        changeSkipFirst { value -> value.incrementByOrRound(5).coerceAtLeast(0) }
    }

    fun changeSkipFirst(rawDuration: String) {
        changeSkipFirst { value -> rawDuration.toIntOrNull() ?: value }
    }

    private fun changeSkipFirst(block: (Int) -> Int) {
        val podcast = podcastFlow.value ?: return
        viewModelScope.launch {
            val newValue = block(podcast.startFromSecs)
            eventHorizon.track(
                PodcastSettingsSkipFirstChangedEvent(
                    value = newValue.toLong(),
                ),
            )

            podcastFlow.update { it?.copy(startFromSecs = newValue) }
            podcastManager.updateStartFromInSec(podcast, newValue)
        }
    }

    fun decrementSkipLast() {
        changeSkipLast { value -> value.decrementByOrRound(5).coerceAtLeast(0) }
    }

    fun incrementSkipLast() {
        changeSkipLast { value -> value.incrementByOrRound(5).coerceAtLeast(0) }
    }

    fun changeSkipLast(rawDuration: String) {
        changeSkipLast { value -> rawDuration.toIntOrNull() ?: value }
    }

    private fun changeSkipLast(block: (Int) -> Int) {
        val podcast = podcastFlow.value ?: return
        viewModelScope.launch {
            val newValue = block(podcast.skipLastSecs)
            eventHorizon.track(
                PodcastSettingsSkipLastChangedEvent(
                    value = newValue.toLong(),
                ),
            )

            podcastFlow.update { it?.copy(skipLastSecs = newValue) }
            podcastManager.updateSkipLastInSec(podcast, newValue)
        }
    }

    fun unfollow() {
        viewModelScope.launch {
            withContext(NonCancellable) {
                podcastManager.unsubscribe(podcastUuid, SourceView.PODCAST_SETTINGS)
                eventHorizon.track(
                    PodcastUnsubscribedEvent(
                        uuid = podcastUuid,
                        source = SourceView.PODCAST_SETTINGS.analyticsValue,
                    ),
                )
            }
        }
    }

    fun addPodcastToPlaylists(playlistUuids: List<String>) {
        changePodcastRule(playlistUuids) { rule -> rule.withPodcast(podcastUuid) }
    }

    fun removePodcastFromPlaylists(playlistUuids: List<String>) {
        changePodcastRule(playlistUuids) { rule -> rule.withoutPodcast(podcastUuid) }
    }

    suspend fun getDownloadedEpisodeCount() = withContext(Dispatchers.IO) {
        podcastManager.countEpisodesInPodcastWithStatusBlocking(podcastUuid, EpisodeDownloadStatus.Downloaded)
    }

    private fun changePodcastRule(
        playlistUuids: List<String>,
        block: (PodcastsRule.Selected) -> PodcastsRule.Selected,
    ) {
        val playlists = playlistsFlow.value ?: return
        viewModelScope.launch(Dispatchers.Default) {
            val playlistRules = playlists
                .filter { it.uuid in playlistUuids }
                .associate { playlist ->
                    val podcastsRule = playlist.smartRules.podcasts
                    playlist.uuid to playlist.smartRules.copy(
                        podcasts = when (podcastsRule) {
                            is PodcastsRule.Any -> podcastsRule
                            is PodcastsRule.Selected -> block(podcastsRule)
                        },
                    )
                }
            if (playlistRules.isNotEmpty()) {
                playlistsFlow.update {
                    it?.map { playlist ->
                        val newRules = playlistRules[playlist.uuid] ?: playlist.smartRules
                        playlist.copy(smartRules = newRules)
                    }
                }
                playlistManager.updateSmartRules(playlistRules)
            }
        }
    }

    private fun updatePlayerEffects() {
        val effects = podcastFlow.value?.playbackEffects
        if (effects == null) {
            return
        }

        val currentEpisode = playbackManager.upNextQueue.currentEpisode
        if (currentEpisode?.podcastOrSubstituteUuid == podcastUuid) {
            playbackManager.updatePlayerEffects(effects)
        }
    }

    data class UiState(
        val podcast: Podcast,
        val playlists: List<SmartPlaylistPreview>,
        val globalUpNextLimit: Int,
        val isGlobalAutoDownloadEnabled: Boolean,
        val mimi: MimiChoices = MimiChoices(),
    ) {
        val selectedPlaylists = playlists
            .filter { playlist ->
                when (val rule = playlist.smartRules.podcasts) {
                    is PodcastsRule.Any -> true
                    is PodcastsRule.Selected -> podcast.uuid in rule.uuids
                }
            }
    }

    /** This podcast's Mimi server choices and the global defaults they fall back to. */
    data class MimiChoices(
        val compression: MimiConversion = MimiConversion.Default,
        val compressesByDefault: Boolean = true,
        val transcription: MimiConversion = MimiConversion.Default,
        val transcribesByDefault: Boolean = true,
        val skipAds: MimiConversion = MimiConversion.Default,
        val skipsAdsByDefault: Boolean = true,
        val skipOpening: MimiConversion = MimiConversion.Default,
        val skipsOpeningByDefault: Boolean = false,
        val skipClosing: MimiConversion = MimiConversion.Default,
        val skipsClosingByDefault: Boolean = false,
        val hubEnabled: Boolean = false,
        /** This podcast's newest backlog on the Mimi server (Convert episodes on Mimi server). */
        val backlog: MimiHub.BacklogJob? = null,
    )

    @AssistedFactory
    interface Factory {
        fun create(podcastUuid: String): PodcastSettingsViewModel
    }
}
