package com.antigem.vnbn;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Rect;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaPlayer;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground service: MediaProjection screen capture -> wait until the dialogue region stops
 * changing (typewriter finished) -> send the frame to Gemini (vision + translation) -> Bengali TTS
 * with the speaker's voice -> play audio + show the translation in a floating overlay.
 * All API calls go directly to Google from this app; the API key is stored in app-private prefs.
 */
public class CaptureService extends Service {
    private static final String TAG = "VnBnCapture";
    public static final String PREFS = "vnbn";
    public static final String ACTION_STOP = "com.antigem.vnbn.STOP";
    private static final String CHANNEL_ID = "vnbn";
    private static final int NOTIF_ID = 4242;

    public static final String[] FEMALE_VOICES = {"Kore", "Aoede", "Leda", "Zephyr", "Despina", "Ernesta", "Callirrhoe", "Autonoe", "Erinome", "Gacrux", "Vindemiatrix"};
    public static final String[] MALE_VOICES = {"Puck", "Fenrir", "Charon", "Umbriel", "Algenib", "Orus", "Enceladus", "Alnilam", "Schedar", "Achird", "Algieba", "Achernar", "Zubenelgenubi", "Sadachbia", "Sadaltager"};

    private static final String DEFAULT_EXTRACT_MODEL = "gemini-3.5-flash-lite";
    private static final String DEFAULT_TTS_MODEL = "gemini-3.1-flash-tts-preview";
    // Many fallbacks spread load across separate per-model quota pools so one exhausted model never blocks a line.
    private static final String[] EXTRACT_FALLBACKS = {"gemini-3-flash-preview", "gemini-3.1-flash-lite", "gemini-4-hydrogen", "gemini-3.1-flash-lite-preview", "gemini-flash-lite-latest", "gemini-3.5-flash", "gemini-3.6-flash", "gemini-3.7-flash", "gemini-3.8-flash", "gemini-4-carbon", "gemini-4-neon"};
    private static final int EXTRACT_ATTEMPT_TIMEOUT_MS = 9000;
    private static final int EXTRACT_BUDGET_MS = 22000;
    private static final int EXTRACT_PROGRESSIVE_BUDGET_MS = 7000;
    private static final int EXTRACT_RETRY_DELAY_MS = 2500;
    private static final String[] TTS_STREAM_MODELS = {"gemini-3.8-flash-tts", "gemini-3.8-flash-lite-tts", "gemini-3.1-flash-tts-preview", "gemini-2.5-flash-preview-tts"};
    private static final String[] TTS_PLAIN_FALLBACKS = {"gemini-3.8-flash-tts", "gemini-3.8-flash-lite-tts", "gemini-2.5-flash-preview-tts", "gemini-2.5-pro-preview-tts", "gemini-3.1-flash-tts-preview"};
    // Multimodal Live API models: prioritize stable gemini-3.8-live first, then fallbacks.
    private static final String[] LIVE_MODELS = {"gemini-3.8-live", "gemini-4-live", "gemini-3.1-flash-live-preview", "gemini-2.5-flash-native-audio-preview-12-2025", "gemini-2.5-flash-native-audio-latest"};
    private static final String LIVE_SYSTEM_INSTRUCTION =
            "You are an expressive Bengali voice actor for visual novel dialogue. " +
            "For every user turn, speak ONLY the exact Bengali line provided inside quotes aloud, with the requested emotion and character delivery. " +
            "Never add greetings, commentary, English words, translations, or extra sentences.";
    private static final java.security.SecureRandom WS_RNG = new java.security.SecureRandom();
    private static final long LIVE_MAX_AGE_MS = 8 * 60_000L;
    private static final long LIVE_MAX_IDLE_MS = 90_000L;
    private static final int LIVE_MAX_TURNS = 12;

    private static final String EXTRACT_INSTRUCTION =
            "This image has TWO stacked parts: TOP = the game scene with the character(s), BOTTOM = a crop of the visual-novel dialogue box (with the speaker name tag near it)." +
            "FIRST identify who is speaking: look at the visible character in the TOP part (face, hair, beard, body, clothing) together with the speaker name tag in the BOTTOM part." +
            "Then read ONLY the single spoken dialogue line inside the BOTTOM dialogue box." +
            "Ignore and NEVER transcribe: choice menus (two or more selectable options such as <Sell Photos>, <Buy items>, <Leave>), on-screen keyboards / text-entry screens / key hints (e.g. \"Enter your name!\", \"To backspace or enter\"), system UI, notifications, floating app overlays, status bars, HUD numbers/buttons, and scenery text." +
            "The TOP scene may contain a dark floating subtitle/status box with Bengali text (this app's own overlay) \u2014 NEVER use that text for any field; the spoken line is ONLY the game dialogue inside the BOTTOM box, in the game's own language (usually English)." +
            "If the BOTTOM part shows a choice menu, a keyboard/name-entry screen, system/overlay text, or no clear spoken dialogue line inside a dialogue box, return empty fields:" +
            "{\"speaker\":\"\",\"original\":\"\",\"translationBn\":\"\",\"emotion\":\"neutral\",\"stylePrompt\":\"\",\"genderGuess\":\"unknown\",\"ageGuess\":\"unknown\"}" +
            "Otherwise return ONLY a JSON object (no markdown fences, no commentary) with exactly these fields:" +
            "{" +
            "  \"speaker\": string,             // speaker name exactly as shown; \"\" if unknown/narration" +
            "  \"original\": string,            // the complete dialogue line exactly as written in-game, including all sentences and punctuation" +
            "  \"translationBn\": string,       // natural COLLOQUIAL spoken Bengali — চলিত বাংলা, how people actually talk every day (কেন, কী, হচ্ছে, যাচ্ছে, ঠিক আছে, আসলে, মানে); NEVER stiff literary/bookish Bengali or word-for-word translation. Preserve tone/emotion/punctuation; polite register that fits the speaker (respectful আপনি for elders/superiors)" +
            "  \"emotion\": string,             // short English label, e.g. \"confused\", \"excited\", \"angry\", \"shy\", \"happy\", \"sad\", \"urgent\", \"playful\"" +
            "  \"stylePrompt\": string,         // short English voice-direction naming WHO is speaking (age+gender+voice quality) and HOW, e.g. \"an elderly man with a slow gravelly voice, speaking playfully and cunningly\" or \"a young woman with a bright youthful voice, worried and confused\"" +
            "  \"genderGuess\": \"female\" | \"male\" | \"unknown\",  // from the visible character first (face/hair/beard/body), else name/context (Mr/sir/shopkeeper/father/he = male; Ms/Mrs/sister/she = female); avoid \"unknown\" unless there is truly no clue" +
            "  \"ageGuess\": \"young\" | \"adult\" | \"elderly\" | \"unknown\"  // young = child/teen/youthful young adult; elderly = old man/woman (white/grey hair, beard, wrinkles); adult = grown middle-aged; judge from the visible character first, else from context" +
            "}" +
            "Rules: narration lines (no character speaking) get speaker \"\" and a calm narration stylePrompt, with genderGuess/ageGuess \"unknown\"." +
            "Keep the Bengali translation natural and spoken-sounding, not word-for-word stiff. Preserve exclamation/question marks and hesitations (\"...\", dashes) because they carry the emotion." +
            "Only transcribe text that is fully visible; never invent or complete a cut-off line.";

    private static final String TEXT_EXTRACT_INSTRUCTION =
            "The following is raw screen text from a game (may include UI labels, buttons and the dialogue line, one per line)." +
            "Find the ONE spoken dialogue line a character says (and the speaker name if shown a line above it). Ignore choice menus (selectable options), keyboard/name-entry screens, buttons, HUD (money, counters) and any app/USB/system text. Never use floating subtitle/status text in Bengali as the dialogue." +
            "If there is no clear spoken dialogue line, return empty fields:" +
            "{\"speaker\":\"\",\"original\":\"\",\"translationBn\":\"\",\"emotion\":\"neutral\",\"stylePrompt\":\"\",\"genderGuess\":\"unknown\",\"ageGuess\":\"unknown\"}" +
            "Otherwise return ONLY a JSON object (no markdown fences, no commentary) with exactly these fields:" +
            "{" +
            "  \"speaker\": string,             // speaker name if shown, else \"\"" +
            "  \"original\": string,            // the complete dialogue line exactly as in the text, all sentences and punctuation" +
            "  \"translationBn\": string,       // natural COLLOQUIAL spoken Bengali (চলিত, everyday spoken words like কেন/কী/হচ্ছে/ঠিক আছে; NEVER stiff literary/bookish Bengali or word-for-word), preserving tone/emotion/punctuation; respectful আপনি register for elders/superiors)" +
            "  \"emotion\": string,             // short English label, e.g. \"confused\", \"excited\", \"angry\", \"shy\", \"happy\", \"sad\", \"urgent\", \"playful\"" +
            "  \"stylePrompt\": string,         // short English voice-direction naming WHO is speaking (age+gender+voice quality) and HOW" +
            "  \"genderGuess\": \"female\" | \"male\" | \"unknown\",  // from speaker name/context in the text (Mr/sir/shopkeeper/father/he = male; Ms/Mrs/sister/she = female)" +
            "  \"ageGuess\": \"young\" | \"adult\" | \"elderly\" | \"unknown\"  // young = child/teen/youthful; elderly = old person/grandfather/grandmother/elder; adult = grown middle-aged" +
            "}" +
            "Rules: narration lines (no character speaking) get speaker \"\" and a calm narration stylePrompt, genderGuess/ageGuess \"unknown\"." +
            "Keep the Bengali natural and spoken-sounding, preserving exclamation/question marks and hesitations (\"...\", dashes)." +
            "Only use text that is actually in the screen text above; never invent a line.";

    private static final String PROGRESSIVE_SUFFIX =
            "\nIMPORTANT (partial line): This dialogue line is STILL BEING TYPED on screen. In \"original\" return ONLY the complete sentences at the very start (each ending with . ? !), or \"\" if no sentence is complete yet. Translate ONLY those complete sentences in \"translationBn\". Ignore any trailing incomplete fragment completely. Still identify the speaker, gender and age from the name tag and visible character. ALSO return \"partialOriginal\" (ALL dialogue text visible so far, including any incomplete trailing fragment) and \"partialBn\" (a translation of that whole visible text so far).";

    private static final String TEXT_PROGR_SUFFIX =
            "\nIMPORTANT (partial line): This dialogue text is STILL BEING TYPED (it grows character by character). In \"original\" return ONLY the complete sentences at the very start (ending with . ? !), or \"\" if none is complete yet. Translate ONLY those in \"translationBn\". Also return \"partialOriginal\" (ALL the dialogue text visible so far including the incomplete fragment) and \"partialBn\" (its full translation so far). Still identify speaker, gender and age from the text.";

    private static final int POLL_MS = 200;
    private static final int A11Y_SETTLE_MS = 400; // accessibility: line considered finished typing after this quiet gap
    private static final int DEFAULT_STABLE_MS = 700;
    private static final int CHANGE_CELLS = 6;   // ignore tiny blinking indicators
    private static final int DEDUP_CELLS = 4;    // a new line changes many cells
    private static final int BAND_W = 64, BAND_H = 24;
    private static final int CROP_SEND_W = 900;

    private SharedPreferences prefs;
    private HandlerThread ht;
    private Handler ch;
    private final Handler mainHandler = new Handler(android.os.Looper.getMainLooper());
    private final ExecutorService net = Executors.newCachedThreadPool();

    private volatile boolean running = false;
    private volatile long activeTaskSeq = -1;
    public static volatile boolean alive = false;
    private volatile int lineSeq = 0;
    private volatile AudioTrack activeTrack = null;
    private final java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicReference<Socket>> activeSocks = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> streamDownUntilMap = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> ttsQuotaDownUntil = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> extractDownUntil = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, LiveSession> liveSessions = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile LiveSession activeLive = null;
    private volatile int retryStep = 0;
    private ConnectivityManager.NetworkCallback netCallback;
    private Network lastNet;
    private final Net.Store netStore = new Net.Store() {
        @Override public String get(String k, String d) { return prefs == null ? d : prefs.getString(k, d); }
        @Override public void put(String k, String v) { if (prefs != null) prefs.edit().putString(k, v).apply(); }
    };
    private final Runnable a11ySettleWake = new Runnable() {
        @Override public void run() { wakeTickSoon(); }
    };

    private java.util.concurrent.atomic.AtomicReference<Socket> sockTracker(long seq) {
        return activeSocks.computeIfAbsent(seq, k -> new java.util.concurrent.atomic.AtomicReference<>());
    }

    private void releaseSockTracker(long seq) {
        activeSocks.remove(seq);
    }

    private void wakeTickSoon() {
        try {
            if (!running || ch == null) return;
            ch.removeCallbacks(tickRunnable);
            ch.post(tickRunnable);
        } catch (Exception ignored) {}
    }

    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                @Override public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
                    if ("relay_base".equals(key) || "proxy_addr".equals(key) || "proxy_auth".equals(key)) {
                        onNetworkChanged();
                    } else if ("voice_speed".equals(key)) {
                        float spd = getVoiceSpeed();
                        applySpeedToTrack(activeTrack, spd);
                        mainHandler.post(() -> applySpeedToPlayer(player, spd));
                    } else if ("overlay_size".equals(key) || "overlay_opacity".equals(key)) {
                        mainHandler.post(CaptureService.this::applyOverlayStyle);
                    } else if ("a11y_text".equals(key)) {
                        // Accessibility saw new screen text: run a capture tick right now (not at next poll),
                        // and again after the settle gap so the final path fires promptly when typing stops.
                        wakeTickSoon();
                        try {
                            mainHandler.removeCallbacks(a11ySettleWake);
                            mainHandler.postDelayed(a11ySettleWake, A11Y_SETTLE_MS);
                        } catch (Exception ignored) {}
                    }
                }
            };

    private static class LiveSession {
        final String model, voice;
        final long createdAt = SystemClock.uptimeMillis();
        volatile long lastUsedAt = createdAt;
        volatile int turnsUsed = 0;
        volatile boolean closeAfterTurn = false;
        Socket socket;
        java.io.BufferedInputStream in;
        java.io.OutputStream out;
        volatile boolean setupDone = false;
        volatile boolean dead = false;
        LiveSession(String m, String v) { model = m; voice = v; }
        boolean isFresh() {
            if (dead || !setupDone || closeAfterTurn || socket == null || socket.isClosed()) return false;
            long now = SystemClock.uptimeMillis();
            if (now - createdAt > LIVE_MAX_AGE_MS) return false;
            if (now - lastUsedAt > LIVE_MAX_IDLE_MS) return false;
            return turnsUsed < LIVE_MAX_TURNS;
        }
        void closeQuiet() {
            dead = true;
            try { if (socket != null) socket.close(); } catch (Exception ignored) {}
        }
    }

    private MediaProjection projection;
    private VirtualDisplay vd;
    private ImageReader reader;
    private int rw = 0, rh = 0;

    private byte[] prevBand = null;
    private volatile byte[] lastProcessedBand = null;
    private volatile boolean hasProcessed = false;
    private volatile long retryAfterMs = 0;
    private volatile boolean typingNow = false; // dialogue band changed within the typewriter window
    private long lastChangeAt = 0;

    private String lastSpokenKey = "";
    private volatile String lastA11yText = "";
    private long firstChangeAt = 0;
    private volatile int emptyRetries = 0;
    private volatile int contaminatedCount = 0;
    private volatile boolean diaOnlyNext = false;
    private volatile boolean progressiveActive = false;
    private long lastProgressiveAt = 0;
    private volatile String progressiveSpokenOriginal = "";
    private volatile boolean progressiveSpokenOk = false;
    private long lastBoxSeenAt = 0;
    private volatile long finalDoneSeq = -1;
    private volatile long finalDoneAt = 0;
    private volatile MediaPlayer player;
    private AudioFocusRequest focusRequest;

    private WindowManager wm;
    private View overlay;
    private volatile int ovL = 0, ovT = 0, ovR = 0, ovB = 0; // overlay bounds on screen, blacked out of captures
    private volatile boolean overlayExpanded = false;
    private TextView tvText;
    private TextView tvStatus;
    private int overlayMaxWidth;

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        // v1 locked a voice even for unknown/wrong gender guesses (e.g. from mis-read overlay text).
        prefs.edit().remove("roster").remove("roster2").apply(); // roster3: locked only when gender+age are known
        if (prefs.getInt("history_ver", 1) < 2) {
            // v1 history could contain app-overlay/UI text mis-read as dialogue; clear it once.
            prefs.edit().putString("history", "[]").putInt("history_ver", 2).apply();
        }
        prefs.registerOnSharedPreferenceChangeListener(prefListener);
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) {
                netCallback = new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network network) {
                        if (lastNet == null || !lastNet.equals(network)) {
                            lastNet = network;
                            onNetworkChanged();
                        }
                    }
                };
                cm.registerDefaultNetworkCallback(netCallback);
            }
        } catch (Exception ignored) {}
    }

    // Network switched or network settings changed: forget stale caches/down-marks and retry immediately.
    private void onNetworkChanged() {
        try {
            Net.clearDnsCache();
            extractDownUntil.clear();
            ttsQuotaDownUntil.clear();
            streamDownUntilMap.clear();
            retryAfterMs = 0;
            retryStep = 0;
            closeAllLiveSessions();
        } catch (Exception ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            setStatus("বন্ধ করা হলো");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running) return START_NOT_STICKY;
        if (intent == null) { stopSelf(); return START_NOT_STICKY; }

        startForeground(NOTIF_ID, buildNotification());
        prefs.edit().putBoolean("running", true).apply();

        int resultCode = intent.getIntExtra("resultCode", Activity.RESULT_CANCELED);
        Intent data = intent.getParcelableExtra("resultData");
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        projection = mpm == null ? null : mpm.getMediaProjection(resultCode, data);
        if (projection == null) {
            setStatus("স্ক্রিন শেয়ার অনুমতি মেলেনি");
            stopSelf();
            return START_NOT_STICKY;
        }

        ht = new HandlerThread("vnbn-capture");
        ht.start();
        ch = new Handler(ht.getLooper());

        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                Log.i(TAG, "MediaProjection stopped by system/user");
                setStatus("স্ক্রিন শেয়ার বন্ধ হয়েছে — আবার শুরু করুন");
                prefs.edit().putString("status_keep", "1").apply();
                stopSelf();
            }
        }, ch);

        running = true;
        alive = true;
        showOverlay();
        ch.post(() -> {
            setupVirtualDisplay();
            ch.postDelayed(tickRunnable, POLL_MS);
        });
        setStatus("শুনছি… গেমে যান (ফোন ল্যান্ডস্কেপে)");
        return START_NOT_STICKY;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (!running || ch == null) return;
        ch.post(() -> {
            Log.i(TAG, "configuration changed -> recreating virtual display");
            lineSeq++;
            activeTaskSeq = -1;
            progressiveActive = false;
            prevBand = null;
            lastProcessedBand = null;
            hasProcessed = false;
            stopPlaybackAsync();
            abortActiveConn();
            setupVirtualDisplay();
            mainHandler.post(this::refreshOverlayBounds);
        });
    }

    @Override
    public void onDestroy() {
        running = false;
        alive = false;
        lineSeq++;
        activeTaskSeq = -1;
        try { prefs.unregisterOnSharedPreferenceChangeListener(prefListener); } catch (Exception ignored) {}
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null && netCallback != null) cm.unregisterNetworkCallback(netCallback);
        } catch (Exception ignored) {}
        abortActiveConn();
        closeAllLiveSessions();
        boolean keepStatus = "1".equals(prefs.getString("status_keep", ""));
        prefs.edit().putBoolean("running", false).putString("status_keep", "").apply();
        if (!keepStatus) {
            String st = prefs.getString("status", "");
            if ("বন্ধ হচ্ছে…".equals(st)) prefs.edit().putString("status", "বন্ধ করা হলো").apply();
        }
        try { if (ch != null) ch.removeCallbacksAndMessages(null); } catch (Exception ignored) {}
        AudioTrack at = activeTrack;
        activeTrack = null;
        if (at != null) { try { at.pause(); at.flush(); at.release(); } catch (Exception ignored) {} }
        mainHandler.post(() -> {
            try { if (player != null) { player.stop(); player.release(); } } catch (Exception ignored) {}
            player = null;
        });
        try { if (reader != null) { reader.setOnImageAvailableListener(null, null); reader.close(); } } catch (Exception ignored) {}
        try { if (vd != null) vd.release(); } catch (Exception ignored) {}
        try { if (projection != null) projection.stop(); } catch (Exception ignored) {}
        removeOverlay();
        try { if (ht != null) ht.quitSafely(); } catch (Exception ignored) {}
        net.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ---------------------------------------------------------------- capture

    private void setupVirtualDisplay() {
        if (projection == null) return;
        try { if (reader != null) { reader.setOnImageAvailableListener(null, null); reader.close(); } } catch (Exception ignored) {}
        try { if (vd != null) vd.release(); } catch (Exception ignored) {}
        int w, h;
        WindowManager wmgr = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (Build.VERSION.SDK_INT >= 30 && wmgr != null) {
            Rect r = wmgr.getMaximumWindowMetrics().getBounds();
            w = r.width(); h = r.height();
        } else {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            wmgr.getDefaultDisplay().getRealMetrics(dm);
            w = dm.widthPixels; h = dm.heightPixels;
        }
        rw = w; rh = h;
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
        int dpi = getResources().getDisplayMetrics().densityDpi;
        vd = projection.createVirtualDisplay("vnbn-capture", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.getSurface(), null, ch);
        Log.i(TAG, "virtual display " + w + "x" + h);
    }

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            try { if (ch != null) ch.removeCallbacks(this); } catch (Exception ignored) {} // keep a single tick chain
            if (!running) return;
            try { tick(); } catch (Throwable t) { Log.w(TAG, "tick error: " + t); }
            if (ch != null && running) ch.postDelayed(this, POLL_MS);
        }
    };

    private void tick() {
        if (reader == null || rw <= 0) return;
        Image img = null;
        try { img = reader.acquireLatestImage(); } catch (Exception e) { return; }
        if (img == null) return;
        Bitmap full = null, small = null, bandBmp = null;
        try {
            Image.Plane p = img.getPlanes()[0];
            ByteBuffer buf = p.getBuffer();
            buf.rewind();
            int rowStride = p.getRowStride();
            int pixStride = Math.max(1, p.getPixelStride());
            int strideW = rowStride / pixStride;
            Bitmap padded = Bitmap.createBitmap(strideW, rh, Bitmap.Config.ARGB_8888);
            padded.copyPixelsFromBuffer(buf);
            full = (strideW == rw) ? padded : Bitmap.createBitmap(padded, 0, 0, rw, rh);
            if (full != padded) padded.recycle();

            // Only landscape frames matter (the game runs in landscape).
            if (full.getWidth() <= full.getHeight()) {
                if (prevBand != null) lineSeq++;
                activeTaskSeq = -1;
                progressiveActive = false;
                typingNow = false;
                prevBand = null;
                lastProcessedBand = null;
                hasProcessed = false;
                stopPlaybackAsync();
                abortActiveConn();
                return;
            }

            int sendW = Math.min(1000, full.getWidth());
            int sendH = Math.max(1, Math.round(full.getHeight() * (sendW / (float) full.getWidth())));
            small = Bitmap.createScaledBitmap(full, sendW, sendH, true);

            // Stability band (fractions of the frame) from prefs; defaults cover the dialogue box text.
            float bx1 = getF("band_x1", 0.18f), bx2 = getF("band_x2", 0.97f);
            float by1 = getF("band_y1", 0.59f), by2 = getF("band_y2", 0.95f);
            int left = clampInt(Math.round(sendW * bx1), 0, sendW - 1);
            int top = clampInt(Math.round(sendH * by1), 0, sendH - 1);
            int bw = clampInt(Math.round(sendW * (bx2 - bx1)), 1, sendW - left);
            int bh = clampInt(Math.round(sendH * (by2 - by1)), 1, sendH - top);
            bandBmp = Bitmap.createBitmap(small, left, top, bw, bh);
            Bitmap tiny = Bitmap.createScaledBitmap(bandBmp, BAND_W, BAND_H, true);
            int[] px = new int[BAND_W * BAND_H];
            tiny.getPixels(px, 0, BAND_W, 0, 0, BAND_W, BAND_H);
            tiny.recycle();
            byte[] band = new byte[px.length];
            for (int i = 0; i < px.length; i++) {
                int c = px[i];
                int lum = (((c >> 16) & 0xff) * 77 + ((c >> 8) & 0xff) * 151 + (c & 0xff) * 28) >> 8;
                band[i] = (byte) lum;
            }

            long now = SystemClock.uptimeMillis();
            // Color-agnostic dialogue-box heuristic: works for dark, white, cream, pink, translucent, or blue boxes
            // by combining crisp horizontal text-edge transitions with a light-blue box bonus.
            boolean boxNow = false;
            try {
                int stepX = Math.max(1, bw / 28), stepY = Math.max(1, bh / 12);
                int blue = 0, edges = 0, total = 0;
                for (int yy = top; yy < top + bh; yy += stepY) {
                    int prevLum = -1;
                    for (int xx = left; xx < left + bw; xx += stepX) {
                        int c = small.getPixel(xx, yy);
                        int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff, b = c & 0xff;
                        int lum = (r * 77 + g * 151 + b * 28) >> 8;
                        total++;
                        if (b > r + 30 && b > g + 10 && b > 110) blue++;
                        if (prevLum >= 0 && Math.abs(lum - prevLum) >= 42) edges++;
                        prevLum = lum;
                    }
                }
                boolean blueBox = total > 0 && blue * 100 >= total * 22;
                boolean textContrast = total > 0 && edges * 100 >= total * 8 && edges * 100 <= total * 68;
                boxNow = blueBox || textContrast;
                if (boxNow) lastBoxSeenAt = now;
            } catch (Exception ignored) {}
            boolean changed;
            int changeDiff;
            if (prevBand == null) {
                prevBand = band;
                lastChangeAt = now;
                changed = true;
                changeDiff = Integer.MAX_VALUE;
            } else {
                changeDiff = diffCells(prevBand, band);
                changed = changeDiff >= CHANGE_CELLS;
                if (changed) {
                    prevBand = band;
                    lastChangeAt = now;
                }
            }
            // A MAJOR change (whole line replaced) means a new line: stale+barge-in. Minor changes are
            // typing or idle character animation and must not kill in-flight work for the same line.
            boolean majorChange = changeDiff >= 80;
            if (changed && firstChangeAt == 0) firstChangeAt = now;
            typingNow = changed || (now - lastChangeAt) < 700;
            if (majorChange && !progressiveActive) {
                lineSeq++;
                activeTaskSeq = -1;
                retryAfterMs = 0;
                if (contaminatedCount >= 4) { contaminatedCount = 0; diaOnlyNext = false; }
                if (emptyRetries >= 2) emptyRetries = 0;
                stopPlaybackAsync();
                abortActiveConn();
            }
            // Accessibility fast path: OS-exposed dialogue text needs no screenshot/vision call.
            // While text is still arriving (typing), use progressive text extracts; once settled, the final text path.
            try {
                String a11yText = prefs.getString("a11y_text", "");
                long a11yAt = prefs.getLong("a11y_at", 0L);
                if (a11yText != null && !a11yText.trim().isEmpty() && !a11yText.equals(lastA11yText)
                        && activeTaskSeq == -1 && a11yAt > 0 && (now - a11yAt) < 20000 && now >= retryAfterMs) {
                    boolean typingFast = (now - a11yAt) < A11Y_SETTLE_MS;
                    if (typingFast && !progressiveActive && lineSeq != finalDoneSeq && (now - lastProgressiveAt) >= 500) {
                        lastProgressiveAt = now;
                        lastA11yText = a11yText;
                        progressiveActive = true;
                        final long pSeq = lineSeq;
                        activeTaskSeq = pSeq;
                        final String rawP = a11yText;
                        net.execute(() -> {
                            try { processTextProgressiveFrame(rawP, pSeq); }
                            catch (Exception e) { Log.w(TAG, "text progressive error: " + e); }
                            finally {
                                progressiveActive = false;
                                if (activeTaskSeq == pSeq) activeTaskSeq = -1;
                            }
                        });
                    } else if (!typingFast) {
                        lastA11yText = a11yText;
                        lineSeq++;
                        stopPlaybackAsync();
                        abortActiveConn();
                        final long aSeq = lineSeq;
                        activeTaskSeq = aSeq;
                        progressiveActive = true; // freeze stale/barge-in while this task runs (same flag as progressive)
                        final String raw = a11yText;
                        net.execute(() -> {
                            try { processTextFrame(raw, aSeq); }
                            catch (Exception e) {
                                Log.w(TAG, "text process error: " + e);
                                if (aSeq == lineSeq) {
                                    diag("text err: " + shortMsg(e));
                                    setStatus(friendlyStatus(e));
                                    lastA11yText = "";
                                    retryAfterMs = SystemClock.uptimeMillis() + nextRetryDelay();
                                }
                            }
                            finally {
                                progressiveActive = false;
                                if (activeTaskSeq == aSeq) activeTaskSeq = -1;
                            }
                        });
                    }
                }
            } catch (Exception ignored) {}

            long stableMs = prefs.getInt("stable_ms", DEFAULT_STABLE_MS);
            boolean stableReady = !changed && (now - lastChangeAt) >= stableMs;
            boolean forceReady = firstChangeAt > 0 && (now - firstChangeAt) >= 4500
                    && (boxNow || (now - lastBoxSeenAt) < 3000);
            // If more text typed after this line already settled/spoke, the 20s done-cooldown must not stall the rest.
            boolean bandGrew = hasProcessed && diffCells(lastProcessedBand, band) >= DEDUP_CELLS;
            boolean sameLineDone = (lineSeq == finalDoneSeq && (now - finalDoneAt) < 20000);
            if ((stableReady || forceReady) && activeTaskSeq == -1 && now >= retryAfterMs
                    && (!sameLineDone || bandGrew)) {
                if (!hasProcessed || diffCells(lastProcessedBand, band) >= DEDUP_CELLS) {
                    final Bitmap toSend = makeDialogueCrop(full, !diaOnlyNext);
                    diaOnlyNext = false;
                    firstChangeAt = 0;
                    hasProcessed = true;
                    lastProcessedBand = band;
                    final long seq = lineSeq;
                    activeTaskSeq = seq;
                    progressiveActive = true; // freeze stale/barge-in while this task runs (same flag as progressive)
                    net.execute(() -> {
                        boolean settled = false;
                        try { settled = processFrame(toSend, seq); }
                        catch (Exception e) {
                            Log.w(TAG, "process error: " + e);
                            if (seq == lineSeq) {
                                diag("process err: " + shortMsg(e));
                                setStatus(friendlyStatus(e));
                                retryAfterMs = SystemClock.uptimeMillis() + nextRetryDelay();
                            }
                        }
                        finally {
                            progressiveActive = false;
                            if (settled) {
                                finalDoneSeq = seq;
                                finalDoneAt = SystemClock.uptimeMillis();
                            } else if (seq == lineSeq) {
                                // Not settled (failure/empty/contaminated): make sure the tick can retry this same line.
                                hasProcessed = false;
                                if (retryAfterMs <= SystemClock.uptimeMillis()) {
                                    retryAfterMs = SystemClock.uptimeMillis() + 1500;
                                }
                            }
                            try { toSend.recycle(); } catch (Exception ignored) {}
                            if (activeTaskSeq == seq) activeTaskSeq = -1;
                        }
                    });
                }
            }            // Progressive typing: while the line types, periodically extract+speak newly completed sentences.
            if (!progressiveActive && activeTaskSeq == -1 && now >= retryAfterMs && (now - lastChangeAt) < 700
                    && (!sameLineDone || bandGrew)
                    && (boxNow || (now - lastBoxSeenAt) < 3000)
                    && firstChangeAt > 0 && (now - firstChangeAt) >= 600
                    && (now - lastProgressiveAt) >= 1200
                    && (!hasProcessed || diffCells(lastProcessedBand, band) >= DEDUP_CELLS)) {
                lastProgressiveAt = now;
                progressiveActive = true;
                final long pSeq = lineSeq;
                activeTaskSeq = pSeq;
                final Bitmap pBmp = makeDialogueCrop(full, !diaOnlyNext);
                diaOnlyNext = false;
                net.execute(() -> {
                    try { processProgressiveFrame(pBmp, pSeq); }
                    catch (Exception e) { Log.w(TAG, "progressive error: " + e); }
                    finally {
                        try { pBmp.recycle(); } catch (Exception ignored) {}
                        progressiveActive = false;
                        if (activeTaskSeq == pSeq) activeTaskSeq = -1;
                    }
                });
            }


        } catch (Throwable t) {
            Log.w(TAG, "tick inner error: " + t);
        } finally {
            try { img.close(); } catch (Exception ignored) {}
            try { if (full != null) full.recycle(); } catch (Exception ignored) {}
            try { if (small != null) small.recycle(); } catch (Exception ignored) {}
            try { if (bandBmp != null) bandBmp.recycle(); } catch (Exception ignored) {}
        }
    }

    /** Crop the dialogue-box region only (excludes HUD, overlays, keyboard top area) and scale it for vision. */
    // Image sent to the model: TOP = scene strip with the character(s) (to identify the speaker),
    // BOTTOM = dialogue-box crop (to read the line). The dialogue text stays full-size below.
    private Bitmap makeDialogueCrop(Bitmap full, boolean includeScene) {
        float cx1 = getF("crop_x1", 0.12f), cx2 = getF("crop_x2", 0.985f);
        float cy1 = getF("crop_y1", 0.55f), cy2 = getF("crop_y2", 1.0f);
        int W = full.getWidth(), H = full.getHeight();
        // Black out our own floating overlay so the model can never read/transcribe it as game dialogue.
        Bitmap src = full;
        Bitmap ownedCopy = null;
        if (ovR > ovL && ovB > ovT) {
            try {
                ownedCopy = full.copy(Bitmap.Config.ARGB_8888, true);
                if (ownedCopy != null) {
                    android.graphics.Canvas bc = new android.graphics.Canvas(ownedCopy);
                    android.graphics.Paint bp = new android.graphics.Paint();
                    bp.setColor(0xFF000000);
                    bc.drawRect(Math.max(0, ovL - 4), Math.max(0, ovT - 4),
                            Math.min(W, ovR + 4), Math.min(H, ovB + 4), bp);
                    src = ownedCopy;
                }
            } catch (Exception ignored) { ownedCopy = null; src = full; }
        }
        int left = clampInt(Math.round(W * cx1), 0, W - 2);
        int top = clampInt(Math.round(H * cy1), 0, H - 2);
        int cw = clampInt(Math.round(W * (cx2 - cx1)), 1, W - left);
        int ch = clampInt(Math.round(H * (cy2 - cy1)), 1, H - top);
        Bitmap crop = Bitmap.createBitmap(src, left, top, cw, ch);
        int outW = Math.min(CROP_SEND_W, cw);
        int outH = Math.max(1, Math.round(ch * (outW / (float) cw)));
        Bitmap dia = crop;
        if (outW != cw || outH != ch) {
            dia = Bitmap.createScaledBitmap(crop, outW, outH, true);
            crop.recycle();
        }
        if (!includeScene) {
            // Dialogue-only fallback (used if the composite keeps getting contaminated by overlay-like text).
            Bitmap out = dia.copy(Bitmap.Config.ARGB_8888, true);
            dia.recycle();
            if (ownedCopy != null) ownedCopy.recycle();
            return out != null ? out : dia;
        }
        int sTop = clampInt(Math.round(H * 0.02f), 0, H - 2);
        int sH = clampInt(Math.round(H * 0.57f), 1, H - sTop);
        Bitmap scene = Bitmap.createBitmap(src, 0, sTop, W, sH);
        Bitmap sceneScaled = scene;
        if (scene.getWidth() != dia.getWidth()) {
            int sOutH = Math.max(1, Math.round(sH * (dia.getWidth() / (float) W)));
            sceneScaled = Bitmap.createScaledBitmap(scene, dia.getWidth(), sOutH, true);
            scene.recycle();
        }
        Bitmap canvasBmp = Bitmap.createBitmap(dia.getWidth(), sceneScaled.getHeight() + dia.getHeight(), Bitmap.Config.ARGB_8888);
        android.graphics.Canvas cv = new android.graphics.Canvas(canvasBmp);
        cv.drawBitmap(sceneScaled, 0, 0, null);
        cv.drawBitmap(dia, 0, sceneScaled.getHeight(), null);
        sceneScaled.recycle();
        dia.recycle();
        if (ownedCopy != null) ownedCopy.recycle();
        return canvasBmp;
    }
    private static int diffCells(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) return Integer.MAX_VALUE;
        int n = 0;
        for (int i = 0; i < a.length; i++) {
            if (Math.abs((a[i] & 0xff) - (b[i] & 0xff)) >= 12) n++;
        }
        return n;
    }

    private float getF(String k, float d) {
        try { return prefs.getFloat(k, d); } catch (Exception e) { return d; }
    }

    private static int clampInt(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    // ---------------------------------------------------------------- processing

    private boolean processFrame(Bitmap bmp, long seq) {
        String apiKey = prefs.getString("api_key", "");
        if (apiKey == null || apiKey.trim().isEmpty()) { setStatus("API key বসান"); return true; }
        apiKey = apiKey.trim();
        if (isStale(seq)) return false;

        long t0 = SystemClock.uptimeMillis();
        setStatus("লেখা পড়ছি…");
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 75, bos);
        String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);

        JSONObject res;
        try {
            res = extractWithFallback(apiKey, b64, seq, false);
        } catch (Exception e) {
            if (!isStale(seq)) {
                diag("extract err: " + shortMsg(e));
                setStatus(friendlyStatus(e));
                hasProcessed = false;
                retryAfterMs = SystemClock.uptimeMillis() + nextRetryDelay();
            }
            return false;
        }
        if (res == null || isStale(seq)) return false;
        long tExtract = SystemClock.uptimeMillis() - t0;
        retryStep = 0;
        setTiming("extract=" + tExtract + "ms [" + cleanTrace(prefs.getString("last_extract_trace", "")) + "]");

        return handleExtractResult(res, seq, t0, tExtract, apiKey, false);
    }

    private boolean handleExtractResult(JSONObject res, long seq, long t0, long tExtract, String apiKey, boolean fromText) {
        String speaker = res.optString("speaker", "");
        String original = res.optString("original", "");
        String bn = res.optString("translationBn", "");
        String style = res.optString("stylePrompt", "");
        if (original.isEmpty() || bn.isEmpty()) {
            if (emptyRetries < 2 && !isStale(seq)) {
                emptyRetries++;
                setStatus("লেখা পড়ছি…");
                hasProcessed = false;
                lastA11yText = "";
                retryAfterMs = SystemClock.uptimeMillis() + 2500;
            } else {
                setStatus("শুনছি… (গেমের ডায়ালগের অপেক্ষায়)");
                return true;
            }
            return false;
        }

        if (containsBengali(original) || original.contains("শুনছি") || bn.contains("শুনছি") || bn.contains("লেখা পড়ছি")) {
            // The model read our own overlay instead of the game dialogue: do not speak it, retry shortly.
            contaminatedCount++;
            setTiming("blocked contaminated extract (own overlay text) #" + contaminatedCount);
            if (!isStale(seq)) {
                if (contaminatedCount >= 4) {
                    setStatus("শুনছি… (গেমের ডায়ালগের অপেক্ষায়)");
                    return true;
                } else {
                    if (contaminatedCount >= 2) diaOnlyNext = true;
                    setStatus("লেখা পড়ছি…");
                    hasProcessed = false;
                    lastA11yText = "";
                    retryAfterMs = SystemClock.uptimeMillis() + 2500;
                }
            }
            return false;
        }

        // Forced extract while the typewriter is still running and the visible text is an unfinished
        // fragment: show the partial translation, speak only any complete-sentence prefix, and do NOT
        // settle the line. The tick re-runs the final extract shortly after typing ends (full line).
        if (typingNow && !endsWithTerminator(original)) {
            final String showSpeakerP = speaker.trim();
            mainHandler.post(() -> {
                if (!isStale(seq) && tvText != null) tvText.setText((showSpeakerP.isEmpty() ? "" : showSpeakerP + "\n") + bn);
            });
            java.util.List<String> os = splitSentences(original);
            java.util.List<String> bs = splitSentences(bn);
            if (os.size() > 1 && bs.size() == os.size()) {
                String prefixOrig = String.join(" ", os.subList(0, os.size() - 1));
                String prefixBn = String.join(" ", bs.subList(0, bs.size() - 1));
                String spokenP = progressiveSpokenOriginal == null ? "" : progressiveSpokenOriginal.trim();
                if (!prefixBn.trim().isEmpty() && !prefixOrig.equals(spokenP)) {
                    String genderP = res.optString("genderGuess", "unknown").trim().toLowerCase();
                    String ageP = res.optString("ageGuess", "unknown").trim().toLowerCase();
                    java.util.List<String> chainP = pickVoiceChain(speaker, genderP, ageP);
                    String descP = speakerDescriptor(genderP, ageP);
                    String styleP = descP.isEmpty() ? style : (style == null || style.trim().isEmpty() ? descP : descP + "; " + style.trim());
                    try {
                        if (speakWithFallback(apiKey, prefixBn, chainP, styleP, seq, t0, tExtract)) {
                            progressiveSpokenOriginal = prefixOrig;
                            progressiveSpokenOk = true;
                        }
                    } catch (Exception e) {
                        diag("provisional speak failed: " + shortMsg(e));
                    }
                }
            }
            if (!isStale(seq)) {
                hasProcessed = false;
                lastA11yText = "";
                retryAfterMs = SystemClock.uptimeMillis() + 600;
            }
            return false;
        }

        String keyLine = speaker.trim() + "|" + original.trim();
        if (keyLine.equals(lastSpokenKey)) {
            progressiveSpokenOriginal = "";
            progressiveSpokenOk = false;
            setStatus("শুনছি…");
            return true;
        }

        String spokenPrefix = progressiveSpokenOriginal == null ? "" : progressiveSpokenOriginal.trim();
        String speakTextBn = bn;
        if (!spokenPrefix.isEmpty() && progressiveSpokenOk && original.startsWith(spokenPrefix)) {
            java.util.List<String> bnParts = splitSentences(bn);
            int prevCount = splitSentences(spokenPrefix).size();
            if (bnParts.size() > prevCount) {
                speakTextBn = String.join(" ", bnParts.subList(prevCount, bnParts.size()));
            } else if (bnParts.size() == prevCount) {
                speakTextBn = ""; // already fully spoken while typing
            }
        }
        progressiveSpokenOriginal = "";
        progressiveSpokenOk = false;

        String gender = res.optString("genderGuess", "unknown").trim().toLowerCase();
        String age = res.optString("ageGuess", "unknown").trim().toLowerCase();
        java.util.List<String> voiceChain = pickVoiceChain(speaker, gender, age);
        String voice = voiceChain.get(0);
        String desc = speakerDescriptor(gender, age);
        String styleFull = desc.isEmpty() ? style
                : (style == null || style.trim().isEmpty() ? desc : desc + "; " + style.trim());
        lastSpokenKey = keyLine;
        emptyRetries = 0;
        contaminatedCount = 0;
        diaOnlyNext = false;
        saveHistory(speaker, original, bn, res.optString("emotion", ""), voice, styleFull, gender, age);
        final String showSpeaker = speaker.trim();
        mainHandler.post(() -> {
            if (isStale(seq)) return;
            if (tvText != null) tvText.setText((showSpeaker.isEmpty() ? "" : showSpeaker + "\n") + bn);
        });
        setStatus("🔊 ভয়েস আসছে…");
        Log.i(TAG, "extract " + tExtract + "ms -> " + original.replace('\n', ' '));
        setTiming(prefs.getString("last_timing", "") + " voice=" + voice + " gender=" + gender + " age=" + age);

        try {
            if (isStale(seq)) return false;
            boolean ok = (speakTextBn == null || speakTextBn.trim().isEmpty())
                    ? true
                    : speakWithFallback(apiKey, speakTextBn, voiceChain, styleFull, seq, t0, tExtract);
            if (isStale(seq)) return false;
            if (ok) {
                setStatus("শুনছি…");
                retryStep = 0;
                return true;
            }
            // Nothing was spoken (e.g. stale cut-off): retry calmly, never silently give up the line.
            lastSpokenKey = "";
            hasProcessed = false;
            retryAfterMs = SystemClock.uptimeMillis() + nextRetryDelay();
            return false;
        } catch (Exception e) {
            if (!isStale(seq)) {
                diag("tts err: " + shortMsg(e));
                setStatus(friendlyStatus(e));
                lastSpokenKey = "";
                hasProcessed = false;
                lastA11yText = "";
                retryAfterMs = SystemClock.uptimeMillis() + nextRetryDelay();
            }
            return false;
        }
    }

    // Accessibility fast path: OCR/vision-free translation of dialogue text exposed by the OS.
    private void processTextFrame(String rawText, long seq) {
        String apiKey = prefs.getString("api_key", "");
        if (apiKey == null || apiKey.trim().isEmpty()) { setStatus("API key বসান"); return; }
        apiKey = apiKey.trim();
        if (isStale(seq)) return;
        long t0 = SystemClock.uptimeMillis();
        setStatus("লেখা পড়ছি…");
        JSONObject res;
        try {
            res = extractTextWithFallback(apiKey, rawText, seq, false);
        } catch (Exception e) {
            if (!isStale(seq)) {
                diag("text extract err: " + shortMsg(e));
                setStatus(friendlyStatus(e));
                lastA11yText = "";
                retryAfterMs = SystemClock.uptimeMillis() + nextRetryDelay();
            }
            return;
        }
        if (res == null || isStale(seq)) return;
        long tExtract = SystemClock.uptimeMillis() - t0;
        retryStep = 0;
        setTiming("textExtract=" + tExtract + "ms [" + cleanTrace(prefs.getString("last_extract_trace", "")) + "]");
        handleExtractResult(res, seq, t0, tExtract, apiKey, true);
    }

    // Typing in progress: translate+speak only newly COMPLETED sentences, so voice starts while the rest still types.
    private void processProgressiveFrame(Bitmap bmp, long seq) {
        String apiKey = prefs.getString("api_key", "");
        if (apiKey == null || apiKey.trim().isEmpty()) return;
        apiKey = apiKey.trim();
        if (isStale(seq)) return;
        long t0 = SystemClock.uptimeMillis();
        JSONObject res;
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 75, bos);
            String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
            res = extractWithFallback(apiKey, b64, seq, true);
        } catch (Exception e) {
            diag("progressive extract failed: " + shortMsg(e));
            return;
        }
        if (res == null || isStale(seq)) return;
        handleProgressiveResult(res, apiKey, seq, t0);
    }

    private void processTextProgressiveFrame(String rawText, long seq) {
        String apiKey = prefs.getString("api_key", "");
        if (apiKey == null || apiKey.trim().isEmpty()) return;
        apiKey = apiKey.trim();
        if (isStale(seq)) return;
        long t0 = SystemClock.uptimeMillis();
        JSONObject res;
        try {
            res = extractTextWithFallback(apiKey, rawText, seq, true);
        } catch (Exception e) {
            diag("progressive text extract failed: " + shortMsg(e));
            if (!isStale(seq)) {
                lastA11yText = "";
                retryAfterMs = SystemClock.uptimeMillis() + 1500;
            }
            return;
        }
        if (res == null || isStale(seq)) return;
        handleProgressiveResult(res, apiKey, seq, t0);
    }

    // Shared progressive handling: speak only newly completed sentences; overlay shows the partial translation live.
    private void handleProgressiveResult(JSONObject res, String apiKey, long seq, long t0) {
        String speaker = res.optString("speaker", "");
        String original = res.optString("original", "").trim();
        String bn = res.optString("translationBn", "").trim();
        String style = res.optString("stylePrompt", "");
        String partialOriginal = res.optString("partialOriginal", "").trim();
        String partialBn = res.optString("partialBn", "").trim();
        if (containsBengali(original) || containsBengali(partialOriginal) || original.contains("শুনছি") || bn.contains("শুনছি")) { diaOnlyNext = true; return; }
        if (!partialBn.isEmpty()) {
            // Show the translation of everything typed so far, even before the first sentence completes.
            final String pSpeaker = speaker.trim();
            mainHandler.post(() -> {
                if (!isStale(seq) && tvText != null) tvText.setText((pSpeaker.isEmpty() ? "" : pSpeaker + "\n") + partialBn);
            });
        }
        if (original.isEmpty() || bn.isEmpty()) return;
        // Drop a trailing incomplete sentence if the model included one anyway.
        if (!endsWithTerminator(original)) {
            java.util.List<String> os = splitSentences(original);
            java.util.List<String> bs = splitSentences(bn);
            if (os.size() > 1 && bs.size() == os.size()) {
                original = String.join(" ", os.subList(0, os.size() - 1));
                bn = String.join(" ", bs.subList(0, bs.size() - 1));
            } else {
                return; // only an incomplete fragment so far
            }
        }
        String spoken = progressiveSpokenOriginal == null ? "" : progressiveSpokenOriginal.trim();
        String newBn;
        if (spoken.isEmpty()) {
            newBn = bn;
        } else if (original.startsWith(spoken)) {
            if (original.equals(spoken)) return; // nothing new completed
            java.util.List<String> bs = splitSentences(bn);
            int prevCount = splitSentences(spoken).size();
            if (bs.size() <= prevCount) return; // alignment failed; final path will handle the full line
            newBn = String.join(" ", bs.subList(prevCount, bs.size()));
        } else {
            // Complete-sentence prefix changed (new line): treat as fresh.
            progressiveSpokenOriginal = "";
            progressiveSpokenOk = false;
            newBn = bn;
        }
        if (newBn == null || newBn.trim().isEmpty()) return;
        String gender = res.optString("genderGuess", "unknown").trim().toLowerCase();
        String age = res.optString("ageGuess", "unknown").trim().toLowerCase();
        java.util.List<String> voiceChain = pickVoiceChain(speaker, gender, age);
        String desc = speakerDescriptor(gender, age);
        String styleFull = desc.isEmpty() ? style : (style == null || style.trim().isEmpty() ? desc : desc + "; " + style.trim());
        final String showSpeaker = speaker.trim();
        final String showBn = bn;
        mainHandler.post(() -> {
            if (!isStale(seq) && tvText != null) tvText.setText((showSpeaker.isEmpty() ? "" : showSpeaker + "\n") + showBn);
        });
        setStatus("🔊 ভয়েস আসছে…");
        long tExtract = SystemClock.uptimeMillis() - t0;
        try {
            boolean ok = speakWithFallback(apiKey, newBn, voiceChain, styleFull, seq, t0, tExtract);
            if (ok && !isStale(seq)) {
                progressiveSpokenOriginal = original;
                progressiveSpokenOk = true;
                setStatus("শুনছি…");
            }
        } catch (Exception e) {
            diag("progressive speak failed: " + shortMsg(e));
        }
    }

    private JSONObject extractTextWithFallback(String apiKey, String rawText, long seq, boolean progressive) throws Exception {
        java.util.List<String> models = new java.util.ArrayList<>();
        String goodModel = prefs.getString("extract_good_model", "");
        if (!goodModel.isEmpty() && (SystemClock.uptimeMillis() - prefs.getLong("extract_good_at", 0L)) < 300000) addUniq(models, goodModel);
        addUniq(models, prefs.getString("extract_model", DEFAULT_EXTRACT_MODEL));
        for (String m : EXTRACT_FALLBACKS) addUniq(models, m);
        Exception last = null;
        StringBuilder trace = new StringBuilder();
        for (int pass = 0; pass < 2; pass++) {
            long deadline = SystemClock.uptimeMillis() + EXTRACT_BUDGET_MS;
            boolean skippedAny = false;
            for (String model : models) {
                if (isStale(seq)) return null;
                if (isExtractSkipped(model)) { skippedAny = true; continue; }
                long remaining = deadline - SystemClock.uptimeMillis();
                if (remaining < 2500) break;
                int timeoutMs = (int) Math.min(EXTRACT_ATTEMPT_TIMEOUT_MS, remaining);
                long t = SystemClock.uptimeMillis();
                try {
                    JSONObject r = extractText(apiKey, model, rawText, seq, timeoutMs, progressive);
                    trace.append(model).append('=').append(SystemClock.uptimeMillis() - t).append("ms ");
                    prefs.edit().putString("last_extract_trace", trace.toString().trim()).putString("extract_good_model", model).putLong("extract_good_at", SystemClock.uptimeMillis()).apply();
                    extractDownUntil.remove(model);
                    retryStep = 0;
                    return r;
                } catch (Exception e) {
                    trace.append(model).append('=').append(SystemClock.uptimeMillis() - t).append("ms!").append(shortMsg(e)).append("; ");
                    prefs.edit().putString("last_extract_trace", trace.toString().trim()).apply();
                    if (isStale(seq)) return null;
                    last = e;
                    markExtractDown(model, e);
                    diag("text extract " + model + " failed: " + shortMsg(e));
                    if (Net.isAuthError(String.valueOf(e.getMessage())) || hardNetFail(e)) throw e;
                }
            }
            if (pass == 0 && last == null && skippedAny) {
                extractDownUntil.clear(); // every model was cooling down: really try again now
                continue;
            }
            break;
        }
        throw last == null ? new IOException("text extract failed") : last;
    }

    private JSONObject extractText(String apiKey, String model, String rawText, long seq, int timeoutMs, boolean progressive) throws Exception {
        JSONObject part = new JSONObject().put("text", TEXT_EXTRACT_INSTRUCTION + (progressive ? TEXT_PROGR_SUFFIX : "") + "\n\nScreen text:\n" + rawText);
        JSONArray contents = new JSONArray().put(new JSONObject().put("parts", new JSONArray().put(part)));
        JSONObject gen = new JSONObject().put("responseMimeType", "application/json");
        if (allowsMinimalThinking(model)) gen.put("thinkingConfig", new JSONObject().put("thinkingLevel", "minimal"));
        JSONObject body = new JSONObject()
                .put("contents", contents)
                .put("generationConfig", gen);
        String resp = postModel(apiKey, model, body, timeoutMs, seq, 1);
        JSONObject root = new JSONObject(resp);
        String text = "";
        JSONArray cands = root.optJSONArray("candidates");
        if (cands != null && cands.length() > 0) {
            JSONObject content = cands.getJSONObject(0).optJSONObject("content");
            JSONArray ps = content == null ? null : content.optJSONArray("parts");
            if (ps != null) for (int i = 0; i < ps.length(); i++) {
                JSONObject p = ps.getJSONObject(i);
                if (p.has("text")) text += p.optString("text", "");
            }
        }
        String cleaned = text.replaceAll("```(?:json)?", "").trim();
        int sIdx = cleaned.indexOf('{'), eIdx = cleaned.lastIndexOf('}');
        if (sIdx < 0 || eIdx <= sIdx) throw new IOException("উত্তর বুঝিনি: " + (text.length() > 120 ? text.substring(0, 120) : text));
        return new JSONObject(cleaned.substring(sIdx, eIdx + 1));
    }

    private boolean isStale(long seq) { return seq != lineSeq; }

    private static boolean endsWithTerminator(String t) {
        if (t == null) return false;
        String x = t.trim();
        if (x.isEmpty()) return false;
        char c = x.charAt(x.length() - 1);
        return c == '.' || c == '!' || c == '?' || c == '\u0964' || c == '\u2026';
    }

    private static java.util.List<String> splitSentences(String t) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (t == null) return out;
        String[] parts = t.trim().split("(?<=[.!?\u0964\u2026])\\s+");
        for (String p : parts) {
            String x = p.trim();
            if (!x.isEmpty()) out.add(x);
        }
        return out;
    }

    private static boolean containsBengali(String t) {
        if (t == null) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c >= '\u0980' && c <= '\u09FF') return true;
        }
        return false;
    }

    private void abortActiveConn() {
        for (java.util.Map.Entry<Long, java.util.concurrent.atomic.AtomicReference<Socket>> e : activeSocks.entrySet()) {
            Net.abort(e.getValue());
        }
        activeSocks.clear();
        LiveSession s = activeLive;
        if (s != null) s.closeQuiet();
    }

    // ---- calm UX + diagnostics ----
    /** Strips raw error text from an extract trace before it is shown in the UI timing line (raw stays in last_extract_trace). */
    private static String cleanTrace(String trace) {
        if (trace == null) return "";
        return trace.replaceAll("!([^;]*)", "!").trim();
    }

    private void diag(String s) {
        try {
            Log.w(TAG, s == null ? "" : s);
            prefs.edit().putString("last_error_trace", (s == null ? "" : s)).apply();
        } catch (Exception ignored) {}
    }

    /** Friendly classification for the retry delay; never shows raw network text to the user. */
    private long nextRetryDelay() {
        long[] steps = {2500L, 5000L, 8000L, 12000L, 15000L};
        int i = Math.max(0, Math.min(steps.length - 1, retryStep));
        retryStep++;
        return steps[i];
    }

    private String friendlyStatus(Throwable e) {
        String msg = e == null ? "" : String.valueOf(e.getMessage() == null ? e : e.getMessage());
        String low = msg.toLowerCase();
        if (low.contains("api key") || low.contains("api_key") || low.contains("401") || low.contains("permission")) {
            return "API key ঠিক নেই — উপরের ঘরে সঠিক key বসান";
        }
        if (Net.isLocationBlocked(msg)) {
            return "এই নেটওয়ার্কে বাধা — অন্য নেট/হটস্পট চেষ্টা করুন";
        }
        if (Net.isQuotaOrBusy(msg) || low.contains("429") || low.contains("quota") || low.contains("503") || low.contains("high demand")) {
            return "সার্ভার একটু ব্যস্ত — আবার চেষ্টা করছি…";
        }
        if (e != null && Net.isNetworkError(e)) {
            return "নেট দুর্বল — আবার চেষ্টা করছি…";
        }
        if (low.contains("location")) {
            return "এই নেটওয়ার্কে বাধা — অন্য নেট/হটস্পট চেষ্টা করুন";
        }
        return "একটু অপেক্ষা — আবার চেষ্টা করছি…";
    }

    /** Minimal thinking is rejected by newer model families; omit it there. */
    private static boolean allowsMinimalThinking(String model) {
        if (model == null) return false;
        return !(model.startsWith("gemini-3.7") || model.startsWith("gemini-3.8") || model.startsWith("gemini-4") || model.startsWith("gemini-2.5"));
    }

    private static boolean hardNetFail(Throwable e) {
        if (e == null) return false;
        if (e instanceof java.net.UnknownHostException || e instanceof java.net.ConnectException
                || e instanceof java.net.NoRouteToHostException || e instanceof javax.net.ssl.SSLException) return true;
        String m = String.valueOf(e.getMessage()).toLowerCase();
        return m.contains("সংযোগ হয়নি") || m.contains("dns") || m.contains("failed to connect")
                || m.contains("network is unreachable") || m.contains("connection refused");
    }

    private void markExtractDown(String model, Exception e) {
        String msg = e == null ? "" : String.valueOf(e.getMessage());
        String low = msg.toLowerCase();
        long now = SystemClock.uptimeMillis();
        long down = 0;
        if (Net.isQuotaOrBusy(msg)) down = low.contains("429") ? 45000L : 20000L;
        else if (Net.isLocationBlocked(msg)) down = 120000L;
        else if (low.contains("404") || low.contains("not found") || low.contains("is not supported") || low.contains("not supported for")) down = 600000L;
        else if (low.startsWith("http 400")) down = 30000L;
        else if (e instanceof java.net.SocketTimeoutException || low.contains("timed out") || low.contains("timeout")) down = 15000L;
        if (down > 0) extractDownUntil.put(model, now + down);
    }

    private boolean isExtractSkipped(String model) {
        Long u = extractDownUntil.get(model);
        return u != null && SystemClock.uptimeMillis() < u;
    }

    private void closeAllLiveSessions() {
        for (LiveSession s : liveSessions.values()) s.closeQuiet();
        liveSessions.clear();
    }

    private static void addUniq(List<String> list, String m) {
        if (m == null) return;
        m = m.trim();
        if (!m.isEmpty() && !list.contains(m)) list.add(m);
    }

    private JSONObject extractWithFallback(String apiKey, String b64, long seq, boolean progressive) throws Exception {
        List<String> models = new ArrayList<>();
        String goodModel = prefs.getString("extract_good_model", "");
        if (!goodModel.isEmpty() && (SystemClock.uptimeMillis() - prefs.getLong("extract_good_at", 0L)) < 300000) addUniq(models, goodModel);
        addUniq(models, prefs.getString("extract_model", DEFAULT_EXTRACT_MODEL));
        for (String m : EXTRACT_FALLBACKS) addUniq(models, m);
        Exception last = null;
        StringBuilder trace = new StringBuilder();
        long budget = progressive ? EXTRACT_PROGRESSIVE_BUDGET_MS : EXTRACT_BUDGET_MS;
        for (int pass = 0; pass < 2; pass++) {
            long deadline = SystemClock.uptimeMillis() + budget;
            boolean skippedAny = false;
            for (String model : models) {
                if (isStale(seq)) return null;
                if (isExtractSkipped(model)) { skippedAny = true; continue; }
                long remaining = deadline - SystemClock.uptimeMillis();
                if (remaining < 2500) break;
                int timeoutMs = (int) Math.min(EXTRACT_ATTEMPT_TIMEOUT_MS, remaining);
                long t = SystemClock.uptimeMillis();
                try {
                    JSONObject r = extract(apiKey, model, b64, seq, timeoutMs, progressive);
                    trace.append(model).append('=').append(SystemClock.uptimeMillis() - t).append("ms ");
                    prefs.edit().putString("last_extract_trace", trace.toString().trim()).putString("extract_good_model", model).putLong("extract_good_at", SystemClock.uptimeMillis()).apply();
                    extractDownUntil.remove(model);
                    if (!progressive) retryStep = 0;
                    Log.i(TAG, "extract model " + model + " " + (SystemClock.uptimeMillis() - t) + "ms");
                    return r;
                } catch (Exception e) {
                    trace.append(model).append('=').append(SystemClock.uptimeMillis() - t).append("ms!").append(shortMsg(e)).append("; ");
                    prefs.edit().putString("last_extract_trace", trace.toString().trim()).apply();
                    if (isStale(seq)) return null;
                    last = e;
                    markExtractDown(model, e);
                    if (!progressive) diag("extract " + model + " failed: " + shortMsg(e));
                    if (Net.isAuthError(String.valueOf(e.getMessage())) || hardNetFail(e)) throw e;
                }
            }
            if (pass == 0 && last == null && skippedAny) {
                extractDownUntil.clear(); // all cooling down: retry now
                continue;
            }
            break;
        }
        throw last == null ? new IOException("extract failed") : last;
    }

    private JSONObject extract(String apiKey, String model, String imageB64, long seq, int timeoutMs, boolean progressive) throws Exception {
        JSONObject inline = new JSONObject().put("mime_type", "image/jpeg").put("data", imageB64);
        JSONObject part1 = new JSONObject().put("inline_data", inline);
        JSONObject part2 = new JSONObject().put("text", EXTRACT_INSTRUCTION + (progressive ? PROGRESSIVE_SUFFIX : ""));
        JSONArray parts = new JSONArray().put(part1).put(part2);
        JSONArray contents = new JSONArray().put(new JSONObject().put("parts", parts));
        JSONObject gen = new JSONObject().put("responseMimeType", "application/json");
        if (allowsMinimalThinking(model)) gen.put("thinkingConfig", new JSONObject().put("thinkingLevel", "minimal"));
        JSONObject body = new JSONObject()
                .put("contents", contents)
                .put("generationConfig", gen);

        String resp = postModel(apiKey, model, body, timeoutMs, seq, 1);
        JSONObject root = new JSONObject(resp);
        String text = "";
        JSONArray cands = root.optJSONArray("candidates");
        if (cands != null && cands.length() > 0) {
            JSONObject content = cands.getJSONObject(0).optJSONObject("content");
            JSONArray ps = content == null ? null : content.optJSONArray("parts");
            if (ps != null) for (int i = 0; i < ps.length(); i++) {
                JSONObject p = ps.getJSONObject(i);
                if (p.has("text")) text += p.optString("text", "");
            }
        }
        String cleaned = text.replaceAll("```(?:json)?", "").trim();
        int s = cleaned.indexOf('{'), e = cleaned.lastIndexOf('}');
        if (s < 0 || e <= s) throw new IOException("উত্তর বুঝিনি: " + (text.length() > 120 ? text.substring(0, 120) : text));
        return new JSONObject(cleaned.substring(s, e + 1));
    }

    private static boolean isGemini38Tts(String model) {
        return model != null && model.contains("3.8") && model.contains("tts");
    }

    /** Build TTS request body. Gemini 3.8 TTS treats text strictly as a verbatim transcript and reads style from speech_metadata. */
    private JSONObject ttsBody(String model, String textBn, String voice, String style) throws Exception {
        JSONObject part = new JSONObject();
        if (isGemini38Tts(model)) {
            part.put("text", textBn);
            if (style != null && !style.trim().isEmpty()) {
                part.put("speech_metadata", new JSONObject().put("style", style.trim()));
            }
        } else {
            String prompt;
            if (style != null && !style.trim().isEmpty()) {
                prompt = "Speak ONLY the following Bengali line aloud, nothing else. Delivery style: " + style.trim()
                        + ". Keep the emotion natural and expressive, matching the punctuation.\nLine: \"" + textBn + "\"";
            } else {
                prompt = "Speak ONLY the following Bengali line aloud, nothing else, naturally and expressively.\nLine: \"" + textBn + "\"";
            }
            part.put("text", prompt);
        }
        JSONObject speech = new JSONObject().put("voiceConfig",
                new JSONObject().put("prebuiltVoiceConfig", new JSONObject().put("voiceName", voice)));
        JSONObject gen = new JSONObject()
                .put("responseModalities", new JSONArray().put("AUDIO"))
                .put("speechConfig", speech);
        JSONObject content = new JSONObject()
                .put("role", "user")
                .put("parts", new JSONArray().put(part));
        return new JSONObject()
                .put("contents", new JSONArray().put(content))
                .put("generationConfig", gen);
    }

    /** Stream PCM from Gemini TTS and play it through AudioTrack as chunks arrive (low first-audio latency). */
    private boolean streamTts(String model, String apiKey, String textBn, String voice, String style, long seq, long t0, long tExtract) throws Exception {
        Net.HttpStream hs = null;
        BufferedReader br = null;
        AudioTrack track = null;
        int rate = 24000, channels = 1;
        long framesWritten = 0;
        long firstChunkAt = 0;
        try {
            byte[] out = ttsBody(model, textBn, voice, style).toString().getBytes(StandardCharsets.UTF_8);
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            headers.put("Content-Type", "application/json; charset=utf-8");
            headers.put("x-goog-api-key", apiKey);
            headers.put("Accept", "text/event-stream");
            hs = Net.open(netStore, "POST", Net.apiUrl(netStore, model, "streamGenerateContent", "alt=sse"),
                    headers, out, 6000, 10000, sockTracker(seq), () -> isStale(seq));
            if (isStale(seq)) throw new IOException("stale");
            if (hs.code != 200) {
                String err = hs.readErrorBody();
                throw new IOException(httpError(hs.code, err));
            }
            br = new BufferedReader(new InputStreamReader(hs.in, StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) {
                if (isStale(seq)) return false;
                if (!line.startsWith("data:")) continue;
                String payload = line.substring(5).trim();
                if (payload.isEmpty() || "[DONE]".equals(payload)) continue;
                JSONObject ev = new JSONObject(payload);
                if (ev.has("error")) {
                    JSONObject er = ev.optJSONObject("error");
                    throw new IOException("HTTP " + er.optInt("code", 0) + ": " + (er == null ? "?" : er.optString("message", "?")));
                }
                JSONArray cands = ev.optJSONArray("candidates");
                if (cands == null) continue;
                for (int i = 0; i < cands.length(); i++) {
                    JSONObject content = cands.getJSONObject(i).optJSONObject("content");
                    JSONArray ps = content == null ? null : content.optJSONArray("parts");
                    if (ps == null) continue;
                    for (int j = 0; j < ps.length(); j++) {
                        JSONObject p = ps.getJSONObject(j);
                        JSONObject il = p.optJSONObject("inlineData");
                        if (il == null) il = p.optJSONObject("inline_data");
                        if (il == null) continue;
                        String data = il.optString("data", "");
                        if (data.isEmpty()) continue;
                        String mime = il.optString("mimeType", il.optString("mime_type", ""));
                        byte[] pcm = Base64.decode(data, Base64.DEFAULT);
                        if (pcm.length >= 44 && pcm[0] == 'R' && pcm[1] == 'I' && pcm[2] == 'F' && pcm[3] == 'F') {
                            pcm = stripWavHeader(pcm);
                        }
                        if (pcm.length < 2) continue;
                        if (track == null) {
                            rate = parseIntParam(mime, "rate", 24000);
                            channels = parseIntParam(mime, "channels", 1);
                            track = createAudioTrack(rate, channels);
                            if (track == null) throw new IOException("AudioTrack তৈরি হয়নি");
                            activeTrack = track;
                            requestDuckFocus();
                            track.play();
                            firstChunkAt = SystemClock.uptimeMillis();
                            Log.i(TAG, "stream tts first chunk " + (firstChunkAt - t0) + "ms (extract " + tExtract + "ms) model=" + model + " rate=" + rate + " ch=" + channels);
                            setTiming(prefs.getString("last_timing", "") + " firstChunk=" + (firstChunkAt - t0) + "ms model=" + model);
                        }
                        int frameBytes = 2 * channels;
                        int off = 0;
                        while (off + frameBytes <= pcm.length) {
                            if (isStale(seq)) return false;
                            int n = Math.min(pcm.length - off, 8192);
                            n -= n % frameBytes;
                            if (n <= 0) break;
                            int wr = track.write(pcm, off, n, AudioTrack.WRITE_BLOCKING);
                            if (wr < 0) {
                                if (isStale(seq)) return false;
                                throw new IOException("AudioTrack write " + wr);
                            }
                            if (wr == 0) { Thread.sleep(5); continue; }
                            off += wr;
                            framesWritten += wr / frameBytes;
                        }
                    }
                }
            }
            if (track == null) throw new IOException("TTS অডিও দেয়নি");
            if (firstChunkAt == 0) firstChunkAt = SystemClock.uptimeMillis();
            float speed = getVoiceSpeed();
            long deadline = SystemClock.uptimeMillis() + 120000;
            while (!isStale(seq) && SystemClock.uptimeMillis() < deadline) {
                long head = track.getPlaybackHeadPosition() & 0xffffffffL;
                long remainFrames = framesWritten - head;
                if (remainFrames <= 0) break;
                long remainMs = (long) (remainFrames * 1000L / Math.max(1f, rate * speed));
                if (remainMs <= 20) break;
                Thread.sleep(Math.min(60, remainMs));
            }
            long total = SystemClock.uptimeMillis() - t0;
            Log.i(TAG, "stream tts done model=" + model + " audio=" + (framesWritten / (float) Math.max(1, rate)) + "s total=" + total + "ms first=" + (firstChunkAt - t0) + "ms (extract " + tExtract + "ms)");
            setTiming(prefs.getString("last_timing", "") + " total=" + total + "ms audio=" + Math.round(framesWritten * 10f / Math.max(1, rate)) / 10f + "s");
            return !isStale(seq);
        } finally {
            if (track != null) {
                try { track.pause(); track.flush(); } catch (Exception ignored) {}
                try { track.stop(); } catch (Exception ignored) {}
                try { track.release(); } catch (Exception ignored) {}
                if (activeTrack == track) activeTrack = null;
            }
            if (br != null) try { br.close(); } catch (Exception ignored) {}
            if (hs != null) hs.close();
            releaseSockTracker(seq);
        }
    }

    // ---------------------------------------------------------------- Live API (WebSocket) TTS

    private void discardLive(LiveSession s) {
        if (s == null) return;
        liveSessions.remove(s.model + "|" + s.voice, s);
        s.closeQuiet();
    }

    private static String liveErrorMsg(JSONObject o) {
        JSONObject er = o == null ? null : o.optJSONObject("error");
        if (er == null) return "live error";
        String m = er.optInt("code", 0) + ": " + er.optString("message", er.optString("status", "?"));
        return m.length() > 140 ? m.substring(0, 140) : m;
    }

    private static byte[] wsReadFully(java.io.InputStream in, int len) throws Exception {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n == -1) throw new IOException("live ws eof");
            off += n;
        }
        return buf;
    }

    private static void wsSendFrame(LiveSession s, int opcode, byte[] payload) throws Exception {
        byte[] mask = new byte[4];
        WS_RNG.nextBytes(mask);
        java.io.ByteArrayOutputStream h = new java.io.ByteArrayOutputStream();
        h.write(0x80 | opcode);
        int len = payload.length;
        if (len < 126) {
            h.write(0x80 | len);
        } else if (len <= 0xFFFF) {
            h.write(0x80 | 126);
            h.write((len >> 8) & 0xff);
            h.write(len & 0xff);
        } else {
            h.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) h.write((int) (((long) len >> (8 * i)) & 0xff));
        }
        h.write(mask);
        byte[] masked = new byte[len];
        for (int i = 0; i < len; i++) masked[i] = (byte) (payload[i] ^ mask[i % 4]);
        synchronized (s.out) {
            s.out.write(h.toByteArray());
            s.out.write(masked);
            s.out.flush();
        }
    }

    private static void wsSendText(LiveSession s, String text) throws Exception {
        wsSendFrame(s, 0x1, text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    // Reads one complete WS message (handles text/binary, fragmentation, ping/pong, close code logging).
    // Returns null on clean close/EOF; throws IOException containing close code if server closed abnormally.
    private static String wsReadMessage(LiveSession s) throws Exception {
        java.io.ByteArrayOutputStream msg = new java.io.ByteArrayOutputStream();
        int msgOp = -1;
        while (true) {
            int b1 = s.in.read();
            if (b1 == -1) return null;
            int b2 = s.in.read();
            if (b2 == -1) return null;
            boolean fin = (b1 & 0x80) != 0;
            int op = b1 & 0x0f;
            boolean masked = (b2 & 0x80) != 0;
            long len = b2 & 0x7f;
            if (len == 126) {
                byte[] e = wsReadFully(s.in, 2);
                len = ((e[0] & 0xff) << 8) | (e[1] & 0xff);
            } else if (len == 127) {
                byte[] e = wsReadFully(s.in, 8);
                len = 0;
                for (byte x : e) len = (len << 8) | (x & 0xffL);
            }
            if (len > 8 * 1024 * 1024) throw new IOException("live ws frame too large");
            byte[] maskKey = masked ? wsReadFully(s.in, 4) : null;
            byte[] payload = wsReadFully(s.in, (int) len);
            if (maskKey != null) for (int i = 0; i < payload.length; i++) payload[i] ^= maskKey[i % 4];
            if (op == 0x9) { // ping -> pong, keep collecting
                try { wsSendFrame(s, 0xA, payload); } catch (Exception ignored) {}
                continue;
            }
            if (op == 0xA) continue; // pong
            if (op == 0x8) { // close frame: inspect code + reason for diagnostics
                if (payload.length >= 2) {
                    int code = ((payload[0] & 0xff) << 8) | (payload[1] & 0xff);
                    String reason = payload.length > 2 ? new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8) : "";
                    if (code != 1000 && code != 1001) {
                        throw new IOException("ws close " + code + (reason.isEmpty() ? "" : ": " + reason));
                    }
                }
                return null;
            }
            if (op == 0x1 || op == 0x2) msgOp = op;
            if (msgOp == -1 && op == 0x0) continue;
            msg.write(payload);
            if (fin) break;
        }
        return new String(msg.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private LiveSession connectLive(String model, String voice, String apiKey, long seq) throws Exception {
        LiveSession s = new LiveSession(model, voice);
        try {
            String[] ep = Net.wsEndpoint(netStore, apiKey);
            String host = ep[0];
            int port = Integer.parseInt(ep[1]);
            String path = ep[2];
            boolean tls = "1".equals(ep[3]);
            Socket plain = Net.connectTunnel(netStore, host, port, 6500, () -> isStale(seq));
            if (isStale(seq)) { try { plain.close(); } catch (Exception ignored) {} throw new IOException("stale"); }
            Socket sock;
            if (tls) {
                sock = Net.tlsWrap(plain, host, port, 15000);
            } else {
                plain.setSoTimeout(15000);
                sock = plain;
            }
            s.socket = sock;
            s.out = sock.getOutputStream();
            s.in = new java.io.BufferedInputStream(sock.getInputStream());
            byte[] kb = new byte[16];
            WS_RNG.nextBytes(kb);
            String wsKey = Base64.encodeToString(kb, Base64.NO_WRAP);
            boolean defaultPort = (tls && port == 443) || (!tls && port == 80);
            String req = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + Net.bracketHost(host) + (defaultPort ? "" : ":" + port) + "\r\n"
                    + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            s.out.write(req.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            s.out.flush();
            java.io.ByteArrayOutputStream hb = new java.io.ByteArrayOutputStream();
            int matched = 0;
            byte[] terminator = {'\r', '\n', '\r', '\n'};
            while (hb.size() < 16384) {
                int b = s.in.read();
                if (b == -1) throw new IOException("live ws handshake eof");
                hb.write(b);
                if (b == terminator[matched]) {
                    matched++;
                    if (matched == 4) break;
                } else {
                    matched = (b == '\r') ? 1 : 0;
                }
            }
            String headers = new String(hb.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
            String[] hLines = headers.split("\r\n");
            String first = hLines.length > 0 ? hLines[0] : "";
            String firstUp = first.toUpperCase();
            if (!firstUp.contains(" 101")) {
                throw new IOException("HTTP " + first.replaceFirst("(?i)HTTP/1\\.[01]\\s*", "").trim());
            }
            String expectedAccept = Net.computeWsAcceptKey(wsKey);
            if (expectedAccept != null) {
                for (String hl : hLines) {
                    if (hl.toLowerCase().startsWith("sec-websocket-accept:")) {
                        String got = hl.substring(hl.indexOf(':') + 1).trim();
                        if (!expectedAccept.equals(got)) throw new IOException("ws accept mismatch");
                        break;
                    }
                }
            }
            if (isStale(seq)) throw new IOException("stale");

            JSONObject speech = new JSONObject().put("voiceConfig",
                    new JSONObject().put("prebuiltVoiceConfig", new JSONObject().put("voiceName", voice)));
            JSONObject sysInst = new JSONObject().put("parts",
                    new JSONArray().put(new JSONObject().put("text", LIVE_SYSTEM_INSTRUCTION)));
            JSONObject setupBody = new JSONObject()
                    .put("model", "models/" + model)
                    .put("generationConfig", new JSONObject()
                            .put("responseModalities", new JSONArray().put("AUDIO"))
                            .put("speechConfig", speech))
                    .put("systemInstruction", sysInst);
            JSONObject setup = new JSONObject().put("setup", setupBody);
            wsSendText(s, setup.toString());
            long deadline = SystemClock.uptimeMillis() + 12000;
            while (SystemClock.uptimeMillis() < deadline) {
                if (isStale(seq)) throw new IOException("stale");
                String msg = wsReadMessage(s);
                if (msg == null) throw new IOException("live closed during setup");
                JSONObject o = new JSONObject(msg);
                if (o.has("error")) throw new IOException(liveErrorMsg(o));
                if (o.has("setupComplete")) {
                    s.setupDone = true;
                    s.lastUsedAt = SystemClock.uptimeMillis();
                    return s;
                }
            }
            throw new IOException("live setup timeout");
        } catch (Exception e) {
            s.closeQuiet();
            throw e;
        }
    }

    /** Speak one line through the Multimodal Live API on a healthy pooled per-voice session; streams PCM to AudioTrack. */
    private boolean liveTts(String model, String apiKey, String textBn, String voice, String style, long seq, long t0, long tExtract) throws Exception {
        String key = model + "|" + voice;
        LiveSession s = liveSessions.get(key);
        if (s == null || !s.isFresh()) {
            if (s != null) discardLive(s);
            s = connectLive(model, voice, apiKey, seq);
            liveSessions.put(key, s);
        }
        synchronized (s) {
            activeLive = s;
            AudioTrack track = null;
            int rate = 24000, channels = 1;
            long framesWritten = 0;
            long firstChunkAt = 0;
            try {
                if (!s.isFresh()) throw new IOException("live session expired");
                String prompt = (style != null && !style.trim().isEmpty())
                        ? "Delivery: " + style.trim() + "\n\"" + textBn + "\""
                        : "\"" + textBn + "\"";
                JSONObject turn = new JSONObject().put("clientContent", new JSONObject()
                        .put("turns", new JSONArray().put(new JSONObject()
                                .put("role", "user")
                                .put("parts", new JSONArray().put(new JSONObject().put("text", prompt)))))
                        .put("turnComplete", true));
                wsSendText(s, turn.toString());
                s.turnsUsed++;
                s.lastUsedAt = SystemClock.uptimeMillis();

                while (true) {
                    if (isStale(seq)) {
                        discardLive(s);
                        return false;
                    }
                    String msg = wsReadMessage(s);
                    if (msg == null) throw new IOException("live connection closed");
                    JSONObject o = new JSONObject(msg);
                    if (o.has("error")) throw new IOException(liveErrorMsg(o));
                    if (o.has("goAway")) {
                        // Server asked us to drain/reconnect soon; finish current line then drop session cleanly.
                        s.closeAfterTurn = true;
                    }
                    JSONObject sc = o.optJSONObject("serverContent");
                    if (sc == null) continue;
                    if (sc.optBoolean("interrupted", false)) {
                        if (framesWritten > 0) break;
                        continue;
                    }
                    JSONObject mt = sc.optJSONObject("modelTurn");
                    JSONArray ps = mt == null ? null : mt.optJSONArray("parts");
                    if (ps != null) {
                        for (int j = 0; j < ps.length(); j++) {
                            JSONObject p = ps.getJSONObject(j);
                            JSONObject il = p.optJSONObject("inlineData");
                            if (il == null) il = p.optJSONObject("inline_data");
                            if (il == null) continue;
                            String data = il.optString("data", "");
                            if (data.isEmpty()) continue;
                            String mime = il.optString("mimeType", il.optString("mime_type", ""));
                            byte[] pcm = Base64.decode(data, Base64.DEFAULT);
                            if (pcm.length >= 44 && pcm[0] == 'R' && pcm[1] == 'I' && pcm[2] == 'F' && pcm[3] == 'F') {
                                pcm = stripWavHeader(pcm);
                            }
                            if (pcm.length < 2) continue;
                            if (track == null) {
                                rate = parseIntParam(mime, "rate", 24000);
                                channels = parseIntParam(mime, "channels", 1);
                                track = createAudioTrack(rate, channels);
                                if (track == null) throw new IOException("AudioTrack তৈরি হয়নি");
                                activeTrack = track;
                                requestDuckFocus();
                                track.play();
                                firstChunkAt = SystemClock.uptimeMillis();
                                Log.i(TAG, "live tts first chunk " + (firstChunkAt - t0) + "ms (extract " + tExtract + "ms) model=" + model + "/" + voice);
                                addTiming("liveFirst=" + (firstChunkAt - t0) + "ms model=" + model + "/" + voice);
                            }
                            int frameBytes = 2 * channels;
                            int off = 0;
                            while (off + frameBytes <= pcm.length) {
                                if (isStale(seq)) {
                                    discardLive(s);
                                    return false;
                                }
                                int n = Math.min(pcm.length - off, 8192);
                                n -= n % frameBytes;
                                if (n <= 0) break;
                                int wr = track.write(pcm, off, n, AudioTrack.WRITE_BLOCKING);
                                if (wr < 0) {
                                    if (isStale(seq)) return false;
                                    throw new IOException("AudioTrack write " + wr);
                                }
                                if (wr == 0) { Thread.sleep(5); continue; }
                                off += wr;
                                framesWritten += wr / frameBytes;
                            }
                        }
                    }
                    if (sc.optBoolean("turnComplete", false)) break;
                    if (sc.optBoolean("generationComplete", false) && framesWritten > 0) {
                        s.lastUsedAt = SystemClock.uptimeMillis();
                    }
                }
                if (track == null) throw new IOException("live: no audio");
                s.lastUsedAt = SystemClock.uptimeMillis();
                if (s.closeAfterTurn || s.turnsUsed >= LIVE_MAX_TURNS) discardLive(s);
                float speed = getVoiceSpeed();
                long deadline = SystemClock.uptimeMillis() + 120000;
                while (!isStale(seq) && SystemClock.uptimeMillis() < deadline) {
                    long head = track.getPlaybackHeadPosition() & 0xffffffffL;
                    long remainFrames = framesWritten - head;
                    if (remainFrames <= 0) break;
                    long remainMs = (long) (remainFrames * 1000L / Math.max(1f, rate * speed));
                    if (remainMs <= 20) break;
                    Thread.sleep(Math.min(60, remainMs));
                }
                if (isStale(seq)) {
                    discardLive(s);
                    return false;
                }
                long total = SystemClock.uptimeMillis() - t0;
                Log.i(TAG, "live tts done model=" + model + "/" + voice + " audio=" + (framesWritten / (float) Math.max(1, rate)) + "s total=" + total + "ms first=" + (firstChunkAt - t0) + "ms");
                addTiming("liveTotal=" + total + "ms audio=" + Math.round(framesWritten * 10f / Math.max(1, rate)) / 10f + "s");
                return true;
            } catch (Exception e) {
                discardLive(s);
                throw e;
            } finally {
                if (track != null) {
                    try { track.pause(); track.flush(); } catch (Exception ignored) {}
                    try { track.stop(); } catch (Exception ignored) {}
                    try { track.release(); } catch (Exception ignored) {}
                    if (activeTrack == track) activeTrack = null;
                }
                if (activeLive == s) activeLive = null;
            }
        }
    }

    private boolean speakWithFallback(String apiKey, String textBn, java.util.List<String> voices, String style, long seq, long t0, long tExtract) throws Exception {
        java.util.List<String> models = new java.util.ArrayList<>();
        addUniq(models, prefs.getString("tts_model", DEFAULT_TTS_MODEL));
        for (String m : TTS_STREAM_MODELS) addUniq(models, m);
        for (String m : TTS_PLAIN_FALLBACKS) addUniq(models, m);

        // If every candidate is marked quota-down, forget the marks and really try (matters on the retry pass).
        if (!ttsQuotaDownUntil.isEmpty()) {
            boolean anyUsable = false;
            outer:
            for (String lm : LIVE_MODELS) {
                for (String v : voices) {
                    Long u = ttsQuotaDownUntil.get(lm + "|" + v);
                    if (u == null || SystemClock.uptimeMillis() >= u) { anyUsable = true; break outer; }
                }
            }
            if (!anyUsable) {
                outer2:
                for (String md : models) {
                    for (String v : voices) {
                        Long u = ttsQuotaDownUntil.get(md + "|" + v);
                        if (u == null || SystemClock.uptimeMillis() >= u) { anyUsable = true; break outer2; }
                    }
                }
            }
            if (!anyUsable) {
                ttsQuotaDownUntil.clear();
                streamDownUntilMap.clear();
            }
        }

        Exception last = null;
        // 1) Multimodal Live API: persistent session per voice; first audio ~1s after sending the line.
        for (String liveModel : LIVE_MODELS) {
            if (isStale(seq)) return false;
            for (String voice : voices) {
                Long u = ttsQuotaDownUntil.get(liveModel + "|" + voice);
                if (u != null && SystemClock.uptimeMillis() < u) continue;
                try {
                    if (liveTts(liveModel, apiKey, textBn, voice, style, seq, t0, tExtract)) return true;
                    if (isStale(seq)) return false;
                } catch (Exception e) {
                    if (isStale(seq)) return false;
                    last = e;
                    Log.w(TAG, "live tts " + liveModel + "/" + voice + " failed: " + shortMsg(e));
                    addTiming("liveFail[" + liveModel + "/" + voice + "]");
                    String m = e.getMessage() == null ? "" : e.getMessage();
                    String low = m.toLowerCase();
                    if (hardNetFail(e) || Net.isAuthError(m)) throw e;
                    if (m.contains("429") || low.contains("quota") || m.contains("RESOURCE_EXHAUSTED")) {
                        ttsQuotaDownUntil.put(liveModel + "|" + voice, SystemClock.uptimeMillis() + 60000L);
                        continue; // per-voice quota: next voice may have its own pool
                    }
                    if (Net.isQuotaOrBusy(m) || low.contains("503") || low.contains("unavailable") || low.contains("overloaded")) {
                        long until = SystemClock.uptimeMillis() + 20000L;
                        for (String vv : voices) ttsQuotaDownUntil.put(liveModel + "|" + vv, until);
                        break; // model busy: skip for everyone for a while, try next live model
                    }
                    if (e instanceof java.net.SocketTimeoutException) break; // same host timing out: don't waste 5 timeouts
                    break; // connection/model-level error: next live model
                }
            }
        }

        // 2) Existing streaming/plain generateContent chain as fallback.
        for (String model : models) {
            if (isStale(seq)) return false;

            // Skip this model entirely only if every voice is quota-down on it.
            boolean modelWhollyDown = true;
            for (String v : voices) {
                Long u = ttsQuotaDownUntil.get(model + "|" + v);
                if (u == null || SystemClock.uptimeMillis() >= u) { modelWhollyDown = false; break; }
            }
            if (modelWhollyDown && models.size() > 1) continue;

            boolean useStream = Arrays.asList(TTS_STREAM_MODELS).contains(model);
            long now = SystemClock.uptimeMillis();
            Long sdUntil = streamDownUntilMap.get(model);
            if (useStream && sdUntil != null && now < sdUntil) useStream = false;
            if (useStream) {
                for (String voice : voices) {
                    Long u = ttsQuotaDownUntil.get(model + "|" + voice);
                    if (u != null && SystemClock.uptimeMillis() < u) continue;
                    try {
                        if (streamTts(model, apiKey, textBn, voice, style, seq, t0, tExtract)) return true;
                        if (isStale(seq)) return false;
                        break; // streamed nothing usable: go to plain for this model
                    } catch (Exception e) {
                        if (isStale(seq)) return false;
                        last = e;
                        Log.w(TAG, "stream tts " + model + "/" + voice + " failed: " + shortMsg(e));
                        addTiming("streamFail[" + model + "/" + voice + "]");
                        String m = e.getMessage() == null ? "" : e.getMessage();
                        String low = m.toLowerCase();
                        if (hardNetFail(e) || Net.isAuthError(m)) throw e;
                        streamDownUntilMap.put(model, SystemClock.uptimeMillis() + 60000L);
                        if (m.contains("429") || low.contains("quota") || m.contains("RESOURCE_EXHAUSTED")) {
                            ttsQuotaDownUntil.put(model + "|" + voice, SystemClock.uptimeMillis() + 60000L);
                            continue; // per-voice quota: try the next voice on this model
                        }
                        if (Net.isQuotaOrBusy(m) || low.contains("503") || low.contains("unavailable") || low.contains("high demand")) {
                            long until = SystemClock.uptimeMillis() + 20000L;
                            for (String vv : voices) ttsQuotaDownUntil.put(model + "|" + vv, until);
                        }
                        break; // non-quota error: plain attempt next
                    }
                }
            }
            if (isStale(seq)) return false;
            for (String voice : voices) {
                Long u = ttsQuotaDownUntil.get(model + "|" + voice);
                if (u != null && SystemClock.uptimeMillis() < u) continue;
                try {
                    long t1 = SystemClock.uptimeMillis();
                    byte[] wav = tts(apiKey, model, textBn, voice, style, seq);
                    if (isStale(seq)) return false;
                    Log.i(TAG, "plain tts " + model + "/" + voice + " " + (SystemClock.uptimeMillis() - t1) + "ms total=" + (SystemClock.uptimeMillis() - t0) + "ms (extract " + tExtract + "ms)");
                    addTiming("plain=" + (SystemClock.uptimeMillis() - t1) + "ms total=" + (SystemClock.uptimeMillis() - t0) + "ms model=" + model + "/" + voice);
                    if (!playWav(wav, seq)) throw new IOException("audio playback failed");
                    return true;
                } catch (Exception e) {
                    if (isStale(seq)) return false;
                    last = e;
                    Log.w(TAG, "plain tts " + model + "/" + voice + " failed: " + shortMsg(e));
                    addTiming("plainFail[" + model + "/" + voice + "]");
                    String m = e.getMessage() == null ? "" : e.getMessage();
                    String low = m.toLowerCase();
                    if ("audio playback failed".equals(m)) throw e; // local playback problem: caller retries the line calmly
                    if (hardNetFail(e) || Net.isAuthError(m)) throw e;
                    if (m.contains("429") || low.contains("quota") || m.contains("RESOURCE_EXHAUSTED")) {
                        ttsQuotaDownUntil.put(model + "|" + voice, SystemClock.uptimeMillis() + 60000L);
                        continue; // per-voice quota: next voice on the same model may work
                    }
                    if (Net.isQuotaOrBusy(m) || low.contains("503") || low.contains("unavailable") || low.contains("high demand")) {
                        long until = SystemClock.uptimeMillis() + 20000L;
                        for (String vv : voices) ttsQuotaDownUntil.put(model + "|" + vv, until);
                    }
                    break; // model-level error (5xx/timeout): next model
                }
            }
        }
        throw last == null ? new IOException("TTS ব্যর্থ") : last;
    }
    private static byte[] stripWavHeader(byte[] wav) {
        // Find the "data" chunk in a RIFF/WAVE stream and return only its payload.
        try {
            if (wav.length < 44 || wav[0] != 'R' || wav[1] != 'I' || wav[2] != 'F' || wav[3] != 'F') return wav;
            int off = 12;
            while (off + 8 <= wav.length) {
                String id = new String(wav, off, 4, java.nio.charset.StandardCharsets.US_ASCII);
                long size = (wav[off + 4] & 0xffL) | ((wav[off + 5] & 0xffL) << 8) | ((wav[off + 6] & 0xffL) << 16) | ((wav[off + 7] & 0xffL) << 24);
                off += 8;
                if ("data".equals(id)) {
                    int len = (int) Math.min(Math.max(0, size), wav.length - off);
                    byte[] out = new byte[len];
                    System.arraycopy(wav, off, out, 0, len);
                    return out;
                }
                off += (int) size + (size % 2);
            }
        } catch (Exception ignored) {}
        return wav.length > 44 ? java.util.Arrays.copyOfRange(wav, 44, wav.length) : wav;
    }

    private static int parseIntParam(String mime, String key, int def) {
        if (mime == null) return def;
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(key + "\\s*=\\s*(\\d+)").matcher(mime);
            if (m.find()) return Integer.parseInt(m.group(1));
        } catch (Exception ignored) {}
        return def;
    }

    private float getVoiceSpeed() {
        float s = getF("voice_speed", 1.0f);
        if (Float.isNaN(s) || Float.isInfinite(s)) return 1.0f;
        return Math.max(0.75f, Math.min(1.50f, s));
    }

    private static void applySpeedToTrack(AudioTrack track, float speed) {
        if (track == null) return;
        try {
            android.media.PlaybackParams pp = new android.media.PlaybackParams();
            pp.setSpeed(Math.max(0.75f, Math.min(1.50f, speed)));
            pp.setPitch(1.0f);
            track.setPlaybackParams(pp);
        } catch (Exception ignored) {}
    }

    private static void applySpeedToPlayer(MediaPlayer mp, float speed) {
        if (mp == null) return;
        try {
            android.media.PlaybackParams pp = new android.media.PlaybackParams();
            pp.setSpeed(Math.max(0.75f, Math.min(1.50f, speed)));
            pp.setPitch(1.0f);
            mp.setPlaybackParams(pp);
        } catch (Exception ignored) {}
    }

    private AudioTrack createAudioTrack(int rate, int channels) {
        try {
            int chMask = channels >= 2 ? android.media.AudioFormat.CHANNEL_OUT_STEREO : android.media.AudioFormat.CHANNEL_OUT_MONO;
            int minBuf = AudioTrack.getMinBufferSize(rate, chMask, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) return null;
            AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(chMask)
                            .build())
                    .setBufferSizeInBytes(Math.max(minBuf * 2, 8192))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            applySpeedToTrack(track, getVoiceSpeed());
            return track;
        } catch (Exception e) {
            Log.w(TAG, "createAudioTrack failed: " + e);
            return null;
        }
    }

    private byte[] tts(String apiKey, String model, String textBn, String voice, String style, long seq) throws Exception {
        if (isStale(seq)) throw new IOException("stale");
        JSONObject body = ttsBody(model, textBn, voice, style);
        String resp = postModel(apiKey, model, body, 60000, seq, 2);
        if (isStale(seq)) throw new IOException("stale");
        JSONObject root = new JSONObject(resp);
        JSONArray cands = root.optJSONArray("candidates");
        if (cands != null) for (int i = 0; i < cands.length(); i++) {
            JSONObject content = cands.getJSONObject(i).optJSONObject("content");
            JSONArray ps = content == null ? null : content.optJSONArray("parts");
            if (ps == null) continue;
            for (int j = 0; j < ps.length(); j++) {
                JSONObject p = ps.getJSONObject(j);
                JSONObject il = p.optJSONObject("inlineData");
                if (il == null) il = p.optJSONObject("inline_data");
                if (il == null) continue;
                String data = il.optString("data", "");
                if (data.isEmpty()) continue;
                String mime = il.optString("mimeType", il.optString("mime_type", ""));
                byte[] raw = Base64.decode(data, Base64.DEFAULT);
                if (mime.contains("wav")) return raw;
                int rate = parseIntParam(mime, "rate", 24000);
                return pcmToWav(raw, rate);
            }
        }
        throw new IOException("TTS অডিও দেয়নি");
    }

    private static byte[] pcmToWav(byte[] pcm, int sampleRate) {
        int dataLen = pcm.length;
        ByteBuffer b = ByteBuffer.allocate(44 + dataLen).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        b.putInt(36 + dataLen);
        b.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        b.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        b.putInt(16);
        b.putShort((short) 1);           // PCM
        b.putShort((short) 1);           // mono
        b.putInt(sampleRate);
        b.putInt(sampleRate * 2);        // byte rate
        b.putShort((short) 2);           // block align
        b.putShort((short) 16);          // bits
        b.put("data".getBytes(StandardCharsets.US_ASCII));
        b.putInt(dataLen);
        b.put(pcm);
        return b.array();
    }

    /** POST JSON to a Gemini generateContent endpoint; a 400 about thinkingConfig is retried without it. */
    private String postModel(String apiKey, String model, JSONObject body, int readTimeoutMs, long seq, int maxAttempts) throws Exception {
        String url = Net.apiUrl(netStore, model, "generateContent", null);
        try {
            return httpPost(apiKey, url, body, readTimeoutMs, seq, maxAttempts);
        } catch (Exception e) {
            String m = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
            JSONObject gen = body.optJSONObject("generationConfig");
            if (m.startsWith("http 400") && (m.contains("thinking") || m.contains("thought")) && gen != null && gen.has("thinkingConfig")) {
                JSONObject gen2 = new JSONObject(gen.toString());
                gen2.remove("thinkingConfig");
                JSONObject body2 = new JSONObject(body.toString());
                body2.put("generationConfig", gen2);
                return httpPost(apiKey, url, body2, readTimeoutMs, seq, maxAttempts);
            }
            throw e;
        }
    }

    private String httpPost(String apiKey, String urlStr, JSONObject body, int readTimeoutMs, long seq, int maxAttempts) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("cancelled");
            if (isStale(seq)) throw new IOException("stale");
            try {
                byte[] out = body.toString().getBytes(StandardCharsets.UTF_8);
                java.util.Map<String, String> headers = new java.util.HashMap<>();
                headers.put("Content-Type", "application/json; charset=utf-8");
                headers.put("x-goog-api-key", apiKey);
                headers.put("Accept", "application/json");
                Net.Resp resp = Net.request(netStore, "POST", urlStr, headers, out, 4500, readTimeoutMs, sockTracker(seq), () -> isStale(seq));
                if (isStale(seq)) throw new IOException("stale");
                if (resp.ok()) return resp.body;
                IOException err = new IOException(httpError(resp.code, resp.body));
                last = err;
                // 4xx (quota, bad request, not found) are not transient for this attempt: fail fast to try a fallback model.
                if (resp.code < 500 && resp.code != 408) throw err;
            } catch (IOException e) {
                last = e;
                if (isStale(seq)) throw new IOException("stale");
                String m = e.getMessage();
                if (m != null && ((m.startsWith("HTTP 4") && !m.startsWith("HTTP 408")) || "cancelled".equals(m) || "stale".equals(m))) throw e;
            } finally {
                releaseSockTracker(seq);
            }
            if (attempt < maxAttempts && !isStale(seq)) {
                try { Thread.sleep(250L * attempt); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw new IOException("cancelled"); }
            }
        }
        throw last == null ? new IOException("network error") : last;
    }

    private static String httpError(int code, String resp) {
        String detail = "";
        try {
            JSONObject j = new JSONObject(resp);
            JSONObject err = j.optJSONObject("error");
            if (err != null) detail = err.optString("message", "");
        } catch (Exception ignored) {}
        if (detail.isEmpty()) detail = resp == null ? "" : resp;
        detail = detail.replaceAll("\\s+", " ").trim();
        if (detail.length() > 160) detail = detail.substring(0, 160);
        return "HTTP " + code + (detail.isEmpty() ? "" : ": " + detail);
    }

    private static String readAll(InputStream is) throws IOException {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
        is.close();
        return bos.toString("UTF-8");
    }

    private String shortMsg(Exception e) {
        String m = e == null ? "" : String.valueOf(e.getMessage());
        if (m == null || m.isEmpty()) return String.valueOf(e);
        String lower = m.toLowerCase();
        if (lower.contains("user location is not supported")) return "এই নেটওয়ার্ক/লোকেশন থেকে API ব্লকড (অন্য নেটওয়ার্ক চেষ্টা করুন)";
        return m.length() > 90 ? m.substring(0, 90) + "…" : m;
    }

    private String defaultVoiceFor(String g, String a) {
        if ("male".equals(g)) {
            if ("elderly".equals(a)) return "Umbriel";
            return prefs.getString("voice_male", "Puck");
        }
        if ("female".equals(g)) {
            if ("elderly".equals(a)) return "Despina";
            if ("young".equals(a)) return "Leda";
            return prefs.getString("voice_female", "Kore");
        }
        return prefs.getString("voice_unknown", "Kore");
    }

    private String speakerDescriptor(String g, String a) {
        if ("male".equals(g)) {
            if ("elderly".equals(a)) return "an elderly man with a slow, creaky, gravelly old voice";
            if ("young".equals(a)) return "a young boy/man with a youthful energetic voice";
            if ("adult".equals(a)) return "a grown man with a mature voice";
            return "a man speaking";
        }
        if ("female".equals(g)) {
            if ("elderly".equals(a)) return "an elderly woman with a slow, gentle aged voice";
            if ("young".equals(a)) return "a young woman/girl with a bright youthful voice";
            if ("adult".equals(a)) return "a grown woman with a mature female voice";
            return "a woman speaking";
        }
        return "";
    }

    private String[] voicePoolFor(String g, String a) {
        if ("male".equals(g)) {
            if ("elderly".equals(a)) return new String[]{"Umbriel", "Algenib", "Orus", "Enceladus", "Sadaltager", "Charon"};
            if ("young".equals(a)) return new String[]{"Puck", "Fenrir", "Achird", "Sadachbia", "Zubenelgenubi", "Achernar"};
            return new String[]{"Fenrir", "Charon", "Alnilam", "Schedar", "Algieba", "Orus", "Puck"};
        }
        if ("female".equals(g)) {
            if ("elderly".equals(a)) return new String[]{"Despina", "Ernesta", "Gacrux", "Callirrhoe", "Vindemiatrix"};
            if ("young".equals(a)) return new String[]{"Leda", "Zephyr", "Aoede", "Autonoe", "Erinome"};
            return new String[]{"Kore", "Aoede", "Callirrhoe", "Autonoe", "Erinome", "Zephyr", "Ernesta"};
        }
        return new String[0];
    }

    // First voice from the character's class pool that no other locked character uses.
    private String pickUnusedVoice(String g, String a, JSONObject roster) {
        java.util.Set<String> used = new java.util.HashSet<>();
        java.util.Iterator<String> it = roster.keys();
        while (it.hasNext()) used.add(roster.optString(it.next(), ""));
        for (String v : voicePoolFor(g, a)) if (!used.contains(v)) return v;
        String[] genderPool = "male".equals(g) ? MALE_VOICES : "female".equals(g) ? FEMALE_VOICES : new String[0];
        for (String v : genderPool) if (!used.contains(v)) return v;
        return defaultVoiceFor(g, a);
    }

    // Voice candidates in try-order: per-character lock (roster3) first, then a NEW distinct voice for this
    // character (unused by others, from its gender+age class), then class alternates and proven fallbacks.
    private java.util.List<String> pickVoiceChain(String speaker, String genderGuess, String ageGuess) {
        String g = genderGuess == null ? "unknown" : genderGuess.trim().toLowerCase();
        String a = ageGuess == null ? "unknown" : ageGuess.trim().toLowerCase();
        if (!"young".equals(a) && !"adult".equals(a) && !"elderly".equals(a)) a = "unknown";
        JSONObject roster = new JSONObject();
        try { roster = new JSONObject(prefs.getString("roster3", "{}")); } catch (Exception ignored) {}
        String name = speaker == null ? "" : speaker.trim().toLowerCase();
        String locked = name.isEmpty() ? "" : roster.optString(name, "");
        boolean known = ("male".equals(g) || "female".equals(g)) && !"unknown".equals(a);
        String assigned = "";
        if (locked.isEmpty() && known && !name.isEmpty()) {
            assigned = pickUnusedVoice(g, a, roster);
        }
        java.util.List<String> chain = new java.util.ArrayList<>();
        if (!locked.isEmpty()) addUniq(chain, locked);
        if (!assigned.isEmpty()) addUniq(chain, assigned);
        addUniq(chain, defaultVoiceFor(g, a));
        for (String v : voicePoolFor(g, a)) addUniq(chain, v);
        if ("male".equals(g)) {
            for (String v : MALE_VOICES) addUniq(chain, v);
        } else if ("female".equals(g)) {
            for (String v : FEMALE_VOICES) addUniq(chain, v);
        } else {
            addUniq(chain, prefs.getString("voice_female", "Kore"));
        }
        addUniq(chain, "Kore");
        addUniq(chain, "Puck");
        // Lock only when gender AND age are known, so a later better guess can still correct the voice.
        if (locked.isEmpty() && !assigned.isEmpty()) {
            try {
                roster.put(name, assigned);
                prefs.edit().putString("roster3", roster.toString()).apply();
            } catch (Exception ignored) {}
        }
        java.util.List<String> clean = new java.util.ArrayList<>();
        for (String v : chain) {
            if (v != null && (Arrays.asList(FEMALE_VOICES).contains(v) || Arrays.asList(MALE_VOICES).contains(v))) addUniq(clean, v);
        }
        if (clean.isEmpty()) clean.add("Kore");
        return clean;
    }
    private void setTiming(String s) {
        try { prefs.edit().putString("last_timing", s == null ? "" : s).apply(); } catch (Exception ignored) {}
        Log.i(TAG, "TIMING " + s);
    }

    private void addTiming(String extra) {
        String cur = prefs.getString("last_timing", "");
        setTiming((cur == null || cur.isEmpty() ? "" : cur + " ") + extra);
    }

    // ---------------------------------------------------------------- audio

    private boolean playWav(byte[] wav, long seq) {
        if (isStale(seq)) return false;
        final java.util.concurrent.atomic.AtomicBoolean ok = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                if (isStale(seq)) return;
                if (player != null) {
                    try { player.stop(); } catch (Exception ignored) {}
                    player.release();
                    player = null;
                }
                File f = new File(getCacheDir(), "line.wav");
                try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(wav); }
                MediaPlayer mp = new MediaPlayer();
                mp.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());
                mp.setDataSource(f.getAbsolutePath());
                mp.setOnCompletionListener(m -> setStatus("শুনছি…"));
                mp.prepare();
                applySpeedToPlayer(mp, getVoiceSpeed());
                requestDuckFocus();
                mp.start();
                player = mp;
                ok.set(true);
            } catch (Exception e) {
                diag("play wav err: " + shortMsg(e));
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(5000, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        return ok.get() && !isStale(seq);
    }

    /** Real barge-in: immediately stops BOTH MediaPlayer fallback AND streaming/Live AudioTrack. */
    private void stopPlaybackAsync() {
        AudioTrack at = activeTrack;
        if (at != null) {
            try {
                at.pause();
                at.flush();
                at.stop();
            } catch (Exception ignored) {}
        }
        if (player == null) return;
        mainHandler.post(() -> {
            MediaPlayer p = player;
            if (p != null) {
                try { p.stop(); } catch (Exception ignored) {}
                try { p.release(); } catch (Exception ignored) {}
                player = null;
            }
        });
    }

    private void requestDuckFocus() {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return;
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener(change -> {})
                    .build();
            am.requestAudioFocus(focusRequest);
        } catch (Exception ignored) {}
    }

    // ---------------------------------------------------------------- overlay + status + history

    private void setStatus(String s) {
        prefs.edit().putString("status", s).apply();
        mainHandler.post(() -> {
            if (tvStatus != null) tvStatus.setText(s == null ? "" : s);
        });
    }

    private void saveHistory(String speaker, String original, String bn, String emotion, String voice, String style, String gender, String age) {
        try {
            JSONArray arr;
            try { arr = new JSONArray(prefs.getString("history", "[]")); } catch (Exception e) { arr = new JSONArray(); }
            String sig = (speaker + "|" + original).replaceAll("\\s+", " ").trim().toLowerCase();
            if (arr.length() > 0) {
                JSONObject top = arr.optJSONObject(0);
                if (top != null && sig.equals((top.optString("speaker", "") + "|" + top.optString("original", "")).replaceAll("\\s+", " ").trim().toLowerCase())) {
                    return; // same line already at the top of history (re-read after a restart adds no duplicate)
                }
            }
            JSONObject item = new JSONObject()
                    .put("t", System.currentTimeMillis())
                    .put("speaker", speaker)
                    .put("original", original)
                    .put("bn", bn)
                    .put("emotion", emotion)
                    .put("voice", voice)
                    .put("style", style)
                    .put("gender", gender == null ? "unknown" : gender)
                    .put("age", age == null ? "unknown" : age);
            JSONArray out = new JSONArray().put(item);
            for (int i = 0; i < arr.length() && out.length() < 15; i++) out.put(arr.get(i));
            prefs.edit().putString("history", out.toString()).apply();
        } catch (Exception ignored) {}
    }

    private WindowManager.LayoutParams overlayLp;
    private GradientDrawable overlayBg;

    private void applyOverlayStyle() {
        try {
            int sizeIdx = clampInt(prefs.getInt("overlay_size", 1), 0, 2);
            int opPct = clampInt(prefs.getInt("overlay_opacity", 88), 55, 100);
            int alpha = Math.round(opPct * 2.55f);
            if (overlayBg != null) {
                overlayBg.setColor((alpha << 24) | 0x0E1525);
            }
            float baseSize = sizeIdx == 0 ? 12f : (sizeIdx == 2 ? 16f : 14f);
            float expSize = baseSize + 1f;
            if (tvText != null) {
                tvText.setTextSize(overlayExpanded ? expSize : baseSize);
                tvText.setMaxLines(overlayExpanded ? 6 : (sizeIdx == 2 ? 3 : 2));
                tvText.setMaxWidth(overlayMaxWidth);
            }
            if (tvStatus != null) {
                tvStatus.setTextSize(overlayExpanded ? 11f : 9.5f);
            }
            if (overlay != null) overlay.requestLayout();
        } catch (Exception ignored) {}
    }

    private void refreshOverlayBounds() {
        try {
            if (wm == null || overlay == null || overlayLp == null) return;
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            overlayMaxWidth = Math.max(dp(180), (int) (dm.widthPixels * 0.42f));
            overlayLp.x = clampInt(overlayLp.x, 0, Math.max(0, dm.widthPixels - dp(80)));
            overlayLp.y = clampInt(overlayLp.y, 0, Math.max(0, dm.heightPixels - dp(60)));
            if (tvText != null) tvText.setMaxWidth(overlayMaxWidth);
            wm.updateViewLayout(overlay, overlayLp);
        } catch (Exception ignored) {}
    }

    private void showOverlay() {
        if (!Settings.canDrawOverlays(this)) { Log.w(TAG, "no overlay permission"); return; }
        try {
            wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            overlayMaxWidth = Math.max(dp(180), (int) (dm.widthPixels * 0.42f));

            FrameLayout root = new FrameLayout(this);
            overlayBg = new GradientDrawable();
            int opPct = clampInt(prefs.getInt("overlay_opacity", 88), 55, 100);
            overlayBg.setColor((Math.round(opPct * 2.55f) << 24) | 0x0E1525);
            overlayBg.setCornerRadius(dp(12));
            overlayBg.setStroke(dp(1), 0x6622D3EE);
            root.setBackground(overlayBg);

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            // Generous right padding prevents Bengali text from overlapping the ✕ button.
            col.setPadding(dp(12), dp(8), dp(42), dp(8));

            tvText = new TextView(this);
            tvText.setTextColor(0xFFF1F5F9);
            tvText.setTextSize(14);
            tvText.setLineSpacing(dp(2), 1.15f);
            tvText.setMaxWidth(overlayMaxWidth);
            tvText.setMaxLines(2);
            tvText.setText("🎧 শুনছি…");
            col.addView(tvText);

            tvStatus = new TextView(this);
            tvStatus.setTextColor(0xFF7DD3FC);
            tvStatus.setTextSize(9.5f);
            tvStatus.setMaxLines(1);
            tvStatus.setText(prefs.getString("status", ""));
            col.addView(tvStatus);

            root.addView(col);
            root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> {
                try {
                    int[] loc = new int[2];
                    v.getLocationOnScreen(loc);
                    ovL = loc[0]; ovT = loc[1];
                    ovR = loc[0] + (r - l); ovB = loc[1] + (b - t);
                } catch (Exception ignored) {}
            });

            TextView close = new TextView(this);
            close.setText("✕");
            close.setTextColor(0xFF94A3B8);
            close.setTextSize(14);
            close.setGravity(Gravity.CENTER);
            close.setMinimumWidth(dp(38));
            close.setMinimumHeight(dp(38));
            close.setPadding(dp(8), dp(6), dp(8), dp(6));
            FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.END);
            root.addView(close, clp);
            // Stop only on long-press so accidentally touching ✕ while dragging/playing cannot kill the service.
            close.setOnClickListener(v -> Toast.makeText(this, "বন্ধ করতে ✕ চেপে ধরে রাখুন", Toast.LENGTH_SHORT).show());
            close.setOnLongClickListener(v -> {
                setStatus("বন্ধ হচ্ছে…");
                stopSelf();
                return true;
            });

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = clampInt(prefs.getInt("ov_x", dp(10)), 0, Math.max(0, dm.widthPixels - dp(80)));
            lp.y = clampInt(prefs.getInt("ov_y", dp(72)), 0, Math.max(0, dm.heightPixels - dp(60)));
            overlayLp = lp;

            root.setOnTouchListener(new View.OnTouchListener() {
                float downRawX, downRawY;
                int startX, startY;
                boolean moved;
                long downAt;
                @Override
                public boolean onTouch(View v, MotionEvent ev) {
                    switch (ev.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            downRawX = ev.getRawX(); downRawY = ev.getRawY();
                            startX = lp.x; startY = lp.y; moved = false;
                            downAt = ev.getEventTime();
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            int dx = (int) (ev.getRawX() - downRawX);
                            int dy = (int) (ev.getRawY() - downRawY);
                            if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) moved = true;
                            if (moved) {
                                android.util.DisplayMetrics cur = getResources().getDisplayMetrics();
                                lp.x = clampInt(startX + dx, 0, Math.max(0, cur.widthPixels - dp(60)));
                                lp.y = clampInt(startY + dy, 0, Math.max(0, cur.heightPixels - dp(48)));
                                try { if (wm != null && overlay != null) wm.updateViewLayout(overlay, lp); } catch (Exception ignored) {}
                            }
                            return true;
                        case MotionEvent.ACTION_UP:
                            if (moved) {
                                prefs.edit().putInt("ov_x", lp.x).putInt("ov_y", lp.y).apply();
                            } else if ((ev.getEventTime() - downAt) < 350) {
                                overlayExpanded = !overlayExpanded;
                                applyOverlayStyle();
                            }
                            return true;
                        default:
                            return true;
                    }
                }
            });

            overlay = root;
            applyOverlayStyle();
            wm.addView(overlay, lp);
        } catch (Exception e) {
            Log.w(TAG, "overlay failed: " + e);
        }
    }

    private void removeOverlay() {
        try {
            if (wm != null && overlay != null) wm.removeView(overlay);
        } catch (Exception ignored) {}
        overlay = null;
        overlayLp = null;
        overlayBg = null;
        tvText = null;
        tvStatus = null;
    }

    private int dp(int v) { return Math.round(getResources().getDisplayMetrics().density * v); }

    // ---------------------------------------------------------------- notification

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel chn = new NotificationChannel(CHANNEL_ID, "VN বাংলা ভয়েস", NotificationManager.IMPORTANCE_LOW);
        chn.setShowBadge(false);
        if (nm != null) nm.createNotificationChannel(chn);

        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stopPi = PendingIntent.getService(this, 1,
                new Intent(this, CaptureService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification.Action stopAction = new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat), "বন্ধ", stopPi).build();
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("VN বাংলা ভয়েস চলছে")
                .setContentText("গেমের ডায়ালগ বাংলায় শোনাচ্ছে")
                .setOngoing(true)
                .setContentIntent(pi)
                .addAction(stopAction)
                .build();
    }
}
