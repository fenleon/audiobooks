package com.fenleon.audiobooks.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.fenleon.audiobooks.AppLightViewModel
import com.fenleon.audiobooks.PlayerSession
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.MutableStateFlow

class SleepTimerViewModel : AppLightViewModel<Int>() {

    /** 0 means Off; otherwise minutes until playback pauses. */
    val options = listOf(0, 5, 15, 30, 60)
    val current = MutableStateFlow(0)

    override fun onScreenShow(screen: SimpleLightScreen<Int>) {
        super.onScreenShow(screen)
        current.value = PlayerSession.sleepTimerMinutes.value ?: 0
    }
}

/**
 * Sleep-timer selection screen. The chosen minutes (0 = Off) are returned as
 * the navigation result; the timer itself lives in [PlayerSession] so it keeps
 * running after this screen and the Player screen are popped.
 */
class SleepTimerScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Int, SleepTimerViewModel>(sealedActivity) {

    override val viewModelClass: Class<SleepTimerViewModel>
        get() = SleepTimerViewModel::class.java

    override fun createViewModel(): SleepTimerViewModel = SleepTimerViewModel()

    @Composable
    override fun Content() {
        val current by viewModel.current.collectAsState()
        val themeColors by LightThemeController.colors.collectAsState()

        LightTheme(colors = themeColors) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(LightThemeTokens.colors.background),
                ) {
                    LightTopBar(
                        leftButton = LightBarButton.LightIcon(
                            icon = LightIcons.BACK,
                            onClick = { goBack() },
                            contentDescription = "Back",
                        ),
                        center = LightTopBarCenter.Text("Sleep Timer"),
                    )
                    LightScrollView {
                        viewModel.options.forEach { minutes ->
                            LightText(
                                text = if (minutes == 0) "Off" else "$minutes min",
                                variant = LightTextVariant.Heading,
                                underline = minutes == current,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .lightClickable { goBack(minutes) }
                                    .padding(horizontal = 24.dp, vertical = 16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
