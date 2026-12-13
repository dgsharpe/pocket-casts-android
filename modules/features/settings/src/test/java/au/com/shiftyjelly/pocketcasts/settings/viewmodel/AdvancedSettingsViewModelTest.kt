package au.com.shiftyjelly.pocketcasts.settings.viewmodel

import android.content.Context
import au.com.shiftyjelly.pocketcasts.analytics.testing.TestEventSink
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.preferences.model.MimiSkipButtonMode
import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import com.automattic.eventhorizon.EventHorizon
import dagger.hilt.android.qualifiers.ApplicationContext
import junit.framework.TestCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.junit.MockitoJUnitRunner
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

@RunWith(MockitoJUnitRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class AdvancedSettingsViewModelTest {
    @get:Rule
    val coroutineRule = MainCoroutineRule()

    @Mock
    private lateinit var settings: Settings

    @Mock
    @ApplicationContext
    private lateinit var context: Context
    private lateinit var viewModel: AdvancedSettingsViewModel

    @Before
    fun setUp() {
        whenever(settings.syncOnMeteredNetwork()).thenReturn(false)
        whenever(settings.backgroundRefreshPodcasts).thenReturn(UserSetting.Mock(true, mock()))
        whenever(settings.prioritizeSeekAccuracy).thenReturn(UserSetting.Mock(false, mock()))
        whenever(settings.cacheEntirePlayingEpisode).thenReturn(UserSetting.Mock(false, mock()))
        whenever(settings.stripTrackingRedirects).thenReturn(UserSetting.Mock(true, mock()))
        whenever(settings.mimiShowSummaries).thenReturn(UserSetting.Mock(true, mock()))
        whenever(settings.mimiSkipAds).thenReturn(UserSetting.Mock(true, mock()))
        whenever(settings.mimiConvertByDefault).thenReturn(UserSetting.Mock(true, mock()))
        whenever(settings.mimiTranscribeByDefault).thenReturn(UserSetting.Mock(true, mock()))
        whenever(settings.mimiSkipPromos).thenReturn(UserSetting.Mock(true, mock()))
        whenever(settings.mimiSkipOpeningCredits).thenReturn(UserSetting.Mock(false, mock()))
        whenever(settings.mimiSkipClosingCredits).thenReturn(UserSetting.Mock(false, mock()))
        whenever(settings.mimiSkipButton).thenReturn(UserSetting.Mock(MimiSkipButtonMode.Off, mock()))
        whenever(settings.mimiDownloadOnStream).thenReturn(UserSetting.Mock(true, mock()))
        whenever(settings.mimiTrimTimeline).thenReturn(UserSetting.Mock(false, mock()))
        whenever(settings.mimiPrefetchOnlyOnWifi).thenReturn(UserSetting.Mock(true, mock()))
        whenever(settings.mimiHubUrl).thenReturn(UserSetting.Mock("", mock()))
        whenever(settings.mimiOpenRouterKey).thenReturn(UserSetting.Mock("", mock()))
        viewModel = AdvancedSettingsViewModel(
            settings = settings,
            eventHorizon = EventHorizon(TestEventSink()),
            context = context,
        )
    }

    @Test
    fun `verify settings methods initialize the viewModel state correctly`() {
        TestCase.assertEquals(viewModel.state.value.backgroundSyncOnMeteredState.isChecked, false)
        TestCase.assertEquals(viewModel.state.value.prioritizeSeekAccuracyState.isChecked, false)
        TestCase.assertEquals(viewModel.state.value.cacheEntirePlayingEpisodeState.isChecked, false)
    }
}
