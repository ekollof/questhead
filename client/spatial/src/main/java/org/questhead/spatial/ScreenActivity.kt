package org.questhead.spatial

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
    private var screenPanel: ScreenPanel? = null
    private var lastStickScroll = 0L

    fun attachPanel(panel: ScreenPanel?) {
        screenPanel = panel
        if (panel != null) ScreenRegistry.activePanel = panel
    }

    /** Open the detached floating keyboard panel next to this screen window. */
    fun openKeyboard(output: String) {
        // The keyboard is global: start by targeting this window, then
        // follow whichever screen window the ray touches next.
        screenPanel?.let { ScreenRegistry.activePanel = it }
        if (ScreenRegistry.keyboardOpen()) {
            ScreenRegistry.bringKeyboardFront()
            return
        }
        val i = Intent(this, KeyboardActivity::class.java).apply {
            putExtra("output", output)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK
                    or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                    or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT
            )
        }
        val density = resources.displayMetrics.density
        val opts = android.app.ActivityOptions.makeBasic()
            .setLaunchBounds(
                android.graphics.Rect(
                    0, 0,
                    (1400f * density).toInt(),
                    (540f * density).toInt(),
                )
            )
        startActivity(i, opts.toBundle())
    }

    /** Take shell focus when the ray enters, so the stick scrolls this panel. */
    fun focusSelf() {
        // The global keyboard follows the ray: last touched window wins.
        screenPanel?.let { ScreenRegistry.activePanel = it }
        if (!hasWindowFocus()) window.decorView.requestFocus()
    }

    /** Right stick scrolls the remote desktop, like a mouse wheel. */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        // Horizon OS turns the right stick into a panel scroll before the app
        // sees joystick axes, so this is the event that actually arrives.
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            // Vertical only; horizontal scroll has no mapping on the server.
            val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (v != 0f) {
                Log.i("QHSpatial", "panel scroll v=$v")
                screenPanel?.pointerScroll(v * 400f)
                return true
            }
        }
        if (event.isFromSource(InputDevice.SOURCE_JOYSTICK) ||
            event.isFromSource(InputDevice.SOURCE_GAMEPAD)
        ) {
            val rightY = event.getAxisValue(MotionEvent.AXIS_RY)
            val leftY = event.getAxisValue(MotionEvent.AXIS_Y)
            val vertical = if (Math.abs(rightY) >= Math.abs(leftY)) rightY else leftY
            val now = SystemClock.uptimeMillis()
            if (Math.abs(vertical) > 0.35f) {
                if (now - lastStickScroll > 70) {
                    lastStickScroll = now
                    Log.i("QHSpatial", "stick vertical=$vertical (ry=$rightY y=$leftY)")
                    screenPanel?.pointerScroll(vertical * 120f)
                }
                return true
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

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

    override fun onPause() {
        // A panel backgrounded mid-press/mid-latch must not leave the host
        // button or modifier held down.
        screenPanel?.releaseLatched()
        super.onPause()
    }

    override fun onDestroy() {
        ScreenRegistry.closeKeyboard()
        ScreenRegistry.remove(output)
        super.onDestroy()
    }
}

@Composable
private fun ScreenContent(host: String, port: Int, output: String) {
    val context = LocalContext.current
    val panel = remember { mutableStateOf<ScreenPanel?>(null) }
    val mods = remember { mutableStateListOf<Int>() }

    // One-shot modifiers: after a normal chip key/click consumes them,
    // release so Ctrl/Shift don't stick for the next action.
    fun releaseChipMods() {
        val p = panel.value ?: return
        for (c in mods.toList()) p.pointerKeyUp(c)
        mods.clear()
    }
    fun tapKey(code: Int) {
        panel.value?.pointerKey(code, mods)
        releaseChipMods()
    }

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
                        (context as? ScreenActivity)?.attachPanel(p)
                        p.start()
                    }
                },
                modifier = Modifier.fillMaxSize(),
                onRelease = {
                    it.stop()
                    panel.value = null
                    (context as? ScreenActivity)?.attachPanel(null)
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
                            (context as? ScreenActivity)?.focusSelf()
                            val px = c.position.x
                            val py = c.position.y
                            val nx = (px / size.width).coerceIn(0f, 1f)
                            val ny = (py / size.height).coerceIn(0f, 1f)

                            val wheel = c.scrollDelta.y
                            if (wheel != 0f) {
                                panel.value?.pointerScroll(wheel * 400f)
                                // A scroll event is not a pointer move; treat
                                // its position as stale.
                                continue
                            }

                            if (c.pressed && !pressed) {
                                // Press immediately so a hold+move drag works,
                                // but hold the pointer still until the ray has
                                // moved enough; jitter then stays a click.
                                pressed = true
                                dragging = false
                                pressX = px
                                pressY = py
                                panel.value?.pointerMove(nx, ny)
                                panel.value?.pointerButton(1, true)
                            } else if (c.pressed && pressed) {
                                if (!dragging &&
                                    Math.hypot((px - pressX).toDouble(), (py - pressY).toDouble()) > 10.0
                                ) {
                                    dragging = true
                                }
                                if (dragging) panel.value?.pointerMove(nx, ny)
                            } else if (!c.pressed && pressed) {
                                pressed = false
                                if (dragging) {
                                    panel.value?.pointerMove(nx, ny)
                                }
                                panel.value?.pointerButton(1, false)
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
            KeyChip("⌨") { (context as? ScreenActivity)?.openKeyboard(output) }
            KeyChip("⌨✕") { ScreenRegistry.closeKeyboard() }
            KeyChip("▲") { panel.value?.pointerScrollPage(120f) }
            KeyChip("▼") { panel.value?.pointerScrollPage(-120f) }
            KeyChip("Esc") { tapKey(1) }
            KeyChip("Tab") { tapKey(15) }
            KeyChip("⏎") { tapKey(28) }
            KeyChip("←") { tapKey(105) }
            KeyChip("↑") { tapKey(103) }
            KeyChip("↓") { tapKey(108) }
            KeyChip("→") { tapKey(106) }
            KeyChip("L") { panel.value?.pointerClick(1); releaseChipMods() }
            KeyChip("M") { panel.value?.pointerClick(2); releaseChipMods() }
            KeyChip("R") { panel.value?.pointerClick(3); releaseChipMods() }
            ModChip("Ctrl", 29, mods, panel.value)
            ModChip("Alt", 56, mods, panel.value)
            ModChip("Super", 125, mods, panel.value)
            ModChip("Shift", 42, mods, panel.value)
        }
    }

}

@Composable
private fun KeyChip(label: String, active: Boolean = false, onClick: () -> Unit) {
    // Fire on press: clickable waits for release, and ray jitter between
    // pinch-down/up on a tilted panel cancels taps (the "dead Esc chip").
    var pressed by remember { mutableStateOf(false) }
    Surface(
        color = if (active || pressed) Color(0xFF2E7D6B) else Color(0xFF23232F),
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.pointerInput(onClick) {
            detectTapGestures(
                onPress = {
                    pressed = true
                    try {
                        onClick()
                        tryAwaitRelease()
                    } finally {
                        pressed = false
                    }
                }
            )
        },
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
private fun ModChip(label: String, code: Int, mods: MutableList<Int>, panel: ScreenPanel?) {
    KeyChip(label, active = mods.contains(code)) {
        if (mods.remove(code)) {
            panel?.pointerKeyUp(code)
        } else {
            mods.add(code)
            panel?.pointerKeyDown(code)
        }
    }
}




