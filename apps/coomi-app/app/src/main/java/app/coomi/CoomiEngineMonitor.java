package app.coomi;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.text.TextUtils;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.termux.R;
import com.termux.shared.logger.Logger;

/**
 * Foreground service that monitors and keeps the Coomi engine alive.
 *
 * - Runs as foreground service with persistent notification
 * - Starts engine if not running
 * - Monitors engine process and restarts if it dies
 * - Handles Android Doze mode with partial wake lock
 */
public class CoomiEngineMonitor extends Service {

    private static final String LOG_TAG = "CoomiEngineMonitor";
    private static final int NOTIFICATION_ID = CoomiConstants.NOTIFICATION_ID;
    private static final int TASK_NOTIFICATION_ID = NOTIFICATION_ID + 1;
    private static final int MONITOR_INTERVAL_MS = 15000; // 15s: faster recovery when foregrounded
    private static final int RESTART_DELAY_MS = 5000;
    private static final int MAX_RESTART_ATTEMPTS = 5;
    // 引擎连续存活超过该时长才视为真正稳定、清零重启计数；1.4.7 的重启风暴里
    // 引擎“先启动成功、1~2 秒后恢复阶段崩溃”，若启动成功即清零，熔断永远触发不了。
    private static final long ENGINE_STABLE_MS = 90 * 1000L;
    // 同一重启原因的反馈入队节流：死循环场景下每 5 秒一次重启，会刷爆反馈通道。
    private static final long RESTART_FEEDBACK_THROTTLE_MS = 5 * 60 * 1000L;
    private static final long WAKELOCK_TIMEOUT_MS = 15 * 60 * 1000L;
    private static final long WAKELOCK_REACQUIRE_INTERVAL_MS = 10 * 60 * 1000L;

    private Handler mHandler = new Handler(Looper.getMainLooper());
    private Runnable mMonitorRunnable;
    private PowerManager.WakeLock mWakeLock;
    private long mWakeLockLastAcquired = 0;

    private CoomiService mCoomiService;
    private boolean mBound = false;
    private boolean mIsMonitoring = false;
    private int mRestartAttempts = 0;
    private int mUnhealthyChecks = 0;
    private boolean mRestartInFlight = false;
    private String mCurrentStatus = "Starting...";
    /** 本次“运行中”周期的开始时间；0 表示引擎当前不处于运行状态。 */
    private long mEngineRunningSinceMs = 0;
    /** 重启原因 -> 最近一次反馈入队时间（静态：进程存活期内跨 Service 重建生效）。 */
    private static final Object sFeedbackThrottleLock = new Object();
    private static final java.util.HashMap<String, Long> sLastRestartFeedbackAt = new java.util.HashMap<>();

    /** Task state from the Web bridge: done or running:&lt;count&gt;. */
    private static volatile String sTaskStatus = null;
    private static volatile String sTaskSessionId = "";
    private static volatile boolean sTaskBackground = false;
    private static volatile boolean sTaskNotificationActive = false;
    private static volatile boolean sAppForeground = true;
    /** 当前运行中的 Monitor 实例（静态持有，供任务状态回调即时刷新通知）。 */
    private static volatile CoomiEngineMonitor sInstance = null;

    /** 前端任务状态回调：更新常驻通知的「任务执行中/已完成」文案。 */
    public static void setTaskStatus(String status) {
        setTaskStatus(status, "", false);
    }

    /**
     * Updates task state reported by the Web UI. Extra task notifications are
     * deliberately limited to background work; the foreground service notice
     * remains present solely to keep the engine alive.
     */
    public static void setTaskStatus(String status, String sessionId, boolean background) {
        // 批次二 #23：前端 2 秒轮询会反复上报同一状态；未变化时直接返回，
        // 不重新 notify（每次 notify 都会响铃/震动，这就是“只有一个任务也一直响”的根源）。
        boolean nextBackground = background || !sAppForeground;
        boolean unchanged = status != null && status.equals(sTaskStatus)
            && nextBackground == sTaskBackground
            && (sessionId == null || sessionId.isEmpty() || sessionId.equals(sTaskSessionId));
        if (unchanged) return;
        int previousCount = runningTaskCount(sTaskStatus);
        boolean previousBackground = sTaskBackground;
        sTaskStatus = status;
        if (sessionId != null && !sessionId.isEmpty()) sTaskSessionId = sessionId;
        sTaskBackground = nextBackground;
        CoomiEngineMonitor instance = sInstance;
        if (instance != null) {
            instance.onTaskStateChanged(previousCount, runningTaskCount(status), previousBackground);
        }
    }

    public static void setAppForeground(boolean foreground) {
        sAppForeground = foreground;
        CoomiEngineMonitor instance = sInstance;
        if (instance == null) return;
        if (foreground) {
            sTaskBackground = false;
            // 回前台即撤掉任务完成通知并清 active 标记，避免残留状态吞掉下一次完成提醒。
            sTaskNotificationActive = false;
            NotificationManager nm = (NotificationManager) instance.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(TASK_NOTIFICATION_ID);
            instance.updateStatus(instance.mCurrentStatus);
            // 回到前台立即做一次探活，不必等下一个轮询周期。
            instance.mHandler.post(instance::checkAndRestartEngine);
        } else if (runningTaskCount() > 0) {
            sTaskBackground = true;
            instance.onTaskStateChanged(runningTaskCount(), runningTaskCount(), true);
        }
    }

    /** 用户是否在引导页配置过自启动权限。 */
    static boolean isAutostartEnabled(Context context) {
        try {
            return context.getSharedPreferences("coomi_launcher", Context.MODE_PRIVATE)
                .getBoolean("autostart_enabled", false);
        } catch (Exception ignored) {
            return false;
        }
    }

    /** 仅当界面在前台、存在运行中任务、或用户允许自启动时才主动拉起引擎。 */
    private boolean canPullEngineUp() {
        return sAppForeground || runningTaskCount() > 0 || isAutostartEnabled(this);
    }

    private static int runningTaskCount() {
        return runningTaskCount(sTaskStatus);
    }

    /** Used by the chat Activity to decide whether leaving should enter PiP. */
    public static boolean hasRunningTasks() {
        return runningTaskCount() > 0;
    }

    // ── Settings（任务完成通知开关）──

    /** 任务完成通知开关（app 设置，默认开）。存 SharedPreferences：coomi_prefs。 */
    public static boolean isTaskNotifyEnabled(Context context) {
        return context.getSharedPreferences(CoomiConstants.PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(CoomiConstants.PREF_TASK_NOTIFY_ENABLED, true);
    }

    /** 写入任务完成通知开关（设置页经 JS bridge 调用）。 */
    public static void setTaskNotifyEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(CoomiConstants.PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(CoomiConstants.PREF_TASK_NOTIFY_ENABLED, enabled).apply();
    }

    private static int runningTaskCount(String status) {
        if (status == null) return 0;
        if ("running".equals(status)) return 1;
        if (!status.startsWith("running:")) return 0;
        try {
            return Math.max(0, Integer.parseInt(status.substring("running:".length())));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            CoomiService.LocalBinder binder = (CoomiService.LocalBinder) service;
            mCoomiService = binder.getService();
            mBound = true;
            Logger.logInfo(LOG_TAG, "Bound to CoomiService");
            if (!mIsMonitoring) startMonitoring();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            mCoomiService = null;
            mBound = false;
            Logger.logInfo(LOG_TAG, "Disconnected from CoomiService");
            scheduleRebind();
        }
    };

    private void scheduleRebind() {
        mHandler.postDelayed(() -> {
            if (mBound) return;
            if (!canPullEngineUp()) {
                Logger.logInfo(LOG_TAG, "Skipping rebind while backgrounded");
                stopMonitoring();
                stopSelf();
                return;
            }
            try {
                Intent i = new Intent(this, CoomiService.class);
                try {
                    startService(i);
                } catch (RuntimeException restricted) {
                    // Android 12-15 background service restriction: fall back to bindService only.
                    Logger.logWarn(LOG_TAG, "Cannot start CoomiService directly on rebind: " + restricted.getMessage());
                }
                bindService(i, mConnection, Context.BIND_AUTO_CREATE);
            } catch (Exception e) {
                Logger.logError(LOG_TAG, "Rebind failed: " + e.getMessage());
                scheduleRebind();
            }
        }, 2000);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        Logger.logInfo(LOG_TAG, "Monitor created");

        Intent intent = new Intent(this, CoomiService.class);
        try {
            startService(intent);
        } catch (RuntimeException restricted) {
            // Android 12-15 BackgroundServiceStartNotAllowedException: bindService still creates/binds it.
            Logger.logWarn(LOG_TAG, "Cannot start CoomiService directly in onCreate: " + restricted.getMessage());
        }
        try {
            bindService(intent, mConnection, Context.BIND_AUTO_CREATE);
        } catch (RuntimeException error) {
            Logger.logError(LOG_TAG, "bindService failed in onCreate: " + error.getMessage());
        }
        createNotificationChannel();

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Coomi::EngineMonitor");
            mWakeLock.setReferenceCounted(false);
            updateWakeLockForTask();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Logger.logInfo(LOG_TAG, "Monitor started");
        if (intent == null && !canPullEngineUp()) {
            Logger.logInfo(LOG_TAG, "Restarted by system while backgrounded; stopping without starting engine");
            stopSelf();
            return START_NOT_STICKY;
        }
        Notification notification = buildNotification("Coomi 引擎运行中");
        try {
            startForeground(NOTIFICATION_ID, notification);
        } catch (RuntimeException restricted) {
            // Android 12-15 ForegroundServiceStartNotAllowedException when revived in background.
            Logger.logWarn(LOG_TAG, "startForeground rejected by system: " + restricted.getMessage());
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (sInstance == this) sInstance = null;
        Logger.logInfo(LOG_TAG, "Monitor destroyed");
        stopMonitoring();
        mHandler.removeCallbacksAndMessages(null);
        if (mBound) {
            try { unbindService(mConnection); } catch (Exception ignored) {}
            mBound = false;
            mCoomiService = null;
        }
        if (mWakeLock != null && mWakeLock.isHeld()) mWakeLock.release();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 划掉界面只表示 UI detach；前台服务与引擎继续执行后台任务。
        // 只有控制台里的显式停止操作才终止引擎及其子进程。
        Logger.logInfo(LOG_TAG, "Task removed; keeping engine and active tasks running");
        super.onTaskRemoved(rootIntent);
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ── Monitoring ──

    private void startMonitoring() {
        mIsMonitoring = true;
        Logger.logInfo(LOG_TAG, "Starting engine monitoring");
        mMonitorRunnable = new Runnable() {
            @Override
            public void run() {
                reacquireWakeLockIfNeeded();
                checkAndRestartEngine();
                if (mIsMonitoring) mHandler.postDelayed(this, MONITOR_INTERVAL_MS);
            }
        };
        mHandler.post(mMonitorRunnable);
    }

    private void stopMonitoring() {
        mIsMonitoring = false;
        if (mMonitorRunnable != null) mHandler.removeCallbacks(mMonitorRunnable);
    }

    private void checkAndRestartEngine() {
        if (!mBound || mCoomiService == null) {
            scheduleRebind();
            return;
        }
        if (mCoomiService.isUpdateInProgress()) {
            updateStatus("部署中…");
            return;
        }
        if (mRestartInFlight) return;

        mCoomiService.getEngineStatus(result -> {
            if (!result.success) return;
            String status = result.stdout.trim();
            if ("running".equals(status)) {
                mUnhealthyChecks = 0;
                long now = System.currentTimeMillis();
                if (mEngineRunningSinceMs == 0) {
                    mEngineRunningSinceMs = now;
                } else if (now - mEngineRunningSinceMs >= ENGINE_STABLE_MS) {
                    // 连续稳定运行足够久才算恢复，清零重启计数。
                    mRestartAttempts = 0;
                }
                updateStatus("运行中");
            } else if ("starting".equals(status)) {
                // `starting` also means the native process is alive but its
                // 2-second HTTP health probe timed out. Model inference and
                // heavy tools can briefly delay that endpoint; restarting at
                // this point aborts an otherwise healthy turn.
                if (runningTaskCount() > 0) {
                    mUnhealthyChecks = 0;
                    updateStatus("忙碌中");
                    return;
                }
                mUnhealthyChecks++;
                if (mUnhealthyChecks < 3) {
                    updateStatus("启动中…");
                    return;
                }
                if (!canPullEngineUp()) {
                    Logger.logInfo(LOG_TAG, "Engine unhealthy while backgrounded; leaving stopped");
                    mUnhealthyChecks = 0;
                    stopMonitoring();
                    stopSelf();
                    return;
                }
                Logger.logWarn(LOG_TAG, "Engine process stayed unhealthy for "
                    + mUnhealthyChecks + " checks; restarting while idle");
                mUnhealthyChecks = 0;
                updateStatus("重启中…");
                restartEngine("引擎健康检查连续失败，已自动重启");
            } else if ("stopped".equals(status)) {
                mUnhealthyChecks = 0;
                long now = System.currentTimeMillis();
                long uptimeMs = mEngineRunningSinceMs > 0 ? now - mEngineRunningSinceMs : -1;
                mEngineRunningSinceMs = 0;
                if (!canPullEngineUp()) {
                    Logger.logInfo(LOG_TAG, "Engine stopped while backgrounded; leaving it stopped");
                    stopMonitoring();
                    stopSelf();
                    return;
                }
                if (uptimeMs >= 0 && uptimeMs < ENGINE_STABLE_MS) {
                    // 快速崩溃：不重置重启计数，让 MAX_RESTART_ATTEMPTS 熔断可以生效。
                    Logger.logWarn(LOG_TAG, "Engine crashed " + uptimeMs
                        + "ms after start; crash-loop guard keeps restart attempt count");
                }
                Logger.logInfo(LOG_TAG, "Engine not running, restarting...");
                updateStatus("重启中…");
                restartEngine("引擎进程意外退出，已自动拉起");
            } else {
                Logger.logWarn(LOG_TAG, "Ignoring unknown engine status: " + status);
            }
        });
    }

    private void restartEngine(String reason) {
        if (!mBound || mCoomiService == null) return;
        if (mRestartInFlight) return;
        if (mRestartAttempts >= MAX_RESTART_ATTEMPTS) {
            updateStatus("失败 - 需要手动重启");
            return;
        }

        mRestartAttempts++;
        mRestartInFlight = true;
        Logger.logInfo(LOG_TAG, "Restart attempt " + mRestartAttempts);
        // 仅在 90s 窗口内连续第 2 次及以上异常重启时才上报反馈，过滤锁屏/低内存单次自愈噪声。
        if (mRestartAttempts >= 2) {
            enqueueRestartFeedbackThrottled(reason, mRestartAttempts);
        }

        mCoomiService.startEngine(result -> {
            mRestartInFlight = false;
            if (result.success) {
                // 不在这里清零 mRestartAttempts：进程拉起成功不代表稳定
                // （1.4.7 曾启动 1~2 秒后即崩），稳定 ENGINE_STABLE_MS 后由
                // 监控轮询的 running 分支清零，保证熔断在快速崩溃循环下生效。
                mHandler.postDelayed(() -> updateStatus("运行中"), RESTART_DELAY_MS);
            } else {
                updateStatus("失败 (尝试 " + mRestartAttempts + "/" + MAX_RESTART_ATTEMPTS + ")");
                if (mRestartAttempts < MAX_RESTART_ATTEMPTS) {
                    mHandler.postDelayed(() -> restartEngine(reason), RESTART_DELAY_MS);
                }
            }
        });
    }

    /**
     * 引擎反复异常重启时，仅在前台且经 5 分钟同因节流后弹出显式询问窗口，
     * 由用户决定是否上报，绝不静默上传。
     */
    private void enqueueRestartFeedbackThrottled(String reason, int attempt) {
        if (!sAppForeground) return;
        long now = System.currentTimeMillis();
        synchronized (sFeedbackThrottleLock) {
            Long last = sLastRestartFeedbackAt.get(reason);
            if (last != null && now - last < RESTART_FEEDBACK_THROTTLE_MS) return;
            sLastRestartFeedbackAt.put(reason, now);
        }
        final String feedbackReason = reason + "（第 " + attempt + " 次）";
        FeedbackManager.promptErrorReport(CoomiEngineMonitor.this,
            "engine_restart", "引擎异常重启", feedbackReason, false, false);
    }

    // ── Notification ──

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
            CoomiConstants.NOTIFICATION_CHANNEL_ID,
            CoomiConstants.NOTIFICATION_CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW
        );
        ch.setDescription("Coomi 引擎状态通知");
        nm.createNotificationChannel(ch);
        NotificationChannel taskChannel = new NotificationChannel(
            CoomiConstants.TASK_NOTIFICATION_CHANNEL_ID,
            CoomiConstants.TASK_NOTIFICATION_CHANNEL_NAME,
            NotificationManager.IMPORTANCE_DEFAULT
        );
        taskChannel.setDescription("后台或长时间运行任务的完成提醒");
        nm.createNotificationChannel(taskChannel);
    }

    private void updateStatus(String status) {
        mCurrentStatus = status;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification("Coomi: " + status));
    }

    private void onTaskStateChanged(int previousCount, int currentCount, boolean previousBackground) {
        updateWakeLockForTask();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        // 批次二 #26：运行状态展示合并进常驻服务通知（1001 已内嵌「N 个任务执行中」），
        // 1002 只承担一件事——后台任务结束时的一次性提醒，不再进入轮询更新循环。
        // 任务完成判定：running:N（N>0）→ done（0）且任务处于后台（sTaskBackground=true）时触发；
        // sTaskNotificationActive 做去重，避免同一完成瞬间被重复通知。
        if (previousCount > 0 && currentCount == 0 && sTaskBackground) {
            sTaskNotificationActive = false;
            if (isTaskNotifyEnabled(this)) {
                nm.notify(TASK_NOTIFICATION_ID, buildTaskCompletionNotification());
                sTaskNotificationActive = true;
            }
        } else if (currentCount > 0 && sTaskNotificationActive) {
            // 新任务开始：撤掉上一条任务完成通知，避免通知栏残留旧结果。
            nm.cancel(TASK_NOTIFICATION_ID);
            sTaskNotificationActive = false;
        }
        updateStatus(mCurrentStatus);
    }

    /** 通知点击目标：按「启动首页」设置跳控制台或对话页。只用 NEW_TASK 复用现有
     *  singleTask 实例，不用 CLEAR_TASK 清任务栈（否则会销毁正在跑的对话页导致任务中断）。 */
    private PendingIntent buildContentIntent() {
        return buildContentIntent(false);
    }

    private PendingIntent buildContentIntent(boolean task) {
        Intent i = new Intent(this, com.termux.app.CoomiActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!TextUtils.isEmpty(sTaskSessionId)) {
            i.putExtra(com.termux.app.CoomiActivity.EXTRA_SESSION_ID, sTaskSessionId);
        }
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        // Keep the task click target independent from the persistent service notice.
        return PendingIntent.getActivity(this, task ? 1 : 0, i, flags);
    }

    private Notification buildNotification(String contentText) {
        // 任务执行状态拼进正文：如「Coomi: 运行中 · 任务执行中」
        int runningTasks = runningTaskCount();
        if (runningTasks > 0 && sTaskBackground) {
            contentText += " · " + runningTasks + " 个任务执行中";
        } else if ("done".equals(sTaskStatus) && sTaskBackground) {
            contentText += " · 任务已完成";
        }
        return new NotificationCompat.Builder(this, CoomiConstants.NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Coomi")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentIntent(buildContentIntent())
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setShowWhen(false)
            .build();
    }

    private Notification buildTaskNotification(String text, boolean ongoing) {
        return buildTaskNotification("Coomi 任务", text, ongoing);
    }

    private Notification buildTaskNotification(String title, String text, boolean ongoing) {
        return new NotificationCompat.Builder(this, CoomiConstants.TASK_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentIntent(buildContentIntent(true))
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            // 批次二 #23：同一通知的重复更新（如轮询刷新）不再重复响铃。
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setShowWhen(true)
            .build();
    }

    /** 后台任务完成通知：标题「任务已完成」，正文带会话信息与回前台查看提示，点击打开主界面。 */
    private Notification buildTaskCompletionNotification() {
        String text = "后台任务已完成，可回前台查看结果";
        String shortId = shortSessionId();
        if (shortId != null) text += "（会话 " + shortId + "）";
        return buildTaskNotification("任务已完成", text, false);
    }

    /** 会话 id 取前 8 位短码用于展示；无会话信息时返回 null。 */
    private static String shortSessionId() {
        String id = sTaskSessionId;
        if (TextUtils.isEmpty(id)) return null;
        return id.length() > 8 ? id.substring(0, 8) : id;
    }

    // ── WakeLock ──

    private void acquireWakeLock() {
        if (mWakeLock != null && !mWakeLock.isHeld()) {
            mWakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            mWakeLockLastAcquired = System.currentTimeMillis();
        }
    }

    private void reacquireWakeLockIfNeeded() {
        if (mWakeLock == null) return;
        if (runningTaskCount() == 0) {
            if (mWakeLock.isHeld()) mWakeLock.release();
            return;
        }
        long elapsed = System.currentTimeMillis() - mWakeLockLastAcquired;
        if (elapsed >= WAKELOCK_REACQUIRE_INTERVAL_MS) {
            if (mWakeLock.isHeld()) mWakeLock.release();
            acquireWakeLock();
        }
    }

    private void updateWakeLockForTask() {
        if (mWakeLock == null) return;
        if (runningTaskCount() > 0) acquireWakeLock();
        else if (mWakeLock.isHeld()) mWakeLock.release();
    }
}
