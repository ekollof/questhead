package org.questhead;

import android.app.Activity;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.util.Log;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * QuestHead — sideloadable panel client. No dependencies, no account.
 *
 * Screen 1: NsdManager browse for _questhead._tcp → list hosts.
 * Screen 2: TCP hello → config → MediaCodec HW decode to SurfaceView.
 * Touch drag = move, tap = left click, two-finger = scroll (v1).
 */
public class QuestHeadActivity extends Activity implements SurfaceHolder.Callback {
    static final String SERVICE = "_questhead._tcp";
    static final String TAG = "QuestHead";
    static final int T_HELLO = 0x10, T_CONFIG = 0x01, T_VIDEO = 0x02,
            T_INPUT = 0x11, T_REFUSE = 0x18, T_ERROR = 0x04;

    NsdManager nsd;
    NsdManager.DiscoveryListener discovery;
    final List<NsdServiceInfo> found = new ArrayList<>();
    ArrayAdapter<String> adapter;
    TextView status;
    SurfaceView surface;
    volatile Socket sock;
    volatile DataOutputStream out;
    MediaCodec decoder;
    Thread netThread;
    int viewW = 2560, viewH = 1440;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        status = new TextView(this);
        status.setText("QuestHead — browsing " + SERVICE + "…");
        status.setPadding(24, 24, 24, 24);
        ListView list = new ListView(this);
        adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<>());
        list.setAdapter(adapter);
        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        surface.setVisibility(View.GONE);
        Button back = new Button(this);
        back.setText("← hosts");
        back.setVisibility(View.GONE);
        back.setOnClickListener(v -> disconnect());
        root.addView(status);
        root.addView(list);
        root.addView(back);
        root.addView(surface, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
        list.setOnItemClickListener((p, v, i, id) -> {
            NsdServiceInfo s = found.get(i);
            nsd.resolveService(s, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo s, int e) {
                    runOnUiThread(() -> status.setText("resolve failed: " + e));
                }
                @Override public void onServiceResolved(NsdServiceInfo s) {
                    // One hostname → many addresses (IPv6 globals, ULA,
                    // link-local, VPNs). Try them all, IPv4 first: the server
                    // listens dual-stack but not every address is routable
                    // from the headset (2026-12-09 lesson: IPv6-first =
                    // "connection refused").
                    java.util.List<java.net.InetAddress> addrs = new java.util.ArrayList<>();
                    try {
                        if (android.os.Build.VERSION.SDK_INT >= 34) {
                            addrs.addAll(s.getHostAddresses());
                        }
                    } catch (Exception ignored) {}
                    if (s.getHost() != null && !addrs.contains(s.getHost())) addrs.add(s.getHost());
                    addrs.sort((a, b) -> Boolean.compare(a instanceof java.net.Inet6Address,
                            b instanceof java.net.Inet6Address));
                    connectAddrs(addrs, s.getPort(), list, back);
                }
            });
        });
        surface.setOnTouchListener((v, e) -> {
            int action = e.getActionMasked();
            float x = e.getX() / Math.max(1, v.getWidth());
            float y = e.getY() / Math.max(1, v.getHeight());
            if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_DOWN) {
                sendInput(move(x, y));
            } else if (action == MotionEvent.ACTION_UP) {
                sendInput(move(x, y));
                sendInput(btn(1, true));
                sendInput(btn(1, false));
            }
            return true;
        });
        startDiscovery(list);
    }

    void startDiscovery(ListView list) {
        nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
        discovery = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String s, int e) {}
            @Override public void onStopDiscoveryFailed(String s, int e) {}
            @Override public void onDiscoveryStarted(String s) {}
            @Override public void onDiscoveryStopped(String s) {}
            @Override public void onServiceFound(NsdServiceInfo s) {
                runOnUiThread(() -> {
                    found.add(s);
                    adapter.add(s.getServiceName());
                    status.setText("found " + found.size() + " host(s) — tap to connect");
                });
            }
            @Override public void onServiceLost(NsdServiceInfo s) {}
        };
        nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, discovery);
    }

    void connectAddrs(java.util.List<java.net.InetAddress> addrs, int port, ListView list, Button back) {
        runOnUiThread(() -> {
            status.setText("connecting " + addrs + " :" + port + "…");
            list.setVisibility(View.GONE);
        });
        netThread = new Thread(() -> {
            Socket connected = null;
            Exception lastErr = null;
            for (java.net.InetAddress a : addrs) {
                try {
                    Socket s = new Socket();
                    s.connect(new java.net.InetSocketAddress(a, port), 3000);
                    connected = s;
                    final String ok = "connected via " + a.getHostAddress();
                    runOnUiThread(() -> status.setText(ok + " — handshaking…"));
                    break;
                } catch (Exception e) {
                    lastErr = e;
                }
            }
            if (connected == null) {
                final String m = "connection refused on all " + addrs.size()
                        + " address(es): " + lastErr;
                runOnUiThread(() -> {
                    status.setText(m);
                    list.setVisibility(View.VISIBLE);
                });
                return;
            }
            try {
                sock = connected;
                DataInputStream in = new DataInputStream(sock.getInputStream());
                out = new DataOutputStream(sock.getOutputStream());
                JSONObject hello = new JSONObject();
                hello.put("proto", 1);
                hello.put("width", viewW);
                hello.put("height", viewH);
                hello.put("panel", android.os.Build.MODEL);
                hello.put("codecs", new org.json.JSONArray("[\"hevc\",\"h264\"]"));
                send(T_HELLO, hello.toString().getBytes());
                // expect config
                int t = in.readUnsignedByte();
                int n = Integer.reverseBytes(in.readInt());
                byte[] body = new byte[n];
                in.readFully(body);
                if (t != T_CONFIG) throw new RuntimeException("expected config, got " + t);
                JSONObject cfg = new JSONObject(new String(body));
                String codec = cfg.getString("codec");
                viewW = cfg.optInt("width", viewW);
                viewH = cfg.optInt("height", viewH);
                runOnUiThread(() -> {
                    status.setText(cfg.toString());
                    surface.setVisibility(View.VISIBLE);
                    back.setVisibility(View.VISIBLE);
                });
                // The Surface must exist before MediaCodec.configure, else
                // output renders nowhere (black screen, no error). It was
                // GONE until just now, so wait for the holder callback.
                long t0 = SystemClock.uptimeMillis();
                while (!surface.getHolder().getSurface().isValid()
                        && SystemClock.uptimeMillis() - t0 < 5000) {
                    try { Thread.sleep(100); } catch (InterruptedException ie) { return; }
                }
                Log.i(TAG, "surface valid=" + surface.getHolder().getSurface().isValid());
                startDecoder(codec);
                // video loop
                byte[] hdr = new byte[13]; // pts u64 + flags u8 + we read type/len separately
                while (!Thread.interrupted()) {
                    int type = in.readUnsignedByte();
                    int len = Integer.reverseBytes(in.readInt());
                    byte[] p = new byte[len];
                    in.readFully(p);
                    if (type == T_VIDEO) {
                        long pts = 0;
                        for (int i = 7; i >= 0; i--) pts = (pts << 8) | (p[i] & 0xff);
                        int flags = p[8] & 0xff;
                        feedDecoder(p, 9, len - 9, pts, flags);
                    } else if (type == T_ERROR) {
                        throw new RuntimeException(new String(p));
                    }
                }
            } catch (Exception e) {
                final String m = "disconnected: " + e.getMessage();
                runOnUiThread(() -> { status.setText(m); });
            }
        });
        netThread.start();
    }

    void startDecoder(String codec) throws Exception {
        String mime = codec.equals("hevc") ? "video/hevc" : "video/avc";
        // Server sends raw Annex-B (start codes 00 00 00 01, SPS/PPS in-band
        // before every keyframe) — exactly what MediaCodec HW decoders eat.
        decoder = MediaCodec.createDecoderByType(mime);
        MediaFormat fmt = MediaFormat.createVideoFormat(mime, viewW, viewH);
        decoder.configure(fmt, surface.getHolder().getSurface(), null, 0);
        decoder.start();
    }

    int framesIn = 0, framesOut = 0;

    void feedDecoder(byte[] data, int off, int len, long pts, int flags) {
        try {
            int idx = decoder.dequeueInputBuffer(10000);
            if (idx >= 0) {
                ByteBuffer bb = decoder.getInputBuffer(idx);
                bb.clear();
                int n = Math.min(len, bb.remaining());
                bb.put(data, off, n);
                decoder.queueInputBuffer(idx, 0, n,
                        pts, (flags & 1) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                framesIn++;
            }
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int o = decoder.dequeueOutputBuffer(info, 0);
            while (o >= 0) {
                decoder.releaseOutputBuffer(o, true);
                framesOut++;
                o = decoder.dequeueOutputBuffer(info, 0);
            }
            if ((framesIn & 63) == 0) {
                final String s = "in=" + framesIn + " out=" + framesOut;
                Log.i(TAG, s);
                runOnUiThread(() -> status.setText(s));
            }
        } catch (Exception e) {
            Log.e(TAG, "feedDecoder failed", e);
        }
    }

    void send(int type, byte[] p) {
        try {
            DataOutputStream o = out;
            if (o == null) return;
            o.writeByte(type);
            o.writeInt(Integer.reverseBytes(p.length));
            o.write(p);
            o.flush();
        } catch (Exception ignored) {}
    }

    void sendInput(JSONObject o) { send(T_INPUT, o.toString().getBytes()); }
    JSONObject move(float x, float y) {
        try { return new JSONObject().put("t", "move").put("x", x).put("y", y); }
        catch (Exception e) { return new JSONObject(); }
    }
    JSONObject btn(int b, boolean down) {
        try { return new JSONObject().put("t", "button").put("b", b).put("down", down); }
        catch (Exception e) { return new JSONObject(); }
    }

    void disconnect() {
        cleanup();   // back button: tear down, then a clean hosts screen
        recreate();  // (recreate() triggers onDestroy: cleanup-only, no loop)
    }

    void cleanup() {
        try { if (netThread != null) netThread.interrupt(); } catch (Exception ignored) {}
        try { if (sock != null) sock.close(); } catch (Exception ignored) {}
        try { if (decoder != null) { decoder.stop(); decoder.release(); } } catch (Exception ignored) {}
        decoder = null; sock = null;
    }

    @Override public void surfaceCreated(SurfaceHolder h) {}
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {}
    @Override public void surfaceDestroyed(SurfaceHolder h) {}

    @Override protected void onDestroy() {
        try { if (discovery != null) nsd.stopServiceDiscovery(discovery); } catch (Exception ignored) {}
        cleanup();  // no recreate() here — that path loops forever
        super.onDestroy();
    }
}
