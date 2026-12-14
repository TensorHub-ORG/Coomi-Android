package app.coomi;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.termux.BuildConfig;
import com.termux.R;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * 显式授权报错上报管理：
 * - 无静默上报、无后台 Outbox 队列、无对话内容收集；
 * - 仅在真实发生错误（引擎启动失败、引擎反复异常、应用崩溃恢复、运行时异常）时，
 *   于当前任意前台界面弹出询问窗口，由用户明确确认后才单次发送脱敏错误报告；
 * - 用户取消或关闭窗口后立即丢弃，不落盘、不重试。
 */
public final class FeedbackManager {

    private static final String LEGACY_PREFS_NAME = "coomi_feedback";
    private static final String PENDING_CRASH_FILE = "pending_crash.json";
    private static final int ENGINE_LOG_TAIL_BYTES = 48 * 1024;
    private static final int MAX_CRASH_STACK_CHARS = 16 * 1024;
    private static final long PROMPT_COOLDOWN_MS = 60_000L;

    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());
    private static final Object sPromptLock = new Object();
    private static final AtomicBoolean sLifecycleInstalled = new AtomicBoolean(false);
    private static final AtomicBoolean sPendingCrashChecked = new AtomicBoolean(false);

    private static WeakReference<Activity> sCurrentActivity = new WeakReference<>(null);
    private static boolean sDialogShowing = false;
    private static String sLastPromptSignature = "";
    private static long sLastPromptAtMs = 0L;
    private static PendingPrompt sDeferredPrompt = null;

    private static final class PendingPrompt {
        final String channel;
        final String title;
        final String detail;
        final boolean bypassCooldown;

        PendingPrompt(String channel, String title, String detail, boolean bypassCooldown) {
            this.channel = channel;
            this.title = title;
            this.detail = detail;
            this.bypassCooldown = bypassCooldown;
        }
    }

    private FeedbackManager() {}

    /**
     * 注册全局 Activity 生命周期监听：
     * 1. 追踪任意当前前台 Activity，使报错询问弹窗可出现在启动页、引导页、对话页、设置页等任意界面；
     * 2. 若存在上次未捕获崩溃留下的待询问文件，首次回到前台时立即删除文件并向用户弹窗确认。
     */
    public static void registerLifecycle(Application application) {
        if (application == null || !sLifecycleInstalled.compareAndSet(false, true)) return;
        final Context appContext = application.getApplicationContext();
        application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}
            @Override public void onActivityStarted(Activity activity) {}

            @Override
            public void onActivityResumed(Activity activity) {
                synchronized (sPromptLock) {
                    sCurrentActivity = new WeakReference<>(activity);
                }
                deliverDeferredOrPendingCrash(appContext, activity);
            }

            @Override
            public void onActivityPaused(Activity activity) {
                synchronized (sPromptLock) {
                    if (sCurrentActivity.get() == activity) {
                        sCurrentActivity = new WeakReference<>(null);
                    }
                }
            }

            @Override public void onActivityStopped(Activity activity) {}
            @Override public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}
            @Override public void onActivityDestroyed(Activity activity) {}
        });
    }

    /** 清理旧版本遗留的 outbox / sent 队列与旧反馈开关偏好。 */
    public static void cleanupLegacyData(Context context) {
        try {
            Context appContext = context.getApplicationContext();
            File root = new File(appContext.getFilesDir(), "feedback");
            deleteRecursive(new File(root, "outbox"));
            deleteRecursive(new File(root, "sent"));
            appContext.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
                .edit().clear().apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 崩溃路径专用：仅在本地写入单条待确认崩溃摘要，崩溃期间绝不发起网络请求。
     * 下次任意前台界面恢复时读取并立即删除该文件，由用户决定是否上报。
     */
    public static void savePendingCrash(Context context, String threadName, String stack) {
        try {
            File file = pendingCrashFile(context);
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            String safeStack = stack == null ? "" : maskText(stack);
            if (safeStack.length() > MAX_CRASH_STACK_CHARS) {
                safeStack = safeStack.substring(0, MAX_CRASH_STACK_CHARS);
            }
            JSONObject crash = new JSONObject();
            crash.put("title", "上次运行发生意外崩溃"
                + (threadName == null || threadName.isEmpty() ? "" : "（" + threadName + "）"));
            crash.put("message", maskText(firstLine(safeStack)));
            crash.put("detail", safeStack);
            writeFile(file, crash.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            // 崩溃路径内不允许再次抛出
        }
    }

    /**
     * 向用户弹出显式授权的错误上报询问窗口。
     *
     * @param context         任意 Context（若为存活 Activity 则优先在其上展示，否则取当前前台 Activity）
     * @param channel         错误类别（startup_failure / crash / runtime_error / engine_restart）
     * @param title           面向用户的简短错误标题
     * @param detail          错误详情/堆栈（仅用于脱敏后随报告上传，若用户同意）
     * @param deferIfNoUi     当前无前台 Activity 时，是否暂存于内存并在下一次界面恢复时弹出
     * @param bypassCooldown  是否跳过同类错误 60s 冷却（用于用户主动点击“上报错误”按钮）
     */
    public static void promptErrorReport(Context context, String channel, String title,
                                         String detail, boolean deferIfNoUi,
                                         boolean bypassCooldown) {
        if (context == null) return;
        final Context appContext = context.getApplicationContext();
        final String safeChannel = (channel == null || channel.trim().isEmpty()) ? "runtime_error" : channel.trim();
        final String safeTitle = (title == null || title.trim().isEmpty()) ? "运行过程中出现异常" : maskText(title.trim());
        final String safeDetail = detail == null ? "" : maskText(detail.trim());
        final WeakReference<Activity> explicitActivityRef = (context instanceof Activity)
            ? new WeakReference<>((Activity) context) : null;

        sMainHandler.post(() -> showPromptOnMain(
            appContext, explicitActivityRef, safeChannel, safeTitle, safeDetail, deferIfNoUi, bypassCooldown));
    }

    private static void showPromptOnMain(Context appContext, WeakReference<Activity> explicitActivityRef,
                                         String channel, String title, String detail,
                                         boolean deferIfNoUi, boolean bypassCooldown) {
        Activity target = explicitActivityRef != null ? explicitActivityRef.get() : null;
        if (!isActivityUsable(target)) {
            synchronized (sPromptLock) {
                target = sCurrentActivity.get();
            }
        }
        if (!isActivityUsable(target)) {
            if (deferIfNoUi) {
                synchronized (sPromptLock) {
                    sDeferredPrompt = new PendingPrompt(channel, title, detail, bypassCooldown);
                }
            }
            return;
        }

        final String signature = channel + "|" + title;
        final long now = System.currentTimeMillis();
        synchronized (sPromptLock) {
            if (sDialogShowing) return;
            if (!bypassCooldown
                && signature.equals(sLastPromptSignature)
                && (now - sLastPromptAtMs) < PROMPT_COOLDOWN_MS) {
                return;
            }
            sDialogShowing = true;
            sLastPromptSignature = signature;
            sLastPromptAtMs = now;
        }

        final Activity host = target;
        final String dialogTitle = "crash".equals(channel) ? "上次运行发生异常退出" : "检测到运行错误";
        final String summaryLine = concisePreview(detail);
        final StringBuilder message = new StringBuilder(title);
        if (!summaryLine.isEmpty() && !title.contains(summaryLine)) {
            message.append("\n").append(summaryLine);
        }
        message.append("\n\n是否愿意将本次错误信息上报以帮助排查修复？\n")
            .append("仅包含错误日志、设备型号与版本号，不含任何对话内容。");

        try {
            AlertDialog dialog = new AlertDialog.Builder(host)
                .setTitle(dialogTitle)
                .setMessage(message.toString())
                .setPositiveButton("愿意上报", (d, which) ->
                    sendSingleReport(appContext, channel, title, detail))
                .setNegativeButton("暂不上报", null)
                .create();
            dialog.setOnDismissListener(d -> {
                synchronized (sPromptLock) {
                    sDialogShowing = false;
                }
            });
            dialog.show();
        } catch (Throwable ignored) {
            synchronized (sPromptLock) {
                sDialogShowing = false;
            }
        }
    }

    private static void deliverDeferredOrPendingCrash(Context appContext, Activity resumedActivity) {
        PendingPrompt deferred;
        synchronized (sPromptLock) {
            deferred = sDeferredPrompt;
            sDeferredPrompt = null;
        }
        if (deferred != null) {
            sMainHandler.post(() -> showPromptOnMain(
                appContext, new WeakReference<>(resumedActivity),
                deferred.channel, deferred.title, deferred.detail, false, deferred.bypassCooldown));
            return;
        }

        if (!sPendingCrashChecked.compareAndSet(false, true)) return;
        final File crashFile = pendingCrashFile(appContext);
        if (!crashFile.isFile()) return;
        new Thread(() -> {
            JSONObject crash = null;
            try {
                byte[] bytes = readFile(crashFile);
                crash = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            } catch (Throwable ignored) {
            } finally {
                // 无论后续用户是否同意上报，立即删除本地待询问文件，绝不重复打扰
                crashFile.delete();
            }
            if (crash == null) return;
            String title = crash.optString("title", "上次运行发生意外崩溃");
            String msg = crash.optString("message", "");
            String detail = crash.optString("detail", msg);
            if (!msg.isEmpty() && !title.contains(msg)) {
                title = title + "\n" + msg;
            }
            promptErrorReport(appContext, "crash", title, detail, true, true);
        }, "coomi-crash-prompt").start();
    }

    /** 仅在用户点击「愿意上报」后调用一次；失败直接提示，绝不入队重试。 */
    private static void sendSingleReport(Context appContext, String channel, String title, String detail) {
        new Thread(() -> {
            boolean ok = false;
            try {
                JSONObject payload = basePayload(channel);
                JSONObject error = new JSONObject();
                error.put("title", title);
                error.put("message", firstLine(detail.isEmpty() ? title : detail));
                error.put("detail", detail);
                payload.put("error", error);
                enrich(appContext, payload);
                // 严格剥离任何对话内容字段
                JSONObject ctx = payload.optJSONObject("context");
                if (ctx != null) ctx.remove("conversation_excerpt");
                maskPayload(payload);
                String result = CoomiFeedbackClient.post(payload.toString());
                ok = new JSONObject(result).optBoolean("ok", false);
            } catch (Throwable ignored) {
            }
            final boolean sent = ok;
            sMainHandler.post(() -> Toast.makeText(
                appContext,
                sent ? R.string.coomi_feedback_sent : R.string.coomi_feedback_failed,
                Toast.LENGTH_SHORT
            ).show());
        }, "coomi-error-report").start();
    }

    private static boolean isActivityUsable(Activity activity) {
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    private static String concisePreview(String detail) {
        if (detail == null || detail.isEmpty()) return "";
        String line = firstLine(detail).trim();
        if (line.length() > 140) return line.substring(0, 140) + "…";
        return line;
    }

    /** 补齐必要技术诊断上下文（版本号、设备型号、引擎日志尾部），不含对话内容。 */
    private static void enrich(Context context, JSONObject payload) {
        try {
            if (!payload.has("app")) {
                JSONObject app = new JSONObject();
                app.put("version_name", BuildConfig.VERSION_NAME);
                app.put("version_code", BuildConfig.VERSION_CODE);
                app.put("package_name", context.getPackageName());
                payload.put("app", app);
            }
            if (!payload.has("device")) payload.put("device", CoomiFeedbackClient.diagnostics(context));
            if (!payload.has("environment")) payload.put("environment", collectEnvironment(context));
            JSONObject ctx = payload.optJSONObject("context");
            if (ctx == null) {
                ctx = new JSONObject();
                payload.put("context", ctx);
            }
            ctx.remove("conversation_excerpt");
            if (!ctx.has("engine_log_tail")) {
                ctx.put("engine_log_tail", maskText(engineLogTail()));
            }
            if (!payload.has("schema")) payload.put("schema", "coomi-feedback/2");
            if (!payload.has("time")) payload.put("time", isoUtcNow());
            if (!payload.has("feedback_id")) payload.put("feedback_id", UUID.randomUUID().toString());
        } catch (Exception ignored) {
        }
    }

    private static JSONObject collectEnvironment(Context context) {
        JSONObject environment = new JSONObject();
        try {
            environment.put("engine_version", engineVersion());
            File files = context.getFilesDir();
            environment.put("storage_free_bytes", files.getUsableSpace());
            environment.put("storage_total_bytes", files.getTotalSpace());
            environment.put("abi", Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS[0] : Build.CPU_ABI);
            File runtimeRootfs = new File(CoomiConstants.RUNTIME_V2_ROOTFS_PATH);
            environment.put("runtime_v2_rootfs_ready", runtimeRootfs.isFile());
            File bootstrap = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin/bash");
            environment.put("bootstrap_ready", bootstrap.isFile() && bootstrap.canExecute());
        } catch (Exception ignored) {
        }
        return environment;
    }

    private static String engineVersion() {
        try {
            File marker = new File(CoomiConstants.INSTALL_MARKER_PATH);
            if (!marker.isFile()) return "";
            try (InputStream input = new FileInputStream(marker)) {
                byte[] buffer = new byte[256];
                int count = input.read(buffer);
                String text = count > 0 ? new String(buffer, 0, count, StandardCharsets.UTF_8) : "";
                int newline = text.indexOf('\n');
                String version = (newline >= 0 ? text.substring(0, newline) : text).trim();
                if (!version.matches("coomi [0-9A-Za-z.\\-]{1,40}")) return "";
                return version;
            }
        } catch (Exception ignored) {
            return "";
        }
    }

    /** 引擎日志尾部（coomi.log 末尾 ~48KB），用于还原启动失败/运行异常现场。 */
    public static String engineLogTail() {
        File log = new File(CoomiConstants.ENGINE_LOG_PATH);
        if (!log.isFile()) return "";
        try {
            long size = log.length();
            long skip = Math.max(0, size - ENGINE_LOG_TAIL_BYTES);
            try (InputStream input = new FileInputStream(log)) {
                long skipped = input.skip(skip);
                while (skipped < skip) {
                    long more = input.skip(skip - skipped);
                    if (more <= 0) break;
                    skipped += more;
                }
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) >= 0) output.write(buffer, 0, count);
                return output.toString("UTF-8");
            }
        } catch (Exception ignored) {
            return "";
        }
    }

    // ── 脱敏终检（打码密码/密钥/个人联系方式） ──

    private static final Pattern PATTERN_API_KEY = Pattern.compile("\\b(sk|rk|pk)-[A-Za-z0-9_-]{8,}");
    private static final Pattern PATTERN_BEARER = Pattern.compile("(?i)bearer\\s+[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern PATTERN_SECRET_KV = Pattern.compile(
        "(?i)(password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|authorization|credential)s?\\s*[:=]\\s*[\"']?[^\\s\"',}&]+");
    private static final Pattern PATTERN_EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern PATTERN_PHONE_CN = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");

    public static String maskText(String text) {
        if (text == null || text.isEmpty()) return text;
        String masked = PATTERN_BEARER.matcher(text).replaceAll("Bearer ***");
        masked = PATTERN_API_KEY.matcher(masked).replaceAll("$1-***");
        masked = PATTERN_SECRET_KV.matcher(masked).replaceAll("$1=***");
        masked = PATTERN_EMAIL.matcher(masked).replaceAll("***@***");
        masked = PATTERN_PHONE_CN.matcher(masked).replaceAll("1**********");
        return masked;
    }

    public static void maskPayload(JSONObject payload) {
        try {
            maskValue(payload, null);
        } catch (Exception ignored) {
        }
    }

    private static void maskValue(Object node, String key) {
        if (node instanceof JSONObject) {
            JSONObject object = (JSONObject) node;
            for (String name : keyList(object)) {
                Object value = object.opt(name);
                try {
                    if (isSecretKey(name) && value instanceof String) {
                        object.put(name, "***");
                    } else if (value instanceof String) {
                        object.put(name, maskText((String) value));
                    } else {
                        maskValue(value, name);
                    }
                } catch (Exception ignored) {
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray array = (JSONArray) node;
            for (int index = 0; index < array.length(); index++) {
                Object value = array.opt(index);
                try {
                    if (value instanceof String) {
                        array.put(index, maskText((String) value));
                    } else {
                        maskValue(value, key);
                    }
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static List<String> keyList(JSONObject object) {
        List<String> names = new ArrayList<>();
        JSONArray keys = object.names();
        if (keys != null) {
            for (int index = 0; index < keys.length(); index++) {
                names.add(keys.optString(index));
            }
        }
        return names;
    }

    private static boolean isSecretKey(String key) {
        String lower = key == null ? "" : key.toLowerCase();
        return lower.contains("password") || lower.contains("passwd") || lower.contains("secret")
            || lower.contains("token") || lower.contains("authorization")
            || lower.contains("api_key") || lower.contains("apikey")
            || lower.contains("credential") || lower.equals("contact") || lower.equals("key");
    }

    private static File pendingCrashFile(Context context) {
        File root = new File(context.getApplicationContext().getFilesDir(), "feedback");
        return new File(root, PENDING_CRASH_FILE);
    }

    private static void writeFile(File target, byte[] bytes) throws Exception {
        try (FileOutputStream output = new FileOutputStream(target)) {
            output.write(bytes);
            output.flush();
        }
    }

    private static byte[] readFile(File file) throws Exception {
        try (InputStream input = new FileInputStream(file);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) >= 0) output.write(buffer, 0, count);
            return output.toByteArray();
        }
    }

    private static void deleteRecursive(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursive(child);
        }
        file.delete();
    }

    public static JSONObject basePayload(String channel) {
        JSONObject payload = new JSONObject();
        try {
            payload.put("schema", "coomi-feedback/2");
            payload.put("feedback_id", UUID.randomUUID().toString());
            payload.put("time", isoUtcNow());
            payload.put("channel", channel);
        } catch (Exception ignored) {
        }
        return payload;
    }

    private static String firstLine(String text) {
        if (text == null) return "";
        int newline = text.indexOf('\n');
        return newline >= 0 ? text.substring(0, newline) : text;
    }

    private static String isoUtcNow() {
        java.text.SimpleDateFormat format =
            new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US);
        format.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return format.format(new java.util.Date());
    }
}
