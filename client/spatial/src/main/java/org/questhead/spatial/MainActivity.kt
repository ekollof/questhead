package org.questhead.spatial

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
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
 * The main window is the control panel (host picker first, then the screens
 * list); every open screen gets its own window sized to that screen's aspect
 * ratio, which is what keeps a 21:9 monitor from arriving letterboxed.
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
                Surface(color = Palette.bg) {
                    val host = connected
                    if (host == null) {
                        HostPicker(hosts, message, ::connect)
                    } else {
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

                val host = connected
                if (host != null) {
                    for (name in open.toList()) {
                        val out = outputs.firstOrNull { it.name == name } ?: continue
                        // 1024dp wide, height from the real aspect: the whole
                        // point of the spatial client.
                        val widthDp = 1024
                        val heightDp = (widthDp / out.aspect).toInt().coerceIn(220, 1500)
                        val index = open.indexOf(name).coerceAtLeast(0)
                        SpatialWindow(
                            key = "screen-$name",
                            modifier = WindowModifier.size(widthDp.dp, heightDp.dp)
                                .anchor(WindowAnchor.Start)
                                // Measured empirically: offsets run opposite to
                                // the assumption, so negative x places the
                                // screen to the right of the control panel,
                                // clear of it. Screens cascade downwards.
                                .offset(
                                    -(widthDp + 600).dp,
                                    (index * (heightDp + 80)).dp,
                                ),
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
        withSession(host) { input, _ -> applyOutputs(readOutputs(input)) }
    }

    private fun spawn(width: Int, height: Int) {
        val host = connected ?: return
        busy = true
        withSession(host) { input, out ->
            Proto.write(
                out, Proto.T_SPAWN_OUTPUT,
                JSONObject().put("width", width).put("height", height)
                    .toString().toByteArray(),
            )
            applyOutputs(readOutputs(input))
        }
    }

    private fun remove(name: String) {
        val host = connected ?: return
        withSession(host) { input, out ->
            Proto.write(
                out, Proto.T_REMOVE_OUTPUT,
                JSONObject().put("name", name).toString().toByteArray(),
            )
            applyOutputs(readOutputs(input))
        }
    }

    companion object {
        private const val TAG = "QHSpatial"
    }
}

// ---- UI ---------------------------------------------------------------------

private data class Host(val name: String, val address: String, val port: Int)

private object Palette {
    val bg = Color(0xFF111118)
    val card = Color(0xFF23232F)
    val cardOpen = Color(0xFF1B3A31)
    val line = Color(0xFF33333F)
    val text = Color(0xFFF6F6FB)
    val muted = Color(0xFF9C9CAD)
    val accent = Color(0xFF9EE36A)
    val warn = Color(0xFFFFB86B)
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        fontSize = 12.sp,
        color = Palette.muted,
        fontWeight = FontWeight.Medium,
        letterSpacing = 1.4.sp,
        modifier = Modifier.padding(top = 8.dp),
    )
}

@Composable
private fun Chip(text: String) {
    Surface(color = Color(0xFF23232F), shape = RoundedCornerShape(8.dp)) {
        Text(
            text,
            fontSize = 13.sp,
            color = Color(0xFFD6D6E2),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun HostPicker(hosts: List<Host>, message: String, onConnect: (Host) -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("QuestHead", fontSize = 30.sp, fontWeight = FontWeight.SemiBold, color = Palette.text)
        Text(
            "Mirror your Omarchy screens. Each screen opens in its own window, shaped to that screen.",
            fontSize = 14.sp,
            color = Palette.muted,
        )
        Spacer(Modifier.height(8.dp))

        SectionLabel("HOSTS")
        if (hosts.isEmpty()) {
            Text("Looking for hosts on the network…", fontSize = 13.sp, color = Palette.muted)
        }
        for (h in hosts) {
            Surface(
                color = Palette.card,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().clickable { onConnect(h) },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(10.dp)
                            .background(Palette.accent, CircleShape),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(h.name, fontSize = 16.sp, color = Palette.text)
                        Text("${h.address}:${h.port}", fontSize = 12.sp, color = Palette.muted)
                    }
                    Text("connect", fontSize = 13.sp, color = Palette.accent)
                }
            }
        }
        if (message.isNotEmpty()) {
            Text(message, fontSize = 13.sp, color = Palette.warn)
        }
    }
}

@Composable
private fun ScreenRow(
    output: Proto.Output,
    isOpen: Boolean,
    onToggle: () -> Unit,
    onRemove: (() -> Unit)?,
) {
    Surface(
        color = if (isOpen) Palette.cardOpen else Palette.card,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().clickable { onToggle() },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(10.dp)
                    .background(if (isOpen) Palette.accent else Palette.muted, CircleShape),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    output.name,
                    fontSize = 17.sp,
                    color = Palette.text,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    "${output.width}×${output.height}" + if (output.virtual) " · virtual" else "",
                    fontSize = 13.sp,
                    color = Palette.muted,
                )
            }
            if (isOpen) Text("open", fontSize = 13.sp, color = Palette.accent)
            if (onRemove != null) {
                TextButton(onClick = onRemove) { Text("✕", color = Palette.muted) }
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
        modifier = Modifier.fillMaxSize().padding(26.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("QuestHead", fontSize = 13.sp, color = Palette.muted)
        Text(host.name, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = Palette.text)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (info != null) {
                Chip(info.codec.uppercase())
                Chip("${info.width}×${info.height}")
                Chip("${info.fps} fps")
                Chip("${info.bitrate} Mbps")
            } else {
                Chip("not streaming yet")
            }
        }

        HorizontalDivider(color = Palette.line, modifier = Modifier.padding(vertical = 6.dp))

        SectionLabel("SCREENS")
        if (outputs.isEmpty()) {
            Text("No screens reported yet.", fontSize = 13.sp, color = Palette.muted)
        }
        for (o in outputs) {
            ScreenRow(
                output = o,
                isOpen = open.contains(o.name),
                onToggle = { onToggle(o.name) },
                onRemove = if (o.virtual) {
                    { onRemove(o.name) }
                } else {
                    null
                },
            )
        }

        SectionLabel("NEW SCREEN")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AspectButton("16:9", busy) { onSpawn(1920, 1080) }
            AspectButton("21:9", busy) { onSpawn(2560, 1080) }
            AspectButton("32:9", busy) { onSpawn(3840, 1080) }
            AspectButton("3:4", busy) { onSpawn(1080, 1440) }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
            OutlinedButton(onClick = onRefresh, enabled = !busy) { Text("Refresh") }
            OutlinedButton(
                onClick = onDisconnect,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Palette.muted),
            ) { Text("Disconnect") }
        }

        if (message.isNotEmpty()) {
            Text(message, fontSize = 12.sp, color = Palette.warn)
        }
    }
}

@Composable
private fun AspectButton(label: String, busy: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = !busy,
        modifier = Modifier.width(88.dp),
        shape = RoundedCornerShape(10.dp),
    ) {
        Text(label, fontSize = 14.sp)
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
