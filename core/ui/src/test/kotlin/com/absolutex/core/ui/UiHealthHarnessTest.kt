package com.absolutex.core.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.absolutex.core.ui.harness.assertUiHealth
import com.absolutex.core.ui.harness.collectUiHealthViolations
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class UiHealthHarnessTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun healthyLayoutPasses() {
        compose.setContent {
            AbsolutexTheme(darkTheme = true, trueBlack = true) {
                Column {
                    Text("Title")
                    Text("Subtitle")
                    IconButton(
                        onClick = {},
                        modifier = Modifier.semantics { contentDescription = "Refresh" },
                    ) {
                        Text("R")
                    }
                }
            }
        }
        compose.assertUiHealth()
    }

    @Test
    fun smallClickableTargetFails() {
        compose.setContent {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clickable(onClickLabel = "Tiny") {},
            ) {
                Text("X")
            }
        }
        val violations = compose.collectUiHealthViolations()
        assertTrue("Expected touch target violation, got $violations", violations.any { "TouchTarget" in it })
    }

    @Test
    fun unlabeledClickableIconFails() {
        compose.setContent {
            IconButton(onClick = {}) {
                Box(Modifier.size(24.dp))
            }
        }
        val violations = compose.collectUiHealthViolations()
        assertTrue("Expected missing label violation, got $violations", violations.any { "Missing ContentDescription" in it })
    }

    @Test
    fun overlappingSiblingTextsFail() {
        compose.setContent {
            Box {
                Text("First overlapping label")
                Text("Second overlapping label")
            }
        }
        val violations = compose.collectUiHealthViolations()
        assertTrue("Expected text overlap violation, got $violations", violations.any { "Text overlap" in it })
    }
}
