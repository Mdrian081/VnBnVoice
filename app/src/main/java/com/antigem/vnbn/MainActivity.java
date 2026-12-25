package com.antigem.vnbn;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

public class MainActivity extends Activity {
    private static final int REQ_CAP = 1001;
    private static final String[] ALL_VOICES = {"Kore", "Aoede", "Leda", "Zephyr", "Despina", "Ernesta", "Callirrhoe", "Autonoe", "Erinome", "Gacrux", "Vindemiatrix", "Puck", "Fenrir", "Charon", "Umbriel", "Algenib", "Orus", "Enceladus", "Alnilam", "Schedar", "Achird", "Algieba", "Achernar", "Zubenelgenubi", "Sadachbia", "Sadaltager"};

    private SharedPreferences prefs;
    private EditText keyEt;
    private TextView statusTv;
    private TextView timingTv;
    private LinearLayout rosterBox;
    private LinearLayout historyBox;
    private boolean pendingStart = false;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Runnable statusPoll = new Runnable() {
        @Override
        public void run() {
            if (statusTv != null) {
                boolean running = prefs.getBoolean("running", false);
                String st = prefs.getString("status", "");
                if (!running && st != null && (st.startsWith("শুনছি") || st.startsWith("লেখা পড়ছি") || st.startsWith("🔊") || "বন্ধ হচ্ছে…".equals(st))) {
                    st = "বন্ধ করা হলো";
                }
                // Never show raw network/server text (defense-in-depth for statuses saved by older builds).
                if (st != null) {
                    String lowSt = st.toLowerCase();
                    if (lowSt.contains("http ") || lowSt.contains("quota") || lowSt.contains("timed out")
                            || lowSt.contains("failed to connect") || lowSt.contains("unable to resolve")
                            || lowSt.contains("resource_exhausted") || lowSt.contains("সংযোগ হয়নি")) {
                        st = "একটু অপেক্ষা — আবার চেষ্টা করছি…";
                    }
                }
                statusTv.setText((running ? "● চলছে — " : "○ বন্ধ") + (st == null || st.isEmpty() ? "" : " — " + st));
                if (timingTv != null) {
                    String tm = prefs.getString("last_timing", "");
                    timingTv.setText(tm == null || tm.isEmpty() ? "" : "⏱ শেষ লাইন: " + cleanTimingDisplay(tm));
                }
            }
            handler.postDelayed(this, 1000);
        }
    };

    // Timing text must never show raw network/server messages (those stay in the service's internal trace).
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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(CaptureService.PREFS, MODE_PRIVATE);
        if (!CaptureService.alive && prefs.getBoolean("running", false)) {
            // The process was restarted (update/crash) without onDestroy; do not show a stale "running" state.
            prefs.edit().putBoolean("running", false).putString("status", "বন্ধ করা হলো").apply();
        }
        buildUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshRoster();
        refreshHistory();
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
    }

    // ------------------------------------------------------------- UI

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(18), dp(18), dp(28));
        sv.addView(root);

        TextView title = new TextView(this);
        title.setText("🎮 VN বাংলা ভয়েস");
        title.setTextSize(22);
        title.setTypeface(null, Typeface.BOLD);
        root.addView(title);

        TextView desc = new TextView(this);
        desc.setText("গেমের ইংরেজি ডায়ালগ স্ক্রিন শেয়ার দিয়ে নিজে পড়ে নেবে, তারপর বাংলায় বলে শোনাবে — আগে কে কথা বলছে (মেয়ে/ছেলে, জোয়ান/বুড়ো) শনাক্ত করে সেই অনুযায়ী ভয়েসে, লেখার আবেগ অনুযায়ী এক্সপ্রেশনসহ বাংলায় বলবে। কথা হয় Live API দিয়ে সাথে সাথে।\n\nকীভাবে:\n১) নিচে Gemini API key বসান (একবার)\n২) “স্ক্রিন শেয়ার শুরু করুন” চাপুন → সিস্টেমের প্রশ্নে “সম্পূর্ণ স্ক্রিন” / Entire screen বাছুন\n৩) গেম চালু করুন (ল্যান্ডস্কেপে)। টাইপ শেষে লেখা কিছুক্ষণ স্থির হলেই বাংলা ভয়েস শুনবেন।\n\nসার্ভিস যেন বারবার বন্ধ না হয়: নিচের “ব্যাটারি সীমাবদ্ধতা বন্ধ করুন” চাপুন। ফ্লোটিং বার্তার ✕ বন্ধ করতে ✕ চেপে ধরে রাখুন (ভুল ট্যাপে বন্ধ হবে না)।");
        desc.setTextSize(14);
        desc.setPadding(0, dp(8), 0, dp(12));
        root.addView(desc);

        // API key
        root.addView(sectionTitle("Gemini API key"));
        keyEt = new EditText(this);
        keyEt.setHint("AI Studio থেকে নেওয়া API key এখানে বসান");
        keyEt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyEt.setText(prefs.getString("api_key", ""));
        keyEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                prefs.edit().putString("api_key", s.toString().trim()).apply();
            }
        });
        root.addView(keyEt);
        TextView keyNote = new TextView(this);
        keyNote.setText("key শুধু এই অ্যাপের ভেতরে থাকে। চ্যাটে বা কোথাও পাঠাবেন না।");
        keyNote.setTextSize(12);
        keyNote.setTextColor(0xFF6B7280);
        root.addView(keyNote);

        // Buttons
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, dp(14), 0, dp(6));

        Button startBtn = new Button(this);
        startBtn.setText("▶ স্ক্রিন শেয়ার শুরু করুন");
        startBtn.setTextSize(15);
        startBtn.setOnClickListener(v -> onStartClick());
        btnRow.addView(startBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));

        Button stopBtn = new Button(this);
        stopBtn.setText("■ বন্ধ");
        stopBtn.setOnClickListener(v -> {
            stopService(new Intent(this, CaptureService.class));
            prefs.edit().putBoolean("running", false).apply();
            Toast.makeText(this, "বন্ধ করা হলো", Toast.LENGTH_SHORT).show();
        });
        btnRow.addView(stopBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.6f));
        root.addView(btnRow);

        statusTv = new TextView(this);
        statusTv.setText("○ বন্ধ");
        statusTv.setTextSize(13);
        statusTv.setTextColor(0xFF374151);
        root.addView(statusTv);

        timingTv = new TextView(this);
        timingTv.setTextSize(11);
        timingTv.setTextColor(0xFF6B7280);
        root.addView(timingTv);

        Button battBtn = new Button(this);
        battBtn.setText("🔋 ব্যাটারি সীমাবদ্ধতা বন্ধ করুন");
        battBtn.setTextSize(14);
        battBtn.setOnClickListener(v -> openBatterySettings());
        root.addView(battBtn);

        Button fastBtn = new Button(this);
        fastBtn.setText("⚡ ফাস্ট মোড চালু করুন (ডায়ালগ সরাসরি পড়বে)");
        fastBtn.setTextSize(14);
        fastBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                Toast.makeText(this, "তালিকায় “VN বাংলা ভয়েস ফাস্ট মোড” চালু করুন — Unity গেমে কাজ না করলে স্ক্রিন শেয়ারই চলবে", Toast.LENGTH_LONG).show();
            } catch (Exception ignored) {}
        });
        root.addView(fastBtn);

        TextView tip = new TextView(this);
        tip.setText("ফ্লোটিং বার্তা (ওভারলে) কাজ করার জন্য একবার “অন্যান্য অ্যাপের উপরে দেখান” অনুমতি দিতে হবে — স্ক্রিন শেয়ারের সময় লেখাটা বাংলায় ওখানেই দেখা যাবে। ভুল ট্যাপে যেন বন্ধ না হয়, তাই ✕ চেপে ধরে রাখলে তবেই বন্ধ হবে। ভুল জায়গায় লেখা পড়লে ফোন ঘুরিয়ে ল্যান্ডস্কেপে গেমে থাকুন।\n\n⚡ ফাস্ট মোড: নিচের বোতাম দিয়ে Accessibility-তে “VN বাংলা ভয়েস ফাস্ট মোড” চালু করলে ডায়ালগের লেখা সরাসরি পেয়ে স্ক্রিনশট ছাড়াই দ্রুত অনুবাদ+ভয়েস হবে (Unity গেমে লেখা না পেলে স্ক্রিন শেয়ারই চলবে — দুটোই রাখা আছে)।");
        tip.setTextSize(12);
        tip.setTextColor(0xFF6B7280);
        tip.setPadding(0, dp(6), 0, dp(8));
        root.addView(tip);

        // Default voices
        root.addView(sectionTitle("ডিফল্ট ভয়েস (লিঙ্গ না জানা থাকলে)"));
        LinearLayout defRow = new LinearLayout(this);
        defRow.setOrientation(LinearLayout.HORIZONTAL);
        defRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView lf = label("মেয়ে: ");
        defRow.addView(lf);
        defRow.addView(voiceSpinner(CaptureService.FEMALE_VOICES,
                prefs.getString("voice_female", "Kore"),
                v -> prefs.edit().putString("voice_female", v).apply()), lpWrap());
        TextView lm = label("  ছেলে: ");
        defRow.addView(lm);
        defRow.addView(voiceSpinner(CaptureService.MALE_VOICES,
                prefs.getString("voice_male", "Puck"),
                v -> prefs.edit().putString("voice_male", v).apply()), lpWrap());
        root.addView(defRow);

        // Roster (per-character voice)
        root.addView(sectionTitle("ক্যারেক্টার অনুযায়ী ভয়েস"));
        rosterBox = new LinearLayout(this);
        rosterBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(rosterBox);

        // History
        root.addView(sectionTitle("সাম্প্রতিক লাইন"));
        historyBox = new LinearLayout(this);
        historyBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(historyBox);

        setContentView(sv);
    }

    private TextView sectionTitle(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(16);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, dp(14), 0, dp(4));
        return tv;
    }

    private TextView label(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(14);
        tv.setTextColor(0xFF374151);
        return tv;
    }

    private LinearLayout.LayoutParams lpWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    // ------------------------------------------------------------- voice roster

    private interface OnVoice { void onVoice(String v); }

    private Spinner voiceSpinner(String[] voices, String selected, OnVoice cb) {
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, voices);
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(ad);
        for (int i = 0; i < voices.length; i++) {
            if (voices[i].equals(selected)) { sp.setSelection(i); break; }
        }
        sp.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int pos, long id) {
                cb.onVoice(voices[pos]);
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
        });
        return sp;
    }

    private void refreshRoster() {
        if (rosterBox == null) return;
        rosterBox.removeAllViews();
        JSONObject roster;
        try { roster = new JSONObject(prefs.getString("roster3", "{}")); } catch (Exception e) { roster = new JSONObject(); }
        if (roster.length() == 0) {
            TextView empty = label("এখনো কোনো ক্যারেক্টার শোনা হয়নি। গেমে কথা শোনার পর নামগুলো এখানে আসবে, ভয়েস বদলাতে পারবেন।");
            empty.setTextSize(12);
            rosterBox.addView(empty);
            return;
        }
        List<String> names = new ArrayList<>();
        for (Iterator<String> it = roster.keys(); it.hasNext(); ) names.add(it.next());
        java.util.Collections.sort(names);
        for (String name : names) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView tv = label(name + ": ");
            tv.setTypeface(null, Typeface.BOLD);
            row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            String cur = roster.optString(name, "Kore");
            row.addView(voiceSpinner(ALL_VOICES, cur, v -> {
                try {
                    JSONObject r = new JSONObject(prefs.getString("roster3", "{}"));
                    r.put(name, v);
                    prefs.edit().putString("roster3", r.toString()).apply();
                } catch (Exception ignored) {}
            }), lpWrap());
            rosterBox.addView(row);
        }
    }

    private void refreshHistory() {
        if (historyBox == null) return;
        historyBox.removeAllViews();
        JSONArray arr;
        try { arr = new JSONArray(prefs.getString("history", "[]")); } catch (Exception e) { arr = new JSONArray(); }
        if (arr.length() == 0) {
            TextView empty = label("এখনো কিছু শোনা হয়নি।");
            empty.setTextSize(12);
            historyBox.addView(empty);
            return;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            String speaker = it.optString("speaker", "");
            TextView tv = new TextView(this);
            String head = (speaker.isEmpty() ? "বর্ণনা" : speaker) + "  ·  " + it.optString("voice", "")
                    + (it.optString("emotion", "").isEmpty() ? "" : "  ·  " + it.optString("emotion", ""));
            tv.setText(head + "\n" + it.optString("original", "") + "\n→ " + it.optString("bn", ""));
            tv.setTextSize(13);
            tv.setPadding(0, dp(6), 0, dp(6));
            historyBox.addView(tv);
        }
    }

    // ------------------------------------------------------------- start flow

    private void openBatterySettings() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                Toast.makeText(this, "ব্যাটারি সীমাবদ্ধতা আগেই বন্ধ আছে ✓", Toast.LENGTH_SHORT).show();
                return;
            }
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
                Toast.makeText(this, "অ্যাপ সেটিংসে Battery → Unrestricted/Allow background চালু করুন", Toast.LENGTH_LONG).show();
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
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()));
            startActivity(i);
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
        Toast.makeText(this, "চালু হচ্ছে… এখন গেম খুলুন (ল্যান্ডস্কেপে)", Toast.LENGTH_LONG).show();
    }

    private int dp(int v) { return Math.round(getResources().getDisplayMetrics().density * v); }
}
