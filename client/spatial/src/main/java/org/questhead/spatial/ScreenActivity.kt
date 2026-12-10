package org.questhead.spatial

import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * One mirrored desktop in its own Home panel.
 *
 * A normal 2D activity, not a Layout SDK child window: Horizon OS gives it a
 * real panel with its own input channel and grab bar, so it can be moved,
 * pinned and closed like any other app window.
 */
class ScreenActivity : ComponentActivity() {

    private var output = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val host = intent.getStringExtra("host") ?: run {
            finish()
            return
        }
        val port = intent.getIntExtra("port", 7710)
        output = intent.getStringExtra("output") ?: run {
            finish()
            return
        }
        ScreenRegistry.register(output, this)

        setContent {
            MaterialTheme {
                Surface(color = Palette.bg) {
                    ScreenContent(host, port, output)
                }
            }
        }
    }

    override fun onDestroy() {
        ScreenRegistry.remove(output)
        super.onDestroy()
    }
}

@Composable
private fun ScreenContent(host: String, port: Int, output: String) {
    val context = LocalContext.current
    val panel = remember { mutableStateOf<ScreenPanel?>(null) }
    val mods = remember { mutableStateListOf<Int>() }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp)
                .background(Color(0xF21C1C26))
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(output, fontSize = 13.sp, color = Palette.text, fontWeight = FontWeight.Medium)
            Spacer(Modifier.weight(1f))
            Text(
                "✕",
                fontSize = 16.sp,
                color = Palette.muted,
                modifier = Modifier
                    .clickable { (context as? Activity)?.finishAndRemoveTask() }
                    .padding(8.dp),
            )
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                factory = { ctx ->
                    ScreenPanel(ctx, host, port, output).also { p ->
                        panel.value = p
                        p.start()
                    }
                },
                modifier = Modifier.fillMaxSize(),
                onRelease = {
                    it.stop()
                    panel.value = null
                },
            )
            // Embedded views don't receive ray presses reliably in this shell;
            // Compose does, so the video area doubles as the pointer pad.
            Box(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    awaitPointerEventScope {
                        var pressed = false
                        var dragging = false
                        var pressX = 0f
                        var pressY = 0f
                        while (true) {
                            val event = awaitPointerEvent()
                            val c = event.changes.firstOrNull() ?: continue
                            val px = c.position.x
                            val py = c.position.y
                            val nx = (px / size.width).coerceIn(0f, 1f)
                            val ny = (py / size.height).coerceIn(0f, 1f)

                            if (c.pressed && !pressed) {
                                // Arm a click; don't press the remote button yet.
                                pressed = true
                                dragging = false
                                pressX = px
                                pressY = py
                                panel.value?.pointerMove(nx, ny)
                            } else if (c.pressed && pressed) {
                                // A real drag starts only after the ray has
                                // moved enough; otherwise tiny jitter turns a
                                // click into a window drag.
                                if (!dragging &&
                                    Math.hypot((px - pressX).toDouble(), (py - pressY).toDouble()) > 20.0
                                ) {
                                    dragging = true
                                    panel.value?.pointerButton(1, true)
                                }
                                panel.value?.pointerMove(nx, ny)
                            } else if (!c.pressed && pressed) {
                                pressed = false
                                panel.value?.pointerMove(nx, ny)
                                if (dragging) {
                                    panel.value?.pointerButton(1, false)
                                } else {
                                    panel.value?.pointerButton(1, true)
                                    panel.value?.pointerButton(1, false)
                                }
                                dragging = false
                            } else {
                                panel.value?.pointerMove(nx, ny)
                            }
                        }
                    }
                },
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .background(Color(0xF2111118))
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            KeyChip("Esc") { panel.value?.pointerKey(1, mods) }
            KeyChip("Tab") { panel.value?.pointerKey(15, mods) }
            KeyChip("⏎") { panel.value?.pointerKey(28, mods) }
            KeyChip("←") { panel.value?.pointerKey(105, mods) }
            KeyChip("↑") { panel.value?.pointerKey(103, mods) }
            KeyChip("↓") { panel.value?.pointerKey(108, mods) }
            KeyChip("→") { panel.value?.pointerKey(106, mods) }
            KeyChip("L") { panel.value?.pointerClick(1) }
            KeyChip("M") { panel.value?.pointerClick(2) }
            KeyChip("R") { panel.value?.pointerClick(3) }
            ModChip("Ctrl", 29, mods)
            ModChip("Alt", 56, mods)
            ModChip("Super", 125, mods)
            ModChip("Shift", 42, mods)
        }
    }
}

@Composable
private fun KeyChip(label: String, active: Boolean = false, onClick: () -> Unit) {
    Surface(
        color = if (active) Color(0xFF2E4A3C) else Color(0xFF23232F),
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.clickable { onClick() },
    ) {
        Text(
            label,
            fontSize = 12.sp,
            color = if (active) Palette.accent else Color(0xFFD6D6E2),
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun ModChip(label: String, code: Int, mods: MutableList<Int>) {
    KeyChip(label, active = mods.contains(code)) {
        if (!mods.remove(code)) mods.add(code)
    }
}
