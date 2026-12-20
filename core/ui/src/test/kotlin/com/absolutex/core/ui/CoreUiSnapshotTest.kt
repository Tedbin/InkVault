package com.absolutex.core.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.absolutex.core.ui.harness.DeviceQualifiers
import com.absolutex.core.ui.harness.STRICT_ROBORAZZI_OPTIONS
import com.absolutex.core.ui.harness.assertUiHealth
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class CoreUiSnapshotTest {

    @get:Rule
    val compose = createComposeRule()

    @Composable
    private fun HeaderSample(title: String = "LIBRARY") {
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(bottom = 16.dp)) {
                PageHeader(
                    navigation = {
                        IconButton(
                            onClick = {},
                            modifier = Modifier.semantics { contentDescription = "Back" },
                        ) {
                            Text("<")
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = {},
                            modifier = Modifier.semantics { contentDescription = "Settings" },
                        ) {
                            Text("*")
                        }
                    },
                    title = {
                        AsciiTitle(
                            text = title,
                            fallback = MaterialTheme.typography.headlineSmall,
                        )
                    },
                )
            }
        }
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.PHONE_PORTRAIT)
    fun pageHeader_phoneTrueBlack() {
        compose.setContent {
            AbsolutexTheme(darkTheme = true, trueBlack = true) {
                HeaderSample()
            }
        }
        compose.assertUiHealth()
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.PHONE_PORTRAIT)
    fun pageHeader_phoneLight() {
        compose.setContent {
            AbsolutexTheme(darkTheme = false, trueBlack = false) {
                HeaderSample()
            }
        }
        compose.assertUiHealth()
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.SMALL_PHONE_RTL_150)
    fun pageHeader_smallPhoneRtl150() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalDensity provides Density(base.density, fontScale = 1.5f),
            ) {
                AbsolutexTheme(darkTheme = true, trueBlack = true) {
                    HeaderSample(title = "المكتبة")
                }
            }
        }
        compose.assertUiHealth()
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }

    @Test
    @Config(qualifiers = DeviceQualifiers.TABLET_LANDSCAPE)
    fun pageHeader_tabletLandscape() {
        compose.setContent {
            AbsolutexTheme(darkTheme = true, trueBlack = true) {
                HeaderSample()
            }
        }
        compose.assertUiHealth()
        compose.onRoot().captureRoboImage(roborazziOptions = STRICT_ROBORAZZI_OPTIONS)
    }
}
