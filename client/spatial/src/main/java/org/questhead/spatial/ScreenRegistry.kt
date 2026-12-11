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

    /**
     * Panel of the screen window the ray last touched. The IME is global:
     * it types into this window, whichever screen that is.
     */
    var activePanel: ScreenPanel? = null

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
        for (a in all) a.finishAndRemoveTask()
    }
}
