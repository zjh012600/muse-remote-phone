package cc.laobing.phone;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class PhoneService extends AccessibilityService {
    public static volatile PhoneService instance;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override public void onServiceConnected() { instance = this; McpServer.ensureStarted(this); KeepAliveService.start(this); }
    @Override public void onAccessibilityEvent(AccessibilityEvent e) {}
    @Override public void onInterrupt() {}
    // Only clear if we are still the registered instance: an old
    // instance unbinding late must not wipe a newer binding.
    @Override public boolean onUnbind(Intent i) { if (instance == this) instance = null; return super.onUnbind(i); }
    @Override public void onDestroy() { if (instance == this) instance = null; super.onDestroy(); }

    /** System-settings toggle state, independent of whether the
     *  service is actually bound to this process. The two can
     *  disagree (2026-12-18: toggle on, instance null after the
     *  process was restarted and Samsung did not rebind), and
     *  reporting only one of them misled both user and Muse. */
    public static boolean systemEnabled(Context ctx) {
        try {
            if (Settings.Secure.getInt(ctx.getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) return false;
            String list = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (list == null) return false;
            String pkg = ctx.getPackageName();
            for (String s : list.split(":")) {
                if (s.startsWith(pkg + "/")) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    public String foregroundApp() {
        AccessibilityNodeInfo r = getRootInActiveWindow();
        return r == null || r.getPackageName() == null ? "" : r.getPackageName().toString();
    }

    // Caps keep observe fast on heavy pages (Taobao/JD webviews):
    // stop traversing once we have enough elements or have visited
    // enough nodes, instead of walking the whole tree every time.
    private static final int MAX_ELEMENTS = 220;
    private static final int MAX_VISITED = 2500;

    public JSONObject observe() throws Exception {
        JSONObject out = new JSONObject();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        out.put("app", root == null || root.getPackageName() == null
                ? "" : root.getPackageName().toString());
        JSONArray els = new JSONArray();
        if (root != null) collect(root, els, new int[]{0, 0});
        out.put("elements", els);
        return out;
    }

    private void collect(AccessibilityNodeInfo n, JSONArray els, int[] cnt) throws Exception {
        if (cnt[0] >= MAX_ELEMENTS || cnt[1] >= MAX_VISITED) return;
        cnt[1]++;
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        CharSequence t = n.getText(), d = n.getContentDescription();
        boolean interesting = (t != null && t.length() > 0) || (d != null && d.length() > 0)
                || n.isClickable() || n.isEditable();
        if (interesting && b.width() > 0 && b.height() > 0) {
            JSONObject e = new JSONObject();
            e.put("i", cnt[0]++);
            e.put("text", t == null ? "" : t.toString());
            e.put("desc", d == null ? "" : d.toString());
            e.put("clickable", n.isClickable());
            e.put("editable", n.isEditable());
            e.put("x", b.centerX()); e.put("y", b.centerY());
            e.put("bounds", b.left + "," + b.top + "," + b.right + "," + b.bottom);
            els.put(e);
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            if (cnt[0] >= MAX_ELEMENTS || cnt[1] >= MAX_VISITED) return;
            AccessibilityNodeInfo c = n.getChild(i);
            if (c != null) { collect(c, els, cnt); c.recycle(); }
        }
    }

    /** Label of the smallest element containing (x,y), or "".
     *  Direct tree walk, no JSON: cheaper and more accurate than
     *  scanning a full observe() result (which returns big parents
     *  first and made the sensitive-word check unreliable). */
    public String labelAt(int x, int y) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return "";
        String[] best = {""};
        long[] bestArea = {Long.MAX_VALUE};
        labelWalk(root, x, y, best, bestArea, new int[]{0});
        return best[0];
    }

    private void labelWalk(AccessibilityNodeInfo n, int x, int y,
                           String[] best, long[] bestArea, int[] visited) {
        if (visited[0]++ >= MAX_VISITED) return;
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        if (b.contains(x, y)) {
            CharSequence t = n.getText(), d = n.getContentDescription();
            String label = ((t == null ? "" : t.toString())
                    + (d == null ? "" : d.toString())).trim();
            long area = (long) b.width() * b.height();
            if (!label.isEmpty() && area < bestArea[0]) {
                best[0] = label;
                bestArea[0] = area;
            }
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c != null) { labelWalk(c, x, y, best, bestArea, visited); c.recycle(); }
        }
    }

    /** True if any visible element text/desc contains any needle. */
    public boolean screenContainsAny(String... needles) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        return containsWalk(root, needles, new int[]{0});
    }

    private boolean containsWalk(AccessibilityNodeInfo n, String[] needles, int[] visited) {
        if (visited[0]++ >= MAX_VISITED) return false;
        CharSequence t = n.getText(), d = n.getContentDescription();
        for (String needle : needles) {
            if ((t != null && t.toString().contains(needle))
                    || (d != null && d.toString().contains(needle))) return true;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c != null) {
                boolean hit = containsWalk(c, needles, visited);
                c.recycle();
                if (hit) return true;
            }
        }
        return false;
    }

    public boolean tap(int x, int y) throws Exception {
        Path p = new Path(); p.moveTo(x, y);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 60)).build();
        return dispatch(g);
    }

    public boolean swipe(int x1, int y1, int x2, int y2, int ms) throws Exception {
        Path p = new Path(); p.moveTo(x1, y1); p.lineTo(x2, y2);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, Math.max(80, ms))).build();
        return dispatch(g);
    }

    private boolean dispatch(GestureDescription g) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Boolean> ok = new AtomicReference<>(false);
        main.post(() -> dispatchGesture(g, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription gd) { ok.set(true); latch.countDown(); }
            @Override public void onCancelled(GestureDescription gd) { latch.countDown(); }
        }, null));
        latch.await(5, TimeUnit.SECONDS);
        return ok.get();
    }

    public boolean typeText(String text) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focus == null) focus = findEditable(root);
        if (focus == null) return false;
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return focus.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }

    public boolean isPasswordFocus() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focus == null) focus = findEditable(root);
        return focus != null && focus.isPassword();
    }

    private AccessibilityNodeInfo findEditable(AccessibilityNodeInfo n) {
        if (n.isEditable()) return n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c != null) {
                AccessibilityNodeInfo r = findEditable(c);
                if (r != null) return r;
            }
        }
        return null;
    }

    public boolean key(String k) {
        switch (k.toLowerCase()) {
            case "back": return performGlobalAction(GLOBAL_ACTION_BACK);
            case "home": return performGlobalAction(GLOBAL_ACTION_HOME);
            case "recents": return performGlobalAction(GLOBAL_ACTION_RECENTS);
            case "notifications": return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
            default: return false;
        }
    }

    public String screenshotBase64() throws Exception {
        if (Build.VERSION.SDK_INT < 30) return null;
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> ref = new AtomicReference<>();
        takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
            @Override public void onSuccess(ScreenshotResult r) {
                try {
                    Bitmap bmp = Bitmap.wrapHardwareBuffer(r.getHardwareBuffer(), r.getColorSpace());
                    if (bmp != null) {
                        Bitmap soft = bmp.copy(Bitmap.Config.ARGB_8888, false);
                        int w = soft.getWidth(), h = soft.getHeight();
                        int longest = Math.max(w, h);
                        if (longest > 1080) {
                            float scale = 1080f / longest;
                            Bitmap scaled = Bitmap.createScaledBitmap(soft,
                                    Math.max(1, Math.round(w * scale)),
                                    Math.max(1, Math.round(h * scale)), true);
                            if (scaled != soft) { soft.recycle(); soft = scaled; }
                        }
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        soft.compress(Bitmap.CompressFormat.JPEG, 70, bos);
                        soft.recycle();
                        ref.set(Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP));
                    }
                } catch (Exception ignored) {}
                latch.countDown();
            }
            @Override public void onFailure(int code) { latch.countDown(); }
        });
        latch.await(8, TimeUnit.SECONDS);
        return ref.get();
    }
}
