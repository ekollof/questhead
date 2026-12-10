package org.questhead.spatial

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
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
    }

    /** Take shell focus when the ray enters, so the stick scrolls this panel. */
    fun focusSelf() {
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
        ScreenRegistry.remove(output)
        super.onDestroy()
    }
}

@Composable
private fun ScreenContent(host: String, port: Int, output: String) {
    val context = LocalContext.current
    val panel = remember { mutableStateOf<ScreenPanel?>(null) }
    val mods = remember { mutableStateListOf<Int>() }
    var kbOpen by remember { mutableStateOf(false) }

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

        if (kbOpen) {
            FullKeyboard(getPanel = { panel.value }, mods = mods)
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .background(Color(0xF2111118))
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            KeyChip("⌨") { kbOpen = true }
            KeyChip("⌨✕") { kbOpen = false }
            KeyChip("▲") { panel.value?.pointerScrollPage(120f) }
            KeyChip("▼") { panel.value?.pointerScrollPage(-120f) }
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
            ModChip("Ctrl", 29, mods, panel.value)
            ModChip("Alt", 56, mods, panel.value)
            ModChip("Super", 125, mods, panel.value)
            ModChip("Shift", 42, mods, panel.value)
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

/**
 * Custom 104-key keyboard, replacing the hidden-EditText IME sink (which
 * summoned Horizon's password-style keyboard). Keys send real text/evdev
 * to the focused remote window; the Shift/Caps keys here only select the
 * glyph layer locally, while Ctrl/Alt/Super latch on the host exactly like
 * the modifier chips below.
 */
@Composable
private fun FullKeyboard(getPanel: () -> ScreenPanel?, mods: MutableList<Int>) {
    var caps by remember { mutableStateOf(false) }
    var shift by remember { mutableStateOf(false) }

    fun sendText(s: String) {
        getPanel()?.pointerText(s)
        shift = false
    }
    fun sendKey(code: Int) {
        getPanel()?.pointerKey(code, mods)
    }
    fun letter(ch: Char) {
        val c = if (shift || caps) ch.uppercaseChar() else ch
        sendText(c.toString())
    }
    fun symbol(normal: Char, shifted: Char) {
        sendText((if (shift) shifted else normal).toString())
    }
    fun toggleMod(code: Int) {
        val p = getPanel() ?: return
        if (mods.remove(code)) p.pointerKeyUp(code)
        else {
            mods.add(code)
            p.pointerKeyDown(code)
        }
    }
    fun backspace() {
        getPanel()?.pointerBackspace()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF14141C))
            .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        KbRow {
            KbKey("Esc") { sendKey(1) }
            listOf(59, 60, 61, 62, 63, 64, 65, 66, 67, 68, 87, 88).forEachIndexed { i, code ->
                KbKey("F${i + 1}") { sendKey(code) }
            }
            KbKey("PrtSc", weight = 1.2f) { sendKey(99) }
            KbKey("ScrLk", weight = 1.2f) { sendKey(70) }
            KbKey("Pause", weight = 1.2f) { sendKey(119) }
        }
        KbRow {
            for ((n, s) in listOf(
                '`' to '~', '1' to '!', '2' to '@', '3' to '#', '4' to '$', '5' to '%',
                '6' to '^', '7' to '&', '8' to '*', '9' to '(', '0' to ')',
                '-' to '_', '=' to '+',
            )) {
                KbKey(n.toString(), sub = s.toString()) { symbol(n, s) }
            }
            KbKey("⌫", weight = 2f) { backspace() }
            KbKey("Ins") { sendKey(110) }
            KbKey("Home") { sendKey(102) }
            KbKey("PgUp") { sendKey(104) }
            KbKey("Num") { sendKey(69) }
            KbKey("/") { sendText("/") }
            KbKey("*") { sendText("*") }
            KbKey("-") { sendText("-") }
        }
        KbRow {
            KbKey("Tab", weight = 1.5f) { sendKey(15) }
            for (ch in "qwertyuiop") {
                val label = if (shift || caps) ch.uppercaseChar().toString() else ch.toString()
                KbKey(label) { letter(ch) }
            }
            KbKey("[", sub = "{") { symbol('[', '{') }
            KbKey("]", sub = "}") { symbol(']', '}') }
            KbKey("\\", weight = 1.5f, sub = "|") { symbol('\\', '|') }
            KbKey("Del") { sendKey(111) }
            KbKey("End") { sendKey(107) }
            KbKey("PgDn") { sendKey(109) }
            KbKey("7") { sendText("7") }
            KbKey("8") { sendText("8") }
            KbKey("9") { sendText("9") }
            KbKey("+") { sendText("+") }
        }
        KbRow {
            KbKey(
                "Caps", weight = 1.8f, active = caps,
                onTap = { caps = !caps; sendKey(58) },
            )
            for (ch in "asdfghjkl") {
                val label = if (shift || caps) ch.uppercaseChar().toString() else ch.toString()
                KbKey(label) { letter(ch) }
            }
            KbKey(";", sub = ":") { symbol(';', ':') }
            KbKey("'", sub = "\"") { symbol('\'', '"') }
            KbKey("⏎", weight = 2.2f) { sendKey(28) }
            KbSpacer(3f)
            KbKey("4") { sendText("4") }
            KbKey("5") { sendText("5") }
            KbKey("6") { sendText("6") }
        }
        KbRow {
            KbKey("Shift", weight = 2.3f, active = shift) { shift = !shift }
            for (ch in "zxcvbnm") {
                val label = if (shift || caps) ch.uppercaseChar().toString() else ch.toString()
                KbKey(label) { letter(ch) }
            }
            KbKey(",", sub = "<") { symbol(',', '<') }
            KbKey(".", sub = ">") { symbol('.', '>') }
            KbKey("/", sub = "?") { symbol('/', '?') }
            KbKey("Shift", weight = 1.8f, active = shift) { shift = !shift }
            KbSpacer(1f)
            KbKey("↑") { sendKey(103) }
            KbSpacer(1f)
            KbKey("1") { sendText("1") }
            KbKey("2") { sendText("2") }
            KbKey("3") { sendText("3") }
            KbKey("⏎") { sendKey(96) }
        }
        KbRow {
            KbKey("Ctrl", weight = 1.3f, active = mods.contains(29)) { toggleMod(29) }
            KbKey("Super", weight = 1.3f, active = mods.contains(125)) { toggleMod(125) }
            KbKey("Alt", weight = 1.3f, active = mods.contains(56)) { toggleMod(56) }
            KbKey("Space", weight = 5f) { sendText(" ") }
            KbKey("Alt", weight = 1.3f, active = mods.contains(100)) { toggleMod(100) }
            KbKey("Super", weight = 1.3f, active = mods.contains(126)) { toggleMod(126) }
            KbKey("Menu", weight = 1.3f) { sendKey(139) }
            KbKey("Ctrl", weight = 1.3f, active = mods.contains(97)) { toggleMod(97) }
            KbKey("←") { sendKey(105) }
            KbKey("↓") { sendKey(108) }
            KbKey("→") { sendKey(106) }
            KbKey("0", weight = 2f) { sendText("0") }
            KbKey(".") { sendText(".") }
        }
    }
}

@Composable
private fun KbRow(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        content = content,
    )
}

@Composable
private fun RowScope.KbSpacer(weight: Float) {
    Box(Modifier.weight(weight).height(42.dp))
}

@Composable
private fun RowScope.KbKey(
    label: String,
    weight: Float = 1f,
    sub: String? = null,
    active: Boolean = false,
    onTap: () -> Unit,
) {
    Surface(
        color = if (active) Color(0xFF2E4A3C) else Color(0xFF23232F),
        shape = RoundedCornerShape(6.dp),
        modifier = Modifier.weight(weight).height(42.dp).clickable { onTap() },
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                label,
                fontSize = 12.sp,
                color = if (active) Palette.accent else Color(0xFFF2F2F7),
            )
            if (sub != null) {
                Text(sub, fontSize = 9.sp, color = Palette.muted)
            }
        }
    }
}
