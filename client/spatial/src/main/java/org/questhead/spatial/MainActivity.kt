package org.questhead.spatial

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import metavrx.layout.compose.SpatialScene
import metavrx.layout.window.compose.SpatialWindow
import metavrx.layout.window.compose.layout.WindowAnchor
import metavrx.layout.window.compose.layout.WindowModifier
import metavrx.layout.window.compose.layout.anchor
import metavrx.layout.window.compose.layout.offset
import metavrx.layout.window.compose.layout.size
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Spatial QuestHead: one correctly-shaped window per mirrored screen.
 *
 * The main window is the host picker; the control window lists every screen the
 * server can stream, spawns new ones, and shows the live stream settings. Each
 * open screen gets its own window sized to that screen's aspect ratio, which is
 * what keeps a 21:9 monitor from arriving letterboxed.
 */
class MainActivity : ComponentActivity() {

    private val hosts = mutableStateListOf<Host>()
    private var connected by mutableStateOf<Host?>(null)
    private val outputs = mutableStateListOf<Proto.Output>()
    private val open = mutableStateListOf<String>()
    private var info by mutableStateOf<Proto.StreamInfo?>(null)
    private var busy by mutableStateOf(false)
    private var message by mutableStateOf("")

    private lateinit var nsd: NsdManager
    private var discovery: NsdManager.DiscoveryListener? = null
    private var discovering = false
    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "onCreate")

        setContent {
            SpatialScene(theme = { content -> MaterialTheme { content() } }) {
                Surface(color = Color(0xFF12121A)) {
                    HostPicker(
                        hosts = hosts,
                        connected = connected,
                        message = message,
                        onConnect = { connect(it) },
                    )
                }

                val host = connected
                if (host != null) {
                    // Anchored windows: without an anchor every child window is
                    // placed at the same default spot and they stack on each
                    // other. Control to the right, screens to the left.
                    SpatialWindow(
                        key = "control",
                        modifier = WindowModifier.size(440.dp, 660.dp)
                            .anchor(WindowAnchor.End),
                    ) {
                        Surface(color = Color(0xFF16161F)) {
                            ControlPanel(
                                host = host,
                                outputs = outputs,
                                open = open,
                                info = info,
                                busy = busy,
                                message = message,
                                onToggle = { name ->
                                    if (open.contains(name)) open.remove(name) else open.add(name)
                                },
                                onSpawn = { w, h -> spawn(w, h) },
                                onRemove = { name -> remove(name) },
                                onRefresh = { refreshOutputs() },
                                onDisconnect = {
                                    connected = null
                                    open.clear()
                                    outputs.clear()
                                    info = null
                                },
                            )
                        }
                    }

                    for (name in open.toList()) {
                        val out = outputs.firstOrNull { it.name == name } ?: continue
                        // 1024dp wide, height from the real aspect: this is the
                        // whole point of the spatial client.
                        val widthDp = 1024
                        val heightDp = (widthDp / out.aspect).toInt().coerceIn(220, 1500)
                        val index = open.indexOf(name).coerceAtLeast(0)
                        SpatialWindow(
                            key = "screen-$name",
                            modifier = WindowModifier.size(widthDp.dp, heightDp.dp)
                                .anchor(WindowAnchor.Start)
                                .offset(0.dp, (index * 56).dp),
                        ) {
                            ScreenWindow(host.address, host.port, name, ::onStreamInfo)
                        }
                    }
                }
            }
        }

        startDiscovery()
    }

    private fun onStreamInfo(si: Proto.StreamInfo) {
        runOnUiThread { info = si }
    }

    // ---- discovery --------------------------------------------------------

    private fun startDiscovery() {
        if (discovering) return
        discovering = true
        nsd = getSystemService(Context.NSD_SERVICE) as NsdManager
        Log.i(TAG, "discovery start")
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "discovery failed $errorCode")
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
                        Log.w(TAG, "resolve failed $err")
                    }

                    override fun onServiceResolved(si: NsdServiceInfo) {
                        // One host resolves to many addresses; prefer IPv4 but
                        // accept IPv6 (the server is dual-stack).
                        val candidates = ArrayList<InetAddress>()
                        if (android.os.Build.VERSION.SDK_INT >= 34) {
                            runCatching { candidates.addAll(si.hostAddresses) }
                        }
                        si.host?.let { if (!candidates.contains(it)) candidates.add(it) }
                        val chosen = candidates.firstOrNull { it is Inet4Address }
                            ?: candidates.firstOrNull() ?: return
                        val address = chosen.hostAddress ?: return
                        Log.i(TAG, "found $name -> $address:${si.port}")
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
        Log.i(TAG, "onResume hosts=${hosts.size} discovering=$discovering")
        if (!discovering) startDiscovery()
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovering = false
        io.shutdownNow()
        super.onDestroy()
    }

    // ---- server conversations --------------------------------------------

    /** Opens a short control connection, runs [block], always closes. */
    private fun withSession(host: Host, block: (DataInputStream, DataOutputStream) -> Unit) {
        io.execute {
            try {
                Socket().use { s ->
                    s.connect(java.net.InetSocketAddress(host.address, host.port), 4000)
                    s.tcpNoDelay = true
                    val input = DataInputStream(s.getInputStream())
                    val out = DataOutputStream(s.getOutputStream())
                    val hello = JSONObject()
                        .put("proto", 1)
                        .put("width", 1920).put("height", 1080)
                        .put("codecs", org.json.JSONArray().put("h264"))
                        .put("panel", "spatial-control")
                    Proto.write(out, Proto.T_HELLO, hello.toString().toByteArray())
                    block(input, out)
                }
            } catch (e: Exception) {
                Log.w(TAG, "control: ${e.message}")
                runOnUiThread { message = "server: ${e.message}" }
            }
        }
    }

    /** Reads until an outputs list arrives, or the stream ends. */
    private fun readOutputs(input: DataInputStream): Pair<List<Proto.Output>, String>? {
        while (true) {
            val msg = Proto.read(input) ?: return null
            if (msg.first == Proto.T_OUTPUTS) {
                return Proto.parseOutputs(String(msg.second))
            }
        }
    }

    private fun applyOutputs(result: Pair<List<Proto.Output>, String>?) {
        if (result == null) return
        val (list, current) = result
        runOnUiThread {
            outputs.clear()
            outputs.addAll(list)
            if (open.isEmpty() && current.isNotEmpty() && list.any { it.name == current }) {
                open.add(current)
            }
            open.retainAll { name -> list.any { it.name == name } }
            message = ""
            busy = false
        }
    }

    private fun connect(host: Host) {
        connected = host
        busy = true
        message = "connecting…"
        refreshOutputs()
    }

    private fun refreshOutputs() {
        val host = connected ?: return
        withSession(host) { input, _ ->
            applyOutputs(readOutputs(input))
        }
    }

    private fun spawn(width: Int, height: Int) {
        val host = connected ?: return
        busy = true
        withSession(host) { input, out ->
            Proto.write(out, Proto.T_SPAWN_OUTPUT,
                JSONObject().put("width", width).put("height", height)
                    .toString().toByteArray())
            applyOutputs(readOutputs(input))
        }
    }

    private fun remove(name: String) {
        val host = connected ?: return
        withSession(host) { input, out ->
            Proto.write(out, Proto.T_REMOVE_OUTPUT,
                JSONObject().put("name", name).toString().toByteArray())
            applyOutputs(readOutputs(input))
        }
    }

    companion object {
        private const val TAG = "QHSpatial"
    }
}

// ---- UI ---------------------------------------------------------------------

/** A server on the network. File-scoped so the composables can take one. */
private data class Host(val name: String, val address: String, val port: Int)

@Composable
private fun HostPicker(
    hosts: List<Host>,
    connected: Host?,
    message: String,
    onConnect: (Host) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(40.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("QuestHead", fontSize = 34.sp, fontWeight = FontWeight.SemiBold, color = Color.White)

        if (connected != null) {
            // Once connected this window stops being a picker and becomes a
            // short status card, so the scene is not dominated by a dead list.
            Text(connected.name, fontSize = 16.sp, color = Color(0xFF9EE36A))
            Text(
                "Screens open to the left; the Screens panel on the right adds, removes and spawns them.",
                fontSize = 14.sp,
                color = Color(0xFFB9B9C6),
            )
            if (message.isNotEmpty()) {
                Text(message, fontSize = 13.sp, color = Color(0xFFFFB86B))
            }
            return@Column
        }

        Text(
            "Mirror your Omarchy screens. Each screen opens as its own window, shaped to that screen.",
            fontSize = 15.sp,
            color = Color(0xFFB9B9C6),
        )
        Text(
            if (hosts.isEmpty()) "Looking for hosts on the network…" else "${hosts.size} host(s) found",
            fontSize = 13.sp,
            color = Color(0xFF8C8C9A),
            modifier = Modifier.padding(top = 8.dp),
        )
        if (message.isNotEmpty()) {
            Text(message, fontSize = 13.sp, color = Color(0xFFFFB86B))
        }
        for (h in hosts) {
            Button(onClick = { onConnect(h) }, modifier = Modifier.width(520.dp)) {
                Text(h.name, fontSize = 15.sp)
            }
        }
    }
}

@Composable
private fun ControlPanel(
    host: Host,
    outputs: List<Proto.Output>,
    open: List<String>,
    info: Proto.StreamInfo?,
    busy: Boolean,
    message: String,
    onToggle: (String) -> Unit,
    onSpawn: (Int, Int) -> Unit,
    onRemove: (String) -> Unit,
    onRefresh: () -> Unit,
    onDisconnect: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(20.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Screens", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
        Text(host.name, fontSize = 12.sp, color = Color(0xFF8C8C9A))
        Text(
            info?.let { "${it.codec.uppercase()} ${it.width}×${it.height} · ${it.fps} fps · ${it.bitrate} Mbps" }
                ?: "pick a screen to start streaming",
            fontSize = 12.sp,
            color = Color(0xFFB9B9C6),
        )
        if (message.isNotEmpty()) {
            Text(message, fontSize = 12.sp, color = Color(0xFFFFB86B))
        }

        for (o in outputs) {
            val isOpen = open.contains(o.name)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Button(
                    onClick = { onToggle(o.name) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isOpen) Color(0xFF2E7D6B) else Color(0xFF2A2A38),
                    ),
                ) {
                    Text(
                        "${o.name}   ${o.width}×${o.height}${if (o.virtual) "   virtual" else ""}",
                        fontSize = 13.sp,
                    )
                }
                if (o.virtual) {
                    TextButton(onClick = { onRemove(o.name) }) { Text("✕") }
                }
            }
        }

        Text("New screen", fontSize = 12.sp, color = Color(0xFF8C8C9A))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { onSpawn(1920, 1080) }, enabled = !busy) { Text("16:9") }
            OutlinedButton(onClick = { onSpawn(2560, 1080) }, enabled = !busy) { Text("21:9") }
            OutlinedButton(onClick = { onSpawn(3840, 1080) }, enabled = !busy) { Text("32:9") }
            OutlinedButton(onClick = { onSpawn(1080, 1440) }, enabled = !busy) { Text("3:4") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onRefresh, enabled = !busy) { Text("Refresh") }
            OutlinedButton(onClick = onDisconnect) { Text("Disconnect") }
        }
    }
}

@Composable
private fun ScreenWindow(
    host: String,
    port: Int,
    output: String,
    onInfo: (Proto.StreamInfo) -> Unit,
) {
    AndroidView(
        factory = { ctx ->
            ScreenPanel(ctx, host, port, output).also { panel ->
                panel.onStreamInfo = onInfo
                panel.start()
            }
        },
        modifier = Modifier.fillMaxSize(),
        onRelease = { it.stop() },
    )
}
