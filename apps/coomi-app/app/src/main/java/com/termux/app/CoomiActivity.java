package com.termux.app;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import app.coomi.CoomiEngineMonitor;
import app.coomi.CoomiTheme;
import com.termux.R;

/** Fullscreen host; the session, not this Activity, owns the chat WebView. */
public class CoomiActivity extends Activity {
    public static final String EXTRA_ROUTE = "coomi.route";
    public static final String EXTRA_SESSION_ID = "coomi.session_id";
    public static final String EXTRA_PREFILL_DRAFT = "coomi.prefill_draft";
    public static final String EXTRA_RETURN_TO_SETUP = "coomi.return_to_setup";
    public static final String EXTRA_RETURN_TO_HOME_SETTINGS = "coomi.return_to_home_settings";
    private static final int REQUEST_OVERLAY = 2105;
    private CoomiChatSession mSession;
    private boolean mWaitingForPermission;
    private boolean mOpeningFloating;
    private boolean mRestoreHomeSettingsAfterQuickCommands;
    /** 启动失败页手动触发报错上报询问对话框。 */
    private Button mSplashFeedbackButton;

    @Override protected void onCreate(Bundle state) {
        CoomiTheme.applyWebTheme(this);
        super.onCreate(state);
        setContentView(R.layout.activity_coomi);
        CoomiTheme.applySystemBars(this);
        mWaitingForPermission = state != null && state.getBoolean("waitingOverlay");
        mRestoreHomeSettingsAfterQuickCommands = state != null
            && state.getBoolean("restoreHomeSettingsAfterQuickCommands");
        findViewById(R.id.btn_coomi_retry).setOnClickListener(v -> mSession.retryStart());
        mSplashFeedbackButton = findViewById(R.id.btn_coomi_feedback);
        mSplashFeedbackButton.setOnClickListener(v -> submitSplashFeedback());
        attachSession();
    }

    public void attachSession() {
        CoomiFloatingService.releaseForFullscreen();
        mSession = CoomiChatSession.get(this);
        mSession.attach(this, (ViewGroup) findViewById(R.id.coomi_webview), getIntent());
        getIntent().removeExtra(EXTRA_ROUTE);
        getIntent().removeExtra(EXTRA_SESSION_ID);
        getIntent().removeExtra(EXTRA_PREFILL_DRAFT);
    }

    void showSessionState(String message, boolean failed, boolean loaded) {
        findViewById(R.id.coomi_splash).setVisibility(loaded ? View.GONE : View.VISIBLE);
        findViewById(R.id.coomi_splash_spinner).setVisibility(failed ? View.GONE : View.VISIBLE);
        findViewById(R.id.btn_coomi_retry).setVisibility(failed ? View.VISIBLE : View.GONE);
        // 失败终态同时提供手动弹出「上报错误」询问窗口的入口；其余状态一律隐藏。
        mSplashFeedbackButton.setVisibility(failed ? View.VISIBLE : View.GONE);
        mSplashFeedbackButton.setEnabled(true);
        findViewById(R.id.coomi_loading_detail).setVisibility(View.GONE);
        TextView text = findViewById(R.id.coomi_loading_text);
        if (message != null) text.setText(message);
        text.setTextColor(ContextCompat.getColor(this, CoomiTheme.isDark(this)
            ? (failed ? R.color.coomi_night_danger : R.color.coomi_night_text_2)
            : (failed ? R.color.coomi_danger : R.color.coomi_text_2)));
    }

    /** 启动失败页点击上报按钮：同样弹出显式询问窗口，用户确认后单次上报。 */
    private void submitSplashFeedback() {
        TextView loadingText = findViewById(R.id.coomi_loading_text);
        String detail = loadingText != null ? loadingText.getText().toString() : "引擎启动失败";
        app.coomi.FeedbackManager.promptErrorReport(
            this, "startup_failure", "引擎启动失败", detail, false, true);
    }

    /** 桥接 reportError：统一委托给全局显式询问报错弹窗。 */
    public void showReportErrorDialog(String type, String title, String detail) {
        app.coomi.FeedbackManager.promptErrorReport(this, type, title, detail, false, false);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        mRestoreHomeSettingsAfterQuickCommands = intent.getBooleanExtra(
            EXTRA_RETURN_TO_HOME_SETTINGS, false);
        setIntent(intent);
        attachSession();
    }

    /** Return from the Web quick-command editor back to settings/chat. */
    public void closeQuickCommandsEditor() {
        mRestoreHomeSettingsAfterQuickCommands = false;
        finish();
        overridePendingTransition(
            R.anim.coomi_activity_close_enter, R.anim.coomi_activity_close_exit);
    }

    @Override protected void onResume() {
        super.onResume();
        mOpeningFloating = false;
        if (mSession != CoomiChatSession.peek() || mSession.isFloating() || !mSession.hasActivity()) attachSession();
        mSession.resume();
        CoomiTheme.applySystemBars(this);
        CoomiEngineMonitor.setAppForeground(true);
    }

    public void openFloatingWindow() {
        if (mOpeningFloating || mWaitingForPermission || mSession.isFloating()) return;
        if (!mSession.isLoaded()) {
            Toast.makeText(this, "请等待聊天加载完成", Toast.LENGTH_SHORT).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            mWaitingForPermission = true;
            try {
                startActivityForResult(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())), REQUEST_OVERLAY);
            } catch (RuntimeException error) {
                mWaitingForPermission = false;
                Toast.makeText(this, "无法打开悬浮窗权限设置", Toast.LENGTH_LONG).show();
            }
            return;
        }
        startFloating();
    }

    private void startFloating() {
        mOpeningFloating = true;
        try {
            ContextCompat.startForegroundService(this, new Intent(this, CoomiFloatingService.class));
        } catch (RuntimeException error) {
            mOpeningFloating = false;
            Toast.makeText(this, "无法打开悬浮窗：" + error.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        // 控制模式悬浮层的悬浮窗权限回传（bridge 在 CoomiChatSession，码 2106）。
        if (request == CoomiChatSession.REQUEST_CONTROL_FLOAT_OVERLAY) {
            boolean granted = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this);
            Toast.makeText(this, granted
                ? "悬浮窗权限已开启，正在显示悬浮层" : "悬浮窗权限未开启", Toast.LENGTH_SHORT).show();
            if (granted) app.coomi.CoomiFloatService.start(this);
            return;
        }
        if (request != REQUEST_OVERLAY || !mWaitingForPermission) return;
        mWaitingForPermission = false;
        if (Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)) startFloating();
        else Toast.makeText(this, "未授予悬浮窗权限，继续使用全屏聊天", Toast.LENGTH_SHORT).show();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("waitingOverlay", mWaitingForPermission);
        state.putBoolean("restoreHomeSettingsAfterQuickCommands", mRestoreHomeSettingsAfterQuickCommands);
        super.onSaveInstanceState(state);
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        CoomiTheme.applySystemBars(this);
        if (mSession != null) mSession.resume();
    }

    @Override protected void onPause() {
        if (mSession != null) mSession.flush();
        CoomiEngineMonitor.setAppForeground(false);
        super.onPause();
    }

    @Override public void onBackPressed() {
        if (mSession != null) mSession.onBackPressed();
    }

    @Override protected void onDestroy() {
        if (mSession != null) mSession.detach(this, isChangingConfigurations());
        mSession = null;
        super.onDestroy();
    }
}
