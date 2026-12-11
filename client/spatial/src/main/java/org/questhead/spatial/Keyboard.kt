package org.questhead.spatial

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * One locale's letter/symbol block. [digits] and the symbol keys are
 * (unshifted, shifted) glyph pairs; letters shift to uppercase.
 */
internal data class KbChar(val normal: Char, val shifted: Char, val weight: Float = 1f)

internal data class KbLayout(
    val name: String,
    val digits: List<Pair<Char, Char>>,
    val rowTop: List<KbChar>,
    val rowMid: List<KbChar>,
    val rowBot: List<KbChar>,
)

private fun letters(s: String): List<KbChar> =
    s.map { KbChar(it, it.uppercaseChar()) }

internal val LAYOUTS = listOf(
    KbLayout(
        name = "English (US)",
        digits = listOf(
            '`' to '~', '1' to '!', '2' to '@', '3' to '#', '4' to '$', '5' to '%',
            '6' to '^', '7' to '&', '8' to '*', '9' to '(', '0' to ')',
            '-' to '_', '=' to '+',
        ),
        rowTop = letters("qwertyuiop") +
            listOf(KbChar('[', '{'), KbChar(']', '}'), KbChar('\\', '|', 1.5f)),
        rowMid = letters("asdfghjkl") + listOf(KbChar(';', ':'), KbChar('\'', '"')),
        rowBot = letters("zxcvbnm") +
            listOf(KbChar(',', '<'), KbChar('.', '>'), KbChar('/', '?')),
    ),
    KbLayout(
        name = "English (UK)",
        digits = listOf(
            '`' to '~', '1' to '!', '2' to '"', '3' to '#', '4' to '$', '5' to '%',
            '6' to '^', '7' to '&', '8' to '*', '9' to '(', '0' to ')',
            '-' to '_', '=' to '+',
        ),
        rowTop = letters("qwertyuiop") +
            listOf(KbChar('[', '{'), KbChar(']', '}'), KbChar('#', '~', 1.5f)),
        rowMid = letters("asdfghjkl") + listOf(KbChar(';', ':'), KbChar('\'', '@')),
        rowBot = letters("zxcvbnm") +
            listOf(KbChar(',', '<'), KbChar('.', '>'), KbChar('/', '?')),
    ),
    KbLayout(
        name = "Deutsch",
        digits = listOf(
            '^' to '`', '1' to '!', '2' to '"', '3' to '§', '4' to '$', '5' to '%',
            '6' to '&', '7' to '/', '8' to '(', '9' to ')', '0' to '=',
            'ß' to '?', '-' to '_',
        ),
        rowTop = letters("qwertzuio") + letters("p") +
            listOf(KbChar('ü', 'Ü'), KbChar('+', '*')),
        rowMid = letters("asdfghjkl") + listOf(KbChar('ö', 'Ö'), KbChar('ä', 'Ä')),
        rowBot = letters("yxcvbnm") +
            listOf(KbChar(',', ';'), KbChar('.', ':'), KbChar('-', '_')),
    ),
    KbLayout(
        name = "Français",
        digits = listOf(
            '&' to '1', 'é' to '2', '"' to '3', '\'' to '4', '(' to '5', '-' to '6',
            'è' to '7', '_' to '8', 'ç' to '9', 'à' to '0', ')' to '°', '=' to '+',
        ),
        rowTop = letters("azertyuiop") +
            listOf(KbChar('^', '¨'), KbChar('$', '£', 1.5f)),
        rowMid = letters("qsdfghjklm") + listOf(KbChar('ù', '%')),
        rowBot = letters("wxcvbn") +
            listOf(KbChar(',', '?'), KbChar('.', ':'), KbChar('/', '!')),
    ),
)

/** Pick the layout matching the device locale (en-GB / de / fr; else en-US). */
fun layoutIndexForLocale(config: Configuration): Int =
    layoutIndexForLocale(config.locales[0])

fun layoutIndexForLocale(locale: java.util.Locale): Int =
    when {
        locale.language == "de" -> 2
        locale.language == "fr" -> 3
        locale.language == "en" && locale.country == "GB" -> 1
        else -> 0
    }

/**
 * Custom 104-key keyboard, replacing the hidden-EditText IME sink (which
 * summoned Horizon's password-style keyboard). Keys send real text/evdev
 * to the focused remote window; the Shift/Caps keys here only select the
 * glyph layer locally, while Ctrl/Alt/Super latch on the host exactly like
 * the modifier chips.
 */
@Composable
fun FullKeyboard(
    getPanel: () -> ScreenPanel?,
    mods: MutableList<Int>,
    initialLayout: Int = 0,
) {
    var caps by remember { mutableStateOf(false) }
    var shift by remember { mutableStateOf(false) }
    var layoutIdx by remember { mutableStateOf(initialLayout.coerceIn(0, LAYOUTS.lastIndex)) }
    val layout = LAYOUTS[layoutIdx]

    fun releaseAllMods() {
        val p = getPanel() ?: return
        for (code in mods.toList()) p.pointerKeyUp(code)
        mods.clear()
    }

    fun sendText(s: String) {
        getPanel()?.pointerText(s)
        shift = false
        releaseAllMods()
    }
    fun sendKey(code: Int) {
        getPanel()?.pointerKey(code, mods)
        releaseAllMods()
    }
    fun glyph(kc: KbChar) {
        val c = when {
            shift -> kc.shifted
            caps && kc.normal.isLetter() -> kc.shifted
            else -> kc.normal
        }
        sendText(c.toString())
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
        releaseAllMods()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF14141C))
            .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Layout: ${layout.name} ▾",
                fontSize = 12.sp,
                color = Palette.muted,
                modifier = Modifier
                    .clickable { layoutIdx = (layoutIdx + 1) % LAYOUTS.size }
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
            Spacer(Modifier.weight(1f))
            if (caps) {
                Text("CAPS", fontSize = 11.sp, color = Palette.accent)
            }
        }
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
            for ((n, s) in layout.digits) {
                KbKey(n.toString(), sub = s.toString()) { glyph(KbChar(n, s)) }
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
            for (kc in layout.rowTop) {
                val label = if (shift || caps) kc.shifted.toString() else kc.normal.toString()
                val sub = when {
                    kc.normal.isLetter() -> null
                    shift -> kc.normal.toString()
                    else -> kc.shifted.toString()
                }
                KbKey(label, weight = kc.weight, sub = sub) { glyph(kc) }
            }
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
            for (kc in layout.rowMid) {
                val label = if (shift || caps) kc.shifted.toString() else kc.normal.toString()
                KbKey(label) { glyph(kc) }
            }
            KbKey("⏎", weight = 3f) { sendKey(28) }
            KbSpacer(1.8f)
            KbKey("4") { sendText("4") }
            KbKey("5") { sendText("5") }
            KbKey("6") { sendText("6") }
        }
        KbRow {
            KbKey("Shift", weight = 2.3f, active = shift) { shift = !shift }
            for (kc in layout.rowBot) {
                val label = if (shift || caps) kc.shifted.toString() else kc.normal.toString()
                KbKey(label) { glyph(kc) }
            }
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
    Box(Modifier.weight(weight).height(64.dp))
}

@Composable
private fun RowScope.KbKey(
    label: String,
    weight: Float = 1f,
    sub: String? = null,
    active: Boolean = false,
    onTap: () -> Unit,
) {
    // Fire on press, like a real key switch: clickable fires on release,
    // and ray jitter between pinch-down and pinch-up on a tilted panel
    // cancels taps intermittently.
    var pressed by remember { mutableStateOf(false) }
    Surface(
        color = if (active || pressed) Color(0xFF2E7D6B) else Color(0xFF23232F),
        shape = RoundedCornerShape(6.dp),
        modifier = Modifier.weight(weight).height(64.dp)
            .pointerInput(onTap) {
                detectTapGestures(
                    onPress = {
                        pressed = true
                        try {
                            onTap()
                            tryAwaitRelease()
                        } finally {
                            pressed = false
                        }
                    }
                )
            },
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
