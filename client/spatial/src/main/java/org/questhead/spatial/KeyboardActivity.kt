package org.questhead.spatial

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Floating keyboard panel: its own top-level Home window, so the screen
 * window keeps its full height. Drag it underneath the screen window (and
 * tilt it with the panel's edge handles) to type "in the air"; the layout
 * follows the device locale and can be cycled in the panel header.
 */
class KeyboardActivity : ComponentActivity() {

    private val kbMods = mutableStateListOf<Int>()
    private var outputName = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val output = intent.getStringExtra("output") ?: ""
        outputName = output
        ScreenRegistry.registerKeyboard(this)

        setContent {
            MaterialTheme {
                Surface(color = Palette.bg) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(36.dp)
                                .background(Color(0xF21C1C26))
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Keyboard",
                                fontSize = 13.sp,
                                color = Palette.text,
                                fontWeight = FontWeight.Medium,
                            )
                            if (output.isNotEmpty()) {
                                Text(
                                    " · $output",
                                    fontSize = 12.sp,
                                    color = Palette.muted,
                                )
                            }
                            Spacer(Modifier.weight(1f))
                            Text(
                                "✕",
                                fontSize = 16.sp,
                                color = Palette.muted,
                                modifier = Modifier
                                    .clickable { finishAndRemoveTask() }
                                    .padding(8.dp),
                            )
                        }
                        FullKeyboard(
                            getPanel = { ScreenRegistry.panelFor(output) },
                            mods = kbMods,
                            initialLayout = layoutIndexForLocale(LocalConfiguration.current),
                        )
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        // Release modifiers this keyboard latched, like the screen chips do.
        val panel = ScreenRegistry.panelFor(outputName)
        for (code in kbMods) panel?.pointerKeyUp(code)
        kbMods.clear()
        ScreenRegistry.unregisterKeyboard(this)
        super.onDestroy()
    }
}
