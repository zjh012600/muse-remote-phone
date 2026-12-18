package cc.laobing.phone;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Floating indicator shown while Muse is controlling the phone.
 * - Pill at screen edge: dot + status text （觀看中/操作中/等待批准）
 * - Idle 3s: collapses to a small dot only
 * - Short-tap dot: expand panel with status + Stop button
 *   (Stop = reject pending approval + turn read-only mode on).
 *   Muse's own accessibility taps landing on the pill are refused
 *   server-side (isPointOnPill), so a short tap is safe for the user.
 * - Approval dialog is also an overlay, no need to return to MainActivity
 * - Draggable; FLAG_NOT_FOCUSABLE + NOT_TOUCH_MODAL so touches outside
 *   the pill pass through to the app underneath.
 * All entry points are no-ops (never crash) when overlay permission
 * has not been granted.
 */
public class Overlay {
    private static Overlay instance;
    private final Context ctx;
    private final WindowManager wm;
    private final Handler main = new Handler(Looper.getMainLooper());

    private LinearLayout pill;        // root of indicator window
    private TextView dotView;
    private TextView statusView;
    private LinearLayout panel;       // expanded area (status + stop)
    private TextView panelStatus;
    private WindowManager.LayoutParams pillParams;
    private boolean pillShown;
    private boolean expanded;
    private String currentStatus = "";

    private LinearLayout approvalView;
    private WindowManager.LayoutParams approvalParams;
    private boolean approvalShown;

    private final Runnable collapseRunnable = () -> {
        if (!expanded && approvalShown == false) setCollapsed(true);
    };

    private Overlay(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.wm = (WindowManager) this.ctx.getSystemService(Context.WINDOW_SERVICE);
    }

    public static synchronized Overlay get(Context ctx) {
        if (instance == null) instance = new Overlay(ctx);
        return instance;
    }

    public static boolean canDraw(Context ctx) {
        try {
            return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(ctx);
        } catch (Exception e) {
            return false;
        }
    }

    private int overlayType() {
        return Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
    }

    private GradientDrawable roundedBg(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    // ---------- indicator pill ----------

    private void ensurePill() {
        if (pill != null) return;
        pill = new LinearLayout(ctx);
        pill.setOrientation(LinearLayout.VERTICAL);
        pill.setBackground(roundedBg(Color.argb(220, 20, 20, 20), 48f));
        pill.setPadding(36, 28, 36, 28);

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        dotView = new TextView(ctx);
        dotView.setText("●");
        dotView.setTextColor(Color.rgb(80, 220, 120));
        dotView.setTextSize(24);
        row.addView(dotView);

        statusView = new TextView(ctx);
        statusView.setTextColor(Color.WHITE);
        statusView.setTextSize(14);
        statusView.setPadding(12, 0, 0, 0);
        row.addView(statusView);
        pill.addView(row);

        panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setVisibility(View.GONE);
        panelStatus = new TextView(ctx);
        panelStatus.setTextColor(Color.WHITE);
        panelStatus.setTextSize(14);
        panelStatus.setPadding(0, 12, 0, 8);
        panel.addView(panelStatus);
        Button stop = new Button(ctx);
        stop.setText("停止操控");
        stop.setOnClickListener(v -> stopControl());
        panel.addView(stop);
        pill.addView(panel);

        pillParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        // Right edge, well below search bars: Muse taps on search boxes
        // (top-left) must never hit the pill and expand the stop panel.
        pillParams.gravity = Gravity.TOP | Gravity.END;
        pillParams.x = 16;
        pillParams.y = 700;

        pill.setOnTouchListener(new View.OnTouchListener() {
            private int startX, startY;
            private float touchX, touchY;
            private long downAt;
            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = pillParams.x; startY = pillParams.y;
                        touchX = e.getRawX(); touchY = e.getRawY();
                        downAt = System.currentTimeMillis();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        // Gravity is TOP|END: x is the offset from the
                        // right edge, so dragging right must decrease x.
                        pillParams.x = Math.max(0, startX - (int) (e.getRawX() - touchX));
                        pillParams.y = Math.max(0, startY + (int) (e.getRawY() - touchY));
                        try { wm.updateViewLayout(pill, pillParams); } catch (Exception ignored) {}
                        return true;
                    case MotionEvent.ACTION_UP:
                        float dx = e.getRawX() - touchX, dy = e.getRawY() - touchY;
                        // Short tap expands. Muse's accessibility taps
                        // cannot reach here: the server refuses any tap
                        // landing on the pill (isPointOnPill).
                        if (Math.hypot(dx, dy) < 40) {
                            toggleExpanded();
                        }
                        return true;
                }
                return false;
            }
        });
    }

    /** True if a screen point lands on the indicator pill. Used by the
     *  server to refuse Muse's own taps on the pill, so the user's
     *  short tap can expand it without any risk of Muse hitting Stop. */
    public boolean isPointOnPill(int x, int y) {
        if (!pillShown || pill == null) return false;
        try {
            int[] loc = new int[2];
            pill.getLocationOnScreen(loc);
            return x >= loc[0] && x <= loc[0] + pill.getWidth()
                    && y >= loc[1] && y <= loc[1] + pill.getHeight();
        } catch (Exception e) {
            return false;
        }
    }

    private void setCollapsed(boolean collapsed) {
        if (pill == null) return;
        statusView.setVisibility(collapsed ? View.GONE : View.VISIBLE);
        if (collapsed) {
            panel.setVisibility(View.GONE);
            expanded = false;
        }
        refreshLayout();
    }

    private void toggleExpanded() {
        expanded = !expanded;
        if (expanded) {
            main.removeCallbacks(collapseRunnable);
            statusView.setVisibility(View.VISIBLE);
            panelStatus.setText("狀態：" + (currentStatus.isEmpty() ? "待機" : currentStatus)
                    + "\n點「停止操控」會拒絕待批准請求並降回第1層唯讀");
            panel.setVisibility(View.VISIBLE);
            // Auto-collapse the panel so the stop button never lingers
            // on screen where a later tap could hit it by accident.
            main.postDelayed(() -> {
                if (expanded) {
                    expanded = false;
                    panel.setVisibility(View.GONE);
                    scheduleCollapse();
                    refreshLayout();
                }
            }, 6000);
        } else {
            panel.setVisibility(View.GONE);
            scheduleCollapse();
        }
        refreshLayout();
    }

    private void refreshLayout() {
        if (pillShown) {
            try { wm.updateViewLayout(pill, pillParams); } catch (Exception ignored) {}
        }
    }

    private void scheduleCollapse() {
        main.removeCallbacks(collapseRunnable);
        main.postDelayed(collapseRunnable, 3000);
    }

    /** Show/update the indicator with a status, e.g. 觀看中/操作中/等待批准. */
    public void showStatus(String status) {
        if (!canDraw(ctx)) return;
        main.post(() -> {
            try {
                ensurePill();
                currentStatus = status;
                int lvl = McpServer.level(ctx);
                boolean ro = lvl == 1;
                statusView.setText("Muse " + status
                        + (lvl == 1 ? "（唯讀）" : lvl == 2 ? "（操控）" : "（全自動）"));
                statusView.setVisibility(View.VISIBLE);
                dotView.setTextColor(ro ? Color.rgb(240, 90, 90)
                        : status.contains("批准")
                        ? Color.rgb(255, 190, 60) : Color.rgb(80, 220, 120));
                if (!pillShown) {
                    wm.addView(pill, pillParams);
                    pillShown = true;
                } else {
                    refreshLayout();
                }
                main.removeCallbacks(collapseRunnable);
            } catch (Exception ignored) {}
        });
    }

    /** Tool call finished: keep dot visible, collapse to dot after 3s idle. */
    public void idle() {
        if (!canDraw(ctx)) return;
        main.post(() -> {
            try {
                if (!pillShown) return;
                currentStatus = "待機";
                if (!expanded) scheduleCollapse();
            } catch (Exception ignored) {}
        });
    }

    private void stopControl() {
        // Reject any pending approval and pause control via read-only mode.
        McpServer.resolveApproval(false);
        McpServer.setLevel(ctx, 1);
        currentStatus = "已停止（唯讀）";
        if (panelStatus != null) panelStatus.setText("狀態：已停止，已降回第1層唯讀\n在 App 首頁可重新調高權限層級");
        if (statusView != null) statusView.setText("Muse 已停止");
        if (dotView != null) dotView.setTextColor(Color.rgb(240, 90, 90));
        hideApproval();
        expanded = false;
        if (panel != null) panel.setVisibility(View.GONE);
        scheduleCollapse();
        refreshLayout();
    }

    // ---------- approval overlay ----------

    public void showApproval(String what) {
        showStatus("等待批准");
        if (!canDraw(ctx)) return;
        main.post(() -> {
            try {
                hideApprovalNow();
                approvalView = new LinearLayout(ctx);
                approvalView.setOrientation(LinearLayout.VERTICAL);
                approvalView.setBackground(roundedBg(Color.argb(245, 30, 30, 30), 32f));
                approvalView.setPadding(48, 40, 48, 40);

                TextView title = new TextView(ctx);
                title.setText("⚠️ Muse 請求批准");
                title.setTextColor(Color.WHITE);
                title.setTextSize(18);
                approvalView.addView(title);

                TextView body = new TextView(ctx);
                body.setText(what + "\n60 秒不答 = 拒絕");
                body.setTextColor(Color.rgb(230, 230, 230));
                body.setTextSize(16);
                body.setPadding(0, 16, 0, 24);
                approvalView.addView(body);

                LinearLayout buttons = new LinearLayout(ctx);
                buttons.setOrientation(LinearLayout.HORIZONTAL);
                Button yes = new Button(ctx);
                yes.setText("批准");
                yes.setOnClickListener(v -> { McpServer.resolveApproval(true); hideApproval(); });
                Button no = new Button(ctx);
                no.setText("拒絕");
                no.setOnClickListener(v -> { McpServer.resolveApproval(false); hideApproval(); });
                buttons.addView(yes);
                buttons.addView(no);
                approvalView.addView(buttons);

                approvalParams = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        overlayType(),
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                        PixelFormat.TRANSLUCENT);
                approvalParams.gravity = Gravity.CENTER;
                wm.addView(approvalView, approvalParams);
                approvalShown = true;
            } catch (Exception ignored) {}
        });
    }

    public void hideApproval() {
        main.post(this::hideApprovalNow);
    }

    private void hideApprovalNow() {
        try {
            if (approvalShown && approvalView != null) wm.removeView(approvalView);
        } catch (Exception ignored) {}
        approvalShown = false;
        approvalView = null;
    }
}
