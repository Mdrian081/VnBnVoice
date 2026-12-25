package com.antigem.vnbn;

import android.accessibilityservice.AccessibilityService;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

// Fast path: when the OS exposes the game's dialogue text in the accessibility tree
// (native/webview games), store it so CaptureService can translate+voice it without
// screenshot/vision latency. Unity/canvas games usually expose little text; the
// screen-share pipeline remains the fallback for those. Both paths share de-duping.
public class VnAccessibilityService extends AccessibilityService {
    private String lastStored = "";
    private long lastStoreAt = 0;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        try {
            if (event == null) return;
            CharSequence pkgCs = event.getPackageName();
            String pkg = pkgCs == null ? "" : pkgCs.toString();
            if (pkg.isEmpty() || pkg.equals(getPackageName()) || pkg.equals("com.android.systemui")) return; // system dialogs are never game dialogue
            int type = event.getEventType();
            if (type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                    && type != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                    && type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
            AccessibilityNodeInfo root = getRootInActiveWindow();
            boolean ownRoot = root != null;
            if (root == null) root = event.getSource();
            if (root == null) return;
            StringBuilder sb = new StringBuilder();
            collect(root, sb, 0);
            try { root.recycle(); } catch (Exception ignored) {}
            String text = sb.toString().trim();
            if (text.length() < 3 || text.length() > 2000) return;
            long now = SystemClock.uptimeMillis();
            if (text.equals(lastStored) || now - lastStoreAt < 120) return;
            lastStored = text;
            lastStoreAt = now;
            SharedPreferences prefs = getSharedPreferences(CaptureService.PREFS, MODE_PRIVATE);
            prefs.edit().putString("a11y_text", text).putLong("a11y_at", now).putString("a11y_pkg", pkg).apply();
        } catch (Exception ignored) {}
    }

    private void collect(AccessibilityNodeInfo node, StringBuilder sb, int depth) {
        if (node == null || depth > 14 || sb.length() > 2500) return;
        try {
            CharSequence t = node.getText();
            if (t != null && t.length() > 0) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(t);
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
    public void onInterrupt() {}
}
