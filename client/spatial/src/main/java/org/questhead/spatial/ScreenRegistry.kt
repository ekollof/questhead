package org.questhead.spatial

import androidx.compose.runtime.mutableStateListOf

/**
 * Screens that currently have their own window. Both the control panel and the
 * screen activities run in the same process, so a plain shared list is enough
 * to keep the "open" marker honest when a window is closed by the system.
 */
object ScreenRegistry {
    val open = mutableStateListOf<String>()

    fun add(name: String) {
        if (!open.contains(name)) open.add(name)
    }

    fun remove(name: String) {
        open.remove(name)
    }
}
