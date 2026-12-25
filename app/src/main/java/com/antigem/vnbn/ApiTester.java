package com.antigem.vnbn;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.PlaybackParams;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs real end-to-end API key, Multimodal Live API WebSocket, and Gemini 3.8 TTS
 * checks + history replay audio straight from MainActivity without starting screen capture.
 */
final class ApiTester {
    private static final String[] LIVE_MODELS = {
            "gemini-3.8-live",
            "gemini-4-live",
            "gemini-3.1-flash-live-preview",
            "gemini-2.5-flash-native-audio-preview-12-2025",
            "gemini-2.5-flash-native-audio-latest"
    };
    private static final String[] TTS_MODELS = {
            "gemini-3.8-flash-tts",
            "gemini-3.8-flash-lite-tts",
            "gemini-3.1-flash-tts-preview",
            "gemini-2.5-flash-preview-tts"
    };
    private static final String SAMPLE_BN = "নমস্কার! ভিএন বাংলা ভয়েস একদম ঠিকমতো কাজ করছে।";
    private static final SecureRandom RNG = new SecureRandom();
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile AudioTrack currentTrack;
    private static volatile int activeGen = 0;

    interface Callback {
        void onProgress(String msg);
        void onDone(boolean ok, String summary);
    }

    private ApiTester() {}

    static void stopActive() {
        activeGen++;
        AudioTrack t = currentTrack;
        currentTrack = null;
        if (t != null) {
            try { t.pause(); t.flush(); t.stop(); t.release(); } catch (Exception ignored) {}
        }
    }

    static void runFullTest(Context ctx, String apiKey, String voice, float speed, Callback cb) {
        final SharedPreferences prefs = ctx.getApplicationContext().getSharedPreferences(CaptureService.PREFS, Context.MODE_PRIVATE);
        final int gen = ++activeGen;
        stopTrackOnly();
        EXEC.execute(() -> {
            Net.Store st = store(prefs);
            String key = apiKey == null ? "" : apiKey.trim();
            if (key.isEmpty()) {
                postDone(cb, false, "আগে Gemini API key বসান।");
                return;
            }
            String v = (voice == null || voice.trim().isEmpty()) ? "Kore" : voice.trim();
            StringBuilder report = new StringBuilder();
            postProgress(cb, "Live API পরীক্ষা করছি…");
            long tLive = SystemClock.uptimeMillis();
            boolean liveOk = false;
            String liveUsed = "";
            String lastErr = "";
            for (String m : LIVE_MODELS) {
                if (gen != activeGen) return;
                try {
                    long firstMs = speakLiveOnce(st, key, m, v, SAMPLE_BN, "warm, clear and friendly", speed, gen);
                    liveOk = true;
                    liveUsed = m;
                    long totalMs = SystemClock.uptimeMillis() - tLive;
                    report.append("✓ Live API চালু (").append(m).append(" · প্রথম অডিও ")
                            .append(firstMs).append("ms · মোট ").append(totalMs).append("ms)");
                    break;
                } catch (Exception e) {
                    lastErr = friendlyErr(e);
                    if (Net.isAuthError(String.valueOf(e.getMessage()))) {
                        postDone(cb, false, "✕ API key ঠিক নেই বা অনুমতি নেই — সঠিক AI Studio key বসান।");
                        return;
                    }
                }
            }
            if (liveOk) {
                postDone(cb, true, report.toString());
                return;
            }

            // Live failed: verify fast streaming TTS fallback (Gemini 3.8 speech_metadata format).
            postProgress(cb, "Live ব্যস্ত — Streaming TTS পরীক্ষা করছি…");
            for (String m : TTS_MODELS) {
                if (gen != activeGen) return;
                try {
                    long firstMs = speakStreamOnce(st, key, m, v, SAMPLE_BN, "warm, clear and friendly", speed, gen);
                    report.append("⚠ Live এড়িয়ে গেছে (").append(lastErr.isEmpty() ? "ব্যস্ত" : lastErr)
                            .append(")\n✓ Streaming TTS চালু (").append(m).append(" · প্রথম অডিও ")
                            .append(firstMs).append("ms)");
                    postDone(cb, true, report.toString());
                    return;
                } catch (Exception e) {
                    lastErr = friendlyErr(e);
                    if (Net.isAuthError(String.valueOf(e.getMessage()))) {
                        postDone(cb, false, "✕ API key ঠিক নেই বা অনুমতি নেই — সঠিক AI Studio key বসান।");
                        return;
                    }
                }
            }
            postDone(cb, false, "✕ সংযোগ সফল হয়নি: " + (lastErr.isEmpty() ? "নেটওয়ার্ক বা কোটা পরীক্ষা করুন" : lastErr));
        });
    }

    static void speakLine(Context ctx, String apiKey, String voice, String textBn, String style, float speed, Callback cb) {
        final SharedPreferences prefs = ctx.getApplicationContext().getSharedPreferences(CaptureService.PREFS, Context.MODE_PRIVATE);
        final int gen = ++activeGen;
        stopTrackOnly();
        EXEC.execute(() -> {
            Net.Store st = store(prefs);
            String key = apiKey == null ? "" : apiKey.trim();
            if (key.isEmpty()) {
                postDone(cb, false, "আগে Gemini API key বসান।");
                return;
            }
            String line = textBn == null ? "" : textBn.trim();
            if (line.isEmpty()) {
                postDone(cb, false, "শোনানোর মতো কোনো লেখা নেই।");
                return;
            }
            String v = (voice == null || voice.trim().isEmpty()) ? "Kore" : voice.trim();
            postProgress(cb, "🔊 ভয়েস তৈরি হচ্ছে…");
            String lastErr = "";
            for (String m : LIVE_MODELS) {
                if (gen != activeGen) return;
                try {
                    long firstMs = speakLiveOnce(st, key, m, v, line, style, speed, gen);
                    postDone(cb, true, "Live (" + m + ") · " + firstMs + "ms");
                    return;
                } catch (Exception e) {
                    lastErr = friendlyErr(e);
                    if (Net.isAuthError(String.valueOf(e.getMessage()))) {
                        postDone(cb, false, "API key ঠিক নেই");
                        return;
                    }
                }
            }
            for (String m : TTS_MODELS) {
                if (gen != activeGen) return;
                try {
                    long firstMs = speakStreamOnce(st, key, m, v, line, style, speed, gen);
                    postDone(cb, true, "TTS (" + m + ") · " + firstMs + "ms");
                    return;
                } catch (Exception e) {
                    lastErr = friendlyErr(e);
                }
            }
            postDone(cb, false, lastErr.isEmpty() ? "শোনানো যায়নি" : lastErr);
        });
    }

    private static Net.Store store(SharedPreferences prefs) {
        return new Net.Store() {
            @Override public String get(String k, String d) { return prefs.getString(k, d); }
            @Override public void put(String k, String v) { prefs.edit().putString(k, v).apply(); }
        };
    }

    private static void stopTrackOnly() {
        AudioTrack t = currentTrack;
        currentTrack = null;
        if (t != null) {
            try { t.pause(); t.flush(); t.stop(); t.release(); } catch (Exception ignored) {}
        }
    }

    private static long speakLiveOnce(Net.Store st, String apiKey, String model, String voice,
                                      String textBn, String style, float speed, int gen) throws Exception {
        long t0 = SystemClock.uptimeMillis();
        String[] ep = Net.wsEndpoint(st, apiKey);
        String host = ep[0];
        int port = Integer.parseInt(ep[1]);
        String path = ep[2];
        boolean tls = "1".equals(ep[3]);
        Socket plain = Net.connectTunnel(st, host, port, 6000, () -> gen != activeGen);
        Socket sock = tls ? Net.tlsWrap(plain, host, port, 12000) : plain;
        sock.setSoTimeout(12000);
        AudioTrack track = null;
        try {
            OutputStream out = sock.getOutputStream();
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            byte[] kb = new byte[16];
            RNG.nextBytes(kb);
            String wsKey = Base64.encodeToString(kb, Base64.NO_WRAP);
            boolean defaultPort = (tls && port == 443) || (!tls && port == 80);
            String req = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + Net.bracketHost(host) + (defaultPort ? "" : ":" + port) + "\r\n"
                    + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.UTF_8));
            out.flush();

            ByteArrayOutputStream hb = new ByteArrayOutputStream();
            int matched = 0;
            byte[] term = {'\r', '\n', '\r', '\n'};
            while (hb.size() < 16384) {
                int b = in.read();
                if (b == -1) throw new IOException("ws handshake eof");
                hb.write(b);
                if (b == term[matched]) {
                    matched++;
                    if (matched == 4) break;
                } else matched = (b == '\r') ? 1 : 0;
            }
            String headers = new String(hb.toByteArray(), StandardCharsets.UTF_8);
            String[] lines = headers.split("\r\n");
            if (lines.length == 0 || !lines[0].toUpperCase().contains(" 101")) {
                throw new IOException("HTTP " + (lines.length == 0 ? "?" : lines[0]));
            }
            String expected = Net.computeWsAcceptKey(wsKey);
            if (expected != null) {
                for (String hl : lines) {
                    if (hl.toLowerCase().startsWith("sec-websocket-accept:")) {
                        String got = hl.substring(hl.indexOf(':') + 1).trim();
                        if (!expected.equals(got)) throw new IOException("ws accept mismatch");
                        break;
                    }
                }
            }

            JSONObject setup = new JSONObject().put("setup", new JSONObject()
                    .put("model", "models/" + model)
                    .put("generationConfig", new JSONObject()
                            .put("responseModalities", new JSONArray().put("AUDIO"))
                            .put("speechConfig", new JSONObject().put("voiceConfig",
                                    new JSONObject().put("prebuiltVoiceConfig", new JSONObject().put("voiceName", voice)))))
                    .put("systemInstruction", new JSONObject().put("parts", new JSONArray().put(
                            new JSONObject().put("text",
                                    "Read ONLY the quoted Bengali line aloud expressively. No greetings or extra words.")))));
            sendWsText(out, setup.toString());

            boolean setupOk = false;
            long dl = SystemClock.uptimeMillis() + 10000;
            while (SystemClock.uptimeMillis() < dl) {
                if (gen != activeGen) throw new IOException("cancelled");
                String msg = readWsText(in, out);
                if (msg == null) throw new IOException("closed during setup");
                JSONObject o = new JSONObject(msg);
                if (o.has("error")) throw new IOException(o.getJSONObject("error").optString("message", "error"));
                if (o.has("setupComplete")) { setupOk = true; break; }
            }
            if (!setupOk) throw new IOException("setup timeout");

            String prompt = (style != null && !style.trim().isEmpty())
                    ? "Delivery: " + style.trim() + "\n\"" + textBn + "\""
                    : "\"" + textBn + "\"";
            JSONObject turn = new JSONObject().put("clientContent", new JSONObject()
                    .put("turns", new JSONArray().put(new JSONObject()
                            .put("role", "user")
                            .put("parts", new JSONArray().put(new JSONObject().put("text", prompt)))))
                    .put("turnComplete", true));
            sendWsText(out, turn.toString());

            long firstMs = -1;
            int rate = 24000, channels = 1;
            long framesWritten = 0;
            while (gen == activeGen) {
                String msg = readWsText(in, out);
                if (msg == null) break;
                JSONObject o = new JSONObject(msg);
                if (o.has("error")) throw new IOException(o.getJSONObject("error").optString("message", "error"));
                JSONObject sc = o.optJSONObject("serverContent");
                if (sc == null) continue;
                JSONObject mt = sc.optJSONObject("modelTurn");
                JSONArray ps = mt == null ? null : mt.optJSONArray("parts");
                if (ps != null) {
                    for (int i = 0; i < ps.length(); i++) {
                        JSONObject p = ps.getJSONObject(i);
                        JSONObject il = p.optJSONObject("inlineData");
                        if (il == null) il = p.optJSONObject("inline_data");
                        if (il == null) continue;
                        String data = il.optString("data", "");
                        if (data.isEmpty()) continue;
                        String mime = il.optString("mimeType", il.optString("mime_type", ""));
                        byte[] pcm = Base64.decode(data, Base64.DEFAULT);
                        if (pcm.length < 2) continue;
                        if (track == null) {
                            rate = parseInt(mime, "rate", 24000);
                            channels = parseInt(mime, "channels", 1);
                            track = buildTrack(rate, channels, speed);
                            currentTrack = track;
                            track.play();
                            firstMs = SystemClock.uptimeMillis() - t0;
                        }
                        int fb = 2 * channels;
                        int off = 0;
                        while (off + fb <= pcm.length && gen == activeGen) {
                            int n = Math.min(pcm.length - off, 8192);
                            n -= n % fb;
                            if (n <= 0) break;
                            int w = track.write(pcm, off, n, AudioTrack.WRITE_BLOCKING);
                            if (w <= 0) break;
                            off += w;
                            framesWritten += w / fb;
                        }
                    }
                }
                if (sc.optBoolean("turnComplete", false)) break;
            }
            if (track == null || firstMs < 0) throw new IOException("no audio");
            drain(track, framesWritten, rate, speed, gen);
            return firstMs;
        } finally {
            try { sock.close(); } catch (Exception ignored) {}
            if (track != null) {
                try { track.pause(); track.flush(); track.stop(); track.release(); } catch (Exception ignored) {}
                if (currentTrack == track) currentTrack = null;
            }
        }
    }

    private static long speakStreamOnce(Net.Store st, String apiKey, String model, String voice,
                                        String textBn, String style, float speed, int gen) throws Exception {
        long t0 = SystemClock.uptimeMillis();
        JSONObject part = new JSONObject();
        if (model.contains("3.8") && model.contains("tts")) {
            part.put("text", textBn);
            if (style != null && !style.trim().isEmpty()) {
                part.put("speech_metadata", new JSONObject().put("style", style.trim()));
            }
        } else {
            part.put("text", "Speak ONLY this Bengali line aloud naturally.\nLine: \"" + textBn + "\"");
        }
        JSONObject body = new JSONObject()
                .put("contents", new JSONArray().put(new JSONObject()
                        .put("role", "user")
                        .put("parts", new JSONArray().put(part))))
                .put("generationConfig", new JSONObject()
                        .put("responseModalities", new JSONArray().put("AUDIO"))
                        .put("speechConfig", new JSONObject().put("voiceConfig",
                                new JSONObject().put("prebuiltVoiceConfig", new JSONObject().put("voiceName", voice)))));
        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Type", "application/json; charset=utf-8");
        headers.put("x-goog-api-key", apiKey);
        headers.put("Accept", "text/event-stream");
        Net.HttpStream hs = Net.open(st, "POST", Net.apiUrl(st, model, "streamGenerateContent", "alt=sse"),
                headers, body.toString().getBytes(StandardCharsets.UTF_8), 6000, 10000, null, () -> gen != activeGen);
        AudioTrack track = null;
        try {
            if (hs.code != 200) throw new IOException("HTTP " + hs.code + ": " + hs.readErrorBody());
            BufferedReader br = new BufferedReader(new InputStreamReader(hs.in, StandardCharsets.UTF_8));
            String line;
            int rate = 24000, channels = 1;
            long framesWritten = 0, firstMs = -1;
            while ((line = br.readLine()) != null && gen == activeGen) {
                if (!line.startsWith("data:")) continue;
                String payload = line.substring(5).trim();
                if (payload.isEmpty() || "[DONE]".equals(payload)) continue;
                JSONObject ev = new JSONObject(payload);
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
                            pcm = java.util.Arrays.copyOfRange(pcm, 44, pcm.length);
                        }
                        if (pcm.length < 2) continue;
                        if (track == null) {
                            rate = parseInt(mime, "rate", 24000);
                            channels = parseInt(mime, "channels", 1);
                            track = buildTrack(rate, channels, speed);
                            currentTrack = track;
                            track.play();
                            firstMs = SystemClock.uptimeMillis() - t0;
                        }
                        int fb = 2 * channels;
                        int off = 0;
                        while (off + fb <= pcm.length && gen == activeGen) {
                            int n = Math.min(pcm.length - off, 8192);
                            n -= n % fb;
                            if (n <= 0) break;
                            int w = track.write(pcm, off, n, AudioTrack.WRITE_BLOCKING);
                            if (w <= 0) break;
                            off += w;
                            framesWritten += w / fb;
                        }
                    }
                }
            }
            if (track == null || firstMs < 0) throw new IOException("no audio");
            drain(track, framesWritten, rate, speed, gen);
            return firstMs;
        } finally {
            hs.close();
            if (track != null) {
                try { track.pause(); track.flush(); track.stop(); track.release(); } catch (Exception ignored) {}
                if (currentTrack == track) currentTrack = null;
            }
        }
    }

    private static AudioTrack buildTrack(int rate, int channels, float speed) throws IOException {
        int chMask = channels >= 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
        int minBuf = AudioTrack.getMinBufferSize(rate, chMask, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) throw new IOException("AudioTrack unavailable");
        AudioTrack t = new AudioTrack.Builder()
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
        try {
            PlaybackParams pp = new PlaybackParams();
            pp.setSpeed(Math.max(0.75f, Math.min(1.50f, speed)));
            pp.setPitch(1.0f);
            t.setPlaybackParams(pp);
        } catch (Exception ignored) {}
        return t;
    }

    private static void drain(AudioTrack track, long framesWritten, int rate, float speed, int gen) {
        long dl = SystemClock.uptimeMillis() + 30000;
        while (gen == activeGen && SystemClock.uptimeMillis() < dl) {
            long head = track.getPlaybackHeadPosition() & 0xffffffffL;
            long rem = framesWritten - head;
            if (rem <= 0) break;
            long remMs = (long) (rem * 1000L / Math.max(1f, rate * Math.max(0.75f, speed)));
            if (remMs <= 20) break;
            try { Thread.sleep(Math.min(50, remMs)); } catch (InterruptedException e) { break; }
        }
    }

    private static void sendWsFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        byte[] mask = new byte[4];
        RNG.nextBytes(mask);
        ByteArrayOutputStream h = new ByteArrayOutputStream();
        h.write(0x80 | opcode);
        int len = payload.length;
        if (len < 126) h.write(0x80 | len);
        else if (len <= 0xFFFF) { h.write(0x80 | 126); h.write((len >> 8) & 0xff); h.write(len & 0xff); }
        else { h.write(0x80 | 127); for (int i = 7; i >= 0; i--) h.write((int) (((long) len >> (8 * i)) & 0xff)); }
        h.write(mask);
        byte[] masked = new byte[len];
        for (int i = 0; i < len; i++) masked[i] = (byte) (payload[i] ^ mask[i % 4]);
        synchronized (out) {
            out.write(h.toByteArray());
            out.write(masked);
            out.flush();
        }
    }

    private static void sendWsText(OutputStream out, String text) throws IOException {
        sendWsFrame(out, 0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String readWsText(BufferedInputStream in, OutputStream out) throws IOException {
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        while (true) {
            int b1 = in.read();
            if (b1 == -1) return null;
            int b2 = in.read();
            if (b2 == -1) return null;
            boolean fin = (b1 & 0x80) != 0;
            int op = b1 & 0x0f;
            boolean masked = (b2 & 0x80) != 0;
            long len = b2 & 0x7f;
            if (len == 126) {
                byte[] e = readExact(in, 2);
                len = ((e[0] & 0xff) << 8) | (e[1] & 0xff);
            } else if (len == 127) {
                byte[] e = readExact(in, 8);
                len = 0;
                for (byte x : e) len = (len << 8) | (x & 0xffL);
            }
            byte[] maskKey = masked ? readExact(in, 4) : null;
            byte[] payload = readExact(in, (int) len);
            if (maskKey != null) for (int i = 0; i < payload.length; i++) payload[i] ^= maskKey[i % 4];
            if (op == 0x9) { try { sendWsFrame(out, 0xA, payload); } catch (Exception ignored) {} continue; }
            if (op == 0xA) continue;
            if (op == 0x8) {
                if (payload.length >= 2) {
                    int code = ((payload[0] & 0xff) << 8) | (payload[1] & 0xff);
                    if (code != 1000 && code != 1001) throw new IOException("ws close " + code);
                }
                return null;
            }
            msg.write(payload);
            if (fin) break;
        }
        return new String(msg.toByteArray(), StandardCharsets.UTF_8);
    }

    private static byte[] readExact(BufferedInputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n == -1) throw new IOException("ws eof");
            off += n;
        }
        return buf;
    }

    private static int parseInt(String mime, String key, int def) {
        if (mime == null) return def;
        Matcher m = Pattern.compile(key + "\\s*=\\s*(\\d+)").matcher(mime);
        if (m.find()) { try { return Integer.parseInt(m.group(1)); } catch (Exception ignored) {} }
        return def;
    }

    private static String friendlyErr(Exception e) {
        String m = e == null ? "" : String.valueOf(e.getMessage());
        if (Net.isLocationBlocked(m)) return "এই নেটওয়ার্কে লোকেশন ব্লকড";
        if (Net.isQuotaOrBusy(m)) return "সার্ভার ব্যস্ত বা কোটা শেষ";
        if (Net.isNetworkError(e)) return "নেটওয়ার্ক দুর্বল";
        return m.length() > 70 ? m.substring(0, 70) : m;
    }

    private static void postProgress(Callback cb, String msg) {
        if (cb != null) MAIN.post(() -> cb.onProgress(msg));
    }

    private static void postDone(Callback cb, boolean ok, String summary) {
        if (cb != null) MAIN.post(() -> cb.onDone(ok, summary));
    }
}
