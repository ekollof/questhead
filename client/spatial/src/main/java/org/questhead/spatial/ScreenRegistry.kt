package org.questhead.spatial

import androidx.compose.runtime.mutableStateListOf

/**
 * Screens that currently have their own window. Both the control panel and the
 * screen activities run in the same process, so a plain shared list is enough
 * to keep the "open" marker honest when a window is closed by the system.
 */
object ScreenRegistry {
    val open = mutableStateListOf<String>()

    private val windows = mutableMapOf<String, ScreenActivity>()
    private val panels = mutableMapOf<String, ScreenPanel>()

    private var keyboard: KeyboardActivity? = null

    fun setPanel(output: String, panel: ScreenPanel?) {
        if (panel == null) panels.remove(output) else panels[output] = panel
    }

    fun panelFor(output: String): ScreenPanel? = panels[output]

    fun add(name: String) {
        if (!open.contains(name)) open.add(name)
    }

    fun register(name: String, activity: ScreenActivity) {
        windows[name] = activity
        add(name)
    }

    fun remove(name: String) {
        open.remove(name)
        windows.remove(name)
        panels.remove(name)
    }

    fun registerKeyboard(activity: KeyboardActivity) {
        keyboard = activity
    }

    fun unregisterKeyboard(activity: KeyboardActivity) {
        if (keyboard === activity) keyboard = null
    }

    fun keyboardOpen(): Boolean = keyboard != null

    fun bringKeyboardFront() {
        keyboard?.let { a ->
            a.startActivity(
                android.content.Intent(a, KeyboardActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            )
        }
    }

    fun closeKeyboard() {
        keyboard?.finishAndRemoveTask()
        keyboard = null
    }

    /** Finish the window streaming this screen, if one is open. */
    fun close(name: String) {
        windows.remove(name)?.finishAndRemoveTask()
        open.remove(name)
    }

    /** Close every screen window, e.g. before starting a clean layout. */
    fun closeAll() {
        val all = windows.values.toList()
        windows.clear()
        open.clear()
        closeKeyboard()
        for (a in all) a.finishAndRemoveTask()
    }
}
