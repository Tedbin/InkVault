package com.absolutex.core.ui.harness

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import com.github.takahirom.roborazzi.RoborazziOptions
import kotlin.math.min

/** Default pixel diff threshold: < 0.1% (0.001). */
val STRICT_ROBORAZZI_OPTIONS = RoborazziOptions(
    compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.001f),
)

/** Standard Robolectric qualifier presets for the 4-matrix visual regression suite. */
object DeviceQualifiers {
    const val PHONE_PORTRAIT = "w411dp-h891dp-xxhdpi"
    const val SMALL_PHONE_RTL_150 = "ldrtl-w360dp-h640dp-xhdpi"
    const val TABLET_LANDSCAPE = "w1280dp-h800dp-land-xhdpi"
}

private const val MIN_TOUCH_TARGET_DP = 48f
private const val TOUCH_TARGET_EPSILON_DP = 0.5f
private const val OVERLAP_MIN_PX = 2f
private const val OVERLAP_MIN_RATIO = 0.10f

/**
 * Programmatic UI health assertions over the live Compose semantics tree:
 * 1. Every visible clickable node has touch target width >= 48dp and height >= 48dp.
 * 2. Every visible clickable node (or its descendants) exposes non-empty ContentDescription or Text.
 * 3. Sibling text nodes under the same parent do not abnormally overlap.
 */
fun ComposeContentTestRule.assertUiHealth(
    checkTouchTargets: Boolean = true,
    checkAccessibilityLabels: Boolean = true,
    checkTextOverlap: Boolean = true,
) {
    val violations = collectUiHealthViolations(
        checkTouchTargets = checkTouchTargets,
        checkAccessibilityLabels = checkAccessibilityLabels,
        checkTextOverlap = checkTextOverlap,
    )
    if (violations.isNotEmpty()) {
        throw AssertionError(
            "UI health check failed with ${violations.size} violation(s):\n" +
                violations.joinToString("\n") { " - $it" },
        )
    }
}

fun ComposeContentTestRule.collectUiHealthViolations(
    checkTouchTargets: Boolean = true,
    checkAccessibilityLabels: Boolean = true,
    checkTextOverlap: Boolean = true,
): List<String> {
    val density = density.density
    val violations = mutableListOf<String>()

    val mergedNodes = onAllNodes(SemanticsMatcher("any") { true }, useUnmergedTree = false)
        .fetchSemanticsNodes(atLeastOneRootRequired = false)

    for (node in mergedNodes) {
        if (!node.isVisible()) continue
        if (!node.config.contains(SemanticsActions.OnClick)) continue

        if (checkTouchTargets) {
            val bounds = node.boundsInRoot
            val widthDp = maxOf(bounds.width, node.layoutInfo.width.toFloat()) / density
            val heightDp = maxOf(bounds.height, node.layoutInfo.height.toFloat()) / density
            if (widthDp + TOUCH_TARGET_EPSILON_DP < MIN_TOUCH_TARGET_DP ||
                heightDp + TOUCH_TARGET_EPSILON_DP < MIN_TOUCH_TARGET_DP
            ) {
                violations += "TouchTarget < 48dp (${widthDp.toInt()}x${heightDp.toInt()}dp) on ${node.describe()}"
            }
        }

        if (checkAccessibilityLabels && !node.hasAccessibleLabel()) {
            violations += "Missing ContentDescription/Text on clickable ${node.describe()}"
        }
    }

    if (checkTextOverlap) {
        val unmergedNodes = onAllNodes(SemanticsMatcher("any") { true }, useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
        val textByParent = unmergedNodes
            .filter { it.isVisible() && it.hasNonBlankText() }
            .groupBy { it.parent?.id ?: -1 }

        for ((parentId, siblings) in textByParent) {
            if (siblings.size < 2) continue
            for (i in siblings.indices) {
                for (j in i + 1 until siblings.size) {
                    val a = siblings[i]
                    val b = siblings[j]
                    if (rectsAbnormallyOverlap(a.boundsInRoot, b.boundsInRoot)) {
                        violations += "Text overlap under parent#$parentId: ${a.describe()} vs ${b.describe()}"
                    }
                }
            }
        }
    }

    return violations
}

private fun SemanticsNode.isVisible(): Boolean {
    if (config.contains(SemanticsProperties.HideFromAccessibility)) return false
    val b = boundsInRoot
    return b.width > 0f && b.height > 0f
}

private fun SemanticsNode.hasNonBlankText(): Boolean {
    val text = config.getOrNull(SemanticsProperties.Text)
    if (!text.isNullOrEmpty() && text.any { it.text.isNotBlank() }) return true
    val editable = config.getOrNull(SemanticsProperties.EditableText)
    return editable != null && editable.text.isNotBlank()
}

private fun SemanticsNode.hasAccessibleLabel(): Boolean {
    val cd = config.getOrNull(SemanticsProperties.ContentDescription)
    if (!cd.isNullOrEmpty() && cd.any { it.isNotBlank() }) return true
    if (hasNonBlankText()) return true
    return children.any { it.hasAccessibleLabel() }
}

private fun SemanticsNode.describe(): String {
    val label = config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
        ?: config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
        ?: config.getOrNull(SemanticsProperties.TestTag)
        ?: "node#$id"
    val b = boundsInRoot
    return "'$label' [${b.left.toInt()},${b.top.toInt()}-${b.right.toInt()},${b.bottom.toInt()}]"
}

private fun rectsAbnormallyOverlap(a: Rect, b: Rect): Boolean {
    val inter = a.intersect(b)
    if (inter.width <= OVERLAP_MIN_PX || inter.height <= OVERLAP_MIN_PX) return false
    val interArea = inter.width * inter.height
    val minArea = min(a.width * a.height, b.width * b.height)
    return minArea > 0f && (interArea / minArea) > OVERLAP_MIN_RATIO
}
