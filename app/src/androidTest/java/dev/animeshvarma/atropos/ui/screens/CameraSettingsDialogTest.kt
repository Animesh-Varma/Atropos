package dev.animeshvarma.atropos.ui.screens

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.animeshvarma.atropos.camera.CameraCapabilities
import dev.animeshvarma.atropos.camera.FpsRange
import dev.animeshvarma.atropos.model.AtroposUiState
import dev.animeshvarma.atropos.ui.theme.AtroposTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CameraSettingsDialogTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun hdrOnDisables60fpsKeeps30AndExplainsOis() {
        val capabilities = CameraCapabilities(
            isAvailable = true,
            supportedQualities = listOf("HD", "FHD", "4K"),
            supportedQualities10BitHdr = listOf("HD"),
            supports10BitHdr = true,
            supportedFpsRanges = listOf(
                FpsRange(24, 24),
                FpsRange(30, 30),
                FpsRange(60, 60)
            ),
            maxFpsByQuality = mapOf("HD" to 60f),
            hdrMaxFpsByQuality = mapOf("HD" to 60),
            hdrFpsCeiling = 30,
            supportsOis = false
        )
        val state = AtroposUiState(
            videoQuality = "HD",
            fps = 30,
            is10BitHdr = true,
            cameraCapabilities = capabilities
        )

        composeRule.setContent {
            AtroposTheme {
                CameraSettingsDialog(
                    uiState = state,
                    onDismiss = {},
                    onQuality = {},
                    onFps = {},
                    onOis = {}
                )
            }
        }

        composeRule.onNodeWithText("60fps").assertIsNotEnabled()
        composeRule.onNodeWithText("30fps").assertIsSelected()
        composeRule.onNodeWithText("HD").assertIsSelected()
        composeRule.onNodeWithText("Not supported by this camera").assertIsDisplayed()
    }
}
