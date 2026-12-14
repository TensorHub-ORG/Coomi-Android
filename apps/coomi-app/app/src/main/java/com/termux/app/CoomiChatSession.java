package com.termux.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.MutableContextWrapper;
import android.view.ViewGroup;
import java.lang.ref.WeakReference;
import java.util.function.Consumer;
import android.content.Intent;
import android.content.ServiceConnection;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.text.TextUtils;
import android.util.Base64;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;


import com.termux.BuildConfig;

import app.coomi.CoomiAppearanceActivity;
import app.coomi.CoomiBackupActivity;
import app.coomi.CoomiConstants;
import app.coomi.CoomiDemo;
import app.coomi.CoomiEngineMonitor;
import app.coomi.CoomiLauncherActivity;
import app.coomi.CoomiService;
import app.coomi.CoomiSetupActivity;
import app.coomi.CoomiTheme;
import app.coomi.CoomiAccessibilityService;
import app.coomi.CoomiFloatService;
import app.coomi.CoomiPowService;
import app.coomi.ShizukuAccessController;
import com.termux.R;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;
import static com.termux.app.CoomiActivity.EXTRA_ROUTE;
import static com.termux.app.CoomiActivity.EXTRA_SESSION_ID;
import static com.termux.app.CoomiActivity.EXTRA_PREFILL_DRAFT;
import static com.termux.app.CoomiActivity.EXTRA_RETURN_TO_SETUP;

/** Owns the single chat WebView and bridge independently of any Activity lifetime. */
public final class CoomiChatSession extends ContextWrapper {
    private static CoomiChatSession sInstance;
    private WeakReference<CoomiActivity> mActivity = new WeakReference<>(null);
    private final MutableContextWrapper mWebContext;
    private Intent mIntent = new Intent();
    private boolean mFloating;
    private boolean mBoundRequested;
    private boolean mDestroyed;
    private boolean mPageFinished;
    private String mLoadingMessage;
    private boolean mLoadingFailed;
    private Consumer<Activity> mRequestAction;
    private long mRequestStartedAt;
    private WeakReference<CoomiChatRequestActivity> mRequestActivity = new WeakReference<>(null);
    private long mLastBackPressAt;
    private static final String COOMI_TUI_SESSION_NAME = "coomi";
    private static final long REQUEST_STALE_MS = 8_000L;
    /** F8 语音陪伴 TTS：惰性初始化，speak 前按需创建；生命周期结束统一 shutdown。 */
    private TextToSpeech mTts;
    private String mTtsPending;
    private float mTtsRate = 1.0f;

    public static CoomiChatSession get(Context context) {
        if (sInstance == null) sInstance = new CoomiChatSession(context.getApplicationContext());
        return sInstance;
    }

    public static CoomiChatSession peek() { return sInstance; }

    private CoomiChatSession(Context context) {
        super(context);
        mWebContext = new MutableContextWrapper(context);
        mWebView = new WebView(mWebContext);
        configureWebView();
    }

    public WebView webView() { return mWebView; }
    public boolean isFloating() { return mFloating; }
    public boolean isLoaded() { return mPageFinished; }
    public boolean hasActivity() { return activity() != null; }
    public boolean hasPendingRequest() { return hasActiveRequest(); }

    private boolean hasActiveRequest() {
        CoomiChatRequestActivity host = mRequestActivity.get();
        if (host != null && (host.isFinishing() || host.isDestroyed())) {
            mRequestActivity.clear();
            host = null;
        }
        if (mRequestAction != null && host == null
            && System.currentTimeMillis() - mRequestStartedAt > REQUEST_STALE_MS) {
            mRequestAction = null;
            mRequestStartedAt = 0L;
        }
        return mRequestAction != null || host != null;
    }

    private void clearRequestLock() {
        mRequestAction = null;
        mRequestStartedAt = 0L;
        CoomiChatRequestActivity host = mRequestActivity.get();
        mRequestActivity.clear();
        if (host != null && !host.isFinishing() && !host.isDestroyed()) {
            host.finish();
        }
    }

    private CoomiActivity activity() {
        CoomiActivity host = mActivity.get();
        return host == null || host.isDestroyed() || host.isFinishing() ? null : host;
    }

    public void attach(CoomiActivity host, ViewGroup container, Intent intent) {
        mActivity = new WeakReference<>(host);
        mIntent = new Intent(intent);
        detachWebView();
        mWebContext.setBaseContext(host);
        container.addView(mWebView, new ViewGroup.LayoutParams(-1, -1));
        mWebView.setVisibility(mPageFinished ? View.VISIBLE : View.GONE);
        host.showSessionState(mLoadingMessage, mLoadingFailed, mPageFinished);
        setFloating(false);
        if (mPageLoaded) navigateToRoute(intent);
        else start();
    }

    public void detach(CoomiActivity host, boolean changingConfigurations) {
        if (mActivity.get() != host) return;
        mActivity.clear();
        if (!mFloating) detachWebView();
        if (mWebContext.getBaseContext() == host) mWebContext.setBaseContext(getApplicationContext());
        if (!changingConfigurations && !mFloating && !hasActiveRequest()) destroy();
    }

    public void detachWebView() {
        if (mWebView != null && mWebView.getParent() instanceof ViewGroup)
            ((ViewGroup) mWebView.getParent()).removeView(mWebView);
        shutdownTts();
    }

    // ── F8 语音陪伴：系统 TTS（惰性初始化，随会话生命周期释放） ──
    private void ensureTts() {
        if (mTts != null) return;
        mTts = new TextToSpeech(getApplicationContext(), status -> {
            if (status != TextToSpeech.SUCCESS) { mTts = null; return; }
            String pending = mTtsPending;
            mTtsPending = null;
            if (pending != null) speakTts(pending);
        });
        mTts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String utteranceId) {}
            @Override public void onDone(String utteranceId) { notifyTtsDone(); }
            @Override public void onError(String utteranceId) { notifyTtsDone(); }
        });
    }

    private void speakTts(String text) {
        if (mTts == null) {
            mTtsPending = text;
            ensureTts();
            return;
        }
        mTts.setSpeechRate(mTtsRate);
        mTts.setPitch(1.0f);
        mTts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "coomi-tts");
    }

    private void stopTts() {
        if (mTts != null) mTts.stop();
    }

    private void setTtsRateInternal(float rate) {
        mTtsRate = Math.max(0.5f, Math.min(2.0f, rate));
        if (mTts != null) mTts.setSpeechRate(mTtsRate);
    }

    private void notifyTtsDone() {
        runOnUiThread(() -> {
            if (mWebView != null && mPageFinished)
                mWebView.evaluateJavascript("window.dispatchEvent(new Event('coomi:tts-done'))", null);
        });
    }

    private void shutdownTts() {
        if (mTts != null) {
            mTts.stop();
            mTts.shutdown();
            mTts = null;
        }
        mTtsPending = null;
    }

    public void useWindowContext(Context context) { mWebContext.setBaseContext(context); }

    public void setFloating(boolean floating) {
        mFloating = floating;
        evaluateJavascript("window.__coomiFloating=" + floating
            + ";window.dispatchEvent(new CustomEvent('coomi:floating-state',{detail:" + floating + "}))");
    }

    public void moveActivityToBackground() {
        CoomiActivity host = activity();
        if (host != null) host.moveTaskToBack(true);
        mActivity.clear();
    }

    public void restoreFullscreen() {
        Intent intent = new Intent(this, CoomiActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        startActivity(intent);
    }

    public void closeFloating() {
        setFloating(false);
        CoomiActivity host = activity();
        if (host != null) host.attachSession();
        else if (mWebView != null) mWebView.evaluateJavascript(
            "window.dispatchEvent(new Event('coomi:flush-persistence'))",
            value -> { if (!mFloating && !hasActivity()) destroy(); });
    }

    public void flush() { evaluateJavascript("window.dispatchEvent(new Event('coomi:flush-persistence'))"); }

    private void runOnUiThread(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) { if (!mDestroyed) action.run(); }
        else mHandler.post(() -> { if (!mDestroyed) action.run(); });
    }

    private Intent getIntent() { return mIntent; }

    @Override public void startActivity(Intent intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        super.startActivity(intent);
    }

    private void withRequestActivity(Consumer<Activity> action) {
        runOnUiThread(() -> {
            if (hasActiveRequest()) {
                Toast.makeText(this, "请先完成当前系统操作", Toast.LENGTH_SHORT).show();
                return;
            }
            mRequestAction = action;
            mRequestStartedAt = System.currentTimeMillis();
            try {
                startActivity(new Intent(this, CoomiChatRequestActivity.class));
            } catch (RuntimeException error) {
                clearRequestLock();
                cancelPendingRequest();
                Toast.makeText(this, "无法打开系统窗口：" + error.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
    }

    void runRequest(CoomiChatRequestActivity host, boolean recreated) {
        mRequestActivity = new WeakReference<>(host);
        Consumer<Activity> action = mRequestAction;
        mRequestAction = null;
        mRequestStartedAt = 0L;
        if (action != null) {
            try { action.accept(host); }
            catch (RuntimeException error) {
                clearRequestLock();
                cancelPendingRequest();
                Toast.makeText(this, "无法打开系统窗口：" + error.getMessage(), Toast.LENGTH_LONG).show();
                host.finish();
            }
        } else if (!recreated) host.finish();
    }

    void releaseRequest(CoomiChatRequestActivity host, boolean changingConfigurations, boolean delivered) {
        if (mRequestActivity.get() == host) mRequestActivity.clear();
        if (!changingConfigurations && !delivered) {
            mRequestAction = null;
            mRequestStartedAt = 0L;
            cancelPendingRequest();
        }
    }

    private void cancelPendingRequest() {
        if (mPendingImportRequestId != null) {
            emitFilesImported(new JSONArray(), mPendingImportRequestId);
            mPendingImportRequestId = null;
        }
        if (mPendingExportRequestId != null) {
            String id = mPendingExportRequestId;
            clearPendingExport();
            emitFileExported(id, null);
        }
        mPendingImageBytes = null;
    }

    private void startActivityForResult(Intent intent, int requestCode) {
        withRequestActivity(host -> host.startActivityForResult(intent, requestCode));
    }

    private static final String LOG_TAG = "CoomiActivity";
    private static final int REQUEST_IMPORT_FILES = 2101;
    private static final int REQUEST_AUTHORIZE_TREE = 2102;
    private static final int REQUEST_EXPORT_FILE = 2103;
    private static final int REQUEST_SAVE_IMAGE = 2104;
    /** 旧系统（API < 29）走 SAF 保存对话框时的待写图片数据。 */
    private byte[] mPendingImageBytes;
    private String mPendingImageName;


    private WebView mWebView;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private CoomiService mCoomiService;
    private boolean mStartRequested;
    private boolean mPageLoaded;
    private int mAutomaticRecoveryAttempts;
    private String mPendingExportPath;
    private String mPendingExportName;
    private String mPendingImportRequestId;
    private String mPendingExportRequestId;
    /** 控制模式悬浮层的悬浮窗权限回传码（区别于 CoomiActivity 自己的 2105）。 */
    public static final int REQUEST_CONTROL_FLOAT_OVERLAY = 2106;
    private final ShizukuAccessController shizukuController = new ShizukuAccessController();
    private String pendingShizukuCommand;
    private final Runnable mExportTimeout = () -> {
        clearRequestLock();
        if (mPendingExportRequestId == null) {
            clearPendingExport();
            return;
        }
        String requestId = mPendingExportRequestId;
        clearPendingExport();
        emitTransferProgress("导出失败：系统导出窗口 30 秒未响应", 0);
        emitFileExported(requestId, null);
    };

    private final ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            mCoomiService = ((CoomiService.LocalBinder) service).getService();
            ensureEngineRunning();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            mCoomiService = null;
            mStartRequested = false;
        }
    };

    private void start() {
        showLoading(getString(R.string.coomi_starting));
        if (CoomiDemo.isEnabled()) { startDemo(); return; }
        if (mBoundRequested) return;
        // Comax DeepSeek 验证码登录需要官方 PoW 求解器常驻（与引擎同目录文件队列，读 COOMI_HOME）。
        try {
            CoomiPowService.start(this);
        } catch (Throwable ignored) {
            // PoW 服务不可用不影响其它功能，验证码登录会退回明确报错。
        }
        try {
            startService(new Intent(this, CoomiEngineMonitor.class));
        } catch (RuntimeException restricted) {
            Logger.logWarn(LOG_TAG, "Cannot start CoomiEngineMonitor directly: " + restricted.getMessage());
        }
        Intent intent = new Intent(this, CoomiService.class);
        try {
            startService(intent);
        } catch (RuntimeException restricted) {
            Logger.logWarn(LOG_TAG, "Cannot start CoomiService directly: " + restricted.getMessage());
        }
        mBoundRequested = bindService(intent, mConnection, Context.BIND_AUTO_CREATE);
        if (!mBoundRequested) showFailure(getString(R.string.coomi_engine_exited), null);
    }

    public void resume() {
        applyThemeToWebView();
    }

    /**
     * 演示模式的「启动」：把 web.zip 解到 filesDir/web，然后加载 https://coomi.local/。
     * 请求全部由 {@link CoomiDemo#serve} 就地应答，不出网、不碰引擎。
     */
    private void startDemo() {
        showLoading(getString(R.string.coomi_demo_loading));
        new Thread(() -> {
            final File dir = CoomiDemo.ensureWebDir(this);
            runOnUiThread(() -> {
                if (mWebView == null) return;
                if (dir == null) {
                    showFailure(getString(R.string.coomi_demo_failed), null);
                    return;
                }
                mPageLoaded = true;
                mWebView.loadUrl(CoomiDemo.START_URL);
            });
        }).start();
    }

    /** Start the engine unless it is already up, then wait for health. */
    private void ensureEngineRunning() {
        if (mStartRequested || mCoomiService == null) return;
        mStartRequested = true;

        mCoomiService.getEngineStatus(status -> {
            if (mDestroyed || mCoomiService == null) return;
            if ("running".equals(status.stdout)) {
                onEngineReady(mCoomiService.getEnginePort());
                return;
            }
            showLoading(getString(R.string.coomi_engine_starting));
            mCoomiService.startEngine(result -> {
                if (mDestroyed) return;
                if (!result.success) {
                    attemptAutomaticRecovery();
                    return;
                }
                waitForEngine();
            });
        });
    }

    private void attemptAutomaticRecovery() {
        if (mCoomiService != null && mAutomaticRecoveryAttempts < 1) {
            mAutomaticRecoveryAttempts++;
            showLoading(getString(R.string.coomi_engine_starting));
            mCoomiService.restartEngine(result -> {
                if (mDestroyed) return;
                if (result.success) waitForEngine();
                else showFailure(getString(R.string.coomi_engine_exited), null);
            });
            return;
        }
        showFailure(getString(R.string.coomi_engine_exited), null);
    }

    /** 失败后允许原地重试，否则用户只能杀进程。 */
    public void retryStart() {
        mStartRequested = false;
        mAutomaticRecoveryAttempts = 0;
        if (CoomiDemo.isEnabled()) { startDemo(); return; }
        showLoading(getString(R.string.coomi_engine_starting));
        if (mBoundRequested) ensureEngineRunning(); else start();
    }

    /** Poll the service until the bridge answers, surfacing log tails as progress. */
    private void waitForEngine() {
        final long deadline = System.currentTimeMillis()
            + CoomiConstants.ENGINE_START_TIMEOUT_SEC * 1000L;

        Runnable poll = new Runnable() {
            @Override
            public void run() {
                if (mCoomiService == null) return;
                mCoomiService.getEngineStatus(status -> {
                    if (mDestroyed || mCoomiService == null) return;
                    if ("running".equals(status.stdout)) {
                        onEngineReady(mCoomiService.getEnginePort());
                        return;
                    }
                    if ("stopped".equals(status.stdout)) {
                        attemptAutomaticRecovery();
                        return;
                    }
                    if (System.currentTimeMillis() > deadline) {
                        attemptAutomaticRecovery();
                        return;
                    }
                    mHandler.postDelayed(this, 2000);
                });
            }
        };
        mHandler.postDelayed(poll, 1000);
    }

    private void onEngineReady(int port) {
        if (mDestroyed || mPageLoaded) return;
        mPageLoaded = true;
        Logger.logInfo(LOG_TAG, "Engine ready on port " + port);
        // 访问令牌：由 Android 侧注入 URL query，前端 JS 读取后用于所有 API/WS 调用。
        String token = mCoomiService != null ? mCoomiService.getEngineToken() : "";
        // 支持从控制台直达特定前端路由（如 SKILL/MCP 管理页 #/catalog）。
        String route = getIntent().getStringExtra(EXTRA_ROUTE);
        String prefill = getIntent().getStringExtra(EXTRA_PREFILL_DRAFT);
        String sessionId = getIntent().getStringExtra(EXTRA_SESSION_ID);
        String url = "http://127.0.0.1:" + port + "/?token=" + token
            + (route != null && !route.equals("#/") ? "&entry=console" : "")
            + (sessionId != null && !sessionId.isEmpty() ? "&session_id=" + Uri.encode(sessionId) : "")
            + (route != null && route.startsWith("#") ? route : "");
        final String target = url;
        runOnUiThread(() -> {
            mWebView.loadUrl(target);
            if (prefill != null && !prefill.isEmpty()) {
                mHandler.postDelayed(() -> evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('coomi:prefill-draft',{detail:{sessionId:window.__coomiSessionId||'',text:" + JSONObject.quote(prefill) + "}}))"), 800);
            }
        });
    }

    /** Reused singleTask instances switch SPA routes without reloading the WebView. */
    private void navigateToRoute(Intent intent) {
        if (mWebView == null || !mPageLoaded || intent == null) return;
        String route = intent.getStringExtra(EXTRA_ROUTE);
        String prefill = intent.getStringExtra(EXTRA_PREFILL_DRAFT);
        String sessionId = intent.getStringExtra(EXTRA_SESSION_ID);
        runOnUiThread(() -> {
            if (route != null && route.startsWith("#/")) {
                mWebView.evaluateJavascript("window.dispatchEvent(new CustomEvent('coomi:navigate',{detail:{route:"
                    + JSONObject.quote(route.substring(1)) + "}}))", null);
            }
            if (sessionId != null && !sessionId.isEmpty()) {
                mWebView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('coomi:open-session',{detail:{sessionId:" + JSONObject.quote(sessionId) + "}}))",
                    null);
            }
            if (prefill != null && !prefill.isEmpty()) {
                mHandler.postDelayed(() -> evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('coomi:prefill-draft',{detail:{text:" + JSONObject.quote(prefill) + "}}))"), 350);
            }
        });
    }

    /** Reset a reused singleTask host before rebuilding the native dashboard/settings stack. */
    void navigateToRoot() {
        if (mWebView == null || !mPageLoaded) return;
        runOnUiThread(() -> mWebView.evaluateJavascript("window.location.hash='/'", null));
    }

    private void configureWebView() {
        WebSettings s = mWebView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        // The bridge serves everything over loopback HTTP; no local file access needed.
        s.setAllowContentAccess(false);
        s.setAllowFileAccess(false);
        // 调试端口仅在 debug 构建开启：release 构建不经调试端口暴露页面内存中的令牌/密钥。
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);
        mWebView.addJavascriptInterface(new AndroidBridge(), "CoomiAndroid");

        mWebView.setWebViewClient(new WebViewClient() {
            /** 演示包用假域名装本地文件；正式包不拦，让它照常走 loopback。 */
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if ("/__coomi_appearance/chat-background".equals(request.getUrl().getPath())) {
                    try {
                        String mimeType = CoomiTheme.backgroundMimeType(
                            CoomiChatSession.this, CoomiTheme.SURFACE_CHAT);
                        InputStream background = CoomiTheme.openBackground(
                            CoomiChatSession.this, CoomiTheme.SURFACE_CHAT);
                        if (background == null) return null;
                        return new WebResourceResponse(
                            mimeType,
                            null,
                            background);
                    } catch (Exception ignored) {
                        return null;
                    }
                }
                if (!CoomiDemo.isEnabled()) return null;
                return CoomiDemo.serve(CoomiChatSession.this, request.getUrl());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // 前端已经可见了，整块闪屏一起收掉，避免残留的 spinner 盖在页面上。
                mPageFinished = true;
                CoomiActivity host = activity();
                if (host != null) host.showSessionState(null, false, true);
                mWebView.setVisibility(View.VISIBLE);
                // 页面加载完把系统深浅色同步给前端（重新加载会清掉之前注入的属性）。
                applyThemeToWebView();
                setFloating(mFloating);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if ("coomi".equals(request.getUrl().getScheme())
                    && "dashboard".equals(request.getUrl().getHost())) {
                    openDashboard();
                    return true;
                }
                // 外部链接（非本机 loopback）交给系统浏览器，避免远程页面留在 WebView
                // 内继续持有 JS bridge（防跨域调用 openFile/exportFile 等敏感桥方法）。
                String host = request.getUrl().getHost();
                if (!"127.0.0.1".equals(host) && !"localhost".equals(host)) {
                    try {
                        Intent external = new Intent(Intent.ACTION_VIEW, request.getUrl());
                        startActivity(external);
                    } catch (Exception ignored) { /* 无浏览器则留在 WebView */ }
                    return true;
                }
                return false;
            }
        });
    }

    private void showLoading(String text) { showState(text, false); }

    private void showFailure(String message, String detail) {
        // 引擎启动失败时弹出显式询问窗口，用户同意后才单次上报。
        final String reason = detail == null || detail.isEmpty() ? message : detail;
        app.coomi.FeedbackManager.promptErrorReport(
            CoomiChatSession.this, "startup_failure", "引擎启动失败", reason, true, false);
        showState(message, true);
    }

    private void showState(String message, boolean failed) {
        runOnUiThread(() -> {
            mLoadingMessage = message;
            mLoadingFailed = failed;
            CoomiActivity host = activity();
            if (host != null) host.showSessionState(message, failed, mPageFinished);
        });
    }

    public void openDashboard() {
        flush();
        if (mIntent.getBooleanExtra(EXTRA_RETURN_TO_SETUP, false)) {
            Intent intent = new Intent(this, CoomiSetupActivity.class);
            intent.putExtra(CoomiSetupActivity.EXTRA_START_STEP, CoomiConstants.STEP_AUTH);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
            CoomiActivity host = activity();
            if (host != null) host.overridePendingTransition(
                R.anim.coomi_activity_close_enter, R.anim.coomi_activity_close_exit);
            return;
        }
        // 无控制台架构：所有旧控制台跳转统一导向应用内设置中心。
        if (mWebView != null && mPageLoaded) {
            runOnUiThread(() -> mWebView.evaluateJavascript(
                "window.dispatchEvent(new CustomEvent('coomi:navigate',{detail:{route:'/settings'}}))", null));
        }
    }

    /** 是否深色：按三档主题偏好（system 跟随系统）计算，Web 内容与原生状态栏共用。 */
    private boolean isDark() {
        return CoomiTheme.isDark(this);
    }

    /** 把深浅色写入 <html data-theme>，前端 global.css 据此切换暗色主题。 */
    private void applyThemeToWebView() {
        if (mWebView == null) return;
        String mode = CoomiTheme.getMode(this);
        String webTheme = CoomiTheme.MODE_SYSTEM.equals(mode) ? (isDark() ? "dark" : "light") : mode;
        String appearance = CoomiTheme.appearanceJson(this);
        runOnUiThread(() -> evaluateJavascript(
            "document.documentElement.setAttribute('data-theme','" + webTheme + "');"
                + "window.__coomiApplyAppearance&&window.__coomiApplyAppearance(" + appearance + ")"));
    }

    private final class AndroidBridge {
        @JavascriptInterface
        public void openFloatingWindow() {
            runOnUiThread(() -> {
                CoomiActivity host = activity();
                if (host != null && !mFloating) host.openFloatingWindow();
            });
        }

        @JavascriptInterface
        public void openDashboard() { runOnUiThread(CoomiChatSession.this::openDashboard); }

        /** 由原生二级设置页进入 Web 全屏编辑器时，关闭宿主并回到原页面。 */
        @JavascriptInterface
        public void closeHostActivity() {
            runOnUiThread(() -> {
                flush();
                CoomiActivity host = activity();
                if (host == null) return;
                host.closeQuickCommandsEditor();
            });
        }

        /** 前端上报任务状态（running/done），更新通知栏「任务执行中/已完成」。 */
        @JavascriptInterface
        public void updateTaskStatus(String status) {
            CoomiEngineMonitor.setTaskStatus(status);
        }

        /**
         * Reports whether the task belongs to a background session. Keeping
         * this as a separate bridge method preserves compatibility with older
         * Web bundles while the 1.4.5 bundle can target a specific session.
         */
        @JavascriptInterface
        public void updateTaskStatusDetails(String status, String sessionId, boolean background) {
            CoomiEngineMonitor.setTaskStatus(status, sessionId, background);
        }

        /** F8 语音陪伴：朗读文本（惰性初始化系统 TTS；init 未完成时暂存补读）。 */
        @JavascriptInterface
        public void speak(String text) {
            if (text == null || text.trim().isEmpty()) return;
            runOnUiThread(() -> speakTts(text));
        }

        /** F8 语音陪伴：停止当前朗读。 */
        @JavascriptInterface
        public void ttsStop() {
            runOnUiThread(CoomiChatSession.this::stopTts);
        }

        /** F8 语音陪伴：设置语速（0.5–2.0，1.0 为正常）。 */
        @JavascriptInterface
        public void setTtsRate(double rate) {
            runOnUiThread(() -> setTtsRateInternal((float) rate));
        }

        /** 前端真实运行时异常：在当前任意前台界面弹出显式询问窗口，用户确认后单次上报。 */
        @JavascriptInterface
        public void reportError(String type, String title, String detail) {
            CoomiActivity host = activity();
            app.coomi.FeedbackManager.promptErrorReport(
                host != null ? host : CoomiChatSession.this,
                type, title, detail, false, false);
        }

        /** 当前主题档位（system/light/dark），前端初始化时同步。 */
        @JavascriptInterface
        public String getThemeMode() {
            return CoomiTheme.getMode(CoomiChatSession.this);
        }

        @JavascriptInterface
        public String getAppearanceConfig() {
            return CoomiTheme.appearanceJson(CoomiChatSession.this);
        }

        @JavascriptInterface
        public void setMottoFont(String font) {
            CoomiTheme.setMottoFont(CoomiChatSession.this, font);
            runOnUiThread(() -> {
                applyThemeToWebView();
                sendBroadcast(new Intent(CoomiTheme.ACTION_THEME_CHANGED).setPackage(getPackageName()));
            });
        }

        /** 前端设置页切换主题档位：持久化 + 刷新 Web 主题与原生状态栏。 */
        @JavascriptInterface
        public void setThemeMode(String mode) {
            if (CoomiTheme.isCustomEnabled(CoomiChatSession.this)) return;
            CoomiTheme.setMode(CoomiChatSession.this, mode);
            runOnUiThread(() -> {
                applyThemeToWebView();
                CoomiActivity host = activity();
                if (host != null) CoomiTheme.applySystemBars(host);
                sendBroadcast(new Intent(CoomiTheme.ACTION_THEME_CHANGED).setPackage(getPackageName()));
            });
        }

        @JavascriptInterface
        public void setDisplayScale(double scale) {
            CoomiTheme.setDisplayScale(CoomiChatSession.this, (int) Math.round(scale * 100d));
            runOnUiThread(() -> {
                applyThemeToWebView();
                sendBroadcast(new Intent(CoomiTheme.ACTION_THEME_CHANGED).setPackage(getPackageName()));
            });
        }

        /**
         * 新会话快捷指令必须跨引擎随机端口保存；Web localStorage 只作为当前页面缓存，
         * Android SharedPreferences 才是原生应用中的持久化权威值。
         */
        @JavascriptInterface
        public String getQuickCommands() {
            return getSharedPreferences("coomi_settings", android.content.Context.MODE_PRIVATE)
                .getString("coomi.quick_commands.v1", "");
        }

        @JavascriptInterface
        public boolean setQuickCommands(String json) {
            if (json == null || json.length() > 256_000) return false;
            return getSharedPreferences("coomi_settings", android.content.Context.MODE_PRIVATE)
                .edit().putString("coomi.quick_commands.v1", json).commit();
        }

        @JavascriptInterface
        public void importFiles() {
            mPendingImportRequestId = null;
            runOnUiThread(CoomiChatSession.this::launchImportPicker);
        }

        @JavascriptInterface
        public void importFilesForRequest(String requestId) {
            mPendingImportRequestId = requestId;
            runOnUiThread(CoomiChatSession.this::launchImportPicker);
        }

        @JavascriptInterface
        public void authorizeFolder() {
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                startActivityForResult(intent, REQUEST_AUTHORIZE_TREE);
            });
        }

        @JavascriptInterface
        public void exportFile(String path, String suggestedName) {
            mPendingExportRequestId = null;
            launchExportPicker(path, suggestedName);
        }

        /** 用系统其它 app 打开文件（图片/文档等），走 FileProvider 授权。 */
        @JavascriptInterface
        public void openFile(String path) {
            runOnUiThread(() -> {
                try {
                    File file = new File(path);
                    if (!file.isFile()) {
                        Toast.makeText(CoomiChatSession.this, "文件不存在：" + path, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(
                        CoomiChatSession.this, getPackageName() + ".fileprovider", file);
                    Intent intent = new Intent(Intent.ACTION_VIEW);
                    intent.setDataAndType(uri, mimeFromName(file.getName()));
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(intent);
                } catch (Exception error) {
                    Toast.makeText(CoomiChatSession.this,
                        "无法打开文件：" + error.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
        }

        private String mimeFromName(String name) {
            String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase() : "";
            String mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (mime != null) return mime;
            switch (ext) {
                case "md": case "markdown": case "txt": case "log": case "sh":
                case "py": case "rs": case "js": case "ts": case "vue": case "json":
                case "toml": case "yaml": case "yml": case "conf": case "ini":
                    return "text/plain";
                case "svg": return "image/svg+xml";
                default: return "application/octet-stream";
            }
        }

        @JavascriptInterface
        public void exportFileForRequest(String requestId, String path, String suggestedName) {
            mPendingExportRequestId = requestId;
            launchExportPicker(path, suggestedName);
        }

        /** 当前安装的 versionCode（检查更新页显示/对比用）。 */
        @JavascriptInterface
        public boolean getTestUpdateDotEnabled() { return app.coomi.UpdateChecker.isTestUpdateDotEnabled(CoomiChatSession.this); }
        @JavascriptInterface
        public void setTestUpdateDotEnabled(boolean enabled) { app.coomi.UpdateChecker.setTestUpdateDotEnabled(CoomiChatSession.this, enabled); }
        @JavascriptInterface
        public boolean getUpdateRemindersEnabled() { return app.coomi.UpdateChecker.remindersEnabled(CoomiChatSession.this); }
        @JavascriptInterface
        public void setUpdateRemindersEnabled(boolean enabled) { app.coomi.UpdateChecker.setRemindersEnabled(CoomiChatSession.this, enabled); }

        @JavascriptInterface
        public int getAppVersionCode() {
            return app.coomi.UpdateChecker.currentVersionCode(CoomiChatSession.this);
        }
        @JavascriptInterface
        public String getAppVersionName() {
            return BuildConfig.VERSION_NAME;
        }

        /** 从 web 检查更新页发起下载并安装（复用更新源的签名校验流程）。 */
        @JavascriptInterface
        public void installApk(String url, String version) {
            runOnUiThread(() -> {
                CoomiActivity host = activity();
                if (version != null && version.contains("-test") && host != null) {
                    new android.app.AlertDialog.Builder(host).setTitle("安装测试版 " + version)
                        .setMessage("测试版包含实验性改动，可能存在不稳定情况。确定下载安装？")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("安装测试版", (dialog, which) -> app.coomi.UpdateChecker.downloadAndInstall(CoomiChatSession.this, url, version)).show();
                } else app.coomi.UpdateChecker.downloadAndInstall(CoomiChatSession.this, url, version);
            });
        }

        /**
         * 保存图片（data URL）到相册或下载目录。
         * Android 10+（API 29+）：MediaStore 免权限直写，弹二选一；
         * 旧系统：走 SAF「另存为」对话框（用户自选位置，免权限）。
         */
        @JavascriptInterface
        public void saveImageData(String dataUrl, String fileName) {
            byte[] bytes = decodeDataUrl(dataUrl);
            if (bytes == null) {
                Toast.makeText(CoomiChatSession.this, "图片数据无效", Toast.LENGTH_SHORT).show();
                return;
            }
            final String mime = mimeFromDataUrl(dataUrl);
            withRequestActivity(host -> {
                if (Build.VERSION.SDK_INT >= 29) {
                    new AlertDialog.Builder(host)
                        .setTitle("保存图片")
                        .setItems(new String[]{"保存到相册", "保存到下载目录"}, (dialog, which) -> {
                            new Thread(() -> {
                                boolean ok = saveViaMediaStore(which == 0, bytes, mime, fileName);
                                runOnUiThread(() -> Toast.makeText(
                                    CoomiChatSession.this, ok ? "已保存" : "保存失败", Toast.LENGTH_SHORT).show());
                            }).start();
                        })
                        .setNegativeButton("取消", null)
                        .setOnDismissListener(dialog -> host.finish())
                        .show();
                } else {
                    // 旧系统：SAF 另存为（免存储权限）
                    mPendingImageBytes = bytes;
                    mPendingImageName = TextUtils.isEmpty(fileName) ? "coomi-image.png" : fileName;
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType(mime);
                    intent.putExtra(Intent.EXTRA_TITLE, mPendingImageName);
                    host.startActivityForResult(intent, REQUEST_SAVE_IMAGE);
                }
            });
        }

        /** 解析 data:image/png;base64,.... → bytes；非法返回 null。 */
        private byte[] decodeDataUrl(String dataUrl) {
            try {
                int comma = dataUrl.indexOf("base64,");
                if (comma < 0) return null;
                return Base64.decode(dataUrl.substring(comma + "base64,".length()), Base64.DEFAULT);
            } catch (Exception e) {
                return null;
            }
        }

        private String mimeFromDataUrl(String dataUrl) {
            try {
                int semi = dataUrl.indexOf(';');
                int colon = dataUrl.indexOf(':');
                if (colon >= 0 && semi > colon) return dataUrl.substring(colon + 1, semi);
            } catch (Exception ignored) { }
            return "image/png";
        }

        /** API 29+：MediaStore 直写相册（Pictures/Coomi）或下载目录（Download/Coomi）。 */
        private boolean saveViaMediaStore(boolean toGallery, byte[] bytes, String mime, String fileName) {
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
                values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                values.put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    (toGallery ? Environment.DIRECTORY_PICTURES : Environment.DIRECTORY_DOWNLOADS) + "/Coomi");
                Uri collection = toGallery
                    ? MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    : MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                Uri uri = getContentResolver().insert(collection, values);
                if (uri == null) return false;
                try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) return false;
                    out.write(bytes);
                }
                return true;
            } catch (Exception e) {
                Logger.logError(LOG_TAG, "saveViaMediaStore failed: " + e.getMessage());
                return false;
            }
        }

        private void launchExportPicker(String path, String suggestedName) {
            runOnUiThread(() -> {
                File source = new File(path);
                if (!source.isFile()) {
                    emitTransferProgress("导出失败：文件不存在", 0);
                    if (mPendingExportRequestId != null) {
                        String requestId = mPendingExportRequestId;
                        clearPendingExport();
                        emitFileExported(requestId, null);
                    }
                    return;
                }
                mPendingExportPath = source.getAbsolutePath();
                mPendingExportName = TextUtils.isEmpty(suggestedName) ? source.getName() : suggestedName;
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/octet-stream");
                intent.putExtra(Intent.EXTRA_TITLE, mPendingExportName);
                try {
                    startActivityForResult(intent, REQUEST_EXPORT_FILE);
                    if (mPendingExportRequestId != null) {
                        mHandler.removeCallbacks(mExportTimeout);
                        mHandler.postDelayed(mExportTimeout, 30_000L);
                    }
                } catch (Exception error) {
                    String requestId = mPendingExportRequestId;
                    clearPendingExport();
                    emitTransferProgress("导出失败：" + error.getMessage(), 0);
                    emitFileExported(requestId, null);
                }
            });
        }

        @JavascriptInterface
        public boolean getDigitalLifeEnabled() {
            return CoomiTheme.isDigitalLifeEnabled(CoomiChatSession.this);
        }

        @JavascriptInterface
        public void setDigitalLifeEnabled(boolean enabled) {
            CoomiTheme.setDigitalLifeEnabled(CoomiChatSession.this, enabled);
        }

        /** 任务完成通知开关（设置页）：读取 app 设置（SharedPreferences，默认开）。 */
        @JavascriptInterface
        public boolean getTaskNotifyEnabled() {
            return CoomiEngineMonitor.isTaskNotifyEnabled(CoomiChatSession.this);
        }

        /** 任务完成通知开关（设置页）：写入 app 设置（SharedPreferences）。 */
        @JavascriptInterface
        public void setTaskNotifyEnabled(boolean enabled) {
            CoomiEngineMonitor.setTaskNotifyEnabled(CoomiChatSession.this, enabled);
        }

        // ── 控制模式（来自 Comax：无障碍 + 悬浮层 + Shizuku 兜底）──────

        /** 控制模式：返回当前前台应用包名（用于待机检测进入微信/QQ 聊天页）。
         *  优先用无障碍服务的事件与窗口信息（免授权、无额外依赖），
         *  无障碍未开启时回退到 ActivityManager。 */
        @JavascriptInterface
        public String controlForegroundApp() {
            String fromAccessibility = CoomiAccessibilityService.currentPackage();
            if (fromAccessibility != null && !fromAccessibility.isEmpty()) return fromAccessibility;
            try {
                android.app.ActivityManager am =
                    (android.app.ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    java.util.List<android.app.ActivityManager.RunningTaskInfo> tasks =
                        am.getRunningTasks(1);
                    if (tasks != null && !tasks.isEmpty() && tasks.get(0) != null
                        && tasks.get(0).topActivity != null) {
                        return tasks.get(0).topActivity.getPackageName();
                    }
                }
            } catch (Exception ignored) { }
            return "";
        }

        /** 控制模式：把文本写入当前前台聊天输入框并发送。
         *  无障碍可用时直接按控件定位（不受输入法、布局位置影响）；
         *  否则回退到 Shizuku 的 input 命令。 */
        @JavascriptInterface
        public void controlSendText(String text) {
            if (text == null || text.isEmpty()) return;
            if (CoomiAccessibilityService.isReady()) {
                boolean ok = CoomiAccessibilityService.get().pasteAndSend(text);
                if (ok) {
                    runOnUiThread(() -> Toast.makeText(CoomiChatSession.this,
                        "已发送", Toast.LENGTH_SHORT).show());
                    return;
                }
            }
            String result = runShizukuCommand(
                "input text '" + text.replace("'", "") + "' && sleep 0.3 && input keyevent 66");
            runOnUiThread(() -> Toast.makeText(CoomiChatSession.this,
                "控制发送：" + (result.isEmpty() ? "等待授权/执行" : result), Toast.LENGTH_SHORT).show());
        }

        /** 无障碍服务是否已开启（控制模式的主要操控后端）。 */
        @JavascriptInterface
        public boolean isAccessibilityEnabled() {
            return CoomiAccessibilityService.isReady();
        }

        /** 跳到系统无障碍设置页，让用户手动开启（系统不允许 App 自行开启）。 */
        @JavascriptInterface
        public void requestAccessibilityPermission() {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                    Toast.makeText(CoomiChatSession.this,
                        "请在「已下载的服务」里开启「控制模式：让 Coomi 替你操作屏幕」",
                        Toast.LENGTH_LONG).show();
                } catch (Exception error) {
                    Toast.makeText(CoomiChatSession.this, "无法打开无障碍设置", Toast.LENGTH_SHORT).show();
                }
            });
        }

        /** 悬浮层权限（SYSTEM_ALERT_WINDOW）是否已授予。 */
        @JavascriptInterface
        public boolean isOverlayGranted() {
            return canDrawOverlays();
        }

        /** 申请悬浮层权限；低版本 ROM 无此开关时退化为直接可用。 */
        @JavascriptInterface
        public void requestOverlayPermission() {
            runOnUiThread(() -> {
                if (canDrawOverlays()) {
                    Toast.makeText(CoomiChatSession.this, "悬浮窗权限已开启", Toast.LENGTH_SHORT).show();
                    return;
                }
                CoomiActivity host = activity();
                if (host == null) {
                    Toast.makeText(CoomiChatSession.this, "请先回到聊天页面再授权悬浮窗", Toast.LENGTH_SHORT).show();
                    return;
                }
                try {
                    Intent intent = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                    host.startActivityForResult(intent, REQUEST_CONTROL_FLOAT_OVERLAY);
                } catch (Exception error) {
                    Toast.makeText(CoomiChatSession.this, "无法打开悬浮窗权限设置", Toast.LENGTH_SHORT).show();
                }
            });
        }

        /** 显示桌面悬浮层（展开态卡片）。 */
        @JavascriptInterface
        public void setControlSession(String sessionId, String providerId, String model) {
            CoomiFloatService.setSession(sessionId, providerId, model);
        }

        @JavascriptInterface
        public void startControlFloat() {
            if (!canDrawOverlays()) {
                runOnUiThread(() -> Toast.makeText(CoomiChatSession.this,
                    "需要先开启悬浮窗权限", Toast.LENGTH_SHORT).show());
                return;
            }
            CoomiFloatService.start(CoomiChatSession.this);
        }

        /** 关闭桌面悬浮层。 */
        @JavascriptInterface
        public void stopControlFloat() {
            CoomiFloatService.stop(CoomiChatSession.this);
        }

        /** 悬浮层是否在运行。 */
        @JavascriptInterface
        public boolean isControlFloatRunning() {
            return CoomiFloatService.isRunning();
        }

        /** 追加一条到悬浮层的思考区：title 是当前动作，body 是细节。 */
        @JavascriptInterface
        public void pushControlFloat(String title, String body) {
            CoomiFloatService.pushTrace(CoomiChatSession.this, title, body);
        }

        /** 只刷新悬浮层顶部的状态行（如「正在思考」「正在调用工具」）。 */
        @JavascriptInterface
        public void pushControlStatus(String status) {
            CoomiFloatService.pushStatus(CoomiChatSession.this, status);
        }

        /** 跳转到 QQ 群（捐赠/交流）。Android 里跳群需要走 QQ 的临时会话协议。 */
        @JavascriptInterface
        public void openQQGroup() {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW);
                    intent.setData(Uri.parse("https://qm.qq.com/q/2JVYVRKnBe"));
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                } catch (Throwable error) {
                    Toast.makeText(CoomiChatSession.this, "无法打开 QQ，请手动搜索群号 1108467806", Toast.LENGTH_LONG).show();
                }
            });
        }

        /** 收起为全宽窄条带 / 重新展开操作面板。 */
        @JavascriptInterface
        public void setControlFloatCollapsed(boolean collapsed) {
            CoomiFloatService.setCollapsed(CoomiChatSession.this, collapsed);
        }

        /** 点击屏幕坐标（无障碍手势）。 */
        @JavascriptInterface
        public boolean controlTap(float x, float y) {
            if (CoomiAccessibilityService.isReady()
                && CoomiAccessibilityService.get().tap(x, y)) {
                return true;
            }
            // 无障碍不可用或手势失败时，退回 Shizuku 的 input tap。
            String result = runShizukuCommand(
                "input tap " + Math.round(x) + " " + Math.round(y));
            return result != null && !result.contains("waiting_auth") && !result.isEmpty();
        }

        /** 滑动（x1,y1 → x2,y2，durationMs 毫秒）。 */
        @JavascriptInterface
        public boolean controlSwipe(float x1, float y1, float x2, float y2, long durationMs) {
            if (CoomiAccessibilityService.isReady()
                && CoomiAccessibilityService.get().swipe(x1, y1, x2, y2, durationMs)) {
                return true;
            }
            String result = runShizukuCommand("input swipe "
                + Math.round(x1) + " " + Math.round(y1) + " "
                + Math.round(x2) + " " + Math.round(y2) + " " + durationMs);
            return result != null && !result.contains("waiting_auth") && !result.isEmpty();
        }

        /** 全局动作：back / home / recents / notifications。 */
        @JavascriptInterface
        public boolean controlGlobalAction(String action) {
            if (!CoomiAccessibilityService.isReady()) return false;
            return CoomiAccessibilityService.get().globalAction(action);
        }

        /** 按文字点击控件（如「发送」「确定」）。 */
        @JavascriptInterface
        public boolean controlClickText(String label) {
            if (!CoomiAccessibilityService.isReady()) return false;
            return CoomiAccessibilityService.get().clickText(label);
        }

        /** 当前输入框里的文字，便于上层判断是否已填充。 */
        @JavascriptInterface
        public String controlCurrentInput() {
            if (!CoomiAccessibilityService.isReady()) return "";
            return CoomiAccessibilityService.get().currentInputText();
        }

        // ── 无控制台架构：统一设置中心原生桥接能力 ────────────────────────

        @JavascriptInterface
        public boolean isDemoMode() {
            return CoomiDemo.isEnabled();
        }

        @JavascriptInterface
        public int getEnginePort() {
            return mCoomiService != null ? mCoomiService.getEnginePort() : CoomiConstants.DEFAULT_ENGINE_PORT;
        }

        @JavascriptInterface
        public String getEngineLogTail(int lines) {
            return CoomiService.readEngineLogTail(lines > 0 ? Math.min(lines, 500) : 120);
        }

        @JavascriptInterface
        public boolean copyText(String text) {
            if (text == null) return false;
            runOnUiThread(() -> {
                try {
                    android.content.ClipboardManager cm =
                        (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("Coomi", text));
                    }
                } catch (Exception ignored) { }
            });
            return true;
        }

        @JavascriptInterface
        public void openTerminal() {
            runOnUiThread(() -> {
                if (CoomiDemo.isEnabled()) {
                    Toast.makeText(CoomiChatSession.this, R.string.coomi_demo_dash_unavailable, Toast.LENGTH_SHORT).show();
                    return;
                }
                try {
                    Intent intent = new Intent(CoomiChatSession.this, TermuxActivity.class);
                    intent.putExtra(TermuxConstants.TERMUX_PACKAGE_NAME + ".app.TERMUX_DIR", TermuxConstants.TERMUX_HOME_DIR_PATH);
                    startActivity(intent);
                } catch (Exception error) {
                    Toast.makeText(CoomiChatSession.this, "无法打开终端：" + error.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void openTui() {
            runOnUiThread(() -> {
                if (CoomiDemo.isEnabled()) {
                    Toast.makeText(CoomiChatSession.this, R.string.coomi_demo_dash_unavailable, Toast.LENGTH_SHORT).show();
                    return;
                }
                try {
                    Intent terminal = new Intent(CoomiChatSession.this, TermuxActivity.class);
                    terminal.putExtra(TermuxConstants.TERMUX_PACKAGE_NAME + ".app.TERMUX_DIR", TermuxConstants.TERMUX_HOME_DIR_PATH);
                    startActivity(terminal);
                    mHandler.postDelayed(() -> launchCoomiTui(), 1200);
                } catch (Exception error) {
                    Toast.makeText(CoomiChatSession.this, "无法打开 TUI：" + error.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void openBackup() {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(CoomiChatSession.this, CoomiBackupActivity.class));
                } catch (Exception error) {
                    Toast.makeText(CoomiChatSession.this, "无法打开备份与导入：" + error.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void openPermissions() {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(CoomiChatSession.this, CoomiLauncherActivity.class);
                    intent.putExtra(CoomiLauncherActivity.EXTRA_SETTINGS_MODE, true);
                    startActivity(intent);
                } catch (Exception error) {
                    Toast.makeText(CoomiChatSession.this, "无法打开权限引导：" + error.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void openStorageSettings() {
            runOnUiThread(() -> {
                try {
                    Intent intent;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:" + getPackageName()));
                    } else {
                        intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName()));
                    }
                    startActivity(intent);
                } catch (Exception error) {
                    Toast.makeText(CoomiChatSession.this, "无法打开手机存储权限设置", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void openAppearanceSettings() {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(CoomiChatSession.this, CoomiAppearanceActivity.class));
                } catch (Exception error) {
                    Toast.makeText(CoomiChatSession.this, "无法打开高级外观定制：" + error.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void openAppInfo() {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                } catch (Exception error) {
                    Toast.makeText(CoomiChatSession.this, "无法打开系统应用信息", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void openWebUiExternal() {
            runOnUiThread(() -> {
                if (CoomiDemo.isEnabled() || mCoomiService == null) {
                    Toast.makeText(CoomiChatSession.this, R.string.coomi_demo_dash_unavailable, Toast.LENGTH_SHORT).show();
                    return;
                }
                int port = mCoomiService.getEnginePort();
                String token = mCoomiService.getEngineToken();
                String url = "http://127.0.0.1:" + port + "/?token=" + token;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception error) {
                    Toast.makeText(CoomiChatSession.this, R.string.coomi_dash_toast_no_browser, Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void restartEngine() {
            runOnUiThread(() -> {
                if (CoomiDemo.isEnabled()) {
                    Toast.makeText(CoomiChatSession.this, R.string.coomi_demo_dash_unavailable, Toast.LENGTH_SHORT).show();
                    return;
                }
                if (mCoomiService == null) {
                    Toast.makeText(CoomiChatSession.this, R.string.coomi_dash_toast_no_service, Toast.LENGTH_SHORT).show();
                    return;
                }
                Toast.makeText(CoomiChatSession.this, "正在重启引擎…", Toast.LENGTH_SHORT).show();
                mCoomiService.restartEngine(result -> runOnUiThread(() -> {
                    if (mDestroyed) return;
                    if (result.success && mCoomiService != null) {
                        int port = mCoomiService.getEnginePort();
                        String token = mCoomiService.getEngineToken();
                        String nextUrl = "http://127.0.0.1:" + port + "/?token=" + token + "#/settings";
                        Toast.makeText(CoomiChatSession.this, R.string.coomi_dash_toast_started, Toast.LENGTH_SHORT).show();
                        if (mWebView != null) mWebView.loadUrl(nextUrl);
                    } else {
                        Toast.makeText(CoomiChatSession.this,
                            getString(R.string.coomi_dash_toast_start_failed, result.stderr),
                            Toast.LENGTH_LONG).show();
                    }
                }));
            });
        }

        @JavascriptInterface
        public void stopEngine() {
            runOnUiThread(() -> {
                if (CoomiDemo.isEnabled() || mCoomiService == null) return;
                mCoomiService.stopEngine(result -> runOnUiThread(() -> {
                    if (result.success) {
                        Toast.makeText(CoomiChatSession.this, R.string.coomi_dash_toast_stopped, Toast.LENGTH_SHORT).show();
                    }
                }));
            });
        }
    }

    private void launchCoomiTui() {
        try {
            Intent intent = new Intent();
            intent.setClassName(this, TermuxConstants.TERMUX_APP.RUN_COMMAND_SERVICE_NAME);
            intent.setAction(TermuxConstants.TERMUX_APP.RUN_COMMAND_SERVICE.ACTION_RUN_COMMAND);
            intent.putExtra(TermuxConstants.TERMUX_APP.RUN_COMMAND_SERVICE.EXTRA_COMMAND_PATH,
                TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin/coomi");
            intent.putExtra(TermuxConstants.TERMUX_APP.RUN_COMMAND_SERVICE.EXTRA_ARGUMENTS,
                new String[0]);
            intent.putExtra(TermuxConstants.TERMUX_APP.RUN_COMMAND_SERVICE.EXTRA_WORKDIR,
                TermuxConstants.TERMUX_HOME_DIR_PATH);
            intent.putExtra(TermuxConstants.TERMUX_APP.RUN_COMMAND_SERVICE.EXTRA_SHELL_NAME,
                COOMI_TUI_SESSION_NAME);
            intent.putExtra(TermuxConstants.TERMUX_APP.RUN_COMMAND_SERVICE.EXTRA_SHELL_CREATE_MODE,
                "no-shell-with-name");
            intent.putExtra(TermuxConstants.TERMUX_APP.RUN_COMMAND_SERVICE.EXTRA_SESSION_ACTION,
                String.valueOf(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_OPEN_ACTIVITY));
            startService(intent);
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to launch Coomi TUI: " + e.getMessage());
        }
    }

    private boolean canDrawOverlays() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        return Settings.canDrawOverlays(this);
    }

    /** Shizuku 通道执行 shell 命令（无障碍不可用时的控制模式兜底）；未授权时挂起，授权后自动重试。 */
    private String runShizukuCommand(String command) {
        if (command == null || command.isEmpty()) return "";
        try {
            if (shizukuController.getStatus().status != ShizukuAccessController.Status.GRANTED) {
                // 未授权：记住本次命令，请求授权；授权成功后自动重试。
                pendingShizukuCommand = command;
                shizukuController.request(result -> runOnUiThread(() -> {
                    if (result.status == ShizukuAccessController.Status.GRANTED) {
                        Toast.makeText(CoomiChatSession.this, "Shizuku 已授权，正在执行", Toast.LENGTH_SHORT).show();
                        String pending = pendingShizukuCommand;
                        pendingShizukuCommand = null;
                        if (pending != null) new Thread(() -> runShizukuCommand(pending)).start();
                    } else {
                        pendingShizukuCommand = null;
                        Toast.makeText(CoomiChatSession.this, "Shizuku 未授权：" + result.message, Toast.LENGTH_SHORT).show();
                    }
                }));
                return "waiting_auth";
            }
            // 使用 ShizukuRemoteProcess 执行（Shizuku API 13 提供）
            try {
                rikka.shizuku.ShizukuRemoteProcess proc = rikka.shizuku.Shizuku.newProcess(
                    new String[]{"/system/bin/sh", "-c", command}, null, null);
                if (proc != null) {
                    java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(proc.getInputStream()));
                    StringBuilder output = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) output.append(line).append('\n');
                    int code = proc.waitFor();
                    return "exit=" + code + " " + output.toString().trim();
                }
            } catch (Throwable ignored) {
                // 旧 API 或受限环境：走 su 兜底
            }
            // 兜底：su -c
            try {
                Process process = new ProcessBuilder("/system/bin/sh", "-c", "su -c '" + command.replace("'", "'\''") + "'")
                    .redirectErrorStream(true).start();
                java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getInputStream()));
                StringBuilder output = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) output.append(line).append('\n');
                process.waitFor();
                return output.toString().trim();
            } catch (Exception error) {
                return "error: " + error.getMessage();
            }
        } catch (Throwable error) {
            return "error: " + error.getMessage();
        }
    }

    private void launchImportPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(intent, REQUEST_IMPORT_FILES);
    }

    void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (resultCode != Activity.RESULT_OK || data == null) {
            if (requestCode == REQUEST_IMPORT_FILES && mPendingImportRequestId != null) {
                emitFilesImported(new JSONArray(), mPendingImportRequestId);
                mPendingImportRequestId = null;
            } else if (requestCode == REQUEST_EXPORT_FILE && mPendingExportRequestId != null) {
                String requestId = mPendingExportRequestId;
                clearPendingExport();
                emitFileExported(requestId, null);
            }
            if (requestCode == REQUEST_SAVE_IMAGE) mPendingImageBytes = null;
            return;
        }
        if (requestCode == REQUEST_IMPORT_FILES) {
            List<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    uris.add(data.getClipData().getItemAt(i).getUri());
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            new Thread(() -> importUris(uris), "coomi-file-import").start();
        } else if (requestCode == REQUEST_AUTHORIZE_TREE && data.getData() != null) {
            authorizeTree(data.getData(), data.getFlags());
        } else if (requestCode == REQUEST_EXPORT_FILE && data.getData() != null) {
            mHandler.removeCallbacks(mExportTimeout);
            if (mPendingExportPath == null) return;
            Uri target = data.getData();
            new Thread(() -> exportToUri(target), "coomi-file-export").start();
        } else if (requestCode == REQUEST_SAVE_IMAGE && data.getData() != null) {
            Uri target = data.getData();
            byte[] bytes = mPendingImageBytes;
            mPendingImageBytes = null;
            new Thread(() -> {
                boolean ok = false;
                if (bytes != null) {
                    try (java.io.OutputStream out = getContentResolver().openOutputStream(target)) {
                        if (out != null) { out.write(bytes); ok = true; }
                    } catch (Exception e) {
                        Logger.logError(LOG_TAG, "save image failed: " + e.getMessage());
                    }
                }
                final boolean saved = ok;
                runOnUiThread(() -> Toast.makeText(
                    CoomiChatSession.this, saved ? "已保存" : "保存失败", Toast.LENGTH_SHORT).show());
            }, "coomi-image-save").start();
        }
    }

    private void importUris(List<Uri> uris) {
        File inbox = new File(CoomiConstants.COOMI_INBOX);
        if (!inbox.isDirectory() && !inbox.mkdirs()) {
            emitTransferProgress("无法创建 Agent inbox", 0);
            return;
        }
        JSONArray paths = new JSONArray();
        for (int index = 0; index < uris.size(); index++) {
            Uri uri = uris.get(index);
            String name = queryDisplayName(uri);
            File destination = uniqueDestination(inbox, name);
            emitTransferProgress("正在导入 " + name, (index * 100) / Math.max(uris.size(), 1));
            try (InputStream input = getContentResolver().openInputStream(uri);
                 OutputStream output = new FileOutputStream(destination)) {
                if (input == null) throw new IllegalStateException("无法读取所选文件");
                copyStream(input, output);
                // 显式授权 0644/0755，避免个别 ROM/文件系统默认权限导致 Termux/proot 环境读不到。
                try {
                    android.system.Os.chmod(destination.getAbsolutePath(), 0644);
                    android.system.Os.chmod(inbox.getAbsolutePath(), 0755);
                } catch (Exception ignored) { /* 权限提示失败不影响导入 */ }
                rememberOrigin(destination, uri.toString(), name);
                paths.put(destination.getAbsolutePath());
            } catch (Exception error) {
                Logger.logError(LOG_TAG, "File import failed: " + error.getMessage());
                emitTransferProgress("导入失败：" + name, 0);
            }
        }
        emitFilesImported(paths, mPendingImportRequestId);
        mPendingImportRequestId = null;
    }

    private void authorizeTree(Uri uri, int flags) {
        try {
            int persistFlags = flags & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            getContentResolver().takePersistableUriPermission(uri, persistFlags);
            String path = treeUriToPath(uri);
            File inbox = new File(CoomiConstants.COOMI_INBOX);
            if (!inbox.isDirectory()) inbox.mkdirs();
            rememberOrigin(new File(path), uri.toString(), "authorized-tree");
            JSONArray paths = new JSONArray();
            paths.put(path);
            emitFilesImported(paths, null);
        } catch (Exception error) {
            Logger.logError(LOG_TAG, "Folder authorization failed: " + error.getMessage());
            emitTransferProgress("目录授权失败", 0);
        }
    }

    private String treeUriToPath(Uri uri) {
        String documentId = DocumentsContract.getTreeDocumentId(uri);
        String[] parts = documentId.split(":", 2);
        String relative = parts.length > 1 ? parts[1] : "";
        String root = parts[0].equalsIgnoreCase("primary") ? "/storage/emulated/0" : "/storage/" + parts[0];
        return relative.isEmpty() ? root : root + "/" + relative;
    }

    private void exportToUri(Uri target) {
        mHandler.removeCallbacks(mExportTimeout);
        File source = new File(mPendingExportPath == null ? "" : mPendingExportPath);
        try (InputStream input = new FileInputStream(source);
             OutputStream output = getContentResolver().openOutputStream(target, "w")) {
            if (output == null) throw new IllegalStateException("无法写入目标文件");
            emitTransferProgress("正在导出 " + source.getName(), 10);
            copyStream(input, output);
            emitTransferProgress("文件已导出", 100);
            emitFileExported(mPendingExportRequestId, source.getAbsolutePath());
        } catch (Exception error) {
            Logger.logError(LOG_TAG, "File export failed: " + error.getMessage());
            emitTransferProgress("导出失败：" + error.getMessage(), 0);
            emitFileExported(mPendingExportRequestId, null);
        } finally {
            clearPendingExport();
        }
    }

    private void clearPendingExport() {
        mHandler.removeCallbacks(mExportTimeout);
        mPendingExportPath = null;
        mPendingExportName = null;
        mPendingExportRequestId = null;
    }

    private static void copyStream(InputStream input, OutputStream output) throws Exception {
        byte[] buffer = new byte[128 * 1024];
        int count;
        while ((count = input.read(buffer)) > 0) output.write(buffer, 0, count);
        output.flush();
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (!TextUtils.isEmpty(name)) return sanitizeName(name);
            }
        } catch (Exception ignored) {}
        return "file-" + System.currentTimeMillis();
    }

    private static String sanitizeName(String name) {
        String safe = name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return safe.isEmpty() ? "file" : safe;
    }

    private static File uniqueDestination(File directory, String name) {
        File candidate = new File(directory, name);
        if (!candidate.exists()) return candidate;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        int suffix = 2;
        while (candidate.exists()) candidate = new File(directory, stem + "-" + suffix++ + extension);
        return candidate;
    }

    private void rememberOrigin(File local, String uri, String displayName) {
        File index = new File(CoomiConstants.COOMI_INBOX, ".origins.jsonl");
        try (FileWriter writer = new FileWriter(index, true)) {
            JSONObject entry = new JSONObject();
            entry.put("localPath", local.getAbsolutePath());
            entry.put("originalUri", uri);
            entry.put("originalName", displayName);
            entry.put("recordedAt", System.currentTimeMillis());
            writer.write(entry.toString());
            writer.write("\n");
        } catch (Exception error) {
            Logger.logError(LOG_TAG, "Cannot record file origin: " + error.getMessage());
        }
    }

    private void emitTransferProgress(String message, int progress) {
        runOnUiThread(() -> evaluateJavascript("window.dispatchEvent(new CustomEvent('coomi:file-transfer-progress',{detail:{message:"
            + JSONObject.quote(message) + ",progress:" + progress + "}}))"));
    }

    private void emitFilesImported(JSONArray paths, String requestId) {
        String request = requestId == null ? "null" : JSONObject.quote(requestId);
        runOnUiThread(() -> evaluateJavascript("window.dispatchEvent(new CustomEvent('coomi:files-imported',{detail:{paths:"
            + paths.toString() + ",requestId:" + request + "}}))"));
    }

    private void emitFileExported(String requestId, String path) {
        if (requestId == null) return;
        String exportedPath = path == null ? "null" : JSONObject.quote(path);
        runOnUiThread(() -> evaluateJavascript("window.dispatchEvent(new CustomEvent('coomi:file-exported',{detail:{requestId:"
            + JSONObject.quote(requestId) + ",path:" + exportedPath + "}}))"));
    }

    private void evaluateJavascript(String script) {
        if (mWebView != null) mWebView.evaluateJavascript(script, null);
    }

    public void onBackPressed() {
        if (mIntent.getBooleanExtra(EXTRA_RETURN_TO_SETUP, false)) {
            openDashboard();
            return;
        }
        if (mWebView == null || !mPageLoaded) {
            handleRootBackPress();
            return;
        }
        mWebView.evaluateJavascript(
            "typeof window.__coomiHandleSystemBack==='function' && window.__coomiHandleSystemBack()",
            value -> { if (!"true".equals(value)) handleRootBackPress(); });
    }

    private void handleRootBackPress() {
        long now = System.currentTimeMillis();
        if (now - mLastBackPressAt < 2000L) {
            mLastBackPressAt = 0L;
            flush();
            moveActivityToBackground();
        } else {
            mLastBackPressAt = now;
            Toast.makeText(this, "再按一次返回桌面（引擎保持后台运行）", Toast.LENGTH_SHORT).show();
        }
    }

    private void destroy() {
        if (mDestroyed) return;
        flush();
        mDestroyed = true;
        mHandler.removeCallbacksAndMessages(null);
        if (mBoundRequested) unbindService(mConnection);
        mBoundRequested = false;
        mCoomiService = null;
        mActivity.clear();
        mRequestAction = null;
        CoomiChatRequestActivity request = mRequestActivity.get();
        if (request != null) request.finish();
        mRequestActivity.clear();
        detachWebView();
        mWebContext.setBaseContext(getApplicationContext());
        mWebView.removeJavascriptInterface("CoomiAndroid");
        mWebView.setWebViewClient(null);
        mWebView.destroy();
        mWebView = null;
        if (sInstance == this) sInstance = null;
    }
}
