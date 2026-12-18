package cc.laobing.phone;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.format.Formatter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.util.Enumeration;

public class MainActivity extends Activity {
    private TextView status;
    private RadioGroup levelGroup;
    private RadioButton[] levelBtns = new RadioButton[4];
    private LinearLayout root;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private static McpServer server;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        McpServer.ensureStarted(this);
        KeepAliveService.start(this);
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        }

        ScrollView scroll = new ScrollView(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("Muse 遙控手機");
        title.setTextSize(28);
        root.addView(title);

        status = new TextView(this);
        status.setTextSize(16);
        root.addView(status);

        Button a11y = new Button(this);
        a11y.setText("開啟無障礙服務");
        a11y.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(a11y);

        Button overlayBtn = new Button(this);
        overlayBtn.setText("開啟懸浮窗");
        overlayBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
            }
        });
        root.addView(overlayBtn);

        TextView levelTitle = new TextView(this);
        levelTitle.setText("\n權限層級（一步一步往上開，付款那一下永遠停）：");
        levelTitle.setTextSize(18);
        root.addView(levelTitle);
        levelGroup = new RadioGroup(this);
        String[] levelTexts = {
            "",
            "第1層 唯讀：只能看螢幕，不能點、不能打開其他 App",
            "第2層 操控：能點、能輸入、能打開其他 App；系統彈窗與下單要你批准",
            "第3層 付款前全自動：彈窗自動「總是允許→打開」，下單自動走到付款頁停駐"
        };
        for (int lvl = 1; lvl <= 3; lvl++) {
            RadioButton rb = new RadioButton(this);
            rb.setText(levelTexts[lvl]);
            rb.setTextSize(16);
            rb.setId(lvl);
            levelBtns[lvl] = rb;
            levelGroup.addView(rb);
        }
        levelGroup.check(McpServer.level(this));
        levelGroup.setOnCheckedChangeListener((g, id) -> McpServer.setLevel(this, id));
        root.addView(levelGroup);

        TextView note = new TextView(this);
        note.setText("\n使用方式：\n1. 點上方按鈕，在系統設定開啟「Muse 遙控手機」無障礙服務\n"
                + "2. 手機開 Tailscale，與 Muse 同一內網\n"
                + "3. 把上方地址與令牌給 Muse 連接\n"
                + "權限分三層，在上方一步一步往上開；付款那一下永遠停駐，不會替你付。操控時螢幕右邊緣有圓點指示，短點圓點展開停止按鈕。");
        root.addView(note);

        setContentView(scroll);
        tick();
    }

    private void tick() {
        handler.postDelayed(this::tick, 1000);
        boolean on = PhoneService.instance != null;
        boolean sysOn = PhoneService.systemEnabled(this);
        String a11yText = on ? "已開啟（已連接）"
                : sysOn ? "系統開關開著，但服務未綁定——請進系統設定把無障礙關掉再打開一次"
                : "未開啟";
        // Keep the tier selector truthful: the overlay stop button
        // drops the tier to 1 while this activity is in background.
        int lvl = McpServer.level(this);
        if (levelGroup != null && levelGroup.getCheckedRadioButtonId() != lvl) {
            levelGroup.check(lvl);
        }
        String[] lvlNames = {"", "第1層 唯讀", "第2層 操控", "第3層 付款前全自動"};
        status.setText("\n無障礙服務：" + a11yText
                + "\n權限層級：" + lvlNames[lvl]
                + "\n懸浮窗：" + (Overlay.canDraw(this) ? "已授權" : "未授權（點下方按鈕開啟）")
                + "\n連接地址：http://" + tailscaleIp() + ":" + McpServer.PORT + "/mcp"
                + "\n令牌：" + McpServer.token(this) + "\n");
        String pending = McpServer.pendingApproval.get();
        // approval buttons rebuilt each tick when pending changes
        if (pending != null && root.findViewWithTag("approve") == null) {
            TextView ask = new TextView(this);
            ask.setTag("approve");
            ask.setText("⚠️ Muse 請求：" + pending);
            ask.setTextSize(20);
            root.addView(ask, 2);
            Button yes = new Button(this);
            yes.setTag("approve");
            yes.setText("批准");
            yes.setOnClickListener(v -> { McpServer.resolveApproval(true); clearApproval(); });
            root.addView(yes, 3);
            Button no = new Button(this);
            no.setTag("approve");
            no.setText("拒絕");
            no.setOnClickListener(v -> { McpServer.resolveApproval(false); clearApproval(); });
            root.addView(no, 4);
        } else if (pending == null) {
            clearApproval();
        }
    }

    private void clearApproval() {
        android.view.View v;
        while ((v = root.findViewWithTag("approve")) != null) root.removeView(v);
    }

    private String tailscaleIp() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            String fallback = "手機IP";
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        String ip = a.getHostAddress();
                        if (ip.startsWith("100.")) return ip; // Tailscale CGNAT range
                        fallback = ip;
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return "手機IP";
        }
    }
}
