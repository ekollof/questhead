package org.questhead.spatial

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import metavrx.layout.compose.SpatialScene
import metavrx.layout.window.compose.SpatialWindow
import metavrx.layout.window.compose.layout.WindowModifier
import metavrx.layout.window.compose.layout.size
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Spatial QuestHead: one correctly-shaped window per mirrored screen.
 *
 * The main window holds the host picker and the screens list. Selecting a
 * screen emits a SpatialWindow sized to that screen's aspect ratio, so a 21:9
 * monitor arrives 21:9 instead of letterboxed inside a fixed panel.
 */
class MainActivity : ComponentActivity() {

    private data class Host(val name: String, val address: String, val port: Int)

    private val hosts = mutableStateListOf<Host>()
    private var connected by mutableStateOf<Host?>(null)
    private val outputs = mutableStateListOf<Proto.Output>()
    private val open = mutableStateListOf<String>()
    private var error by mutableStateOf("")
    private var status by mutableStateOf("")

    private lateinit var nsd: NsdManager
    private var discovery: NsdManager.DiscoveryListener? = null
    private var discovering = false
    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        android.util.Log.i("QHSpatial", "onCreate")

        setContent {
            SpatialScene(theme = { content -> MaterialTheme { content() } }) {
                AndroidView(
                    factory = { ctx -> buildMainView(ctx) },
                    modifier = Modifier.fillMaxSize(),
                )

                // Control window: screens you can toggle.
                val host = connected
                if (host != null) {
                    SpatialWindow(
                        key = "control",
                        modifier = WindowModifier.size(420.dp, 560.dp),
                    ) {
                        AndroidView(
                            factory = { ctx -> buildControlView(ctx) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    // One window per open screen, shaped like that screen.
                    for (name in open.toList()) {
                        val out = outputs.firstOrNull { it.name == name } ?: continue
                        val widthDp = 1024
                        val heightDp = (widthDp / out.aspect).toInt().coerceIn(240, 1400)
                        SpatialWindow(
                            key = "screen-$name",
                            modifier = WindowModifier.size(widthDp.dp, heightDp.dp),
                        ) {
                            ScreenWindowHost(host.address, host.port, name)
                        }
                    }
                }
            }
        }

        startDiscovery()
    }

    // ---- host discovery ---------------------------------------------------

    private fun startDiscovery() {
        if (discovering) return
        discovering = true
        nsd = getSystemService(Context.NSD_SERVICE) as NsdManager
        android.util.Log.i("QHSpatial", "discovery start")
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                android.util.Log.w("QHSpatial", "discovery failed $errorCode")
                discovering = false
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                discovering = false
            }

            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {
                discovering = false
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}

            override fun onServiceFound(info: NsdServiceInfo) {
                val name = info.serviceName
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(si: NsdServiceInfo, err: Int) {
                        android.util.Log.w("QHSpatial", "resolve failed $err")
                    }

                    override fun onServiceResolved(si: NsdServiceInfo) {
                        // One host resolves to several addresses; prefer IPv4
                        // because that is what the server listens on most
                        // reliably, but accept anything routable.
                        val candidates = ArrayList<java.net.InetAddress>()
                        if (android.os.Build.VERSION.SDK_INT >= 34) {
                            runCatching { candidates.addAll(si.hostAddresses) }
                        }
                        si.host?.let { if (!candidates.contains(it)) candidates.add(it) }
                        val chosen = candidates.firstOrNull { it is Inet4Address } ?: candidates.firstOrNull()
                        if (chosen == null) return
                        val address = chosen.hostAddress ?: return
                        android.util.Log.i("QHSpatial", "found $name -> $address:${si.port}")
                        runOnUiThread {
                            if (hosts.none { it.name == name }) {
                                hosts.add(Host(name, address, si.port))
                            }
                        }
                    }
                })
            }
        }
        discovery = listener
        nsd.discoverServices("_questhead._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
    }

    override fun onResume() {
        super.onResume()
        android.util.Log.i("QHSpatial", "onResume hosts=${hosts.size} discovering=$discovering")
        if (!discovering) startDiscovery()
    }

    // ---- main window ------------------------------------------------------

    private fun buildMainView(context: Context) = android.widget.LinearLayout(context).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        setPadding(32, 24, 32, 24)

        addView(android.widget.TextView(context).apply {
            text = "QuestHead spatial"
            textSize = 22f
        })
        addView(android.widget.TextView(context).apply {
            text = "Pick a host. Each screen opens as its own window, shaped to that screen."
            textSize = 14f
            setPadding(0, 8, 0, 16)
        })

        val list = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        addView(list)

        fun refresh() {
            list.removeAllViews()
            for (h in hosts) {
                list.addView(android.widget.Button(context).apply {
                    text = "${h.name}  (${h.address})"
                    isAllCaps = false
                    setOnClickListener { connect(h) }
                })
            }
        }
        refresh()
        addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: android.view.View) {}
            override fun onViewDetachedFromWindow(v: android.view.View) {}
        })
        postDelayed(object : Runnable {
            override fun run() {
                refresh()
                postDelayed(this, 1500)
            }
        }, 1500)
    }

    // ---- control window ---------------------------------------------------

    private fun buildControlView(context: Context) = android.widget.LinearLayout(context).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        setPadding(24, 20, 24, 20)

        addView(android.widget.TextView(context).apply {
            text = "Screens"
            textSize = 18f
            setPadding(0, 0, 0, 8)
        })
        addView(android.widget.TextView(context).apply {
            id = 1001
            textSize = 12f
            text = status.ifEmpty { "connected" }
            setPadding(0, 0, 0, 12)
        })

        val list = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        addView(list)

        addView(android.widget.Button(context).apply {
            text = "Refresh"
            isAllCaps = false
            setOnClickListener { refreshOutputs() }
        })
        addView(android.widget.Button(context).apply {
            text = "Disconnect"
            isAllCaps = false
            setOnClickListener {
                connected = null
                open.clear()
                outputs.clear()
            }
        })

        fun render() {
            list.removeAllViews()
            if (outputs.isEmpty()) {
                list.addView(android.widget.TextView(context).apply { text = "no screens reported" })
            }
            for (o in outputs) {
                val row = android.widget.LinearLayout(context)
                row.orientation = android.widget.LinearLayout.HORIZONTAL
                row.addView(android.widget.Button(context).apply {
                    text = (if (open.contains(o.name)) "● " else "○ ") +
                        "${o.name}  ${o.width}x${o.height}" + if (o.virtual) "  (virtual)" else ""
                    isAllCaps = false
                    setOnClickListener {
                        if (open.contains(o.name)) open.remove(o.name) else open.add(o.name)
                        render()
                    }
                })
                list.addView(row)
            }
        }
        refreshOutputs()
        render()
        postDelayed(object : Runnable {
            override fun run() {
                render()
                postDelayed(this, 1500)
            }
        }, 1500)
    }

    // ---- session helpers --------------------------------------------------

    private fun connect(host: Host) {
        connected = host
        refreshOutputs()
    }

    /** Ask the server for its output list over a short-lived connection. */
    private fun refreshOutputs() {
        val host = connected ?: return
        io.execute {
            try {
                Socket().use { s ->
                    s.connect(java.net.InetSocketAddress(host.address, host.port), 4000)
                    s.tcpNoDelay = true
                    val input = DataInputStream(s.getInputStream())
                    val out = DataOutputStream(s.getOutputStream())
                    val hello = JSONObject()
                        .put("proto", 1).put("width", 1920).put("height", 1080)
                        .put("codecs", org.json.JSONArray().put("h264"))
                        .put("panel", "spatial-control")
                    Proto.write(out, Proto.T_HELLO, hello.toString().toByteArray())
                    while (true) {
                        val msg = Proto.read(input) ?: break
                        if (msg.first == Proto.T_OUTPUTS) {
                            val (list, current) = Proto.parseOutputs(String(msg.second))
                            runOnUiThread {
                                outputs.clear()
                                outputs.addAll(list)
                                status = "connected to ${host.name} · current $current"
                                if (open.isEmpty() && current.isNotEmpty()) open.add(current)
                            }
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { error = "outputs: ${e.message}" }
            }
        }
    }

    override fun onDestroy() {
        android.util.Log.i("QHSpatial", "onDestroy")
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovering = false
        io.shutdownNow()
        super.onDestroy()
    }
}

/** Hosts a ScreenPanel inside a spatial window and starts/stops it with it. */
@Composable
private fun ScreenWindowHost(host: String, port: Int, output: String) {
    val panel = remember(output) { mutableStateOf<ScreenPanel?>(null) }
    AndroidView(
        factory = { ctx ->
            ScreenPanel(ctx, host, port, output).also {
                panel.value = it
                it.start()
            }
        },
        modifier = Modifier.fillMaxSize(),
        onRelease = { it.stop() },
    )
}
