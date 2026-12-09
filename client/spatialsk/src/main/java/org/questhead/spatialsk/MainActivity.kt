package org.questhead.spatialsk

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Bundle
import android.util.Log
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.SpatialFeature
import com.meta.spatial.core.Vector3
import com.meta.spatial.isdk.IsdkPanelResize
import com.meta.spatial.isdk.ResizeMode
import com.meta.spatial.runtime.ButtonBits
import com.meta.spatial.runtime.HitInfo
import com.meta.spatial.runtime.InputListener
import com.meta.spatial.runtime.ReferenceSpace
import com.meta.spatial.runtime.SceneObject
import com.meta.spatial.runtime.StereoMode
import com.meta.spatial.toolkit.AppSystemActivity
import com.meta.spatial.toolkit.Grabbable
import com.meta.spatial.toolkit.Hittable
import com.meta.spatial.toolkit.MediaPanelRenderOptions
import com.meta.spatial.toolkit.MediaPanelSettings
import com.meta.spatial.toolkit.MeshCollision
import com.meta.spatial.toolkit.Panel
import com.meta.spatial.toolkit.PanelRegistration
import com.meta.spatial.toolkit.PixelDisplayOptions
import com.meta.spatial.toolkit.QuadShapeOptions
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.VideoSurfacePanelRegistration
import com.meta.spatial.vr.VRFeature
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Spatial SDK client: one native panel per mirrored screen.
 *
 * Unlike the activity/child-window route, these panels are first-class scene
 * objects, so they are ray-interactive, grabbable, and resize with the aspect
 * ratio preserved (IsdkPanelResize). A VideoSurfacePanelRegistration hands us a
 * real Surface, which MediaCodec writes straight into — no SurfaceView needed.
 */
class MainActivity : AppSystemActivity() {

    // Spike: pin to a physical screen so the panel has real content. Once the
    // screen picker lands this comes from the UI.
    private val stream = StreamClient(output = "DP-2")
    private var panel: Entity? = null
    private val discovered = AtomicBoolean(false)

    override fun registerFeatures(): List<SpatialFeature> = listOf(VRFeature(this))

    /**
     * Input: the SDK reports the hit point as a texture coordinate, so the
     * pointer maps straight onto the streamed screen. The listener goes on the
     * panel's own SceneObject — the ISDK listener system only feeds ISDK
     * components and never sees raw panel hits.
     */
    private val inputListener = object : InputListener {
        private var lastState = 0

        override fun onInput(
            receiver: SceneObject,
            hitInfo: HitInfo,
            sourceOfInput: Entity,
            changed: Int,
            buttonState: Int,
            downTime: Long,
        ): Boolean {
            val (nx, ny) = uv(hitInfo)
            // Every input event carries a fresh hit point; moving the host
            // pointer here is what makes the ray track the desktop cursor.
            stream.move(nx, ny)

            val primary = ButtonBits.ButtonTriggerL or ButtonBits.ButtonTriggerR or
                ButtonBits.ButtonA
            val secondary = ButtonBits.ButtonB or ButtonBits.ButtonX

            val primaryNow = (buttonState and primary) != 0
            val primaryBefore = (lastState and primary) != 0
            if (primaryNow != primaryBefore) {
                Log.i(TAG, "primary $primaryNow")
                stream.button(1, primaryNow)
            }

            val secondaryNow = (buttonState and secondary) != 0
            val secondaryBefore = (lastState and secondary) != 0
            if (secondaryNow != secondaryBefore) {
                Log.i(TAG, "secondary $secondaryNow")
                stream.button(3, secondaryNow)
            }

            lastState = buttonState
            // Let the ISDK also see these events: Grabbable needs the squeeze,
            // which is a different bit, so consuming here would only hurt.
            return false
        }
    }

    override fun registerPanels(): List<PanelRegistration> = listOf(
        VideoSurfacePanelRegistration(
            R.id.video_panel,
            surfaceConsumer = { _, surface ->
                Log.i(TAG, "panel surface ready")
                stream.attachSurface(surface)
            },
            settingsCreator = {
                MediaPanelSettings(
                    // 16:9 to start; the resize handles keep whatever aspect the
                    // panel was created with.
                    shape = QuadShapeOptions(width = 1.6f, height = 0.9f),
                    display = PixelDisplayOptions(width = 1920, height = 1080),
                    rendering = MediaPanelRenderOptions(stereoMode = StereoMode.None),
                )
            },
            panelSetup = { so, _ ->
                so.addInputListener(inputListener)
                Log.i(TAG, "panel input listener attached")
            },
        )
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        stream.onConfig = { codec, w, h -> Log.i(TAG, "streaming $codec ${w}x$h") }
        discover()
    }

    override fun onSceneReady() {
        super.onSceneReady()
        Log.i(TAG, "scene ready")
        // Without this the scene origin sits at eye level, so a panel placed at
        // y=1.55 ends up above the user's head.
        scene.setReferenceSpace(ReferenceSpace.LOCAL_FLOOR)
        // Show the room instead of a black void: the panels float in
        // passthrough. The Horizon home environment belongs to the system app,
        // so an immersive app cannot draw into it.
        scene.enablePassthrough(true)
        val e = Entity.create(
            Panel(R.id.video_panel),
            // Spatial SDK is Z-forward and panel fronts face -Z, so a plain
            // positive Z places the panel ahead of the user, facing them.
            Transform(Pose(Vector3(0f, 1.55f, 1.6f))),
            Hittable(MeshCollision.LineTest),
            // Grabbable() is the toolkit component the ISDK systems know how to
            // move; IsdkGrabbable alone only matters for physics objects.
            Grabbable(),
            // ...and resize it, keeping its aspect ratio.
            IsdkPanelResize(
                enabled = true,
                resizeMode = ResizeMode.Relayout,
                preserveAspectRatio = true,
            ),
        )
        panel = e
        Log.i(TAG, "panel entity created")
    }

    /**
     * Panel texture coordinates are already top-down for these media panels;
     * the extra flip put the pointer on the wrong half of the screen.
     */
    private fun uv(hitInfo: HitInfo): Pair<Float, Float> {
        val tc = hitInfo.textureCoordinate
        return tc.x.coerceIn(0f, 1f) to tc.y.coerceIn(0f, 1f)
    }

    // ---- discovery -------------------------------------------------------

    private fun discover() {
        val nsd = getSystemService(Context.NSD_SERVICE) as NsdManager
        nsd.discoverServices(
            "_questhead._tcp",
            NsdManager.PROTOCOL_DNS_SD,
            object : NsdManager.DiscoveryListener {
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.w(TAG, "discovery failed $errorCode")
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onServiceLost(serviceInfo: NsdServiceInfo) {}

                override fun onServiceFound(info: NsdServiceInfo) {
                    if (!discovered.compareAndSet(false, true)) return
                    nsd.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(si: NsdServiceInfo, err: Int) {
                            Log.w(TAG, "resolve failed $err")
                            discovered.set(false)
                        }

                        override fun onServiceResolved(si: NsdServiceInfo) {
                            val candidates = ArrayList<InetAddress>()
                            runCatching { candidates.addAll(si.hostAddresses) }
                            si.host?.let { if (!candidates.contains(it)) candidates.add(it) }
                            val chosen = candidates.firstOrNull { it is Inet4Address }
                                ?: candidates.firstOrNull() ?: return
                            val addr = chosen.hostAddress ?: return
                            Log.i(TAG, "host ${si.serviceName} -> $addr:${si.port}")
                            stream.setHost(addr, si.port)
                        }
                    })
                }
            },
        )
    }

    override fun onDestroy() {
        stream.stop()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "QHSpatialSK"
    }
}
