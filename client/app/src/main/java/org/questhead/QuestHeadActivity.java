package org.questhead;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * QuestHead — sideloadable panel client. No dependencies, no account.
 *
 * Host list (NsdManager) -> one TCP connection -> MediaCodec to a SurfaceView.
 *
 * Networking is single-flight: sharing `sock`/`out` fields between concurrent
 * connect threads (duplicate mDNS records) sent hellos down the wrong socket.
 *
 * Input: touch drives the pointer; a hidden EditText summons the Horizon OS
 * keyboard so the desktop is usable in a fully immersive (non-passthrough)
 * session where the physical keyboard is invisible. A modifier strip provides
 * Ctrl/Alt/Super/Shift and the navigation keys a desktop actually needs.
 */
public class QuestHeadActivity extends Activity implements SurfaceHolder.Callback {
    static final String SERVICE = "_questhead._tcp";
    static final String TAG = "QuestHead";
    static final int T_HELLO = 0x10, T_CONFIG = 0x01, T_VIDEO = 0x02,
            T_INPUT = 0x11, T_REFUSE = 0x18, T_ERROR = 0x04;
    static final int T_LIST_OUTPUTS = 0x20, T_OUTPUTS = 0x21,
            T_SELECT_OUTPUT = 0x22, T_SPAWN_OUTPUT = 0x23, T_REMOVE_OUTPUT = 0x24,
            T_RESIZE_OUTPUT = 0x25;

    // Linux evdev codes (the server forwards them to ydotool verbatim).
    static final int K_ESC = 1, K_TAB = 15, K_ENTER = 28, K_BACKSPACE = 14;
    static final int K_LEFT = 105, K_UP = 103, K_DOWN = 108, K_RIGHT = 106;
    static final int K_CTRL = 29, K_ALT = 56, K_SHIFT = 42, K_SUPER = 125;

    NsdManager nsd;
    NsdManager.DiscoveryListener discovery;
    final List<NsdServiceInfo> found = new ArrayList<>();
    final Set<String> foundNames = new LinkedHashSet<>();
    ArrayAdapter<String> adapter;
    TextView status;
    SurfaceView surface;
    AspectFrame surfaceBox;
    ListView list;
    LinearLayout keyStrip;
    FrameLayout keyBar;
    LinearLayout drawer;
    LinearLayout drawerScreens;
    TextView drawerHint;
    Button menuButton;
    boolean drawerOpen;
    String currentOutput = "";
    boolean currentIsVirtual;
    EditText keySink;
    final Set<Integer> heldMods = new LinkedHashSet<>();
    String lastTyped = "";
    boolean suppressText;
    long touches;

    volatile Session session;
    volatile boolean connecting;
    volatile boolean surfaceReady;
    String activeCodec;   // codec of the running decoder, for surface recreation
    Thread netThread;
    Thread inputThread;
    /** Framed input messages awaiting the socket. Written off the UI thread. */
    final java.util.concurrent.LinkedBlockingQueue<byte[]> outgoing =
            new java.util.concurrent.LinkedBlockingQueue<>();
    MediaCodec decoder;
    int viewW = 2560, viewH = 1440;

    /**
     * Pointer feedback drawn on the headset itself.
     *
     * The host cursor only moves when a frame arrives, and frames lag by
     * encode+network+decode (plus a possible keyframe wait), so the cursor
     * appeared to jump between taps. This ring follows the finger at panel
     * refresh rate and is independent of the stream.
     */
    static class PointerOverlay extends View {
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float px = -1, py = -1;
        private boolean active;

        PointerOverlay(Context c) {
            super(c);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(5f);
            ring.setColor(0xFF29E3FF);
            dot.setStyle(Paint.Style.FILL);
            dot.setColor(0xFF29E3FF);
        }

        void at(float nx, float ny) {
            px = nx * getWidth();
            py = ny * getHeight();
            active = true;
            invalidate();
        }

        void hide() {
            active = false;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            if (!active || px < 0) return;
            c.drawCircle(px, py, 16f, ring);
            c.drawCircle(px, py, 4f, dot);
        }
    }

    /**
     * Keeps the video at its true aspect ratio inside the panel.
     *
     * Without this the Surface is stretched to the panel's shape, so a 21:9
     * ultrawide arrives squashed into whatever rectangle the window happens to
     * be. The pointer ring lives in this same view, so touch coordinates stay
     * aligned with the picture.
     */
    static class AspectFrame extends FrameLayout {
        private double aspect = 16.0 / 9.0;
        private int lastW = -1;
        private int lastH = -1;
        /** Human-readable mismatch hint, shown in the drawer. */
        static volatile String hint = null;

        AspectFrame(Context c) {
            super(c);
        }

        void setAspect(double a) {
            if (a > 0.05 && Math.abs(a - aspect) > 0.001) {
                aspect = a;
                requestLayout();
            }
        }

        @Override protected void onMeasure(int wSpec, int hSpec) {
            int w = MeasureSpec.getSize(wSpec);
            int h = MeasureSpec.getSize(hSpec);
            if (w > 0 && h > 0) {
                double boxAspect = (double) w / (double) h;
                int nw;
                int nh;
                if (boxAspect > aspect) {
                    nh = h;                       // pillarbox
                    nw = (int) Math.round(h * aspect);
                } else {
                    nw = w;                       // letterbox
                    nh = (int) Math.round(w / aspect);
                }
                double mismatch = Math.abs(boxAspect - aspect) / aspect;
                hint = mismatch > 0.06
                        ? String.format("window %.2f:1 · video %.2f:1 — resize the panel to fit",
                                boxAspect, aspect)
                        : null;
                if (nw != lastW || nh != lastH) {
                    lastW = nw;
                    lastH = nh;
                    Log.i(TAG, "layout: panel " + w + "x" + h
                            + " video " + nw + "x" + nh
                            + " videoAspect " + String.format("%.3f", aspect)
                            + " panelAspect " + String.format("%.3f", boxAspect));
                }
                super.onMeasure(
                        MeasureSpec.makeMeasureSpec(nw, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(nh, MeasureSpec.EXACTLY));
                return;
            }
            super.onMeasure(wSpec, hSpec);
        }
    }

    PointerOverlay pointer;
    final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    final Runnable hidePointer = () -> { if (pointer != null) pointer.hide(); };

    // Direct-touch gesture state. Pressing the left button on contact made a
    // tap-with-a-little-movement drag on the host, so instead: a tap clicks, a
    // press-and-hold starts a drag, and moving without holding just moves the
    // pointer (same as hover).
    boolean btnHeld;
    long touchDownAt;
    float downNx, downNy;
    static final float DRAG_SLOP = 0.02f;   // ~2% of panel width
    static final long HOLD_MS = 350;
    final Runnable dragStart = () -> {
        if (!btnHeld && session != null) {
            btnHeld = true;
            sendInput(btn(1, true));
            Log.i(TAG, "hold -> left button down (drag)");
        }
    };

    /** One live connection. Only the owning thread touches these. */    static final class Session {
        final Socket sock;
        final DataOutputStream out;
        Session(Socket s, DataOutputStream o) { sock = s; out = o; }
        void close() {
            try { if (sock != null) sock.close(); } catch (Exception ignored) {}
        }
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);

        FrameLayout root = new FrameLayout(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        status = new TextView(this);
        status.setText("QuestHead — browsing " + SERVICE + "…");
        status.setPadding(24, 16, 24, 16);
        list = new ListView(this);
        adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<>());
        list.setAdapter(adapter);
        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        surface.setVisibility(View.GONE);

        // The pointer ring must share the video view's coordinate space, not
        // the whole window (status text above and the key strip below offset
        // and rescale it otherwise).
        surfaceBox = new AspectFrame(this);
        surfaceBox.addView(surface, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        pointer = new PointerOverlay(this);
        pointer.setClickable(false);
        pointer.setFocusable(false);
        surfaceBox.addView(pointer, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Centring holder: the aspect-locked surface sits inside the free area.
        FrameLayout videoHolder = new FrameLayout(this);
        videoHolder.addView(surfaceBox, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        content.addView(status);
        content.addView(list);
        content.addView(videoHolder, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---- keyboard / shortcut strip (only while streaming) ----
        keyStrip = new LinearLayout(this);
        keyStrip.setOrientation(LinearLayout.HORIZONTAL);
        keyStrip.setGravity(Gravity.CENTER);
        keyStrip.setBackgroundColor(0x99000000);

        addKey(keyStrip, "⌨", v -> showKeyboard(true));
        addKey(keyStrip, "⌨✕", v -> showKeyboard(false));
        addKey(keyStrip, "Esc", v -> { sendKey(K_ESC); });
        addKey(keyStrip, "Tab", v -> { sendKey(K_TAB); });
        addKey(keyStrip, "⏎", v -> { sendKey(K_ENTER); });
        addKey(keyStrip, "←", v -> { sendKey(K_LEFT); });
        addKey(keyStrip, "↑", v -> { sendKey(K_UP); });
        addKey(keyStrip, "↓", v -> { sendKey(K_DOWN); });
        addKey(keyStrip, "→", v -> { sendKey(K_RIGHT); });
        // Explicit buttons: a ray pointer cannot express a second/third mouse
        // button, and two-finger taps on a panel are unreliable.
        addKey(keyStrip, "L", v -> clickAt(1));
        addKey(keyStrip, "M", v -> clickAt(2));
        addKey(keyStrip, "R", v -> clickAt(3));
        addModifier(keyStrip, "Ctrl", K_CTRL);
        addModifier(keyStrip, "Alt", K_ALT);
        addModifier(keyStrip, "Super", K_SUPER);
        addModifier(keyStrip, "Shift", K_SHIFT);

        FrameLayout.LayoutParams stripLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        stripLp.gravity = Gravity.BOTTOM;
        // Scrollable so added buttons can never push the strip off-screen.
        android.widget.HorizontalScrollView stripScroll =
                new android.widget.HorizontalScrollView(this);
        stripScroll.setHorizontalScrollBarEnabled(false);
        stripScroll.addView(keyStrip);
        keyBar = new FrameLayout(this);
        keyBar.setVisibility(View.GONE);
        keyBar.addView(stripScroll, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        root.addView(content, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(keyBar, stripLp);
        buildDrawer(root);

        // Invisible text sink: gaining focus makes Horizon OS show its own
        // keyboard (layout, voice, dictation all handled by the platform).
        keySink = new EditText(this);
        keySink.setSingleLine(true);
        keySink.setImeOptions(EditorInfo.IME_ACTION_DONE);
        keySink.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        keySink.setAlpha(0f);
        root.addView(keySink, new FrameLayout.LayoutParams(1, 1));
        keySink.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable e) {
                if (suppressText) return;
                String now = e.toString();
                sendTextDiff(lastTyped, now);
                lastTyped = now;
                if (now.length() > 32) resetSink();
            }
        });
        keySink.setOnEditorActionListener((v, actionId, ev) -> {
            sendKey(K_ENTER);
            resetSink();
            return true;
        });

        setContentView(root);

        list.setOnItemClickListener((p, v, i, id) -> {
            NsdServiceInfo s = found.get(i);
            Log.i(TAG, "tapped " + s.getServiceName() + ", resolving");
            nsd.resolveService(s, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo info, int e) {
                    Log.w(TAG, "resolve failed code=" + e);
                    runOnUiThread(() -> status.setText("resolve failed: " + e));
                }
                @Override public void onServiceResolved(NsdServiceInfo info) {
                    List<InetAddress> addrs = new ArrayList<>();
                    try {
                        if (android.os.Build.VERSION.SDK_INT >= 34) {
                            addrs.addAll(info.getHostAddresses());
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "getHostAddresses failed", e);
                    }
                    if (info.getHost() != null && !addrs.contains(info.getHost())) {
                        addrs.add(info.getHost());
                    }
                    addrs.sort((a, b) -> Boolean.compare(
                            !(a instanceof Inet4Address), !(b instanceof Inet4Address)));
                    Log.i(TAG, "resolved " + info.getServiceName() + " -> " + addrs
                            + " port=" + info.getPort());
                    connect(addrs, info.getPort());
                }
            });
        });

        surface.setOnTouchListener((v, e) -> {
            int action = e.getActionMasked();
            float x = e.getX() / Math.max(1, v.getWidth());
            float y = e.getY() / Math.max(1, v.getHeight());
            if (action == MotionEvent.ACTION_DOWN) {
                touches++;
                if (touches <= 3 || touches % 30 == 0) {
                    Log.i(TAG, "touch #" + touches + " at " + x + "," + y
                            + " session=" + (session != null));
                }
                touchDownAt = SystemClock.uptimeMillis();
                downNx = x;
                downNy = y;
                btnHeld = false;
                ui.removeCallbacks(hidePointer);
                ui.removeCallbacks(dragStart);
                ui.postDelayed(dragStart, HOLD_MS);
                pointer.at(x, y);
                sendInput(move(x, y));
            } else if (action == MotionEvent.ACTION_MOVE) {
                ui.removeCallbacks(hidePointer);
                pointer.at(x, y);
                sendInput(move(x, y));
                if (!btnHeld) {
                    float dx = x - downNx, dy = y - downNy;
                    if (Math.sqrt(dx * dx + dy * dy) > DRAG_SLOP) {
                        // Moved before the hold timer: this is pointer motion,
                        // not a drag, so don't click on release.
                        ui.removeCallbacks(dragStart);
                    }
                }
            } else if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL) {
                ui.removeCallbacks(dragStart);
                ui.removeCallbacks(hidePointer);
                ui.postDelayed(hidePointer, 400);
                sendInput(move(x, y));
                float dx = x - downNx, dy = y - downNy;
                boolean moved = Math.sqrt(dx * dx + dy * dy) > DRAG_SLOP;
                long held = SystemClock.uptimeMillis() - touchDownAt;
                if (btnHeld) {
                    btnHeld = false;
                    sendInput(btn(1, false));
                    Log.i(TAG, "drag end");
                } else if (!moved && held < HOLD_MS) {
                    clickAt(1);
                }
                // moved without holding: pointer motion only, no click
            }
            return true;
        });

        // Hover (controller ray / hand pointer entering the panel): move the
        // host pointer without requiring a press. Without this you had to
        // click-and-hold just to move at all.
        final long[] lastHover = {0};
        View.OnHoverListener hover = (v, e) -> {
            if (e.getEventTime() == lastHover[0]) return true;
            lastHover[0] = e.getEventTime();
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_HOVER_EXIT) {
                ui.removeCallbacks(hidePointer);
                ui.postDelayed(hidePointer, 800);
                return true;
            }
            if (action != MotionEvent.ACTION_HOVER_ENTER
                    && action != MotionEvent.ACTION_HOVER_MOVE) {
                return true;
            }
            float x = e.getX() / Math.max(1, v.getWidth());
            float y = e.getY() / Math.max(1, v.getHeight());
            ui.removeCallbacks(hidePointer);
            pointer.at(x, y);
            sendInput(move(x, y));
            if (action == MotionEvent.ACTION_HOVER_ENTER) Log.i(TAG, "hover enter");
            return true;
        };
        surface.setOnHoverListener(hover);
        surfaceBox.setOnHoverListener(hover);

        startDiscovery();
    }

    // ---- slide-out menu -----------------------------------------------------

    /**
     * Right-edge drawer: pick which screen to mirror, spawn a new virtual one,
     * delete one, or go back to the host picker. Replaces the old back button,
     * which sat in an awkward corner.
     */
    void buildDrawer(FrameLayout root) {
        int w = (int) (getResources().getDisplayMetrics().widthPixels * 0.46f);
        drawer = new LinearLayout(this);
        drawer.setOrientation(LinearLayout.VERTICAL);
        drawer.setBackgroundColor(0xF0121218);
        drawer.setPadding(16, 16, 16, 16);
        FrameLayout.LayoutParams lp =
                new FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.MATCH_PARENT);
        lp.gravity = Gravity.END;
        drawer.setLayoutParams(lp);
        drawer.setTranslationX(w);
        drawer.setVisibility(View.GONE);

        TextView title = new TextView(this);
        title.setText("SCREENS");
        title.setTextSize(13f);
        title.setAlpha(0.7f);
        title.setPadding(0, 0, 0, 10);
        drawer.addView(title);

        drawerHint = new TextView(this);
        drawerHint.setTextSize(11f);
        drawerHint.setAlpha(0.75f);
        drawerHint.setPadding(0, 0, 0, 10);
        drawerHint.setVisibility(View.GONE);
        drawer.addView(drawerHint);

        ScrollView sc = new ScrollView(this);
        drawerScreens = new LinearLayout(this);
        drawerScreens.setOrientation(LinearLayout.VERTICAL);
        sc.addView(drawerScreens);
        drawer.addView(sc, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout spawn = new LinearLayout(this);
        spawn.setOrientation(LinearLayout.HORIZONTAL);
        // Same shapes Meta's built-in Virtual Display offers (3:4, 16:9,
        // 21:9, 32:9), created at 1080-class height.
        spawn.addView(drawerAction("+16:9", v -> spawnOutput(1920, 1080)));
        spawn.addView(drawerAction("+21:9", v -> spawnOutput(2560, 1080)));
        spawn.addView(drawerAction("+32:9", v -> spawnOutput(3840, 1080)));
        spawn.addView(drawerAction("+3:4", v -> spawnOutput(1080, 1440)));
        drawer.addView(spawn);
        drawer.addView(drawerAction("Fit window", v -> fitWindow()));
        drawer.addView(drawerAction("+ New window", v -> newWindow()));
        drawer.addView(drawerAction("Hosts", v -> disconnect()));

        root.addView(drawer);

        menuButton = new Button(this);
        menuButton.setText("☰");
        menuButton.setTextSize(16f);
        menuButton.setAlpha(0.8f);
        menuButton.setVisibility(View.GONE);
        menuButton.setOnClickListener(v -> toggleDrawer());
        FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        mlp.gravity = Gravity.TOP | Gravity.START;
        mlp.setMargins(6, 6, 6, 6);
        root.addView(menuButton, mlp);
    }

    Button drawerAction(String label, View.OnClickListener cb) {
        Button b = chip(label);
        b.setTextSize(11f);
        b.setOnClickListener(cb);
        return b;
    }

    void toggleDrawer() {
        if (drawer == null) return;
        int w = drawer.getWidth() > 0 ? drawer.getWidth()
                : (int) (getResources().getDisplayMetrics().widthPixels * 0.46f);
        if (!drawerOpen) {
            drawerOpen = true;
            if (drawerHint != null) {
                String h = AspectFrame.hint;
                drawerHint.setText(h == null ? "" : h);
                drawerHint.setVisibility(h == null ? View.GONE : View.VISIBLE);
            }
            drawer.setVisibility(View.VISIBLE);
            drawer.animate().translationX(0f).setDuration(160).start();
            requestOutputs();
        } else {
            drawerOpen = false;
            drawer.animate().translationX(w).setDuration(140)
                    .withEndAction(() -> drawer.setVisibility(View.GONE)).start();
        }
    }

    void closeDrawer() {
        if (drawerOpen) toggleDrawer();
    }

    /** Replace the drawer list with the server's current outputs. */
    void updateOutputs(JSONObject o) {
        currentOutput = o.optString("current", currentOutput);
        org.json.JSONArray arr = o.optJSONArray("outputs");
        if (drawerScreens == null || arr == null) return;
        drawerScreens.removeAllViews();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject out = arr.optJSONObject(i);
            if (out == null) continue;
            final String name = out.optString("name", "?");
            int w = out.optInt("width");
            int h = out.optInt("height");
            boolean virt = "virtual".equals(out.optString("kind"));
            boolean active = name.equals(currentOutput);
            if (active) currentIsVirtual = virt;

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            Button sel = drawerAction((active ? "● " : "") + name + "   " + w + "x" + h
                    + (virt ? "  (virtual)" : ""), v -> selectOutput(name));
            sel.setLayoutParams(new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(sel);
            if (virt && !active) {
                row.addView(drawerAction("✕", v -> removeOutput(name)));
            }
            drawerScreens.addView(row);
        }
    }

    void requestOutputs() {
        send(T_LIST_OUTPUTS, "{}".getBytes());
    }

    /**
     * Open another panel. The Quest launcher resumes the existing task instead
     * of starting a second one, so we ask for a new document task ourselves;
     * the server then hands the new panel a free screen.
     */
    void newWindow() {
        try {
            Intent i = new Intent(this, QuestHeadActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT
                    | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
            // Best-effort: ask for a window shaped like the current video.
            // Horizon may ignore launch bounds for panels; the in-panel
            // letterboxing covers that case.
            android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
            float density = getResources().getDisplayMetrics().density;
            int w = (int) (1024 * density);
            double aspect = (viewH > 0) ? (double) viewW / (double) viewH : 16.0 / 9.0;
            int h = (int) Math.round(w / aspect);
            opts.setLaunchBounds(new android.graphics.Rect(0, 0, w, h));
            startActivity(i, opts.toBundle());
            Log.i(TAG, "requested new window " + w + "x" + h);
        } catch (Exception e) {
            Log.e(TAG, "new window failed", e);
        }
        closeDrawer();
    }

    void selectOutput(String name) {
        try {
            send(T_SELECT_OUTPUT,
                    new JSONObject().put("name", name).toString().getBytes("UTF-8"));
            Log.i(TAG, "select output " + name);
        } catch (Exception ignored) {
        }
        closeDrawer();
    }

    /**
     * Fit the screen you are watching to this window.
     *
     * A virtual screen's mode can be changed, so we resize it in place and keep
     * streaming. A physical monitor's mode is its own, so there we create a
     * matching virtual screen instead of silently doing nothing.
     */
    void fitWindow() {
        int boxW = (surfaceBox != null && surfaceBox.getWidth() > 0)
                ? surfaceBox.getWidth() : 1280;
        int boxH = (surfaceBox != null && surfaceBox.getHeight() > 0)
                ? surfaceBox.getHeight() : 720;
        double aspect = (double) boxW / (double) boxH;
        int h = 1080;
        int w = (int) Math.round(h * aspect);
        w = Math.max(320, Math.min(3840, (w / 8) * 8));
        h = (h / 8) * 8;
        Log.i(TAG, "fit window " + w + "x" + h + " virtual=" + currentIsVirtual
                + " current=" + currentOutput);
        if (currentIsVirtual && currentOutput != null && !currentOutput.isEmpty()) {
            resizeOutput(currentOutput, w, h);
        } else {
            spawnOutput(w, h);
        }
        closeDrawer();
    }

    void resizeOutput(String name, int w, int h) {
        try {
            send(T_RESIZE_OUTPUT,
                    new JSONObject().put("name", name)
                            .put("width", w).put("height", h)
                            .toString().getBytes("UTF-8"));
            Log.i(TAG, "resize output " + name + " -> " + w + "x" + h);
        } catch (Exception ignored) {
        }
    }

    void spawnOutput(int w, int h) {
        try {
            send(T_SPAWN_OUTPUT,
                    new JSONObject().put("width", w).put("height", h)
                            .toString().getBytes("UTF-8"));
            Log.i(TAG, "spawn output " + w + "x" + h);
        } catch (Exception ignored) {
        }
        closeDrawer();
    }

    /**
     * Spawn a virtual screen whose aspect matches this window, so it fills the
     * panel exactly with no letterboxing.
     *
     * The panel shape is OS-managed and cannot be set at runtime by a plain
     * Android app (that needs Spatial SDK's panel resize), so for physical
     * screens with an unusual aspect the choice is letterbox or crop. For
     * virtual screens we can simply create one that fits.
     */
    void spawnOutputForWindow() {
        int boxW = (surfaceBox != null && surfaceBox.getWidth() > 0)
                ? surfaceBox.getWidth()
                : (drawer != null && drawer.getWidth() > 0 ? drawer.getWidth() : 1280);
        int boxH = (surfaceBox != null && surfaceBox.getHeight() > 0)
                ? surfaceBox.getHeight() : 720;
        double aspect = (double) boxW / (double) boxH;
        int h = 1080;
        int w = (int) Math.round(h * aspect);
        w = Math.max(640, Math.min(3840, (w / 8) * 8));   // keep it encoder friendly
        h = (h / 8) * 8;
        Log.i(TAG, "spawn fit-window " + w + "x" + h + " from panel " + boxW + "x" + boxH);
        spawnOutput(w, h);
    }

    void removeOutput(String name) {
        try {
            send(T_REMOVE_OUTPUT,
                    new JSONObject().put("name", name).toString().getBytes("UTF-8"));
            Log.i(TAG, "remove output " + name);
        } catch (Exception ignored) {
        }
    }

    // ---- keyboard -----------------------------------------------------------

    // Android KeyEvent -> Linux evdev, so chords reach the host as real keys.
    static final int[] LETTER_EVDEV = {
            30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50,          // a-m
            49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44,          // n-z
    };
    static final int[] DIGIT_EVDEV = {11, 2, 3, 4, 5, 6, 7, 8, 9, 10};    // 0-9

    static int evdevFor(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) {
            return LETTER_EVDEV[keyCode - KeyEvent.KEYCODE_A];
        }
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
            return DIGIT_EVDEV[keyCode - KeyEvent.KEYCODE_0];
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_SPACE: return 57;
            case KeyEvent.KEYCODE_ENTER: return K_ENTER;
            case KeyEvent.KEYCODE_DEL: return K_BACKSPACE;
            case KeyEvent.KEYCODE_FORWARD_DEL: return 111;
            case KeyEvent.KEYCODE_TAB: return K_TAB;
            case KeyEvent.KEYCODE_ESCAPE: return K_ESC;
            case KeyEvent.KEYCODE_DPAD_LEFT: return K_LEFT;
            case KeyEvent.KEYCODE_DPAD_UP: return K_UP;
            case KeyEvent.KEYCODE_DPAD_DOWN: return K_DOWN;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return K_RIGHT;
            case KeyEvent.KEYCODE_MOVE_HOME: return 102;
            case KeyEvent.KEYCODE_MOVE_END: return 107;
            case KeyEvent.KEYCODE_PAGE_UP: return 104;
            case KeyEvent.KEYCODE_PAGE_DOWN: return 109;
            case KeyEvent.KEYCODE_INSERT: return 110;
            case KeyEvent.KEYCODE_COMMA: return 51;
            case KeyEvent.KEYCODE_PERIOD: return 52;
            case KeyEvent.KEYCODE_SLASH: return 53;
            case KeyEvent.KEYCODE_SEMICOLON: return 39;
            case KeyEvent.KEYCODE_APOSTROPHE: return 40;
            case KeyEvent.KEYCODE_GRAVE: return 41;
            case KeyEvent.KEYCODE_MINUS: return 12;
            case KeyEvent.KEYCODE_EQUALS: return 13;
            case KeyEvent.KEYCODE_LEFT_BRACKET: return 26;
            case KeyEvent.KEYCODE_RIGHT_BRACKET: return 27;
            case KeyEvent.KEYCODE_BACKSLASH: return 43;
            case KeyEvent.KEYCODE_CTRL_LEFT: return K_CTRL;
            case KeyEvent.KEYCODE_CTRL_RIGHT: return 97;
            case KeyEvent.KEYCODE_SHIFT_LEFT: return K_SHIFT;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: return 54;
            case KeyEvent.KEYCODE_ALT_LEFT: return K_ALT;
            case KeyEvent.KEYCODE_ALT_RIGHT: return 100;
            case KeyEvent.KEYCODE_META_LEFT: return K_SUPER;
            case KeyEvent.KEYCODE_META_RIGHT: return 126;
            default: return -1;
        }
    }

    static boolean isNavKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_DEL:
            case KeyEvent.KEYCODE_FORWARD_DEL:
            case KeyEvent.KEYCODE_TAB:
            case KeyEvent.KEYCODE_ESCAPE:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MOVE_HOME:
            case KeyEvent.KEYCODE_MOVE_END:
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_PAGE_DOWN:
            case KeyEvent.KEYCODE_INSERT:
                return true;
            default:
                return false;
        }
    }

    long keys;

    void keyLog(String s) {
        keys++;
        if (keys <= 5 || keys % 25 == 0) Log.i(TAG, "key #" + keys + " " + s);
    }

    static boolean isModifierKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_SHIFT_LEFT:
            case KeyEvent.KEYCODE_SHIFT_RIGHT:
            case KeyEvent.KEYCODE_CTRL_LEFT:
            case KeyEvent.KEYCODE_CTRL_RIGHT:
            case KeyEvent.KEYCODE_ALT_LEFT:
            case KeyEvent.KEYCODE_ALT_RIGHT:
            case KeyEvent.KEYCODE_META_LEFT:
            case KeyEvent.KEYCODE_META_RIGHT:
            case KeyEvent.KEYCODE_CAPS_LOCK:
            case KeyEvent.KEYCODE_SYM:
                return true;
            default:
                return false;
        }
    }

    /**
     * Press modifiers, tap the key, release in reverse order.
     *
     * Modifier state is applied per action and always released, so nothing can
     * be left held on the host. The desk keyboard reports modifier state on
     * every keystroke but does not reliably send the release, which is how
     * Shift ended up stuck down.
     */
    void sendChord(int ev, boolean ctrl, boolean alt, boolean meta, boolean shift) {
        List<Integer> mods = new ArrayList<>();
        if (ctrl) mods.add(K_CTRL);
        if (alt) mods.add(K_ALT);
        if (meta) mods.add(K_SUPER);
        if (shift) mods.add(K_SHIFT);
        for (int m : mods) sendKeyRaw(m, true);
        sendKeyRaw(ev, true);
        sendKeyRaw(ev, false);
        for (int i = mods.size() - 1; i >= 0; i--) sendKeyRaw(mods.get(i), false);
        keyLog("evdev " + ev + " mods=" + mods);
    }

    /**
     * Hardware key events — the Horizon OS desk keyboard (hands flat on the
     * desk) and Bluetooth keyboards arrive here, NOT through our hidden text
     * field, so without this they did nothing. Printable characters go out as
     * text (respecting the headset's layout and case); navigation keys and
     * chords go out as evdev key codes wrapped in their modifiers.
     */
    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (keySink != null && keySink.hasFocus()) {
            return super.dispatchKeyEvent(e);   // IME path handles it
        }
        int kc = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;

        if (isGamepadButton(kc)) {
            handleGamepadButton(kc, down);
            return true;
        }

        // A bare modifier is NEVER forwarded: only its effect on the next
        // action matters, and forwarding it risks a stuck key on the host.
        if (isModifierKey(kc)) {
            if (down) keyLog("modifier " + kc + " applied per-action");
            return true;
        }

        int ev = evdevFor(kc);
        boolean nav = isNavKey(kc);

        if (down) {
            boolean ctrl = e.isCtrlPressed();
            boolean alt = e.isAltPressed();
            boolean meta = e.isMetaPressed();
            if (!nav && !ctrl && !alt && !meta) {
                int ch = e.getUnicodeChar();
                if (ch != 0) {
                    keyLog("char '" + (char) ch + "'");
                    sendInput(text(String.valueOf((char) ch)));
                    return true;
                }
            }
            if (ev > 0) {
                // Shift matters for nav keys (Shift+Tab); case in text is
                // already handled by getUnicodeChar.
                sendChord(ev, ctrl, alt, meta, nav && e.isShiftPressed());
                return true;
            }
        }
        if (ev > 0 || nav) {
            return true;   // consume the release; the tap was synthesised
        }
        return super.dispatchKeyEvent(e);
    }

    Button chip(String label) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextSize(12f);
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setMinHeight(0);
        btn.setMinimumHeight(0);
        btn.setPadding(18, 6, 18, 6);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(2, 4, 2, 4);
        btn.setLayoutParams(lp);
        return btn;
    }

    void addKey(LinearLayout strip, String label, View.OnClickListener cb) {
        Button btn = chip(label);
        btn.setOnClickListener(v -> {
            Log.i(TAG, "chip " + label);
            cb.onClick(v);
        });
        strip.addView(btn);
    }

    void addModifier(LinearLayout strip, String label, int code) {
        Button btn = chip(label);
        btn.setAlpha(0.45f);
        btn.setOnClickListener(v -> {
            if (!heldMods.remove(code)) heldMods.add(code);
            btn.setAlpha(heldMods.contains(code) ? 1f : 0.45f);
            Log.i(TAG, "mod " + label + " held=" + heldMods.contains(code));
        });
        strip.addView(btn);
    }

    void showKeyboard(boolean show) {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (show) {
            keySink.requestFocus();
            imm.showSoftInput(keySink, InputMethodManager.SHOW_IMPLICIT);
            Log.i(TAG, "keyboard requested");
        } else {
            imm.hideSoftInputFromWindow(keySink.getWindowToken(), 0);
            resetSink();
        }
    }

    void resetSink() {
        suppressText = true;
        keySink.setText("");
        suppressText = false;
        lastTyped = "";
    }

    /** Diff old -> new and replay it: deletions first, then inserted text. */
    void sendTextDiff(String before, String after) {
        if (before.equals(after)) return;
        int p = 0;
        int max = Math.min(before.length(), after.length());
        while (p < max && before.charAt(p) == after.charAt(p)) p++;
        int s = 0;
        while (s < max - p
                && before.charAt(before.length() - 1 - s) == after.charAt(after.length() - 1 - s)) {
            s++;
        }
        int removed = before.length() - p - s;
        String added = after.substring(p, after.length() - s);
        for (int i = 0; i < removed; i++) sendKey(K_BACKSPACE);
        if (!added.isEmpty()) sendWithMods(() -> sendInput(text(added)));
    }

    /** Press and release one mouse button at the current pointer position. */
    void clickAt(int button) {
        sendInput(btn(button, true));
        sendInput(btn(button, false));
        Log.i(TAG, "click button " + button);
    }

    static boolean isGamepadButton(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_BUTTON_B:
            case KeyEvent.KEYCODE_BUTTON_X:
            case KeyEvent.KEYCODE_BUTTON_Y:
            case KeyEvent.KEYCODE_BUTTON_L1:
            case KeyEvent.KEYCODE_BUTTON_R1:
            case KeyEvent.KEYCODE_BUTTON_THUMBL:
            case KeyEvent.KEYCODE_BUTTON_THUMBR:
            case KeyEvent.KEYCODE_BUTTON_START:
            case KeyEvent.KEYCODE_BUTTON_SELECT:
                return true;
            default:
                return false;
        }
    }

    /**
     * Quest Touch controller buttons. There is no physical right/middle mouse
     * button, so the controller stands in for them:
     *   A / R1 / right trigger  -> left click
     *   L1 / left trigger       -> right click
     *   X                       -> Escape
     *   Start                   -> Super (host launcher)
     *   Select                  -> Alt+Tab
     *
     * B and Y are deliberately NOT mapped: Horizon OS uses them as the system
     * back button, so binding a mouse button to them fights the OS.
     */
    void handleGamepadButton(int keyCode, boolean down) {
        if (!down) return;
        switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_BUTTON_R1:
                clickAt(1);
                break;
            case KeyEvent.KEYCODE_BUTTON_L1:
                clickAt(3);
                break;
            case KeyEvent.KEYCODE_BUTTON_X:
                sendKey(K_ESC);
                break;
            case KeyEvent.KEYCODE_BUTTON_START:
                sendChord(K_SUPER, false, false, false, false);
                break;
            case KeyEvent.KEYCODE_BUTTON_SELECT:
                sendChord(K_TAB, false, true, false, false);
                break;
            default:
                break;
        }
        Log.i(TAG, "gamepad button " + keyCode);
    }

    // Trigger edge detection: press past 0.6, release below 0.3 (hysteresis so
    // a resting finger doesn't chatter).
    boolean lTriggerHeld, rTriggerHeld;
    float scrollAccum;

    /**
     * Trigger and thumbstick input. Triggers act as mouse buttons; the
     * thumbstick scrolls, picking whichever stick axis is actually moving
     * (Quest maps the two controllers differently).
     */
    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) {
        int src = e.getSource();
        boolean pad = (src & InputDevice.SOURCE_JOYSTICK) != 0
                || (src & InputDevice.SOURCE_GAMEPAD) != 0;
        if (!pad) return super.dispatchGenericMotionEvent(e);

        float rt = Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                e.getAxisValue(MotionEvent.AXIS_BRAKE));
        float lt = Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                e.getAxisValue(MotionEvent.AXIS_GAS));
        if (!rTriggerHeld && rt > 0.6f) {
            rTriggerHeld = true;
            clickAt(1);
        } else if (rTriggerHeld && rt < 0.3f) {
            rTriggerHeld = false;
        }
        if (!lTriggerHeld && lt > 0.6f) {
            lTriggerHeld = true;
            clickAt(3);
        } else if (lTriggerHeld && lt < 0.3f) {
            lTriggerHeld = false;
        }

        float stick = 0f;
        for (int axis : new int[]{MotionEvent.AXIS_Y, MotionEvent.AXIS_RY,
                MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ}) {
            float v = e.getAxisValue(axis);
            if (Math.abs(v) > Math.abs(stick)) stick = v;
        }
        if (Math.abs(stick) > 0.35f) {
            scrollAccum += stick * 60f;
            if (Math.abs(scrollAccum) >= 60f) {
                sendInput(scroll(scrollAccum > 0 ? -120f : 120f));
                scrollAccum = 0f;
            }
        } else {
            scrollAccum = 0f;
        }
        return true;
    }

    void sendKey(int code) {        sendWithMods(() -> {
            try {
                sendInput(new JSONObject().put("t", "key").put("code", code).put("down", true));
                sendInput(new JSONObject().put("t", "key").put("code", code).put("down", false));
            } catch (Exception ignored) {}
        });
    }

    /** Hold active modifiers across one action, then release them. */
    void sendWithMods(Runnable action) {
        List<Integer> mods = new ArrayList<>(heldMods);
        for (int m : mods) sendKeyRaw(m, true);
        try {
            action.run();
        } finally {
            for (int m : mods) sendKeyRaw(m, false);
        }
    }

    void sendKeyRaw(int code, boolean down) {
        try {
            sendInput(new JSONObject().put("t", "key").put("code", code).put("down", down));
        } catch (Exception ignored) {}
    }

    // ---- discovery / connection ---------------------------------------------

    void startDiscovery() {
        nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
        discovery = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String s, int e) {
                Log.w(TAG, "discovery start failed " + e);
            }
            @Override public void onStopDiscoveryFailed(String s, int e) {}
            @Override public void onDiscoveryStarted(String s) { Log.i(TAG, "discovery started"); }
            @Override public void onDiscoveryStopped(String s) { Log.i(TAG, "discovery stopped"); }
            @Override public void onServiceFound(NsdServiceInfo s) {
                Log.i(TAG, "found " + s.getServiceName());
                runOnUiThread(() -> {
                    // avahi publishes per interface, so the same host arrives
                    // several times; dedupe or we get parallel connects.
                    if (!foundNames.add(s.getServiceName())) return;
                    found.add(s);
                    adapter.add(s.getServiceName());
                    status.setText("found " + found.size() + " host(s) — tap to connect");
                });
            }
            @Override public void onServiceLost(NsdServiceInfo s) {
                Log.i(TAG, "lost " + s.getServiceName());
            }
        };
        nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, discovery);
    }

    void connect(List<InetAddress> addrs, int port) {
        if (connecting) {
            Log.w(TAG, "already connecting, ignoring");
            return;
        }
        connecting = true;
        runOnUiThread(() -> {
            status.setText("connecting…");
            list.setVisibility(View.GONE);
        });
        netThread = new Thread(() -> {
            Socket connected = null;
            String connectedVia = null;
            Exception lastErr = null;
            for (InetAddress a : addrs) {
                Socket s = new Socket();
                try {
                    s.connect(new InetSocketAddress(a, port), 3000);
                    s.setTcpNoDelay(true);
                    connected = s;
                    connectedVia = a.getHostAddress();
                    Log.i(TAG, "tcp connected via " + connectedVia);
                    break;
                } catch (Exception e) {
                    Log.w(TAG, "connect " + a.getHostAddress() + " failed: " + e);
                    try { s.close(); } catch (Exception ignored) {}
                    lastErr = e;
                }
            }
            if (connected == null) {
                final String m = "no route to host (tried " + addrs.size() + "): " + lastErr;
                Log.w(TAG, m);
                runOnUiThread(() -> {
                    status.setText(m);
                    list.setVisibility(View.VISIBLE);
                });
                connecting = false;
                return;
            }
            final String via = connectedVia;
            runOnUiThread(() -> status.setText("connected via " + via + " — handshaking…"));
            run(connected, via);
        }, "questhead-connect");
        netThread.start();
    }

    void run(Socket sock, String via) {
        Session s = null;
        try {
            DataInputStream in = new DataInputStream(sock.getInputStream());
            DataOutputStream out = new DataOutputStream(sock.getOutputStream());
            s = new Session(sock, out);
            session = s;
            outgoing.clear();
            startInputWriter();

            JSONObject hello = new JSONObject();
            hello.put("proto", 1);
            hello.put("width", viewW);
            hello.put("height", viewH);
            hello.put("panel", android.os.Build.MODEL);
            hello.put("codecs", new org.json.JSONArray("[\"hevc\",\"h264\"]"));
            byte[] helloBytes = hello.toString().getBytes("UTF-8");
            Log.i(TAG, "sending hello (" + helloBytes.length + " bytes): " + hello);
            sendNow(out, T_HELLO, helloBytes);

            sock.setSoTimeout(10000);
            int t = in.readUnsignedByte();
            int n = Integer.reverseBytes(in.readInt());
            Log.i(TAG, "config header type=" + t + " len=" + n);
            if (n < 0 || n > (1 << 20)) throw new RuntimeException("bad config length " + n);
            byte[] body = new byte[n];
            in.readFully(body);
            if (t != T_CONFIG) throw new RuntimeException("expected config, got " + t);
            JSONObject cfg = new JSONObject(new String(body, "UTF-8"));
            String codec = cfg.getString("codec");
            viewW = cfg.optInt("width", viewW);
            viewH = cfg.optInt("height", viewH);
            setVideoAspect(viewW, viewH);
            Log.i(TAG, "config " + cfg + " via " + via);

            final JSONObject fcfg = cfg;
            runOnUiThread(() -> {
                status.setText(fcfg.toString());
                surface.setVisibility(View.VISIBLE);
                menuButton.setVisibility(View.VISIBLE);
                keyBar.setVisibility(View.VISIBLE);
            });
            requestOutputs();

            // MediaCodec must be configured with a live Surface or it renders
            // nowhere (black panel, no error).
            long t0 = SystemClock.uptimeMillis();
            while (!surface.getHolder().getSurface().isValid()
                    && SystemClock.uptimeMillis() - t0 < 5000) {
                Thread.sleep(50);
            }
            boolean valid = surface.getHolder().getSurface().isValid();
            surfaceReady = valid;
            Log.i(TAG, "surface valid=" + valid);
            startDecoder(codec);

            sock.setSoTimeout(0);
            long frames = 0, decoded = 0;
            while (!Thread.currentThread().isInterrupted()) {
                int type = in.readUnsignedByte();
                int len = Integer.reverseBytes(in.readInt());
                if (len < 0 || len > 32 * 1024 * 1024) {
                    throw new RuntimeException("bad frame len " + len);
                }
                byte[] p = new byte[len];
                in.readFully(p);
                if (type == T_VIDEO) {
                    long pts = 0;
                    for (int i = 7; i >= 0; i--) pts = (pts << 8) | (p[i] & 0xff);
                    int flags = p[8] & 0xff;
                    frames++;
                    if (feedDecoder(p, 9, len - 9, pts, flags)) decoded++;
                    if ((frames % 60) == 0) {
                        final String st = "in=" + frames + " out=" + decoded;
                        Log.i(TAG, st);
                        runOnUiThread(() -> status.setText(st));
                    }
                } else if (type == T_CONFIG) {
                    // The server switched output (or we asked it to): rebuild
                    // the decoder for the new size instead of dying.
                    JSONObject newCfg = new JSONObject(new String(p, "UTF-8"));
                    String newCodec = newCfg.optString("codec",
                            activeCodec == null ? "h264" : activeCodec);
                    viewW = newCfg.optInt("width", viewW);
                    viewH = newCfg.optInt("height", viewH);
                    setVideoAspect(viewW, viewH);
                    Log.i(TAG, "reconfigure " + newCfg);
                    restartDecoder(newCodec);
                } else if (type == T_OUTPUTS) {
                    final JSONObject outs = new JSONObject(new String(p, "UTF-8"));
                    Log.i(TAG, "outputs " + outs);
                    runOnUiThread(() -> updateOutputs(outs));
                } else if (type == T_ERROR) {
                    throw new RuntimeException("server: " + new String(p, "UTF-8"));
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "session failed", e);
            final String m = "disconnected: " + e;
            runOnUiThread(() -> status.setText(m));
        } finally {
            if (session == s) session = null;
            if (s != null) s.close();
            try { if (decoder != null) { decoder.stop(); decoder.release(); } } catch (Exception ignored) {}
            decoder = null;
            connecting = false;
        }
    }

    void startDecoder(String codec) throws Exception {
        String mime = "hevc".equals(codec) ? "video/hevc" : "video/avc";
        // Server sends raw Annex-B, one access unit per message, SPS/PPS
        // in-band before each keyframe — what MediaCodec wants.
        decoder = MediaCodec.createDecoderByType(mime);
        MediaFormat fmt = MediaFormat.createVideoFormat(mime, viewW, viewH);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            // Lets the decoder emit as soon as a frame is ready instead of
            // batching, which shaves a frame or two off display latency.
            try { fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1); } catch (Exception ignored) {}
        }
        decoder.configure(fmt, surface.getHolder().getSurface(), null, 0);
        decoder.start();
        activeCodec = codec;
        Log.i(TAG, "decoder started " + mime + " " + viewW + "x" + viewH);
    }

    /** @return true when the access unit was handed to the decoder. */
    boolean feedDecoder(byte[] data, int off, int len, long pts, int flags) {
        if (decoder == null || !surfaceReady) return false;
        try {
            int idx = -1;
            long deadline = SystemClock.uptimeMillis() + 200;
            do {
                idx = decoder.dequeueInputBuffer(5000);
            } while (idx < 0 && SystemClock.uptimeMillis() < deadline);
            if (idx < 0) {
                // Never silently drop: that is a guaranteed reference loss.
                Log.w(TAG, "no input buffer within 200ms, dropping access unit");
                return false;
            }
            ByteBuffer bb = decoder.getInputBuffer(idx);
            bb.clear();
            int n = Math.min(len, bb.remaining());
            bb.put(data, off, n);
            decoder.queueInputBuffer(idx, 0, n, pts,
                    (flags & 1) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int o;
            while ((o = decoder.dequeueOutputBuffer(info, 0)) >= 0) {
                decoder.releaseOutputBuffer(o, true);
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "feedDecoder failed", e);
            return false;
        }
    }

    static void sendNow(DataOutputStream out, int type, byte[] p) throws Exception {
        out.writeByte(type);
        out.writeInt(Integer.reverseBytes(p.length));
        out.write(p);
        out.flush();
    }

    /** Frame a message. Pure CPU, safe on any thread. */
    static byte[] frame(int type, byte[] p) {
        byte[] buf = new byte[5 + p.length];
        buf[0] = (byte) type;
        int n = p.length;
        buf[1] = (byte) (n & 0xff);
        buf[2] = (byte) ((n >> 8) & 0xff);
        buf[3] = (byte) ((n >> 16) & 0xff);
        buf[4] = (byte) ((n >> 24) & 0xff);
        System.arraycopy(p, 0, buf, 5, n);
        return buf;
    }

    /**
     * Queue an input message. Socket writes MUST NOT happen here: this is
     * called from touch handlers and buttons on the UI thread, and Android
     * throws NetworkOnMainThreadException for that.
     */
    void send(int type, byte[] p) {
        if (session == null) return;
        if (outgoing.size() > 512) outgoing.poll();   // never grow unbounded
        outgoing.offer(frame(type, p));
    }

    /** Single writer thread: preserves event order and keeps I/O off the UI. */
    void startInputWriter() {
        if (inputThread != null && inputThread.isAlive()) return;
        inputThread = new Thread(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    byte[] msg = outgoing.take();
                    Session s = session;
                    if (s == null) continue;
                    try {
                        synchronized (s) {
                            s.out.write(msg);
                            s.out.flush();
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "input write failed: " + e);
                        return;
                    }
                }
            } catch (InterruptedException ignored) {
            } finally {
                Log.i(TAG, "input writer stopped");
            }
        }, "questhead-input");
        inputThread.setDaemon(true);
        inputThread.start();
    }

    void sendInput(JSONObject o) {
        try { send(T_INPUT, o.toString().getBytes("UTF-8")); } catch (Exception ignored) {}
    }

    JSONObject move(float x, float y) {
        try { return new JSONObject().put("t", "move").put("x", x).put("y", y); }
        catch (Exception e) { return new JSONObject(); }
    }

    JSONObject btn(int b, boolean down) {
        try { return new JSONObject().put("t", "button").put("b", b).put("down", down); }
        catch (Exception e) { return new JSONObject(); }
    }

    JSONObject text(String s) {
        try { return new JSONObject().put("t", "text").put("s", s); }
        catch (Exception e) { return new JSONObject(); }
    }

    JSONObject scroll(float dy) {
        try { return new JSONObject().put("t", "scroll").put("dy", (double) dy); }
        catch (Exception e) { return new JSONObject(); }
    }

    void disconnect() {
        cleanup();
        recreate();
    }

    void cleanup() {
        if (netThread != null) netThread.interrupt();
        if (inputThread != null) inputThread.interrupt();
        inputThread = null;
        outgoing.clear();
        ui.removeCallbacks(dragStart);
        if (btnHeld) {
            btnHeld = false;
            sendInput(btn(1, false));   // never leave a button stuck down
        }
        Session s = session;
        session = null;
        if (s != null) s.close();
        activeCodec = null;
        releaseDecoder();
        connecting = false;
    }

    @Override public void surfaceCreated(SurfaceHolder h) {
        surfaceReady = true;
        Log.i(TAG, "surface created");
        // The panel's Surface is destroyed when you switch to the Horizon
        // navigator. MediaCodec stays bound to the dead Surface and renders
        // nowhere, which is the "comes back black" bug — rebuild the decoder.
        if (activeCodec != null) restartDecoder(activeCodec);
    }

    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {
        surfaceReady = true;
    }

    @Override public void surfaceDestroyed(SurfaceHolder h) {
        surfaceReady = false;
        Log.i(TAG, "surface destroyed — releasing decoder");
        releaseDecoder();
    }

    /** Match the panel to the incoming video so nothing is stretched. */
    void setVideoAspect(int w, int h) {
        if (w <= 0 || h <= 0 || surfaceBox == null) return;
        final double aspect = (double) w / (double) h;
        Log.i(TAG, "video aspect " + w + "x" + h + " = " + aspect);
        // requestLayout() must run on the UI thread; this is called from the
        // network thread when a new config arrives.
        runOnUiThread(() -> surfaceBox.setAspect(aspect));
    }

    void releaseDecoder() {        try {
            if (decoder != null) {
                decoder.stop();
                decoder.release();
            }
        } catch (Exception ignored) {
        }
        decoder = null;
    }

    void restartDecoder(String codec) {
        if (!surfaceReady || !surface.getHolder().getSurface().isValid()) {
            Log.i(TAG, "cannot restart decoder yet, surface not ready");
            return;
        }
        releaseDecoder();
        try {
            startDecoder(codec);
            Log.i(TAG, "decoder restarted on new surface");
        } catch (Exception e) {
            Log.e(TAG, "decoder restart failed", e);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        Log.i(TAG, "onResume surfaceReady=" + surfaceReady + " codec=" + activeCodec);
        if (activeCodec != null && surfaceReady) restartDecoder(activeCodec);
    }

    @Override protected void onDestroy() {
        try { if (discovery != null) nsd.stopServiceDiscovery(discovery); } catch (Exception ignored) {}
        cleanup();
        super.onDestroy();
    }
}
