package cc.laobing.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;

// Foreground service so Android does not kill the MCP server in background.
public class KeepAliveService extends Service {
    private static final String CHANNEL_ID = "laobing_keepalive";
    private static final int NOTIFICATION_ID = 7467;
    private static final int A11Y_ALERT_ID = 7468;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean a11yAlertShown = false;

    public static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, KeepAliveService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Exception ignored) {
            // Background-start restrictions may reject this; MainActivity
            // start (foreground) is the reliable path.
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null
                && nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Muse 遙控手機保活", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("保持 Muse 連接服務在背景運行");
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = b.setContentTitle("Muse 遙控手機運行中")
                .setContentText("Muse 可經 Tailscale 內網連接此手機")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
        McpServer.ensureStarted(this);
        handler.postDelayed(this::watchA11y, 30000);
    }

    // Android will not let an app rebind its own accessibility
    // service. If the system toggle is on but the service is not
    // bound to this process (seen 2026-12-18 after a process
    // restart), the only cure is the user toggling it off/on,
    // so surface that instead of silently reporting "off".
    private void watchA11y() {
        handler.postDelayed(this::watchA11y, 60000);
        boolean mismatch = PhoneService.systemEnabled(this)
                && PhoneService.instance == null;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (!mismatch) {
            if (a11yAlertShown) { nm.cancel(A11Y_ALERT_ID); a11yAlertShown = false; }
            return;
        }
        if (a11yAlertShown) return;
        a11yAlertShown = true;
        Intent open = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        nm.notify(A11Y_ALERT_ID, b
                .setContentTitle("Muse 遙控手機：無障礙服務未綁定")
                .setContentText("系統開關開著但服務沒連上，請把無障礙關掉再打開一次")
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build());
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        McpServer.ensureStarted(this);
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
