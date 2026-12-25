package com.antigem.vnbn;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQ_CAP = 1001;
    private static final int REQ_NOTIF = 1002;
    private static final String[] ALL_VOICES = {
            "Kore", "Aoede", "Leda", "Zephyr", "Despina", "Ernesta", "Callirrhoe", "Autonoe",
            "Erinome", "Gacrux", "Vindemiatrix", "Puck", "Fenrir", "Charon", "Umbriel",
            "Algenib", "Orus", "Enceladus", "Alnilam", "Schedar", "Achird", "Algieba",
            "Achernar", "Zubenelgenubi", "Sadachbia", "Sadaltager"
    };

    private SharedPreferences prefs;
    private EditText keyEt;
    private boolean keyVisible = false;
    private TextView statusDot;
    private ObjectAnimator pulseAnim;
    private TextView statusTv;
    private TextView timingTv;
    private TextView liveBadge;
    private TextView testResultTv;
    private TextView testBtn;
    private boolean testing = false;

    // Permission dashboard pills
    private TextView permOverlayState, permA11yState, permBattState, permNotifState;

    // Dialogue area controls
    private VoiceUi.DialoguePreviewView previewView;
    private TextView[] presetChips = new TextView[4];
    private SeekBar seekY1, seekY2;
    private TextView y1ValTv, y2ValTv;
    private boolean updatingSliders = false;

    // Overlay controls
    private TextView[] ovSizeChips = new TextView[3];
    private TextView ovOpacityVal;

    private LinearLayout rosterBox;
    private LinearLayout historyBox;
    private boolean pendingStart = false;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Runnable statusPoll = new Runnable() {
        @Override
        public void run() {
            updateLiveStatus();
            handler.postDelayed(this, 900);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(CaptureService.PREFS, MODE_PRIVATE);
        if (!CaptureService.alive && prefs.getBoolean("running", false)) {
            prefs.edit().putBoolean("running", false).putString("status", "বন্ধ করা হলো").apply();
        }
        getWindow().setStatusBarColor(VoiceUi.BG);
        getWindow().setNavigationBarColor(VoiceUi.BG);
        buildUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPermissions();
        refreshRoster();
        refreshHistory();
        handler.removeCallbacks(statusPoll);
        handler.post(statusPoll);
        if (pendingStart && Settings.canDrawOverlays(this)) {
            pendingStart = false;
            launchCapture();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(statusPoll);
        if (pulseAnim != null) { pulseAnim.cancel(); pulseAnim = null; }
    }

    @Override
    protected void onDestroy() {
        ApiTester.stopActive();
        super.onDestroy();
    }

    // ------------------------------------------------------------- live status

    private void updateLiveStatus() {
        if (statusTv == null) return;
        boolean running = CaptureService.alive && prefs.getBoolean("running", false);
        String st = prefs.getString("status", "");
        if (!running && st != null && (st.startsWith("শুনছি") || st.startsWith("লেখা পড়ছি") || st.startsWith("🔊") || "বন্ধ হচ্ছে…".equals(st))) {
            st = "প্রস্তুত — শুরু করতে নিচের বাটন চাপুন";
        }
        if (st != null) {
            String lowSt = st.toLowerCase(Locale.ROOT);
            if (lowSt.contains("http ") || lowSt.contains("quota") || lowSt.contains("timed out")
                    || lowSt.contains("failed to connect") || lowSt.contains("unable to resolve")
                    || lowSt.contains("resource_exhausted") || lowSt.contains("সংযোগ হয়নি")) {
                st = "একটু অপেক্ষা — আবার চেষ্টা করছি…";
            }
        }
        statusTv.setText((running ? "চলছে" : "বন্ধ") + (st == null || st.isEmpty() ? "" : " · " + st));
        if (statusDot != null) {
            statusDot.setBackground(VoiceUi.roundRect(running ? VoiceUi.GREEN : VoiceUi.TEXT_MUTED, 0, 0, dp(99)));
            if (running) {
                if (pulseAnim == null || !pulseAnim.isRunning()) {
                    pulseAnim = ObjectAnimator.ofFloat(statusDot, View.ALPHA, 1f, 0.35f);
                    pulseAnim.setDuration(750);
                    pulseAnim.setRepeatMode(ValueAnimator.REVERSE);
                    pulseAnim.setRepeatCount(ValueAnimator.INFINITE);
                    pulseAnim.start();
                }
            } else {
                if (pulseAnim != null) { pulseAnim.cancel(); pulseAnim = null; }
                statusDot.setAlpha(1f);
            }
        }
        if (liveBadge != null) {
            liveBadge.setText(running ? "LIVE ACTIVE" : "STANDBY");
            liveBadge.setTextColor(running ? VoiceUi.GREEN : VoiceUi.TEXT_SEC);
            liveBadge.setBackground(VoiceUi.roundRect(
                    running ? VoiceUi.GREEN_DIM : VoiceUi.CARD_ALT,
                    running ? 0x6610B981 : VoiceUi.BORDER, dp(1), dp(999)));
        }
        if (timingTv != null) {
            String tm = prefs.getString("last_timing", "");
            String clean = cleanTimingDisplay(tm);
            if (clean.isEmpty()) {
                timingTv.setVisibility(View.GONE);
            } else {
                timingTv.setVisibility(View.VISIBLE);
                timingTv.setText("⏱ " + clean);
            }
        }
    }

    private String cleanTimingDisplay(String tm) {
        if (tm == null || tm.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        boolean skip = false;
        for (String tok : tm.split(" ")) {
            if (tok.isEmpty()) continue;
            if (skip) {
                if (tok.endsWith(";")) { skip = false; continue; }
                if (!tok.contains("=")) continue;
                skip = false;
            }
            int bang = tok.indexOf('!');
            if (bang >= 0) {
                out.append(tok.substring(0, bang + 1)).append(' ');
                skip = true;
                continue;
            }
            if (tok.startsWith("liveFail[") || tok.startsWith("streamFail[") || tok.startsWith("plainFail[")) {
                int close = tok.indexOf(']');
                out.append(close >= 0 ? tok.substring(0, close + 1) : tok).append(' ');
                if (close >= 0 && tok.indexOf('=', close) >= 0) skip = true;
                continue;
            }
            out.append(tok).append(' ');
        }
        return out.toString().trim();
    }

    // ------------------------------------------------------------- UI builder

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(VoiceUi.BG);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int hPad = dp(16);
        root.setPadding(hPad, dp(16), hPad, dp(32));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bot = insets.getSystemWindowInsetBottom();
            v.setPadding(hPad, Math.max(dp(14), top + dp(10)), hPad, Math.max(dp(28), bot + dp(18)));
            return insets.consumeSystemWindowInsets();
        });
        sv.addView(root);

        root.addView(buildHeroCard());
        root.addView(buildActionBar());
        root.addView(buildPermissionCard());
        root.addView(buildApiKeyCard());
        root.addView(buildVoiceSpeedCard());
        root.addView(buildDialogueAreaCard());
        root.addView(buildOverlayControlCard());
        root.addView(buildRosterCard());
        root.addView(buildHistoryCard());

        TextView footer = VoiceUi.muted(this, "Live API (gemini-3.8-live) · Gemini 3.8 TTS · সব রঙের ডায়ালগ বক্সে কাজ করে", 11);
        footer.setGravity(Gravity.CENTER);
        footer.setTextColor(VoiceUi.TEXT_MUTED);
        footer.setPadding(0, dp(4), 0, dp(10));
        root.addView(footer);

        setContentView(sv);
    }

    private View buildHeroCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{0xFF191D3A, 0xFF111829, 0xFF0E1A2D});
        bg.setCornerRadius(dp(18));
        bg.setStroke(dp(1.2f), 0x668B5CF6);
        card.setBackground(bg);
        int p = dp(16);
        card.setPadding(p, p, p, p);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(12);
        card.setLayoutParams(clp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_launcher);
        icon.setContentDescription("VN বাংলা ভয়েস লোগো");
        icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
        icon.setBackground(VoiceUi.roundRect(0xFF0B1120, 0x6622D3EE, dp(1), dp(14)));
        icon.setClipToOutline(true);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(50), dp(50));
        ilp.rightMargin = dp(12);
        top.addView(icon, ilp);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("VN বাংলা ভয়েস");
        title.setTextColor(VoiceUi.TEXT);
        title.setTextSize(21);
        title.setTypeface(null, Typeface.BOLD);
        titles.addView(title);

        TextView sub = new TextView(this);
        sub.setText("রিয়েল-টাইম বাংলা গেমিং ভয়েস ডাবিং");
        sub.setTextColor(VoiceUi.TEXT_SEC);
        sub.setTextSize(12.5f);
        titles.addView(sub);
        top.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        liveBadge = VoiceUi.pill(this, "STANDBY", VoiceUi.CARD_ALT, VoiceUi.TEXT_SEC, VoiceUi.BORDER);
        top.addView(liveBadge);
        card.addView(top);

        // Status row
        LinearLayout stRow = new LinearLayout(this);
        stRow.setOrientation(LinearLayout.HORIZONTAL);
        stRow.setGravity(Gravity.CENTER_VERTICAL);
        stRow.setBackground(VoiceUi.roundRect(0x88090D16, VoiceUi.BORDER, dp(1), dp(10)));
        stRow.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srlp.topMargin = dp(12);
        stRow.setLayoutParams(srlp);

        statusDot = new TextView(this);
        statusDot.setBackground(VoiceUi.roundRect(VoiceUi.TEXT_MUTED, 0, 0, dp(99)));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(9), dp(9));
        dlp.rightMargin = dp(9);
        stRow.addView(statusDot, dlp);

        statusTv = new TextView(this);
        statusTv.setText("বন্ধ");
        statusTv.setTextColor(VoiceUi.TEXT);
        statusTv.setTextSize(12.5f);
        statusTv.setMaxLines(2);
        stRow.addView(statusTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(stRow);

        timingTv = new TextView(this);
        timingTv.setTextColor(VoiceUi.CYAN);
        timingTv.setTextSize(11);
        timingTv.setTypeface(Typeface.MONOSPACE);
        timingTv.setPadding(dp(4), dp(8), dp(4), 0);
        timingTv.setVisibility(View.GONE);
        card.addView(timingTv);

        return card;
    }

    private View buildActionBar() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(12);
        row.setLayoutParams(rlp);

        TextView startBtn = VoiceUi.actionButton(this, "▶  স্ক্রিন শেয়ার শুরু করুন",
                VoiceUi.VIOLET, 0xFF0EA5E9, 0xFFFFFFFF, 0x6622D3EE);
        startBtn.setOnClickListener(v -> onStartClick());
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.55f);
        slp.rightMargin = dp(8);
        row.addView(startBtn, slp);

        TextView stopBtn = VoiceUi.outlineButton(this, "■  বন্ধ", VoiceUi.ROSE, VoiceUi.ROSE_DIM, 0x66F43F5E);
        stopBtn.setOnClickListener(v -> {
            stopService(new Intent(this, CaptureService.class));
            ApiTester.stopActive();
            prefs.edit().putBoolean("running", false).putString("status", "বন্ধ করা হলো").apply();
            updateLiveStatus();
            Toast.makeText(this, "বন্ধ করা হলো", Toast.LENGTH_SHORT).show();
        });
        row.addView(stopBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.72f));
        return row;
    }

    private View buildPermissionCard() {
        LinearLayout card = VoiceUi.card(this);
        card.addView(VoiceUi.cardHeader(this, "🛡️", "পারমিশন ড্যাশবোর্ড", "লাইভ", VoiceUi.CYAN));

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        permOverlayState = addPermTile(row1, "ওভারলে", "অন্য অ্যাপের উপরে", () -> {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {}
        }, true);
        permA11yState = addPermTile(row1, "ফাস্ট মোড", "Accessibility (Native)", () -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                Toast.makeText(this, "তালিকায় “VN বাংলা ভয়েস ফাস্ট মোড” চালু করুন", Toast.LENGTH_LONG).show();
            } catch (Exception ignored) {}
        }, false);
        card.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r2lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r2lp.topMargin = dp(8);
        row2.setLayoutParams(r2lp);
        permBattState = addPermTile(row2, "ব্যাটারি", "ব্যাকগ্রাউন্ড সক্রিয়", this::openBatterySettings, true);
        permNotifState = addPermTile(row2, "নোটিফিকেশন", "সার্ভিস স্ট্যাটাস", this::requestNotifPermission, false);
        card.addView(row2);

        return card;
    }

    private TextView addPermTile(LinearLayout row, String title, String sub, Runnable onClick, boolean addEndMargin) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setBackground(VoiceUi.rippleRect(VoiceUi.CARD_ALT, VoiceUi.BORDER, dp(1), dp(12), 0x3322D3EE));
        tile.setPadding(dp(11), dp(10), dp(11), dp(10));
        tile.setMinimumHeight(dp(64));
        tile.setClickable(true);
        tile.setFocusable(true);
        tile.setOnClickListener(v -> onClick.run());

        TextView stateTv = new TextView(this);
        stateTv.setTextSize(11);
        stateTv.setTypeface(null, Typeface.BOLD);
        tile.addView(stateTv);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(VoiceUi.TEXT);
        t.setTextSize(13.5f);
        t.setTypeface(null, Typeface.BOLD);
        t.setPadding(0, dp(3), 0, 0);
        tile.addView(t);

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(VoiceUi.TEXT_MUTED);
        s.setTextSize(10.5f);
        tile.addView(s);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (addEndMargin) lp.rightMargin = dp(8);
        row.addView(tile, lp);
        return stateTv;
    }

    private void setPermState(TextView tv, boolean ok, String okText, String offText) {
        if (tv == null) return;
        tv.setText(ok ? "● " + okText : "● " + offText);
        tv.setTextColor(ok ? VoiceUi.GREEN : VoiceUi.AMBER);
    }

    private boolean isAccessibilityEnabled() {
        try {
            String enabled = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null || enabled.isEmpty()) return false;
            ComponentName mine = new ComponentName(this, VnAccessibilityService.class);
            String flat = mine.flattenToString();
            String shortFlat = mine.flattenToShortString();
            for (String s : enabled.split(":")) {
                if (s.equalsIgnoreCase(flat) || s.equalsIgnoreCase(shortFlat)
                        || s.contains(VnAccessibilityService.class.getSimpleName())) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private boolean isNotifGranted() {
        if (Build.VERSION.SDK_INT < 33) return true;
        return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestNotifPermission() {
        if (Build.VERSION.SDK_INT >= 33 && !isNotifGranted()) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        } else {
            Toast.makeText(this, "নোটিফিকেশন অনুমতি আগেই চালু আছে ✓", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIF) refreshPermissions();
    }

    private void refreshPermissions() {
        boolean ov = Settings.canDrawOverlays(this);
        boolean a11y = isAccessibilityEnabled();
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean batt = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        boolean notif = isNotifGranted();
        setPermState(permOverlayState, ov, "চালু", "দরকার");
        setPermState(permA11yState, a11y, "চালু", "ঐচ্ছিক");
        setPermState(permBattState, batt, "আনরেস্ট্রিক্টেড", "সীমিত");
        setPermState(permNotifState, notif, "চালু", "অনুমতি দিন");
    }

    private View buildApiKeyCard() {
        LinearLayout card = VoiceUi.card(this);
        card.addView(VoiceUi.cardHeader(this, "🔑", "Gemini API Key ও লাইভ টেস্ট", "প্রাইভেট", VoiceUi.VIOLET));

        LinearLayout inputRow = new LinearLayout(this);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        inputRow.setBackground(VoiceUi.roundRect(VoiceUi.INPUT, VoiceUi.BORDER_STRONG, dp(1), dp(12)));
        inputRow.setPadding(dp(12), dp(2), dp(4), dp(2));

        keyEt = new EditText(this);
        keyEt.setHint("AI Studio থেকে নেওয়া API key বসান");
        keyEt.setHintTextColor(VoiceUi.TEXT_MUTED);
        keyEt.setTextColor(VoiceUi.TEXT);
        keyEt.setTextSize(13.5f);
        keyEt.setBackground(null);
        keyEt.setSingleLine(true);
        keyEt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyEt.setMinimumHeight(dp(48));
        keyEt.setText(prefs.getString("api_key", ""));
        keyEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                prefs.edit().putString("api_key", s.toString().trim()).apply();
            }
        });
        inputRow.addView(keyEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView toggle = new TextView(this);
        toggle.setText("👁");
        toggle.setTextSize(16);
        toggle.setGravity(Gravity.CENTER);
        toggle.setMinimumWidth(dp(48));
        toggle.setMinimumHeight(dp(48));
        toggle.setClickable(true);
        toggle.setContentDescription("API key দেখুন বা লুকান");
        toggle.setOnClickListener(v -> {
            keyVisible = !keyVisible;
            int sel = keyEt.getSelectionStart();
            keyEt.setInputType(keyVisible
                    ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
                    : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
            keyEt.setSelection(Math.max(0, Math.min(sel, keyEt.getText().length())));
            toggle.setAlpha(keyVisible ? 1f : 0.6f);
        });
        inputRow.addView(toggle);
        card.addView(inputRow);

        TextView note = VoiceUi.muted(this, "Key শুধু এই অ্যাপের প্রাইভেট স্টোরেজে থাকে।", 11);
        note.setTextColor(VoiceUi.TEXT_MUTED);
        note.setPadding(dp(2), dp(6), 0, dp(10));
        card.addView(note);

        testBtn = VoiceUi.outlineButton(this, "⚡  কী ও ভয়েস টেস্ট করুন", VoiceUi.CYAN, VoiceUi.CYAN_DIM, 0x6622D3EE);
        testBtn.setOnClickListener(v -> onTestClick());
        card.addView(testBtn);

        testResultTv = new TextView(this);
        testResultTv.setTextSize(12);
        testResultTv.setLineSpacing(dp(2), 1.25f);
        testResultTv.setPadding(dp(12), dp(9), dp(12), dp(9));
        testResultTv.setVisibility(View.GONE);
        LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trlp.topMargin = dp(8);
        testResultTv.setLayoutParams(trlp);
        card.addView(testResultTv);

        return card;
    }

    private void onTestClick() {
        if (testing) {
            ApiTester.stopActive();
            testing = false;
            testBtn.setText("⚡  কী ও ভয়েস টেস্ট করুন");
            return;
        }
        String key = keyEt.getText().toString().trim();
        if (key.isEmpty()) {
            Toast.makeText(this, "আগে Gemini API key বসান", Toast.LENGTH_SHORT).show();
            return;
        }
        testing = true;
        testBtn.setText("■  টেস্ট বন্ধ করুন");
        testResultTv.setVisibility(View.VISIBLE);
        testResultTv.setTextColor(VoiceUi.CYAN);
        testResultTv.setBackground(VoiceUi.roundRect(VoiceUi.CARD_ALT, VoiceUi.BORDER_STRONG, dp(1), dp(10)));
        testResultTv.setText("সংযোগ পরীক্ষা হচ্ছে…");
        String voice = prefs.getString("voice_female", "Kore");
        float speed = getSpeedPref();
        ApiTester.runFullTest(this, key, voice, speed, new ApiTester.Callback() {
            @Override public void onProgress(String msg) {
                if (testResultTv != null) testResultTv.setText("⏳ " + msg);
            }
            @Override public void onDone(boolean ok, String summary) {
                testing = false;
                if (testBtn != null) testBtn.setText("⚡  কী ও ভয়েস টেস্ট করুন");
                if (testResultTv != null) {
                    testResultTv.setText(summary);
                    testResultTv.setTextColor(ok ? VoiceUi.GREEN : VoiceUi.ROSE);
                    testResultTv.setBackground(VoiceUi.roundRect(
                            ok ? VoiceUi.GREEN_DIM : VoiceUi.ROSE_DIM,
                            ok ? 0x5510B981 : 0x55F43F5E, dp(1), dp(10)));
                }
            }
        });
    }

    private View buildVoiceSpeedCard() {
        LinearLayout card = VoiceUi.card(this);
        card.addView(VoiceUi.cardHeader(this, "🎙️", "ডিফল্ট ভয়েস ও গতি", null, 0));

        LinearLayout vRow = new LinearLayout(this);
        vRow.setOrientation(LinearLayout.HORIZONTAL);
        vRow.addView(labeledSpinner("মেয়ে চরিত্র", CaptureService.FEMALE_VOICES,
                prefs.getString("voice_female", "Kore"),
                v -> prefs.edit().putString("voice_female", v).apply(), true));
        vRow.addView(labeledSpinner("ছেলে চরিত্র", CaptureService.MALE_VOICES,
                prefs.getString("voice_male", "Puck"),
                v -> prefs.edit().putString("voice_male", v).apply(), false));
        card.addView(vRow);

        // Speed slider (0.75x - 1.50x in 0.05x steps -> 0..15)
        float curSpd = getSpeedPref();
        LinearLayout spHead = new LinearLayout(this);
        spHead.setOrientation(LinearLayout.HORIZONTAL);
        spHead.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams shlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        shlp.topMargin = dp(12);
        spHead.setLayoutParams(shlp);

        TextView spLbl = new TextView(this);
        spLbl.setText("ভয়েসের গতি (লাইভ প্রয়োগ হয়)");
        spLbl.setTextColor(VoiceUi.TEXT_SEC);
        spLbl.setTextSize(12.5f);
        spHead.addView(spLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView spVal = VoiceUi.pill(this, String.format(Locale.US, "%.2f×", curSpd),
                VoiceUi.CYAN_DIM, VoiceUi.CYAN, 0x5522D3EE);
        spHead.addView(spVal);
        card.addView(spHead);

        SeekBar sb = new SeekBar(this);
        sb.setMax(15);
        sb.setProgress(Math.max(0, Math.min(15, Math.round((curSpd - 0.75f) / 0.05f))));
        sb.setProgressTintList(ColorStateList.valueOf(VoiceUi.CYAN));
        sb.setThumbTintList(ColorStateList.valueOf(VoiceUi.CYAN));
        sb.setPadding(dp(8), dp(10), dp(8), dp(6));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int p, boolean fromUser) {
                float val = 0.75f + p * 0.05f;
                spVal.setText(String.format(Locale.US, "%.2f×", val));
                if (fromUser) prefs.edit().putFloat("voice_speed", val).apply();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        card.addView(sb);

        return card;
    }

    private LinearLayout labeledSpinner(String labelText, String[] voices, String selected, OnVoice cb, boolean endMargin) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView lbl = new TextView(this);
        lbl.setText(labelText);
        lbl.setTextColor(VoiceUi.TEXT_SEC);
        lbl.setTextSize(11.5f);
        lbl.setPadding(dp(2), 0, 0, dp(4));
        col.addView(lbl);

        Spinner sp = voiceSpinner(voices, selected, cb);
        sp.setBackground(VoiceUi.roundRect(VoiceUi.INPUT, VoiceUi.BORDER_STRONG, dp(1), dp(10)));
        sp.setMinimumHeight(dp(48));
        sp.setPadding(dp(10), dp(4), dp(10), dp(4));
        col.addView(sp);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (endMargin) lp.rightMargin = dp(8);
        col.setLayoutParams(lp);
        return col;
    }

    private View buildDialogueAreaCard() {
        LinearLayout card = VoiceUi.card(this);
        card.addView(VoiceUi.cardHeader(this, "🎯", "ডায়ালগ এরিয়া ও ডিটেকশন", "সব রঙ", VoiceUi.GREEN));

        previewView = new VoiceUi.DialoguePreviewView(this);
        card.addView(previewView);

        String[] names = {"নিচের অংশ", "মাঝখান-নিচ", "বড় বক্স", "কাস্টম"};
        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams crlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crlp.topMargin = dp(8);
        chipRow.setLayoutParams(crlp);

        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            TextView ch = VoiceUi.chip(this, names[i], false);
            ch.setOnClickListener(v -> applyPreset(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < names.length - 1) lp.rightMargin = dp(6);
            chipRow.addView(ch, lp);
            presetChips[i] = ch;
        }
        card.addView(chipRow);

        // Y1 & Y2 sliders
        y1ValTv = new TextView(this);
        seekY1 = addRangeRow(card, "উপরের সীমা (Top)", y1ValTv, 30, 80);
        y2ValTv = new TextView(this);
        seekY2 = addRangeRow(card, "নিচের সীমা (Bottom)", y2ValTv, 60, 100);

        SeekBar.OnSeekBarChangeListener listener = new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int p, boolean fromUser) {
                if (updatingSliders || !fromUser) return;
                int y1p = 30 + seekY1.getProgress();
                int y2p = 60 + seekY2.getProgress();
                if (y2p < y1p + 14) {
                    if (bar == seekY1) y1p = Math.max(30, y2p - 14);
                    else y2p = Math.min(100, y1p + 14);
                }
                float y1 = y1p / 100f;
                float y2 = y2p / 100f;
                saveRegion(3, y1, y2);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        };
        seekY1.setOnSeekBarChangeListener(listener);
        seekY2.setOnSeekBarChangeListener(listener);

        syncRegionUi();

        TextView tip = VoiceUi.muted(this, "কালো, সাদা, গোলাপি, নীল বা স্বচ্ছ — যেকোনো রঙের ডায়ালগ বক্সে কনট্রাস্ট-ভিত্তিক ডিটেকশন কাজ করে।", 11);
        tip.setTextColor(VoiceUi.TEXT_MUTED);
        tip.setPadding(dp(2), dp(6), 0, 0);
        card.addView(tip);
        return card;
    }

    private SeekBar addRangeRow(LinearLayout parent, String label, TextView valTv, int minPct, int maxPct) {
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(8);
        head.setLayoutParams(hlp);
        TextView lbl = new TextView(this);
        lbl.setText(label);
        lbl.setTextColor(VoiceUi.TEXT_SEC);
        lbl.setTextSize(12);
        head.addView(lbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        valTv.setTextColor(VoiceUi.CYAN);
        valTv.setTextSize(12);
        valTv.setTypeface(null, Typeface.BOLD);
        head.addView(valTv);
        parent.addView(head);

        SeekBar sb = new SeekBar(this);
        sb.setMax(maxPct - minPct);
        sb.setProgressTintList(ColorStateList.valueOf(VoiceUi.VIOLET));
        sb.setThumbTintList(ColorStateList.valueOf(VoiceUi.CYAN));
        sb.setPadding(dp(8), dp(6), dp(8), dp(4));
        parent.addView(sb);
        return sb;
    }

    private void applyPreset(int idx) {
        if (idx == 0) saveRegion(0, 0.55f, 1.00f);
        else if (idx == 1) saveRegion(1, 0.48f, 0.95f);
        else if (idx == 2) saveRegion(2, 0.40f, 1.00f);
        else {
            prefs.edit().putInt("crop_preset", 3).apply();
            syncRegionUi();
        }
    }

    private void saveRegion(int preset, float y1, float y2) {
        float by1 = Math.min(y2 - 0.06f, y1 + 0.03f);
        float by2 = Math.max(by1 + 0.06f, y2 - 0.03f);
        prefs.edit()
                .putInt("crop_preset", preset)
                .putFloat("crop_y1", y1)
                .putFloat("crop_y2", y2)
                .putFloat("band_y1", by1)
                .putFloat("band_y2", by2)
                .apply();
        syncRegionUi();
    }

    private void syncRegionUi() {
        int preset = prefs.getInt("crop_preset", 0);
        float y1 = prefs.getFloat("crop_y1", 0.55f);
        float y2 = prefs.getFloat("crop_y2", 1.00f);
        float x1 = prefs.getFloat("crop_x1", 0.12f);
        float x2 = prefs.getFloat("crop_x2", 0.985f);
        if (previewView != null) previewView.setRegion(x1, x2, y1, y2);
        for (int i = 0; i < presetChips.length; i++) {
            if (presetChips[i] != null) VoiceUi.styleChip(this, presetChips[i], i == preset);
        }
        updatingSliders = true;
        int y1p = Math.max(30, Math.min(80, Math.round(y1 * 100)));
        int y2p = Math.max(60, Math.min(100, Math.round(y2 * 100)));
        if (seekY1 != null) seekY1.setProgress(y1p - 30);
        if (seekY2 != null) seekY2.setProgress(y2p - 60);
        if (y1ValTv != null) y1ValTv.setText(y1p + "%");
        if (y2ValTv != null) y2ValTv.setText(y2p + "%");
        updatingSliders = false;
    }

    private View buildOverlayControlCard() {
        LinearLayout card = VoiceUi.card(this);
        card.addView(VoiceUi.cardHeader(this, "💬", "ভাসমান ওভারলে কন্ট্রোল", "লাইভ", VoiceUi.VIOLET));

        TextView lbl = new TextView(this);
        lbl.setText("লেখার সাইজ");
        lbl.setTextColor(VoiceUi.TEXT_SEC);
        lbl.setTextSize(12);
        lbl.setPadding(dp(2), 0, 0, dp(6));
        card.addView(lbl);

        String[] szNames = {"ছোট", "মাঝারি", "বড়"};
        int curSz = prefs.getInt("overlay_size", 1);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView ch = VoiceUi.chip(this, szNames[i], i == curSz);
            ch.setOnClickListener(v -> {
                prefs.edit().putInt("overlay_size", idx).apply();
                for (int j = 0; j < 3; j++) VoiceUi.styleChip(this, ovSizeChips[j], j == idx);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < 2) lp.rightMargin = dp(8);
            row.addView(ch, lp);
            ovSizeChips[i] = ch;
        }
        card.addView(row);

        int opPct = prefs.getInt("overlay_opacity", 88);
        LinearLayout opHead = new LinearLayout(this);
        opHead.setOrientation(LinearLayout.HORIZONTAL);
        opHead.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ohlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ohlp.topMargin = dp(12);
        opHead.setLayoutParams(ohlp);

        TextView opLbl = new TextView(this);
        opLbl.setText("ব্যাকগ্রাউন্ড স্বচ্ছতা");
        opLbl.setTextColor(VoiceUi.TEXT_SEC);
        opLbl.setTextSize(12);
        opHead.addView(opLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ovOpacityVal = VoiceUi.pill(this, opPct + "%", VoiceUi.VIOLET_DIM, VoiceUi.TEXT, 0x558B5CF6);
        opHead.addView(ovOpacityVal);
        card.addView(opHead);

        SeekBar opSb = new SeekBar(this);
        opSb.setMax(45); // 55..100
        opSb.setProgress(Math.max(0, Math.min(45, opPct - 55)));
        opSb.setProgressTintList(ColorStateList.valueOf(VoiceUi.VIOLET));
        opSb.setThumbTintList(ColorStateList.valueOf(VoiceUi.CYAN));
        opSb.setPadding(dp(8), dp(8), dp(8), dp(4));
        opSb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int p, boolean fromUser) {
                int v = 55 + p;
                ovOpacityVal.setText(v + "%");
                if (fromUser) prefs.edit().putInt("overlay_opacity", v).apply();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        card.addView(opSb);

        return card;
    }

    private View buildRosterCard() {
        LinearLayout card = VoiceUi.card(this);
        LinearLayout head = VoiceUi.cardHeader(this, "🎭", "ক্যারেক্টার অনুযায়ী ভয়েস", null, 0);
        TextView clearBtn = VoiceUi.pill(this, "সব রিসেট", VoiceUi.CARD_ALT, VoiceUi.TEXT_SEC, VoiceUi.BORDER);
        clearBtn.setOnClickListener(v -> {
            prefs.edit().putString("roster3", "{}").apply();
            refreshRoster();
            Toast.makeText(this, "ক্যারেক্টার ভয়েস রিসেট করা হয়েছে", Toast.LENGTH_SHORT).show();
        });
        head.addView(clearBtn);
        card.addView(head);

        rosterBox = new LinearLayout(this);
        rosterBox.setOrientation(LinearLayout.VERTICAL);
        card.addView(rosterBox);
        return card;
    }

    private View buildHistoryCard() {
        LinearLayout card = VoiceUi.card(this);
        LinearLayout head = VoiceUi.cardHeader(this, "📜", "সাম্প্রতিক ডায়ালগ", null, 0);
        TextView clearBtn = VoiceUi.pill(this, "মুছুন", VoiceUi.ROSE_DIM, VoiceUi.ROSE, 0x44F43F5E);
        clearBtn.setOnClickListener(v -> {
            prefs.edit().putString("history", "[]").apply();
            refreshHistory();
            Toast.makeText(this, "হিস্ট্রি মুছে ফেলা হয়েছে", Toast.LENGTH_SHORT).show();
        });
        head.addView(clearBtn);
        card.addView(head);

        historyBox = new LinearLayout(this);
        historyBox.setOrientation(LinearLayout.VERTICAL);
        card.addView(historyBox);
        return card;
    }

    // ------------------------------------------------------------- voice roster & history

    private interface OnVoice { void onVoice(String v); }

    private Spinner voiceSpinner(String[] voices, String selected, OnVoice cb) {
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, voices) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextColor(VoiceUi.TEXT);
                tv.setTextSize(13);
                tv.setPadding(dp(4), dp(8), dp(4), dp(8));
                return tv;
            }
            @Override public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
                tv.setTextColor(VoiceUi.TEXT);
                tv.setBackgroundColor(VoiceUi.CARD_ALT);
                tv.setTextSize(13.5f);
                tv.setPadding(dp(14), dp(12), dp(14), dp(12));
                return tv;
            }
        };
        sp.setAdapter(ad);
        sp.setPopupBackgroundDrawable(VoiceUi.roundRect(VoiceUi.CARD_ALT, VoiceUi.BORDER_STRONG, dp(1), dp(10)));
        for (int i = 0; i < voices.length; i++) {
            if (voices[i].equals(selected)) { sp.setSelection(i, false); break; }
        }
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            boolean init = true;
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (init) { init = false; return; }
                cb.onVoice(voices[pos]);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        return sp;
    }

    private void refreshRoster() {
        if (rosterBox == null) return;
        rosterBox.removeAllViews();
        JSONObject roster;
        try { roster = new JSONObject(prefs.getString("roster3", "{}")); } catch (Exception e) { roster = new JSONObject(); }
        if (roster.length() == 0) {
            TextView empty = VoiceUi.muted(this, "এখনো কোনো ক্যারেক্টার লক হয়নি। গেমে কথা শোনার পর নামগুলো এখানে আসবে, তখন ভয়েস বদলাতে বা রিসেট করতে পারবেন।", 12);
            empty.setTextColor(VoiceUi.TEXT_MUTED);
            rosterBox.addView(empty);
            return;
        }
        List<String> names = new ArrayList<>();
        for (Iterator<String> it = roster.keys(); it.hasNext(); ) names.add(it.next());
        Collections.sort(names);
        for (String name : names) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(VoiceUi.roundRect(VoiceUi.CARD_ALT, VoiceUi.BORDER, dp(1), dp(12)));
            row.setPadding(dp(12), dp(6), dp(6), dp(6));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = dp(8);
            row.setLayoutParams(rlp);

            TextView tv = new TextView(this);
            tv.setText(name);
            tv.setTextColor(VoiceUi.TEXT);
            tv.setTextSize(13.5f);
            tv.setTypeface(null, Typeface.BOLD);
            row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            String cur = roster.optString(name, "Kore");
            Spinner sp = voiceSpinner(ALL_VOICES, cur, v -> {
                try {
                    JSONObject r = new JSONObject(prefs.getString("roster3", "{}"));
                    r.put(name, v);
                    prefs.edit().putString("roster3", r.toString()).apply();
                } catch (Exception ignored) {}
            });
            sp.setBackground(VoiceUi.roundRect(VoiceUi.INPUT, VoiceUi.BORDER_STRONG, dp(1), dp(8)));
            row.addView(sp, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView del = new TextView(this);
            del.setText("✕");
            del.setTextColor(VoiceUi.TEXT_MUTED);
            del.setTextSize(14);
            del.setGravity(Gravity.CENTER);
            del.setMinimumWidth(dp(48));
            del.setMinimumHeight(dp(48));
            del.setClickable(true);
            del.setOnClickListener(v -> {
                try {
                    JSONObject r = new JSONObject(prefs.getString("roster3", "{}"));
                    r.remove(name);
                    prefs.edit().putString("roster3", r.toString()).apply();
                    refreshRoster();
                } catch (Exception ignored) {}
            });
            row.addView(del);
            rosterBox.addView(row);
        }
    }

    private void refreshHistory() {
        if (historyBox == null) return;
        historyBox.removeAllViews();
        JSONArray arr;
        try { arr = new JSONArray(prefs.getString("history", "[]")); } catch (Exception e) { arr = new JSONArray(); }
        if (arr.length() == 0) {
            TextView empty = VoiceUi.muted(this, "এখনো কোনো ডায়ালগ শোনা হয়নি।", 12);
            empty.setTextColor(VoiceUi.TEXT_MUTED);
            historyBox.addView(empty);
            return;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            final String speaker = it.optString("speaker", "");
            final String orig = it.optString("original", "");
            final String bn = it.optString("bn", "");
            final String voice = it.optString("voice", "Kore");
            final String emotion = it.optString("emotion", "");
            final String style = it.optString("style", "");

            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setBackground(VoiceUi.roundRect(VoiceUi.CARD_ALT, VoiceUi.BORDER, dp(1), dp(12)));
            item.setPadding(dp(12), dp(10), dp(12), dp(10));
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ilp.bottomMargin = dp(8);
            item.setLayoutParams(ilp);

            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            TextView spk = new TextView(this);
            spk.setText((speaker.isEmpty() ? "বর্ণনা" : speaker) + " · " + voice
                    + (emotion.isEmpty() ? "" : " · " + emotion));
            spk.setTextColor(VoiceUi.CYAN);
            spk.setTextSize(11.5f);
            spk.setTypeface(null, Typeface.BOLD);
            top.addView(spk, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView replay = new TextView(this);
            replay.setText("🔊");
            replay.setTextSize(15);
            replay.setGravity(Gravity.CENTER);
            replay.setMinimumWidth(dp(48));
            replay.setMinimumHeight(dp(48));
            replay.setBackground(VoiceUi.rippleRect(VoiceUi.CYAN_DIM, 0x5522D3EE, dp(1), dp(9), 0x4422D3EE));
            replay.setClickable(true);
            replay.setContentDescription("আবার শুনুন");
            replay.setOnClickListener(v -> {
                String k = keyEt.getText().toString().trim();
                ApiTester.speakLine(this, k, voice, bn, style, getSpeedPref(), new ApiTester.Callback() {
                    @Override public void onProgress(String msg) {
                        Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
                    }
                    @Override public void onDone(boolean ok, String summary) {
                        if (!ok) Toast.makeText(MainActivity.this, summary, Toast.LENGTH_SHORT).show();
                    }
                });
            });
            top.addView(replay);
            item.addView(top);

            if (!orig.isEmpty()) {
                TextView origTv = new TextView(this);
                origTv.setText(orig);
                origTv.setTextColor(VoiceUi.TEXT_MUTED);
                origTv.setTextSize(12);
                origTv.setPadding(0, dp(3), 0, dp(2));
                item.addView(origTv);
            }
            TextView bnTv = new TextView(this);
            bnTv.setText(bn);
            bnTv.setTextColor(VoiceUi.TEXT);
            bnTv.setTextSize(13.5f);
            bnTv.setLineSpacing(dp(2), 1.2f);
            item.addView(bnTv);

            historyBox.addView(item);
        }
    }

    // ------------------------------------------------------------- start flow

    private float getSpeedPref() {
        float s = prefs.getFloat("voice_speed", 1.0f);
        if (Float.isNaN(s) || Float.isInfinite(s)) return 1.0f;
        return Math.max(0.75f, Math.min(1.50f, s));
    }

    private void openBatterySettings() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                Toast.makeText(this, "ব্যাটারি সীমাবদ্ধতা আগেই বন্ধ আছে ✓", Toast.LENGTH_SHORT).show();
                return;
            }
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
                Toast.makeText(this, "অ্যাপ সেটিংসে Battery → Unrestricted চালু করুন", Toast.LENGTH_LONG).show();
            } catch (Exception ignored) {}
        }
    }

    private void onStartClick() {
        if (keyEt.getText().toString().trim().isEmpty()) {
            Toast.makeText(this, "আগে Gemini API key বসান", Toast.LENGTH_LONG).show();
            return;
        }
        if (CaptureService.alive && prefs.getBoolean("running", false)) {
            Toast.makeText(this, "আগে থেকেই চলছে — গেমে ফিরে যান", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            pendingStart = true;
            Toast.makeText(this, "“অন্যান্য অ্যাপের উপরে দেখান” অনুমতি চালু করে ফিরে আসুন", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
            return;
        }
        launchCapture();
    }

    private void launchCapture() {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) return;
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAP);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAP) return;
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "স্ক্রিন শেয়ার অনুমতি দেওয়া হয়নি", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent si = new Intent(this, CaptureService.class)
                .putExtra("resultCode", resultCode)
                .putExtra("resultData", data);
        startForegroundService(si);
        prefs.edit().putBoolean("running", true).apply();
        updateLiveStatus();
        Toast.makeText(this, "চালু হচ্ছে… এখন গেম খুলুন (ল্যান্ডস্কেপে)", Toast.LENGTH_LONG).show();
    }

    private int dp(float v) { return VoiceUi.dp(this, v); }
}
