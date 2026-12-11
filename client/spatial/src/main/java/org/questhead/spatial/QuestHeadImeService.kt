package org.questhead.spatial

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/**
 * QuestHead's own system keyboard (dual-mode IME).
 *
 * Enabled and selected like any Android IME (Settings > Virtual keyboard,
 * or `adb shell ime set org.questhead.spatial/.QuestHeadImeService`).
 * Horizon OS then places it in front of the user at an angle, in the
 * active locale's subtype layout — placement no app panel can request.
 *
 * Two modes, decided by the focused editor:
 *  - **Remote mode** (our hidden sink in ScreenActivity, package matches):
 *    keys go straight to the active screen window's session via
 *    [ScreenRegistry.activePanel] — text through the batched text path,
 *    special keys as evdev, modifiers latched one-shot on the host.
 *  - **Generic mode** (any other app): behaves as a normal keyboard —
 *    commitText into the focused editor, editor actions for Enter,
 *    key events for navigation/F-keys.
 *
 * The view is built from plain Views (not Compose) so it survives
 * Horizon OS's wildly variable IME window sizes: rows share height by
 * weight and relayout at any window size.
 */
class QuestHeadImeService : InputMethodService() {

    private var remoteMode = false
    private var caps = false
    private var localShift = false
    private var layoutIdx = 0
    private val latched = mutableSetOf<Int>()

    private var rootView: LinearLayout? = null
    private var targetLabel: TextView? = null
    private var capsLabel: TextView? = null
    private val glyphButtons = mutableListOf<Pair<Button, KbChar>>()
    private val modButtons = mutableMapOf<Int, Button>()
    private var shiftButtons = mutableListOf<Button>()
    private var capsButton: Button? = null

    // ---- lifecycle ---------------------------------------------------------

    override fun onCreateInputView(): View {
        layoutIdx = layoutIndexForLocale(resources.configuration.locales[0])
        applyWindowSize()
        return buildRoot().also { rootView = it }
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        // The system resets the IME window to its 780x355 default between
        // sessions; re-assert our larger size every time we are shown.
        applyWindowSize()
    }

    private fun applyWindowSize() {
        // Horizon hands IMEs a small fixed window (780x355px measured),
        // which makes 104 keys ~40px wide. The window honors setLayout
        // (verified in dumpsys: Requested w/h follow the request).
        // Re-measure after resizing: the view hierarchy was first laid
        // out at the old size and otherwise keeps the old row widths,
        // clipping the right-hand clusters inside the new window.
        runCatching {
            window?.window?.setLayout(1200, 440)
        }
        // The hierarchy was first measured at the full-display width the
        // shell hands IMEs initially; without forcing a re-measure at the
        // requested size, rows keep the old widths and the right-hand
        // clusters clip inside the window.
        rootView?.let { root ->
            root.measure(
                View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(440, View.MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, 1200, 440)
        }
    }

    override fun onStartInput(info: EditorInfo, restarting: Boolean) {
        super.onStartInput(info, restarting)
        remoteMode = info.packageName == packageName
        targetLabel?.text = if (remoteMode) "QuestHead · remote" else "Keyboard"
    }

    @Suppress("DEPRECATION")
    override fun onCurrentInputMethodSubtypeChanged(subtype: InputMethodSubtype) {
        super.onCurrentInputMethodSubtypeChanged(subtype)
        val locale = runCatching {
            Locale.forLanguageTag(subtype.locale.replace('_', '-'))
        }.getOrNull() ?: return
        val idx = layoutIndexForLocale(locale)
        if (idx != layoutIdx) {
            layoutIdx = idx
            refresh()
        }
    }

    private fun refresh() {
        val root = buildRoot()
        rootView = root
        setInputView(root)
    }

    // ---- key actions ---------------------------------------------------------

    private fun panel() = ScreenRegistry.activePanel

    private fun typeText(s: String) {
        if (remoteMode) {
            panel()?.pointerText(s)
        } else if (latched.isNotEmpty() && s.length == 1 && s[0].isLetter()) {
            sendLetterWithMeta(s[0])
        } else {
            currentInputConnection?.commitText(s, 1)
        }
        localShift = false
        releaseAllMods()
        relabel()
    }

    private fun pressKey(evdev: Int) {
        if (remoteMode) {
            panel()?.pointerKey(evdev, emptyList())
        } else {
            genericKey(evdev)
        }
        localShift = false
        releaseAllMods()
        relabel()
    }

    private fun backspace() {
        if (remoteMode) {
            panel()?.pointerBackspace()
        } else {
            sendKeyPair(KeyEvent.KEYCODE_DEL, 0)
        }
        localShift = false
        releaseAllMods()
        relabel()
    }

    private fun toggleMod(evdev: Int) {
        if (latched.remove(evdev)) {
            if (remoteMode) panel()?.pointerKeyUp(evdev)
        } else {
            latched.add(evdev)
            if (remoteMode) panel()?.pointerKeyDown(evdev)
        }
        updateModBg(evdev)
    }

    private fun releaseAllMods() {
        if (latched.isEmpty()) return
        val copy = latched.toList()
        latched.clear()
        if (remoteMode) for (code in copy) panel()?.pointerKeyUp(code)
        for (code in copy) updateModBg(code)
    }

    private fun glyph(kc: KbChar): Char = when {
        localShift -> kc.shifted
        caps && kc.normal.isLetter() -> kc.shifted
        else -> kc.normal
    }

    private fun relabel() {
        for ((btn, kc) in glyphButtons) {
            btn.text = labelFor(kc)
        }
        capsLabel?.visibility = if (caps) View.VISIBLE else View.INVISIBLE
        capsButton?.background = roundedBg(caps)
        for (b in shiftButtons) b.background = roundedBg(localShift)
    }

    private fun labelFor(kc: KbChar): String {
        val main = glyph(kc).toString()
        return if (kc.normal.isLetter()) main else "$main\n${kc.shifted}"
    }

    // ---- generic-mode key events --------------------------------------------

    private fun metaForLatched(): Int {
        var m = 0
        if (latched.contains(29) || latched.contains(97)) m = m or KeyEvent.META_CTRL_ON
        if (latched.contains(42) || latched.contains(54)) m = m or KeyEvent.META_SHIFT_ON
        if (latched.contains(56) || latched.contains(100)) m = m or KeyEvent.META_ALT_ON
        if (latched.contains(125) || latched.contains(126)) m = m or KeyEvent.META_META_ON
        return m
    }

    private fun sendKeyPair(androidCode: Int, meta: Int) {
        val now = SystemClock.uptimeMillis()
        val ic = currentInputConnection ?: return
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, androidCode, 0, meta))
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, androidCode, 0, meta))
    }

    private fun sendLetterWithMeta(ch: Char) {
        val code = KeyEvent.KEYCODE_A + (ch.lowercaseChar() - 'a')
        sendKeyPair(code, metaForLatched())
    }

    private fun genericKey(evdev: Int) {
        if (evdev == 28) {
            val action = currentInputEditorInfo
                ?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: 0
            if (action != 0 && action != EditorInfo.IME_ACTION_NONE) {
                currentInputConnection?.performEditorAction(action)
                return
            }
        }
        val code = androidKeyFor(evdev) ?: return
        sendKeyPair(code, metaForLatched())
    }

    private fun androidKeyFor(evdev: Int): Int? = when (evdev) {
        28 -> KeyEvent.KEYCODE_ENTER
        96 -> KeyEvent.KEYCODE_NUMPAD_ENTER
        14 -> KeyEvent.KEYCODE_DEL
        111 -> KeyEvent.KEYCODE_FORWARD_DEL
        15 -> KeyEvent.KEYCODE_TAB
        1 -> KeyEvent.KEYCODE_ESCAPE
        57 -> KeyEvent.KEYCODE_SPACE
        58 -> KeyEvent.KEYCODE_CAPS_LOCK
        103 -> KeyEvent.KEYCODE_DPAD_UP
        108 -> KeyEvent.KEYCODE_DPAD_DOWN
        105 -> KeyEvent.KEYCODE_DPAD_LEFT
        106 -> KeyEvent.KEYCODE_DPAD_RIGHT
        102 -> KeyEvent.KEYCODE_MOVE_HOME
        107 -> KeyEvent.KEYCODE_MOVE_END
        104 -> KeyEvent.KEYCODE_PAGE_UP
        109 -> KeyEvent.KEYCODE_PAGE_DOWN
        110 -> KeyEvent.KEYCODE_INSERT
        99 -> KeyEvent.KEYCODE_SYSRQ
        70 -> KeyEvent.KEYCODE_SCROLL_LOCK
        119 -> KeyEvent.KEYCODE_BREAK
        in 59..68 -> KeyEvent.KEYCODE_F1 + (evdev - 59)
        87 -> KeyEvent.KEYCODE_F11
        88 -> KeyEvent.KEYCODE_F12
        69 -> KeyEvent.KEYCODE_NUM_LOCK
        else -> null
    }

    // ---- view construction ----------------------------------------------------

    private fun roundedBg(active: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 6f * resources.displayMetrics.density
            setColor(if (active) Color.rgb(0x2E, 0x7D, 0x6B) else Color.rgb(0x23, 0x23, 0x2F))
        }

    private fun updateModBg(evdev: Int) {
        modButtons[evdev]?.background = roundedBg(latched.contains(evdev))
    }

    private fun keyButton(
        label: String,
        weight: Float = 1f,
        kc: KbChar? = null,
        modCode: Int? = null,
        onDown: () -> Unit,
    ): Button {
        val b = Button(this)
        b.text = label
        b.textSize = 13f
        b.isAllCaps = false
        b.setPadding(0, 0, 0, 0)
        b.minimumWidth = 0
        b.minimumHeight = 0
        b.setTextColor(Color.rgb(0xF2, 0xF2, 0xF7))
        b.background = roundedBg(false)
        b.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.background = roundedBg(true)
                    onDown()
                    v.performClick()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.background = roundedBg(modCode?.let { latched.contains(it) } ?: false)
                    true
                }
                else -> false
            }
        }
        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
        val m = (2 * resources.displayMetrics.density).toInt()
        lp.setMargins(m, m, m, m)
        b.layoutParams = lp
        if (kc != null) glyphButtons.add(b to kc)
        if (modCode != null) modButtons[modCode] = b
        return b
    }

    private fun row(): LinearLayout {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        r.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        )
        return r
    }

    private fun spacer(weight: Float): View {
        val v = View(this)
        v.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
        return v
    }

    private fun buildRoot(): View {
        glyphButtons.clear()
        modButtons.clear()
        shiftButtons = mutableListOf()
        capsButton = null

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.rgb(0x14, 0x14, 0x1C))
        root.setPadding(
            (6 * resources.displayMetrics.density).toInt(),
            (6 * resources.displayMetrics.density).toInt(),
            (6 * resources.displayMetrics.density).toInt(),
            (6 * resources.displayMetrics.density).toInt(),
        )

        // Header: target, layout cycler, CAPS indicator, IME switcher.
        val header = LinearLayout(this)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        val title = TextView(this)
        title.text = if (remoteMode) "QuestHead · remote" else "Keyboard"
        title.textSize = 13f
        title.setTextColor(Color.WHITE)
        targetLabel = title
        val layoutLabel = TextView(this)
        layoutLabel.text = "Layout: ${LAYOUTS[layoutIdx].name} ▾"
        layoutLabel.textSize = 12f
        layoutLabel.setTextColor(Color.rgb(0x9C, 0x9C, 0xAD))
        layoutLabel.setOnClickListener {
            layoutIdx = (layoutIdx + 1) % LAYOUTS.size
            refresh()
        }
        val capsLbl = TextView(this)
        capsLbl.text = "CAPS"
        capsLbl.textSize = 11f
        capsLbl.setTextColor(Color.rgb(0x9E, 0xE3, 0x6A))
        capsLbl.visibility = if (caps) View.VISIBLE else View.INVISIBLE
        capsLabel = capsLbl
        val switcher = TextView(this)
        switcher.text = "🌐"
        switcher.textSize = 16f
        switcher.setOnClickListener {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                .showInputMethodPicker()
        }
        header.addView(title)
        header.addView(layoutLabel)
        val sp = View(this)
        sp.layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        header.addView(sp)
        header.addView(capsLbl)
        header.addView(switcher)
        root.addView(header)

        val layout = LAYOUTS[layoutIdx]

        fun letterKey(kc: KbChar, weight: Float = 1f) =
            keyButton(labelFor(kc), weight, kc = kc) { typeText(glyph(kc).toString()) }

        fun modKey(label: String, code: Int, weight: Float = 1f) =
            keyButton(label, weight, modCode = code) { toggleMod(code) }

        // Function row
        root.addView(row().apply {
            addView(keyButton("Esc") { pressKey(1) })
            listOf(59, 60, 61, 62, 63, 64, 65, 66, 67, 68, 87, 88)
                .forEachIndexed { i, code -> addView(keyButton("F${i + 1}") { pressKey(code) }) }
            addView(keyButton("PrtSc", 1.2f) { pressKey(99) })
            addView(keyButton("ScrLk", 1.2f) { pressKey(70) })
            addView(keyButton("Pause", 1.2f) { pressKey(119) })
        })

        // Number row + nav + numpad top
        root.addView(row().apply {
            for ((n, s) in layout.digits) {
                val kc = KbChar(n, s)
                addView(keyButton("$n\n$s", kc = kc) { typeText(glyph(kc).toString()) })
            }
            addView(keyButton("⌫", 2f) { backspace() })
            addView(keyButton("Ins") { pressKey(110) })
            addView(keyButton("Home") { pressKey(102) })
            addView(keyButton("PgUp") { pressKey(104) })
            addView(keyButton("Num") { pressKey(69) })
            addView(keyButton("/") { typeText("/") })
            addView(keyButton("*") { typeText("*") })
            addView(keyButton("-") { typeText("-") })
        })

        // Tab + top letter row + nav + numpad
        root.addView(row().apply {
            addView(keyButton("Tab", 1.5f) { pressKey(15) })
            for (kc in layout.rowTop) addView(letterKey(kc, kc.weight))
            addView(keyButton("Del") { pressKey(111) })
            addView(keyButton("End") { pressKey(107) })
            addView(keyButton("PgDn") { pressKey(109) })
            addView(keyButton("7") { typeText("7") })
            addView(keyButton("8") { typeText("8") })
            addView(keyButton("9") { typeText("9") })
            addView(keyButton("+") { typeText("+") })
        })

        // Caps + home row + Enter + numpad
        root.addView(row().apply {
            val capsBtn = keyButton("Caps", 1.8f) {
                caps = !caps
                if (remoteMode) panel()?.pointerKey(58, emptyList())
                else sendKeyPair(KeyEvent.KEYCODE_CAPS_LOCK, 0)
                relabel()
            }
            capsButton = capsBtn
            addView(capsBtn)
            for (kc in layout.rowMid) addView(letterKey(kc))
            addView(keyButton("⏎", 3f) { pressKey(28) })
            addView(spacer(1.8f))
            addView(keyButton("4") { typeText("4") })
            addView(keyButton("5") { typeText("5") })
            addView(keyButton("6") { typeText("6") })
        })

        // Shift + bottom letters + arrows + numpad
        root.addView(row().apply {
            val s1 = keyButton("Shift", 2.3f) { localShift = !localShift; relabel() }
            shiftButtons.add(s1); addView(s1)
            for (kc in layout.rowBot) addView(letterKey(kc))
            val s2 = keyButton("Shift", 1.8f) { localShift = !localShift; relabel() }
            shiftButtons.add(s2); addView(s2)
            addView(spacer(1f))
            addView(keyButton("↑") { pressKey(103) })
            addView(spacer(1f))
            addView(keyButton("1") { typeText("1") })
            addView(keyButton("2") { typeText("2") })
            addView(keyButton("3") { typeText("3") })
            addView(keyButton("⏎") { pressKey(96) })
        })

        // Modifiers + space + arrows + numpad bottom
        root.addView(row().apply {
            addView(modKey("Ctrl", 29, 1.3f))
            addView(modKey("Super", 125, 1.3f))
            addView(modKey("Alt", 56, 1.3f))
            addView(keyButton("Space", 5f) { typeText(" ") })
            addView(modKey("Alt", 100, 1.3f))
            addView(modKey("Super", 126, 1.3f))
            addView(keyButton("Menu", 1.3f) { pressKey(139) })
            addView(modKey("Ctrl", 97, 1.3f))
            addView(keyButton("←") { pressKey(105) })
            addView(keyButton("↓") { pressKey(108) })
            addView(keyButton("→") { pressKey(106) })
            addView(keyButton("0", 2f) { typeText("0") })
            addView(keyButton(".") { typeText(".") })
        })

        // Explicit panel bounds, centered in a full-window frame: the IME
        // window is first measured at full-display width, and only an
        // explicit width keeps row weights distributing over 1200px
        // instead of the display width (which clipped the right-hand
        // key clusters inside the panel).
        val frame = android.widget.FrameLayout(this)
        frame.addView(
            root,
            android.widget.FrameLayout.LayoutParams(
                1200,
                440,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ),
        )
        return frame
    }
}
