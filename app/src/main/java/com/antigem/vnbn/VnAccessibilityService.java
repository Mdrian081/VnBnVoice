package com.antigem.vnbn;

import android.accessibilityservice.AccessibilityService;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * Fast path: when the OS exposes the game's dialogue text in the accessibility tree
 * (native/webview games), store it so CaptureService can translate+voice it without
 * screenshot/vision latency. Includes a trailing debounce flush so the FINAL settled
 * dialogue text is never dropped when typing ends inside the throttle window.
 */
public class VnAccessibilityService extends AccessibilityService {
    private static final long MIN_INTERVAL_MS = 120L;
    private static final long FLUSH_DELAY_MS = 140L;

    private final Handler flushHandler = new Handler(Looper.getMainLooper());
    private String lastStored = "";
    private long lastStoreAt = 0;
    private String pendingText = "";
    private String pendingPkg = "";
    private long pendingAt = 0;

    private final Runnable flushRunnable = new Runnable() {
        @Override
        public void run() {
            String t = pendingText;
            String p = pendingPkg;
            if (t == null || t.isEmpty() || t.equals(lastStored)) return;
            writeText(t, p, pendingAt > 0 ? pendingAt : SystemClock.uptimeMillis());
        }
    };

    private static boolean isIgnoredPackage(String pkg, String ownPkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        if (pkg.equals(ownPkg)) return true;
        String low = pkg.toLowerCase();
        return low.equals("com.android.systemui")
                || low.equals("android")
                || low.contains("inputmethod")
                || low.contains("gboard")
                || low.contains("honeyboard")
                || low.contains("swiftkey")
                || low.contains("launcher")
                || low.contains("permissioncontroller");
    }

    private void writeText(String text, String pkg, long at) {
        lastStored = text;
        lastStoreAt = at;
        pendingText = "";
        SharedPreferences prefs = getSharedPreferences(CaptureService.PREFS, MODE_PRIVATE);
        prefs.edit()
                .putString("a11y_text", text)
                .putLong("a11y_at", at)
                .putString("a11y_pkg", pkg == null ? "" : pkg)
                .apply();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        try {
            if (event == null) return;
            CharSequence pkgCs = event.getPackageName();
            String pkg = pkgCs == null ? "" : pkgCs.toString();
            if (isIgnoredPackage(pkg, getPackageName())) return;
            int type = event.getEventType();
            if (type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                    && type != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                    && type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;

            AccessibilityNodeInfo root = getRootInActiveWindow();
            boolean fromActive = (root != null);
            if (root == null) root = event.getSource();
            if (root == null) return;

            StringBuilder sb = new StringBuilder();
            collect(root, sb, 0);
            if (fromActive) {
                try { root.recycle(); } catch (Exception ignored) {}
            }

            String text = sb.toString().trim();
            if (text.length() < 3 || text.length() > 2000) return;

            long now = SystemClock.uptimeMillis();
            if (text.equals(lastStored)) {
                flushHandler.removeCallbacks(flushRunnable);
                pendingText = "";
                return;
            }
            if (now - lastStoreAt >= MIN_INTERVAL_MS) {
                flushHandler.removeCallbacks(flushRunnable);
                writeText(text, pkg, now);
            } else {
                // Keep the latest snapshot and guarantee a trailing flush once the throttle window passes.
                pendingText = text;
                pendingPkg = pkg;
                pendingAt = now;
                flushHandler.removeCallbacks(flushRunnable);
                long wait = Math.max(40L, Math.min(FLUSH_DELAY_MS, MIN_INTERVAL_MS - (now - lastStoreAt) + 20L));
                flushHandler.postDelayed(flushRunnable, wait);
            }
        } catch (Exception ignored) {}
    }

    private void collect(AccessibilityNodeInfo node, StringBuilder sb, int depth) {
        if (node == null || depth > 14 || sb.length() > 2500) return;
        try {
            if (!node.isVisibleToUser()) return;
            CharSequence t = node.getText();
            if (t != null && t.length() > 0) {
                String s = t.toString().trim();
                if (!s.isEmpty() && !s.contains("শুনছি") && !s.contains("লেখা পড়ছি")) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(s);
                }
            }
            int n = node.getChildCount();
            for (int i = 0; i < n && i < 60; i++) {
                AccessibilityNodeInfo c = node.getChild(i);
                if (c != null) {
                    collect(c, sb, depth + 1);
                    try { c.recycle(); } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onInterrupt() {
        flushHandler.removeCallbacks(flushRunnable);
    }

    @Override
    public void onDestroy() {
        flushHandler.removeCallbacks(flushRunnable);
        super.onDestroy();
    }
}
