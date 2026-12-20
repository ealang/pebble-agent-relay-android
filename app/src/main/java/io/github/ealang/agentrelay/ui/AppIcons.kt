package io.github.ealang.agentrelay.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * Tab icons the bundled material-icons-core set does not carry, inlined as
 * path data rather than pulled in via material-icons-extended — the
 * extended artifact is thousands of icons for the sake of three.
 */
private fun icon(name: String, pathData: String) = ImageVector.Builder(
    name = name,
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    addPath(addPathNodes(pathData), fill = SolidColor(Color.Black))
}.build()

/**
 * The Telegram paper plane, from the Material Design Icons community set
 * (Apache-2.0). Closer to the actual Telegram logo than core's Send icon.
 */
val TelegramIcon = icon(
    "Telegram",
    "M9.78,18.65 L10.06,14.42 L17.74,7.5 C18.08,7.19 17.67,7.04 17.22,7.31 " +
        "L7.74,13.3 L3.64,12 C2.76,11.75 2.75,11.14 3.84,10.7 L19.81,4.54 " +
        "C20.54,4.21 21.24,4.72 20.96,5.84 L18.24,18.65 C18.05,19.56 17.5," +
        "19.78 16.74,19.36 L12.6,16.3 L10.61,18.23 C10.38,18.46 10.19,18.65 " +
        "9.78,18.65 Z",
)

val WebhookIcon = icon(
    "Webhook",
    "M10,7 H7 a5,5 0,0 0,0,10 H10 v-2 H7 a3,3 0,0 1,0,-6 H10 Z " +
        "M14,7 H17 a5,5 0,0 1,0,10 H14 v-2 H17 a3,3 0,0 0,0,-6 H14 Z M8,11 h8 v2 H8 Z",
)

val MicrophoneIcon = icon(
    "Microphone",
    "M9,5 a3,3 0,0 1,6,0 v6 a3,3 0,0 1,-6,0 Z " +
        "M5,11 h2 a5,5 0,0 0,10,0 h2 a7,7 0,0 1,-6,6.93 V22 h-2 v-4.07 A7,7 0,0 1,5,11 Z",
)
