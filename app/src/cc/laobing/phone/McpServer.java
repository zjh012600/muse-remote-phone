package cc.laobing.phone;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Enumeration;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class McpServer {
    public static final int PORT = 7467;
    private final Context ctx;
    private volatile boolean running;
    // approval gate
    public static final AtomicReference<String> pendingApproval = new AtomicReference<>();
    private static volatile CountDownLatch approvalLatch;
    private static volatile boolean approvalResult;
    private static final Object WRITE_LOCK = new Object();

    public McpServer(Context ctx) { this.ctx = ctx; }

    public static String token(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences("laobing", Context.MODE_PRIVATE);
        String t = sp.getString("token", null);
        if (t == null) {
            t = java.util.UUID.randomUUID().toString().replace("-", "")
                    + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            sp.edit().putString("token", t).apply();
        }
        return t;
    }

    // Permission tiers, set in the app UI, cumulative:
    //   1 唯讀: observe/screenshot only, no taps, no launching apps
    //   2 操控: tap/swipe/type/launch allowed, but system launch
    //     dialogs are left for the user and buy/submit/send/transfer
    //     taps ask for approval
    //   3 付款前全自動: launch dialogs auto-handled （總是允許→打開）,
    //     checkout flows run to the payment page unattended.
    //     Final payment is hard-refused at every tier; there is no tier 4.
    // Migration: installs from before tiers derive level from the old
    // readonly switch (readonly on -> 1, off -> 3, preserving behavior).
    public static int level(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences("laobing", Context.MODE_PRIVATE);
        if (sp.contains("perm_level")) return sp.getInt("perm_level", 1);
        return sp.getBoolean("readonly", false) ? 1 : 3;
    }

    public static void setLevel(Context ctx, int lvl) {
        ctx.getSharedPreferences("laobing", Context.MODE_PRIVATE).edit()
                .putInt("perm_level", lvl)
                .putBoolean("readonly", lvl == 1)
                .apply();
    }

    public static boolean readOnly(Context ctx) {
        return level(ctx) == 1;
    }

    public static void resolveApproval(boolean ok) {
        approvalResult = ok;
        pendingApproval.set(null);
        CountDownLatch l = approvalLatch;
        if (l != null) l.countDown();
    }

    private boolean askApproval(String what) throws Exception {
        pendingApproval.set(what);
        approvalLatch = new CountDownLatch(1);
        Overlay.get(ctx).showApproval(what); // overlay dialog, no need to open app
        boolean answered;
        try {
            answered = approvalLatch.await(60, TimeUnit.SECONDS);
        } finally {
            Overlay.get(ctx).hideApproval();
        }
        pendingApproval.set(null);
        return answered && approvalResult;
    }

    private static McpServer instance;
    public static synchronized void ensureStarted(Context ctx) {
        if (instance == null) instance = new McpServer(ctx.getApplicationContext());
        instance.start();
    }
    // Only bind the Tailscale (100.x CGNAT) address, never 0.0.0.0.
    // If Tailscale is not up yet, wait and retry every 5s.
    static InetAddress tailscaleAddress() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()
                            && a.getHostAddress().startsWith("100.")) return a;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public void start() {
        if (running) return;
        running = true;
        new Thread(() -> {
            while (running) {
                InetAddress addr = tailscaleAddress();
                if (addr == null) { sleepQuiet(5000); continue; }
                try (ServerSocket ss = new ServerSocket(PORT, 50, addr)) {
                    while (running) {
                        Socket s = ss.accept();
                        new Thread(() -> handle(s)).start();
                    }
                } catch (Exception e) {
                    sleepQuiet(1000); // address gone / bind failed: re-resolve and retry
                }
            }
        }).start();
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int MAX_BODY_BYTES = 1024 * 1024;

    // Read one CRLF/LF-terminated line as raw bytes; returns null on EOF.
    // headerBytes[0] accumulates total header size for the 16KB cap.
    private String readHeaderLine(InputStream in, int[] headerBytes) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        boolean any = false;
        while ((c = in.read()) != -1) {
            any = true;
            headerBytes[0]++;
            if (headerBytes[0] > MAX_HEADER_BYTES) throw new Exception("header too large");
            if (c == '\n') break;
            if (c != '\r') buf.write(c);
        }
        if (!any) return null;
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(90000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            int[] headerBytes = {0};
            String line = readHeaderLine(in, headerBytes);
            if (line == null) { s.close(); return; }
            long len = 0; String auth = ""; boolean chunked = false;
            while ((line = readHeaderLine(in, headerBytes)) != null && !line.isEmpty()) {
                String low = line.toLowerCase();
                if (low.startsWith("content-length:")) {
                    try { len = Long.parseLong(line.substring(15).trim()); }
                    catch (NumberFormatException e) { reply(out, 400, "{\"error\":\"bad content-length\"}"); s.close(); return; }
                }
                if (low.startsWith("authorization:")) auth = line.substring(14).trim();
                if (low.startsWith("transfer-encoding:") && low.contains("chunked")) chunked = true;
            }
            if (chunked) { reply(out, 400, "{\"error\":\"chunked not supported\"}"); s.close(); return; }
            if (len < 0 || len > MAX_BODY_BYTES) { reply(out, 413, "{\"error\":\"body too large\"}"); s.close(); return; }
            byte[] buf = new byte[(int) len];
            int read = 0;
            while (read < len) { int n = in.read(buf, read, (int) len - read); if (n < 0) break; read += n; }
            if (!auth.equals("Bearer " + token(ctx))) {
                reply(out, 401, "{\"error\":\"unauthorized\"}");
                s.close(); return;
            }
            JSONObject req = new JSONObject(new String(buf, 0, read, StandardCharsets.UTF_8));
            JSONObject resp = dispatch(req);
            reply(out, 200, resp.toString());
            s.close();
        } catch (Exception e) {
            try { reply(s.getOutputStream(), 500, "{\"error\":\"" + e + "\"}"); } catch (Exception ignored) {}
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private void reply(OutputStream out, int code, String body) throws Exception {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String h = "HTTP/1.1 " + code + " OK\r\nContent-Type: application/json\r\nContent-Length: "
                + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.UTF_8));
        out.write(b);
        out.flush();
    }

    private JSONObject dispatch(JSONObject req) throws Exception {
        JSONObject resp = new JSONObject();
        resp.put("jsonrpc", "2.0");
        if (req.has("id")) resp.put("id", req.get("id"));
        String method = req.optString("method");
        if (method.equals("initialize")) {
            JSONObject r = new JSONObject();
            r.put("protocolVersion", "2025-03-26");
            r.put("capabilities", new JSONObject().put("tools", new JSONObject()));
            r.put("serverInfo", new JSONObject().put("name", "laobing-phone").put("version", "1.8"));
            resp.put("result", r);
        } else if (method.equals("tools/list")) {
            resp.put("result", new JSONObject().put("tools", toolList()));
        } else if (method.equals("tools/call")) {
            JSONObject p = req.getJSONObject("params");
            String name = p.getString("name");
            JSONObject args = p.optJSONObject("arguments");
            if (args == null) args = new JSONObject();
            String text;
            boolean isErr = false;
            boolean watching = name.equals("phone_status") || name.equals("phone_observe")
                    || name.equals("phone_screenshot") || name.equals("phone_apps")
                    || name.equals("phone_wait");
            Overlay.get(ctx).showStatus(watching ? "觀看中" : "操作中");
            // Serialize write tools: concurrent gestures/approvals race.
            // Read-only tools (status/observe/screenshot) stay parallel.
            try {
                if (watching) {
                    text = callTool(name, args);
                } else {
                    synchronized (WRITE_LOCK) { text = callTool(name, args); }
                }
            }
            catch (Exception e) { text = "error: " + e.getMessage(); isErr = true; }
            finally { Overlay.get(ctx).idle(); }
            JSONObject r = new JSONObject();
            r.put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", text)));
            r.put("isError", isErr);
            resp.put("result", r);
        } else if (method.startsWith("notifications/")) {
            resp.put("result", new JSONObject());
        } else {
            resp.put("error", new JSONObject().put("code", -32601).put("message", "unknown method"));
        }
        return resp;
    }

    private JSONArray toolList() throws Exception {
        String[][] tools = {
            {"phone_status", "Phone and accessibility service status"},
            {"phone_observe", "Read current screen element tree with coordinates"},
            {"phone_screenshot", "Screenshot as base64 JPEG (long edge <=1080)"},
            {"phone_apps", "List launchable apps"},
            {"phone_launch", "Launch app by package name"},
            {"phone_tap", "Tap at x,y"},
            {"phone_type", "Type text into focused field"},
            {"phone_key", "back/home/recents/notifications"},
            {"phone_swipe", "Swipe x1,y1 to x2,y2"},
            {"phone_wait", "Wait milliseconds then observe"},
        };
        JSONArray arr = new JSONArray();
        for (String[] t : tools) {
            arr.put(new JSONObject().put("name", t[0]).put("description", t[1])
                    .put("inputSchema", new JSONObject().put("type", "object")));
        }
        return arr;
    }

    // Permission model (user, 2026-12-18): everything before payment is
    // automated — launching apps, system "allow opening app" dialogs,
    // 领券购买 / 立即购买 / 提交订单 all proceed without asking.
    // The one stop is payment itself: final-pay buttons are hard-refused
    // (no approval can override), and on a payment-password screen taps
    // and typing are refused. Sending messages / transfers still ask,
    // because those are irreversible and not part of a checkout flow.
    private static final String[] FINAL_PAY = {
        "立即支付", "确认支付", "确认付款", "立即付款",
        "支付密码", "输入密码", "指纹支付", "刷脸支付", "面容支付"
    };
    private static final String[] ASK_FIRST = {"发送", "转账"};
    // Checkout steps: approval at tier 2, automated at tier 3.
    private static final String[] BUY_STEPS = {
        "领券购买", "立即购买", "提交订单", "去结算", "确认订单"
    };

    private static boolean containsAny(String label, String[] words) {
        for (String w : words) if (label.contains(w)) return true;
        return false;
    }

    private String callTool(String name, JSONObject a) throws Exception {
        PhoneService svc = PhoneService.instance;
        switch (name) {
            case "phone_status": {
                JSONObject o = new JSONObject();
                boolean sysOn = PhoneService.systemEnabled(ctx);
                o.put("accessibility", svc != null);
                o.put("a11y_bound", svc != null);
                o.put("a11y_system_enabled", sysOn);
                if (sysOn && svc == null) o.put("a11y_hint",
                        "system toggle is ON but service not bound to app process; "
                        + "user must toggle accessibility off and on once in system settings");
                o.put("app", svc == null ? "" : svc.foregroundApp());
                o.put("readonly", readOnly(ctx));
                o.put("level", level(ctx));
                return o.toString();
            }
            case "phone_observe":
                requireSvc(svc);
                return svc.observe().toString();
            case "phone_screenshot": {
                requireSvc(svc);
                String b64 = svc.screenshotBase64();
                return b64 == null ? "screenshot unavailable" : b64;
            }
            case "phone_apps": {
                PackageManager pm = ctx.getPackageManager();
                JSONArray arr = new JSONArray();
                List<ApplicationInfo> apps = pm.getInstalledApplications(0);
                for (ApplicationInfo ai : apps) {
                    if (pm.getLaunchIntentForPackage(ai.packageName) != null) {
                        arr.put(new JSONObject().put("name", pm.getApplicationLabel(ai).toString())
                                .put("package", ai.packageName));
                    }
                }
                return arr.toString();
            }
            case "phone_launch": {
                guardWrite();
                String pkg = a.getString("package");
                Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
                if (i == null) return "no launch intent for " + pkg;
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                Thread.sleep(1200);
                if (svc == null) return "launched";
                // System dialog "X 想要打开 Y 应用程序" with 总是允许 +
                // 打开/取消: handle it ourselves (always-allow, then
                // open) instead of leaving it for the user.
                JSONObject after = level(ctx) >= 3 ? autoHandleLaunchDialog(svc, 4) : null;
                return (after != null ? after : svc.observe()).toString();
            }
            case "phone_tap": {
                guardWrite(); requireSvc(svc);
                int x = a.getInt("x"), y = a.getInt("y");
                if (Overlay.get(ctx).isPointOnPill(x, y))
                    return "tap refused: point is on the Muse indicator pill";
                if (svc.screenContainsAny("支付密码", "请输入密码"))
                    return "stopped before payment: payment-password screen, user takes over";
                String label = svc.labelAt(x, y);
                if (containsAny(label, FINAL_PAY))
                    return "stopped before payment: refused final-pay tap「" + label + "」";
                if (containsAny(label, ASK_FIRST)
                        || (level(ctx) < 3 && containsAny(label, BUY_STEPS))) {
                    if (!askApproval("点按「" + label + "」")) return "user denied or timed out: " + label;
                }
                boolean ok = svc.tap(x, y);
                Thread.sleep(400);
                JSONObject after = level(ctx) >= 3 ? autoHandleLaunchDialog(svc, 1) : null;
                return "tap " + ok + " " + (after != null ? after : svc.observe()).toString();
            }
            case "phone_type": {
                guardWrite(); requireSvc(svc);
                String text = a.getString("text");
                if (text.length() > 2000) return "error: text too long (max 2000 chars)";
                if (svc.isPasswordFocus())
                    return "stopped before payment: refused typing into a password field";
                boolean ok = svc.typeText(text);
                Thread.sleep(250);
                return "type " + ok + " " + svc.observe().toString();
            }
            case "phone_key": {
                guardWrite(); requireSvc(svc);
                boolean ok = svc.key(a.getString("key"));
                Thread.sleep(600);
                return "key " + ok + " " + svc.observe().toString();
            }
            case "phone_swipe": {
                guardWrite(); requireSvc(svc);
                boolean ok = svc.swipe(a.getInt("x1"), a.getInt("y1"), a.getInt("x2"), a.getInt("y2"),
                        a.optInt("ms", 300));
                Thread.sleep(400);
                return "swipe " + ok + " " + svc.observe().toString();
            }
            case "phone_wait": {
                Thread.sleep(Math.min(10000, a.optInt("ms", 1000)));
                return svc == null ? "waited" : svc.observe().toString();
            }
            default:
                return "unknown tool " + name;
        }
    }

    /** Samsung-style system dialog: "X 想要打开 Y 应用程序" with a
     *  总是允许 checkbox and 取消/打开 buttons. Per the permission
     *  model this is pre-payment plumbing, so Muse handles it:
     *  tick 总是允许 first, then tap 打开. Polls briefly because the
     *  dialog can appear a beat after the launch/tap that caused it.
     *  Returns the post-dialog observe, or the observe that showed
     *  no dialog (so callers can reuse it instead of re-reading). */
    private JSONObject autoHandleLaunchDialog(PhoneService svc, int attempts) {
        try {
            for (int attempt = 0; attempt < attempts; attempt++) {
                JSONObject obs = svc.observe();
                JSONArray els = obs.getJSONArray("elements");
                JSONObject always = null, open = null;
                boolean isLaunchDialog = false;
                for (int i = 0; i < els.length(); i++) {
                    JSONObject e = els.getJSONObject(i);
                    String t = e.optString("text");
                    if (t.contains("想要打开") && t.contains("应用程序")) isLaunchDialog = true;
                    if (t.equals("总是允许")) always = e;
                    if (t.equals("打开")) open = e;
                }
                if (isLaunchDialog && open != null) {
                    if (always != null) {
                        svc.tap(always.getInt("x"), always.getInt("y"));
                        Thread.sleep(350);
                    }
                    svc.tap(open.getInt("x"), open.getInt("y"));
                    Thread.sleep(900);
                    return svc.observe();
                }
                if (attempt == attempts - 1) return obs;
                Thread.sleep(400);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void requireSvc(PhoneService svc) throws Exception {
        if (svc == null) throw new Exception(PhoneService.systemEnabled(ctx)
                ? "accessibility toggle ON but service not bound; ask user to toggle it off and on once"
                : "accessibility service not enabled");
    }

    private void guardWrite() throws Exception {
        if (readOnly(ctx)) throw new Exception("permission tier 1 (read-only): raise the tier in the app to allow control");
    }
}
