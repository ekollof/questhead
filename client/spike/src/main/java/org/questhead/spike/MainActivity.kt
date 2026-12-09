package org.questhead.spike

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import metavrx.layout.compose.SpatialScene
import metavrx.layout.window.compose.SpatialWindow
import metavrx.layout.window.compose.layout.WindowModifier
import metavrx.layout.window.compose.layout.size

/**
 * Throwaway feasibility spike for the Meta VR Layout SDK.
 *
 * Answers the two questions that decide whether the real client should adopt
 * spatial windows:
 *   1. can a window be given an explicit size (here 21:9, 4:3 and 1:1)?
 *   2. does a SurfaceView render (and animate) inside one?
 *
 * If both hold, each mirrored screen can live in its own correctly-shaped
 * window instead of letterboxing inside an OS-shaped panel.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SpatialScene(theme = { content -> MaterialTheme { content() } }) {
                Text(
                    "QuestHead spatial spike — three sized windows should appear:\n" +
                        "21:9, 4:3, 1:1. Each must show a moving coloured circle.",
                    modifier = Modifier.fillMaxSize()
                )
                SpatialWindow(
                    key = "wide",
                    modifier = WindowModifier.size(768.dp, 324.dp),
                ) {
                    AndroidView(
                        factory = { AnimatedSurfaceView(it) },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                SpatialWindow(
                    key = "classic",
                    modifier = WindowModifier.size(540.dp, 405.dp),
                ) {
                    AndroidView(
                        factory = { AnimatedSurfaceView(it) },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                SpatialWindow(
                    key = "square",
                    modifier = WindowModifier.size(405.dp, 405.dp),
                ) {
                    AndroidView(
                        factory = { AnimatedSurfaceView(it) },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

/** SurfaceView that paints an animated circle and its own pixel size. */
class AnimatedSurfaceView(context: Context) : FrameLayout(context) {
    private val surface = SurfaceView(context)

    @Volatile private var running = false

    init {
        addView(surface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                running = true
                start(holder)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                running = false
            }
        })
    }

    private fun start(holder: SurfaceHolder) {
        Thread {
            var i = 0
            while (running) {
                var canvas: Canvas? = null
                try {
                    canvas = holder.lockCanvas() ?: continue
                    canvas.drawColor(Color.BLACK)
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                    paint.color = Color.HSVToColor(floatArrayOf((i * 4f) % 360f, 0.9f, 1f))
                    canvas.drawCircle(
                        canvas.width / 2f,
                        canvas.height / 2f,
                        minOf(canvas.width, canvas.height) / 3f,
                        paint,
                    )
                    paint.color = Color.WHITE
                    paint.textSize = 56f
                    canvas.drawText("${canvas.width}x${canvas.height}", 40f, 80f, paint)
                    i++
                } catch (_: Exception) {
                } finally {
                    if (canvas != null) {
                        try {
                            holder.unlockCanvasAndPost(canvas)
                        } catch (_: Exception) {
                        }
                    }
                }
                Thread.sleep(33)
            }
        }.start()
    }
}
