package com.fenleon.audiobooks.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.fenleon.audiobooks.AudiobookLibrary
import com.fenleon.audiobooks.AppLightViewModel
import com.fenleon.audiobooks.library.PlaybackSettingsStore
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsViewModel : AppLightViewModel<Unit>() {

    val autoPlayNext = MutableStateFlow(true)
    private var loaded = false

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        if (loaded) return
        loaded = true
        viewModelScope.launch {
            autoPlayNext.value = withContext(Dispatchers.IO) { PlaybackSettingsStore.autoPlayNext }
        }
    }

    fun toggleAutoPlayNext() {
        viewModelScope.launch {
            val next = !autoPlayNext.value
            withContext(Dispatchers.IO) { PlaybackSettingsStore.autoPlayNext = next }
            autoPlayNext.value = next
        }
    }
}

class SettingsScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, SettingsViewModel>(sealedActivity) {

    override val viewModelClass: Class<SettingsViewModel>
        get() = SettingsViewModel::class.java

    override fun createViewModel(): SettingsViewModel {
        AudiobookLibrary.init(lightContext.filesDir)
        return SettingsViewModel()
    }

    @Composable
    override fun Content() {
        val autoPlayNext by viewModel.autoPlayNext.collectAsState()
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
                            contentDescription = "Back to Library",
                        ),
                        center = LightTopBarCenter.Text("Settings"),
                        modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .lightClickable { viewModel.toggleAutoPlayNext() }
                            .heightIn(min = 48.dp).padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
                        verticalAlignment = Alignment.Top,
                    ) {
                        // Toggle sits immediately left of its action label,
                        // top-aligned so it lines up with the main label, not
                        // centered between the label and the caption.
                        Box(
                            modifier = Modifier.size(36.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            LightIcon(
                                icon = if (autoPlayNext) {
                                    LightIcons.TOGGLE_STATE_ON
                                } else {
                                    LightIcons.TOGGLE_STATE_OFF
                                },
                                // 2 gu ≈ the native LP3 switch pill (same as
                                // the Chats settings toggles; was 1.5 gu).
                                size = 2f,
                                contentDescription = if (autoPlayNext) {
                                    "Auto-play next chapter on"
                                } else {
                                    "Auto-play next chapter off"
                                },
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column {
                            LightText(
                                text = "Auto-Play",
                                variant = LightTextVariant.Copy,
                            )
                            LightText(
                                text = "next chapter",
                                variant = LightTextVariant.Detail,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                    LightText(
                        text = "Sync Library",
                        variant = LightTextVariant.Copy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .lightClickable { openScanProgress() }
                            .heightIn(min = 48.dp).padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
                    )
                }
            }
        }
    }
    }

    private fun openScanProgress() {
        // Dismissing the scan panel returns straight to the library: the panel
        // pops back to this screen, whose callback pops straight through it.
        navigateTo(screenFactory = { ScanProgressScreen(it) }) { goBack() }
    }
}
