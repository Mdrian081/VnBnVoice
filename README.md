# VN বাংলা ভয়েস — নেটিভ Android অ্যাপ (v1.0, আপডেট: Live API + ক্যারেক্টার ডিটেক্ট)

সোর্স: `/data/user/0/ai.antigem/files/home/AndroidProjects/VnBnVoice/`
APK: `output/VnBnVoice-1.0.apk` (debug-signed, ~91 KB)

## কী করে

1. **দুটো ইনপুট পদ্ধতি (দুটোই রাখা আছে):**
   - **স্ক্রিন শেয়ার (MediaProjection):** প্রতি 200ms ফ্রেম → ডায়ালগ-ব্যান্ডের স্থিতি দেখে টাইপ শেষ হলে (700ms স্থির) লাইন ধরা হয়।
   - **⚡ ফাস্ট মোড (Accessibility):** অ্যাপে “ফাস্ট মোড চালু করুন” বোতাম দিয়ে Settings → Accessibility-তে “VN বাংলা ভয়েস ফাস্ট মোড” চালু করলে গেমের ডায়ালগের লেখা সরাসরি OS থেকে পাওয়া যায় — স্ক্রিনশট/ভিশন ছাড়াই দ্রুত। Unity/canvas গেমে লেখা accessibility tree-তে থাকে না, তখন স্ক্রিন শেয়ারই চলে।
2. **ক্যারেক্টার আগে শনাক্ত:** পাঠানো ছবি দুই অংশের composite — উপরে গেমের সিন/ক্যারেক্টার, নিচে ডায়ালগ-বক্স ক্রপ। মডেল প্রথমে দেখে কে কথা বলছে (মুখ/চুল/দাড়ি/পোশাক + নাম ট্যাগ) → `genderGuess` (female/male) + `ageGuess` (young/adult/elderly), তারপর লাইন পড়ে বাংলা অনুবাদ (আবেগ ও ভদ্রতা অনুযায়ী রেজিস্টার) + emotion + stylePrompt দেয়।
   - নিজের ফ্লোটিং ওভারলে ক্যাপচার থেকে কালো করে ঢাকা হয় (মডেল যেন নিজের সাবটাইটেল না পড়ে); তবু Bengali-contamination হলে guard লাইন ব্লক করে আবার চেষ্টা করে।
3. **ক্যারেক্টার অনুযায়ী ভয়েস:** `roster3`-এ প্রতি ক্যারেক্টারের ভয়েস lock হয় (লিঙ্গ+বয়স দুটোই জানা থাকলেই)। ডিফল্ট: বুড়ো পুরুষ → Umbriel (গভীর), জোয়ান পুরুষ → Puck (voice_male প্রেফ), প্রাপ্তবয়স্ক → Puck/Fenrir/Charon; বুড়ি মহিলা → Despina, জোয়ান মেয়ে → Leda, প্রাপ্তবয়স্ক মহিলা → Kore (voice_female প্রেফ)। stylePrompt-এ বয়স+লিঙ্গের বর্ণনা যোগ হয় (যেমন "slow, creaky, gravelly old voice") যাতে fallback ভয়েসও চরিত্রমতো শোনায়। অ্যাপের রোস্টার থেকে যেকোনো ক্যারেক্টারের ভয়েস হাতে বদলানো যায়।
4. **কথা বলা — Multimodal Live API (প্রথমে):** `gemini-3.1-flash-live-preview` WebSocket-এ per-voice persistent session; লাইন পাঠালেই ~১ সেকেন্ডে অডিও stream শুরু হয়ে AudioTrack-এ বাজে। Fallback: Live দ্বিতীয় মডেল → SSE streaming TTS (`gemini-3.1-flash-tts-preview`, `gemini-2.5-flash-preview-tts`) → plain TTS (`gemini-3.8-flash-lite-tts` ইত্যাদি)। প্রতি (model, voice) quota-429 হলে ৬০s skip; সব ব্যর্থ হলে লাইন না হারিয়ে ১৫s পর আবার চেষ্টা।
5. ভাসমান ওভারলে বাংলা লেখা + স্ট্যাটাস + ✕ (লম্বা চাপে বন্ধ); ইতিহাস SharedPreferences-এ (শেষ ১৫টি, duplicate ছাড়া)।

## নির্ভরযোগ্যতা/গতি (জানা সমস্যার fix)

- Extract: per-attempt timeout 9s, মোট বাজেট 14s, fallback মডেল (`gemini-flash-lite-latest`, `gemini-3.5-flash`, `gemini-3.1-flash-lite`); ব্যর্থ লাইন auto-retry (আগে হারিয়ে যেত)।
- নতুন লাইন এলে পুরনো extract/TTS সাথে সাথে বাতিল (connection abort + stale চেক), cached thread pool — দ্রুত ট্যাপেও আটকে না।
- Choice menu / কীবোর্ড / ওভারলে লেখা বলা হয় না (prompt + খালি ফলাফল = অপেক্ষা)।
- সার্ভিস বারবার বন্ধ হলে সমাধান: অ্যাপে “ব্যাটারি সীমাবদ্ধতা বন্ধ করুন” বোতাম (real phone-এ জরুরি)।
- Local Node সার্ভার (`vn-bn-voice/server.js`, port 8788): watchdog (`run-server.sh`) মরলে 2s-এ restart; extract-এও একই fallback chain + 15s বাজেট। Web speak এখনো plain TTS pool ব্যবহার করে (quota শেষ হলে 429 আসতে পারে; অ্যাপ Live pool ব্যবহার করে)।
- Measurements (emulator, Store Owner = elderly male): extract 2.1–4.9s, Live first audio ≈ extract + ~1–2s (pooled session), পুরো লাইন ~8–12s।

## টেকনিক্যাল

- API key শুধু অ্যাপের প্রাইভেট SharedPreferences-এ; কোড/APK-তে নেই। (চ্যাটে দেওয়া key revoke করে নতুন key বসানো নিরাপদ।)
- Dedup: বক্তা+লাইন key (দুই পদ্ধতিতেই শেয়ার করা), band তুলনা, history-top signature।
- Portrait ফ্রেমে কিছু করা হয় না; rotation-এ VirtualDisplay পুনর্নির্মাণ।

## যেকোনো নেটে চলা (network resilience)

- কোনো raw এরর (`HTTP 429`, quota, timeout, DNS…) ওভারলে বা অ্যাপ স্ক্রিনে দেখায় না — শুধু শান্ত বার্তা: “নেট দুর্বল — আবার চেষ্টা করছি…”, “সার্ভার একটু ব্যস্ত — আবার চেষ্টা করছি…”, “একটু অপেক্ষা — আবার চেষ্টা করছি…”। Raw বিবরণ শুধু internal prefs-এ থাকে (`last_error_trace` / `last_extract_trace`); অ্যাপের “শেষ লাইন” timing লাইনও পরিষ্কার করে দেখায়।
- ব্যর্থ লাইন হারায় না: আগের অনুবাদ ওভারলেতে থেকে যায়, backoff retry (2.5s → 5s → 8s → 12s → 15s) চলতেই থাকে; নেট/কোটা ফিরলেই একই লাইন আবার চেষ্টা করে বলে শোনায়।
- নিজের HTTPS/WebSocket ক্লায়েন্ট (`Net.java`): system DNS ব্যর্থ হলে DNS-over-HTTPS (Cloudflare 1.1.1.1 / Google 8.8.8.8), শেষ ভালো IP মনে রাখে (restart-এর পরও), পাওয়া সব IP (IPv4 + IPv6) একে একে চেষ্টা করে।
- নেট বদলালে (Wi-Fi ↔ মোবাইল ডাটা) বা relay/proxy বদলালে (`ConnectivityManager` callback): পুরনো DNS cache, quota-down চিহ্ন আর আটকে থাকা Live session মুছে সাথে সাথে আবার চেষ্টা শুরু।
- অনেক fallback মডেল: extract chain-এ `gemini-3-flash-preview`, `gemini-4-hydrogen`, `gemini-3.1-flash-lite` ইত্যাদি; quota/404/timeout অনুযায়ী প্রতি মডেলের আলাদা cooldown। TTS-এ `gemini-3.8-flash-tts`, `gemini-2.5-pro-preview-tts`; Live chain-এ `gemini-3.8-live`, `gemini-4-live`, `gemini-2.5-flash-native-audio-latest`।
- UI পরিষ্কার: Relay/Proxy-র কোনো ঘর নেই; ভেতরের DNS/IP fallback চুপচাপ কাজ করে।
- ⚡ Accessibility instant path: স্ক্রিনের লেখা বদলালেই accessibility service সাথে সাথে জানায় — poll-এর অপেক্ষা না করে CaptureService সাথে সাথে tick চালায়; টাইপ চলাকালে progressive প্রায় প্রতি 500ms-এ নতুন বাক্য বলে, আর লেখা থামার 400ms পর final লাইন পাঠায়। (Gemini-র network reply নিজেই ~১–৩ সেকেন্ড নেয়, তাই শোনা পর্যন্ত সাধারণত ১.৫–৩ সেকেন্ড; typing-এর সময় progressive বাক্য আগেই শোনা যায়।)
- টাইপিং চলাকালে মাঝখানের ছোট অংশ পুরো লাইন ধরে বলা হয় না: অসম্পূর্ণ fragment এলে শুধু overlay-তে আংশিক অনুবাদ দেখায় (সম্পূর্ণ বাক্য থাকলে সেটুকুই বলে), টাইপ শেষ হলেই পুরো লাইন সাথে সাথে বলে। একবার settled হওয়ার পরও বাকি লেখা টাইপ হলে 20s cooldown ভেঙে বাকিটা বলে — আগে অনেকক্ষণ অপেক্ষা করতে হতো।
- Emulator টেস্ট: ভাঙা প্রক্সি (`127.0.0.1:1`) দিয়ে নেট ফেইল করিয়ে দেখা হয়েছে — ওভারলেতে শুধু “নেট দুর্বল — আবার চেষ্টা করছি…” আর আগের অনুবাদ অটুট ছিল; প্রক্সি সরালেই একই সেশন থেকে নতুন লাইন অনুবাদ+ভয়েস স্বয়ংক্রিয়ভাবে ফিরেছে (এক লাইনে ৩ মডেল timeout/429 খেয়ে ৪র্থ মডেলে সফল; timing-এ কোনো raw এরর নেই)।

## বিল্ড

```bash
cd VnBnVoice
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Gradle 8.4 wrapper included. Android SDK 34 + JDK 17 required. The API key is entered in the app UI (stored only in app-private prefs) — never commit a key.

## সীমাবদ্ধতা

- Voice cloning নেই: Gemini API prebuilt voices + style direction দেয় (হুবহু আসল মানুষের কণ্ঠ clone সম্ভব নয়)।
- Accessibility ফাস্ট মোড Unity/canvas গেমে কাজ করে না (লেখা tree-তে নেই) — সেখানে স্ক্রিন শেয়ার।
- ব্যান্ড/ক্রপ range ও `stable_ms` এখনো UI ছাড়া প্রেফসে।
- Android 12 (API 31/32) emulator-এ টেস্ট করা; real phone-এ battery/autostart সেটিং হাতে করতে হতে পারে।
- নেটওয়ার্ক/ISP নিজে Google API ব্লক করলে (geo/IP block) অ্যাপ একা তা বাইপাস করতে পারে না — তখন অন্য নেট/হটস্পট, VPN, বা VPN ব্যবহার করতে হবে।
