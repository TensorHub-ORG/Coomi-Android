package app.coomi;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import com.termux.BuildConfig;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Owns deployment and lifecycle of the native coomi-rs process. */
public class CoomiService extends Service {

    private static final String LOG_TAG = "CoomiService";
    private static final int HEALTH_CHECK_TIMEOUT_MS = 2000;
    private static final int CMD_TIMEOUT_SEC = 30;
    private static final int ENGINE_START_WAIT_MS = 12_000;
    private static final int ENGINE_HEALTH_POLL_MS = 300;
    private static final long ENGINE_LOG_MAX_BYTES = 8L * 1024 * 1024;
    private static final int ENGINE_LOG_KEEP_BYTES = 1024 * 1024;
    /** ~/.profile 与 ~/.bashrc 里由 Coomi 管理的块标记：块内整体替换，块外保留用户内容。 */
    private static final String SHELL_BLOCK_START = "# >>> Coomi Android managed block >>>";
    private static final String SHELL_BLOCK_END = "# <<< Coomi Android managed block <<<";

    private final IBinder mBinder = new LocalBinder();
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();

    private volatile Process mEngineProcess;
    private volatile int mEnginePort = CoomiConstants.DEFAULT_ENGINE_PORT;
    /** 每次引擎启动生成的随机访问令牌（WebView 经 URL query 注入，防同设备 app 直连）。 */
    private volatile String mEngineToken = "";
    private volatile boolean mIsEngineRunning;
    /** 引擎启动流程进行中（含部署检查/进程拉起/健康探测），供控制台显示「引擎启动中」。 */
    private volatile boolean mIsEngineStarting;
    private volatile boolean mUpdateInProgress;
    /** Cancels health/install callbacks when the service is torn down. */
    private volatile boolean mDestroyed;
    private volatile Thread mRuntimeInstallThread;
    private ShizukuShellBridge mShizukuShellBridge;
    private static volatile CoomiService current;
    public static CoomiService current() { return current; }

    private static String prefix() { return TermuxConstants.TERMUX_PREFIX_DIR_PATH; }
    private static String home() { return TermuxConstants.TERMUX_HOME_DIR_PATH; }

    /** 工作区目录固定为默认 $HOME/coomi（引擎 --cwd）；目录不存在则尝试创建，失败回退 home。 */
    private static String workspaceDir(Context context) {
        File f = new File(CoomiConstants.COOMI_WORKSPACE);
        if (!f.isDirectory() && !f.mkdirs()) return home();
        return CoomiConstants.COOMI_WORKSPACE;
    }
    private static String preload() { return prefix() + "/lib/libtermux-exec-ld-preload.so"; }

    private static String termuxEnvironment() {
        return "export HOME=" + shellQuote(home())
            + " PREFIX=" + shellQuote(prefix())
            + " TMPDIR=" + shellQuote(prefix() + "/tmp")
            + " PATH=" + shellQuote(prefix() + "/bin:/system/bin")
            + " LD_LIBRARY_PATH=" + shellQuote(prefix() + "/lib")
            + " LD_PRELOAD=" + shellQuote(preload())
            + " COOMI_HOME=" + shellQuote(CoomiConstants.COOMI_CONFIG_DIR)
            + " COOMI_SHELL=" + shellQuote(prefix() + "/bin/bash")
            + " SSL_CERT_FILE=" + shellQuote(prefix() + "/etc/tls/cert.pem")
            + "; ";
    }

    private CommandResult execTermux(String command) {
        try {
            String shell = termuxEnvironment()
                + "exec " + shellQuote(prefix() + "/bin/bash") + " --noprofile --norc -c " + shellQuote(command);
            ProcessBuilder builder = new ProcessBuilder("/system/bin/sh", "-c", shell);
            builder.redirectErrorStream(true);
            Process process = builder.start();
            CoomiProcessRunner.Result result = CoomiProcessRunner.collect(process, CMD_TIMEOUT_SEC, TimeUnit.SECONDS);
            return new CommandResult(result.exitCode == 0, result.output,
                result.exitCode == -1 ? "Termux command timed out" : "", result.exitCode);
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Termux command failed: " + e.getMessage());
            return new CommandResult(false, "", e.getMessage(), -1);
        }
    }

    public static class CommandResult {
        public final boolean success;
        public final String stdout;
        public final String stderr;
        public final int exitCode;

        public CommandResult(boolean success, String stdout, String stderr, int exitCode) {
            this.success = success;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
            this.exitCode = exitCode;
        }
    }

    public interface ProgressCallback {
        void onStep(String message);
        void onError(String error);
        void onComplete();
    }

    public class LocalBinder extends Binder {
        public CoomiService getService() { return CoomiService.this; }
    }

    @Override public IBinder onBind(Intent intent) { return mBinder; }
    @Override
    public void onCreate() {
        super.onCreate();
        current = this;
        mShizukuShellBridge = new ShizukuShellBridge();
        Logger.logInfo(LOG_TAG, "Native service created");
        mExecutor.execute(() -> {
            try {
                ensureTermuxProperties();
                ensureRuntimeManifestCurrent();
                // Deployment/start stage archives before launching the engine.
                // Do not copy the rootfs while first-run bootstrap is extracting.
            } catch (Exception error) {
                Logger.logError(LOG_TAG, "Bundled Runtime V2 deployment failed: " + error.getMessage());
            }
        });
    }
    @Override public int onStartCommand(Intent intent, int flags, int startId) { return START_NOT_STICKY; }

    @Override
    public void onDestroy() {
        mDestroyed = true;
        if (current == this) current = null;
        if (mShizukuShellBridge != null) mShizukuShellBridge.close();
        Thread installThread = mRuntimeInstallThread;
        if (installThread != null) installThread.interrupt();
        stopEngineSync();
        mExecutor.shutdownNow();
        super.onDestroy();
    }

    /**
     * bootstrap 是否已完整安装。只检查 bin/bash 不可靠：安装中断会留下残缺 prefix
     * （bin/ 在、lib/ 缺）→ bash/dpkg 因缺 libandroid-support.so 等起不来
     * （CANNOT LINK EXECUTABLE）。以核心 shell 与基础库同时存在为准。
     */
    public static boolean isBootstrapInstalled() {
        File bash = new File(prefix() + "/bin/bash");
        // canExecute(): 覆盖安装/中断会留下「存在但不可执行」的 bash（sh 直接
        // 报 Permission denied），此时必须重装而非跳过。
        return bash.isFile() && bash.canExecute()
            && new File(prefix() + "/lib/libandroid-support.so").isFile();
    }

    public static boolean isDeployComplete() {
        return new File(CoomiConstants.INSTALL_MARKER_PATH).isFile();
    }

    /** Route an existing installation through repair instead of first-run setup. */
    public static boolean canRepairDeployment(Context context) {
        return isBootstrapInstalled()
            && new File(CoomiConstants.COOMI_CONFIG_DIR).isDirectory()
            && new File(context.getApplicationInfo().nativeLibraryDir,
                CoomiConstants.NATIVE_BINARY_NAME).isFile();
    }

    private File nativeBinary() {
        return new File(getApplicationInfo().nativeLibraryDir, CoomiConstants.NATIVE_BINARY_NAME);
    }

    /**
     * APK 覆盖安装会更换 /data/app 下的 nativeLibraryDir，旧的 usr/bin/coomi
     * 因而变成悬空软链接。已有部署标记时在启动前将它刷新到当前 APK。
     */
    private boolean ensureNativeBinaryLinkCurrent() {
        File marker = new File(CoomiConstants.INSTALL_MARKER_PATH);
        File binary = nativeBinary();
        File link = new File(prefix() + "/bin/coomi");
        if (!binary.isFile()) return false;

        String expected = binary.getAbsolutePath();
        String actual = "";
        try {
            actual = Os.readlink(link.getAbsolutePath());
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT && e.errno != OsConstants.EINVAL) {
                Logger.logError(LOG_TAG, "Failed to inspect native engine link: " + e.getMessage());
                return false;
            }
        }

        if (expected.equals(actual) && link.isFile()) return true;

        try {
            try {
                Os.remove(link.getAbsolutePath());
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) throw e;
            }
            Os.symlink(expected, link.getAbsolutePath());
            if (!expected.equals(Os.readlink(link.getAbsolutePath())) || !link.isFile()) {
                Logger.logError(LOG_TAG, "Native engine link verification failed");
                return false;
            }
            Logger.logInfo(LOG_TAG, "Refreshed native engine link after APK update: " + expected);
            if (marker.isFile()) updateInstallMarkerNativePath(marker, expected);
            return true;
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to refresh native engine link: " + e.getMessage());
            return false;
        }
    }

    private void updateInstallMarkerNativePath(File marker, String nativePath) {
        try {
            String markerText = readText(marker).trim();
            int newline = markerText.indexOf('\n');
            String version = newline >= 0 ? markerText.substring(0, newline).trim() : markerText;
            try (FileWriter writer = new FileWriter(marker)) {
                if (!version.isEmpty()) writer.write(version + "\n");
                writer.write(nativePath + "\n");
            }
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to update deployment marker: " + e.getMessage());
        }
    }

    public String getRuntimeVersion() {
        CommandResult result = execTermux("coomi --version");
        return result.success ? result.stdout : result.stderr;
    }

    public void deployCoomi(ProgressCallback callback) {
        mExecutor.execute(() -> {
            mUpdateInProgress = true;
            try {
                File binary = nativeBinary();
                File web = ensureCurrentWebAssets();
                stageBundledRuntimeForStartup();
                if (!binary.isFile()) {
                    callback.onError("APK 中缺少 ARM64 coomi-rs 二进制：" + binary.getAbsolutePath());
                    return;
                }
                if (!new File(web, "index.html").isFile()) {
                    callback.onError("APK 中缺少已构建的前端 web.zip");
                    return;
                }

                callback.onStep("准备 Rust 运行目录");
                ensureTermuxProperties();
                CommandResult directories = execTermux(
                    "mkdir -p " + shellQuote(home() + "/.coomi/config")
                        + " " + shellQuote(home() + "/.coomi/sessions")
                        + " " + shellQuote(home() + "/coomi"));
                if (!directories.success) {
                    callback.onError("无法创建运行目录：" + directories.stdout);
                    return;
                }

                callback.onStep("部署 coomi-rs ARM64 二进制");
                CommandResult link = execTermux(
                    "ln -sf " + shellQuote(binary.getAbsolutePath())
                        + " " + shellQuote(prefix() + "/bin/coomi"));
                if (!link.success) {
                    callback.onError("无法部署 coomi-rs：" + link.stdout);
                    return;
                }

                callback.onStep("校验原生引擎");
                CommandResult version = execTermux("coomi --version");
                if (!version.success || !version.stdout.contains("coomi")) {
                    callback.onError("coomi-rs 无法启动：\n" + version.stdout + "\n" + version.stderr);
                    return;
                }
                callback.onStep(version.stdout);

                writeShellEnvironment();
                removeLegacyRuntimePayloads();
                try (FileWriter writer = new FileWriter(CoomiConstants.INSTALL_MARKER_PATH)) {
                    writer.write(version.stdout + "\n" + binary.getAbsolutePath() + "\n");
                }
                callback.onComplete();
            } catch (Exception e) {
                Logger.logError(LOG_TAG, "Native deployment failed: " + e.getMessage());
                callback.onError(e.getMessage());
            } finally {
                mUpdateInProgress = false;
            }
        });
    }

    /**
     * 把 Coomi 需要的环境变量写入 ~/.profile / ~/.bashrc。
     * 用「托管块」而非整文件覆盖：软件升级不会丢用户自定义的终端环境。
     */
    private void writeShellEnvironment() throws Exception {
        writeShellBlock(new File(home(), ".profile"),
            "# Created by Coomi Android\n"
                + "export PREFIX=\"" + prefix() + "\"\n"
                + "export HOME=\"" + home() + "\"\n"
                + "export COOMI_HOME=\"$HOME/.coomi\"\n"
                + "export COOMI_SHELL=\"$PREFIX/bin/bash\"\n"
                + "export SSL_CERT_FILE=\"$PREFIX/etc/tls/cert.pem\"\n"
                + "export PATH=\"$PREFIX/bin:$PATH\"\n"
                + "[ -f ~/.bashrc ] && . ~/.bashrc\n");
        writeShellBlock(new File(home(), ".bashrc"),
            "# Created by Coomi Android\n"
                + "export COOMI_HOME=\"$HOME/.coomi\"\n"
                + "export COOMI_SHELL=\"$PREFIX/bin/bash\"\n"
                + "export SSL_CERT_FILE=\"$PREFIX/etc/tls/cert.pem\"\n"
                + "alias ll='ls -la'\n");
    }

    /** 幂等合并写入：仅替换两个标记之间的托管块，块外用户内容原样保留。 */
    private void writeShellBlock(File file, String body) throws Exception {
        String existing = file.exists() ? readText(file) : "";
        // Legacy generated profiles may contain later user additions. Keep them
        // intact and append the managed block; a header does not imply ownership
        // of every command in the file.
        String block = SHELL_BLOCK_START + "\n" + body + SHELL_BLOCK_END + "\n";
        if (existing.contains(SHELL_BLOCK_START)) {
            int start = existing.indexOf(SHELL_BLOCK_START);
            int end = existing.indexOf(SHELL_BLOCK_END, start);
            if (end >= 0) end += SHELL_BLOCK_END.length();
            else end = start; // 块未闭合（被用户截断过），从标记处截掉
            existing = existing.substring(0, start) + existing.substring(end);
        }
        String content = existing;
        if (!content.isEmpty() && !content.endsWith("\n")) content += "\n";
        content += block;
        try (FileWriter writer = new FileWriter(file)) {
            writer.write(content);
        }
    }

    private static String readText(File file) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * 幂等写入 ~/.termux/termux.properties：保证 allow-external-apps=true。
     * 外部 app（如自动化侧）经 RUN_COMMAND 拉起 Termux 命令时，RunCommandService 会检查
     * 该属性，缺失即拒绝执行并报 "requires allow-external-apps property"。Coomi 的引擎
     * 与插件都需要这条路，因此由服务启动时自动补写；只补 Coomi 需要的键，用户已有配置
     * 原样保留（键值冲突时改为 true，其余行不动）。
     */
    private void ensureTermuxProperties() {
        try {
            File directory = new File(TermuxConstants.TERMUX_DATA_HOME_DIR_PATH);
            if (!directory.isDirectory() && !directory.mkdirs()) {
                Logger.logError(LOG_TAG, "cannot create ~/.termux directory");
                return;
            }
            File properties = new File(TermuxConstants.TERMUX_PROPERTIES_PRIMARY_FILE_PATH);
            String content = properties.isFile() ? readText(properties) : "";
            String key = TermuxConstants.PROP_ALLOW_EXTERNAL_APPS + "=true";
            if (content.contains(key)) return;
            String keyPrefix = TermuxConstants.PROP_ALLOW_EXTERNAL_APPS + "=";
            StringBuilder updated = new StringBuilder();
            boolean patched = false;
            for (String line : content.split("\n", -1)) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty() && !trimmed.startsWith("#") && trimmed.startsWith(keyPrefix)) {
                    if (!patched) {
                        updated.append(key).append('\n');
                        patched = true;
                    }
                    continue; // 丢弃旧值行（无论 true/false，统一替换为 true）
                }
                updated.append(line).append('\n');
            }
            if (!patched) updated.append(key).append('\n');
            try (FileWriter writer = new FileWriter(properties)) {
                writer.write(updated.toString());
            }
            Logger.logInfo(LOG_TAG, "termux.properties ensured allow-external-apps=true");
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "failed to ensure termux.properties: " + e.getMessage());
        }
    }

    private void removeLegacyRuntimePayloads() {
        CoomiBootstrap.deleteRecursive(new File(getFilesDir(), "pysrc"));
        CoomiBootstrap.deleteRecursive(new File(getFilesDir(), "wheels"));
        new File(home() + "/.coomi/config.json").delete();
        new File(home() + "/.coomi/credentials.json").delete();
        new File(prefix() + "/share/coomi/install.sh").delete();
    }

    public void startEngine(Consumer<CommandResult> callback) {
        mExecutor.execute(() -> {
            CommandResult result = startEngineSync();
            reportStartupFailureIfNeeded(result);
            callback.accept(result);
        });
    }

    /** 引擎启动失败时弹出显式询问窗口，仅在用户确认后才单次上报。 */
    private void reportStartupFailureIfNeeded(CommandResult result) {
        if (result == null || result.success) return;
        try {
            String reason = (result.stderr == null || result.stderr.isEmpty()) ? result.stdout : result.stderr;
            FeedbackManager.promptErrorReport(this, "startup_failure",
                "引擎启动失败", reason, true, false);
        } catch (Exception ignored) {
        }
    }

    /** InputStream.readAllBytes 是 Java 9 / API 33+ 才有的方法，Android 7-12 调用必然
     * NoSuchMethodError（已引发首装冷启动崩溃）。手写循环读取代之，全版本可用。 */
    private static byte[] readFully(InputStream input) throws java.io.IOException {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream(4096);
        byte[] chunk = new byte[4096];
        int count;
        while ((count = input.read(chunk)) != -1) {
            buffer.write(chunk, 0, count);
        }
        return buffer.toByteArray();
    }

    /** java.nio.file.Files.readAllBytes 是 API 26+；minSdk 24 请走这里。 */
    private static byte[] readFileBytes(File file) throws java.io.IOException {
        try (java.io.FileInputStream input = new java.io.FileInputStream(file)) {
            return readFully(input);
        }
    }

    /** java.nio.file.Files.write/move 是 API 26+；用 tmp + rename 保持原子写语义。 */
    private static void writeFileAtomically(File target, byte[] bytes) throws java.io.IOException {
        File parent = target.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) {
            throw new java.io.IOException("cannot create parent for " + target.getAbsolutePath());
        }
        File temporary = new File(parent, target.getName() + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            output.write(bytes);
            output.flush();
            output.getFD().sync();
        }
        if (temporary.exists() && !temporary.renameTo(target)) {
            temporary.delete();
            throw new java.io.IOException("failed to move " + temporary + " -> " + target);
        }
    }

    /** 引擎自身写入的指纹（~/.coomi/engine.version，MD5+版本）是否与 APK 内二进制一致。 */
    private boolean engineMatchesApk() {
        try {
            File versionFile = new File(CoomiConstants.COOMI_CONFIG_DIR, "engine.version");
            if (!versionFile.isFile()) return false; // 旧引擎无指纹文件：视为不匹配，重启以加载新代码
            String recorded = new String(
                readFileBytes(versionFile),
                java.nio.charset.StandardCharsets.UTF_8
            ).trim();
            String current = binaryFingerprint(nativeBinary());
            if (current.isEmpty()) return false;
            return recorded.startsWith(current);
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "engine fingerprint check failed: " + e.getMessage());
            return true; // 读不到指纹时不冒险杀引擎
        }
    }

    /** 文件 MD5（十六进制小写）；失败返回空串。 */
    private static String binaryFingerprint(File file) {
        try (java.io.InputStream in = new java.io.FileInputStream(file)) {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private void repairDeploymentIfNeeded() throws Exception {
        if (!isBootstrapInstalled()) throw new java.io.IOException("基础环境未安装完整，请在安装页修复");
        for (String path : new String[] {prefix() + "/bin", CoomiConstants.COOMI_CONFIG_DIR,
                CoomiConstants.COOMI_CONFIG_DIR + "/config", CoomiConstants.COOMI_CONFIG_DIR + "/sessions",
                workspaceDir(this)}) {
            File directory = new File(path);
            if (!directory.isDirectory() && !directory.mkdirs()) throw new java.io.IOException("无法创建运行目录：" + path);
        }
        boolean repair = !isDeployComplete();
        File link = new File(prefix() + "/bin/coomi");
        try { repair |= !nativeBinary().getAbsolutePath().equals(Os.readlink(link.getAbsolutePath())); }
        catch (ErrnoException missing) { repair = true; }
        if (!ensureNativeBinaryLinkCurrent()) throw new java.io.IOException("无法刷新原生引擎软链");
        if (repair) {
            CommandResult version = execTermux("coomi --version");
            if (!version.success || !version.stdout.contains("coomi")) {
                throw new java.io.IOException("原生引擎校验失败：" + version.stdout + " " + version.stderr);
            }
            writeShellEnvironment();
            writeFileAtomically(new File(CoomiConstants.INSTALL_MARKER_PATH),
                (version.stdout.trim() + "\n" + nativeBinary().getAbsolutePath() + "\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Logger.logInfo(LOG_TAG, "Repaired native engine deployment");
        }
    }

    private boolean waitForHealthy(Process process, int port) {
        long deadline = android.os.SystemClock.elapsedRealtime() + ENGINE_START_WAIT_MS;
        while (!mDestroyed && !Thread.currentThread().isInterrupted()
                && android.os.SystemClock.elapsedRealtime() < deadline) {
            if (mEngineProcess != process || !CoomiProcessRunner.isAliveCompat(process)) return false;
            if (checkHealth(port)) return true;
            try { Thread.sleep(ENGINE_HEALTH_POLL_MS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
        }
        return false;
    }

    private void rotateEngineLog() throws Exception {
        File log = new File(CoomiConstants.ENGINE_LOG_PATH);
        if (!log.isFile() || log.length() <= ENGINE_LOG_MAX_BYTES) return;
        try (java.io.RandomAccessFile input = new java.io.RandomAccessFile(log, "r")) {
            input.seek(Math.max(0, input.length() - ENGINE_LOG_KEEP_BYTES));
            byte[] tail = new byte[(int) (input.length() - input.getFilePointer())];
            input.readFully(tail);
            writeFileAtomically(log, tail);
        }
    }

    private CommandResult startEngineSync() {
        mIsEngineStarting = true;
        try {
            if (mDestroyed || Thread.currentThread().isInterrupted()) return new CommandResult(false, "", "引擎启动已取消", -1);
            if (!engineMatchesApk()) stopEngineSync();
            if (mEngineProcess != null && CoomiProcessRunner.isAliveCompat(mEngineProcess)) {
                if (checkHealth(mEnginePort)) {
                    mIsEngineRunning = true;
                    return new CommandResult(true, "already running", "", 0);
                }
                stopEngineSync();
            }
            purgeOwnedEngines();
            mIsEngineStarting = true;
            repairDeploymentIfNeeded();
            File binary = nativeBinary();
            File web = ensureCurrentWebAssets();
            if (!new File(web, "index.html").isFile()) return new CommandResult(false, "", "APK 中缺少前端资源", -1);
            stageBundledRuntimeForStartup();
            try { rotateEngineLog(); }
            catch (Exception rotation) { Logger.logError(LOG_TAG, "Log rotation failed: " + rotation.getMessage()); }
            String lastFailure = "";
            for (int attempt = 1; attempt <= 2; attempt++) {
                if (mDestroyed || Thread.currentThread().isInterrupted()) break;
                int port = findFreePort();
                String token = generateToken();
                mEngineToken = token;
                String command = termuxEnvironment()
                    + "export RUST_BACKTRACE=1; cd " + shellQuote(workspaceDir(this)) + "; "
                    + "exec >>" + shellQuote(CoomiConstants.ENGINE_LOG_PATH) + " 2>&1; "
                    + "exec " + shellQuote(binary.getAbsolutePath())
                    + " --home " + shellQuote(CoomiConstants.COOMI_CONFIG_DIR)
                    + " --cwd " + shellQuote(workspaceDir(this))
                    + " serve --port " + port + " --token " + shellQuote(token)
                    + " --static-dir " + shellQuote(web.getAbsolutePath());
                Process process = new ProcessBuilder("/system/bin/sh", "-c", command).redirectErrorStream(true).start();
                mEngineProcess = process;
                mEnginePort = port;
                if (waitForHealthy(process, port)) {
                    mIsEngineRunning = true;
                    startBundledRuntimeInstallWhenReady(process, port, token);
                    reportDailyActive();
                    new Thread(() -> {
                        try { Logger.logInfo(LOG_TAG, "coomi-rs exited with code " + process.waitFor()); }
                        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                        finally { if (mEngineProcess == process) { mEngineProcess = null; mIsEngineRunning = false; } }
                    }, "coomi-rs-waiter").start();
                    return new CommandResult(true, "Engine healthy on port " + port, "", 0);
                }
                lastFailure = "引擎启动失败（" + attempt + "/2）："
                    + (CoomiProcessRunner.isAliveCompat(process) ? "健康检查超时" : "进程已退出") + "\n" + readEngineLogTail(60);
                stopEngineSync();
                mIsEngineStarting = true;
            }
            return new CommandResult(false, "", lastFailure.isEmpty() ? "引擎启动已取消" : lastFailure, -1);
        } catch (Exception error) {
            stopEngineSync();
            return new CommandResult(false, "", "引擎启动失败：" + error.getMessage() + "\n" + readEngineLogTail(60), -1);
        } finally { mIsEngineStarting = false; }
    }

    private void reportDailyActive() {
        new Thread(() -> {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL("https://updates.septemc.com/coomi/feedback/api/stats/dau").openConnection();
                connection.setRequestMethod("POST");
                connection.setConnectTimeout(4000);
                connection.setReadTimeout(4000);
                connection.setDoOutput(true);
                connection.setRequestProperty("X-Coomi-Version", BuildConfig.VERSION_NAME);
                connection.setFixedLengthStreamingMode(0);
                connection.getOutputStream().close();
                connection.getResponseCode();
            } catch (Exception e) {
                Logger.logDebug(LOG_TAG, "DAU report skipped: " + e.getMessage());
            } finally {
                if (connection != null) connection.disconnect();
            }
        }, "coomi-dau").start();
    }

    private synchronized File ensureCurrentWebAssets() throws Exception {
        File web = new File(getFilesDir(), CoomiConstants.WEB_DIR_BASENAME);
        File stampFile = new File(web, ".app-stamp");
        String expected = CoomiBootstrap.appStamp(this);
        String actual = "";
        if (stampFile.isFile()) {
            actual = new String(readFileBytes(stampFile), java.nio.charset.StandardCharsets.UTF_8).trim();
        }
        if (!expected.equals(actual) || !new File(web, "index.html").isFile()) {
            CoomiBootstrap.deleteRecursive(web);
            int count = CoomiBootstrap.deployZipAsset(this, CoomiConstants.WEB_ASSET, web);
            if (count < 1 || !new File(web, "index.html").isFile()) {
                throw new IllegalStateException("无法部署 APK 内置前端");
            }
            try (FileWriter writer = new FileWriter(stampFile)) {
                writer.write(expected);
            }
        }
        return web;
    }

    /** Keep the signed-in-APK Runtime V2 manifest in the engine config directory across upgrades. */
    private synchronized void ensureRuntimeManifestCurrent() throws Exception {
        byte[] expected;
        try (InputStream input = getAssets().open(CoomiConstants.RUNTIME_V2_MANIFEST_ASSET)) {
            expected = readFully(input);
        }
        if (expected.length == 0) {
            throw new IllegalStateException("APK Runtime V2 manifest is empty");
        }

        File target = new File(CoomiConstants.RUNTIME_V2_MANIFEST_PATH);
        File parent = target.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) {
            throw new IllegalStateException("cannot create Runtime V2 config directory");
        }
        if (target.isFile() && Arrays.equals(expected, readFileBytes(target))) {
            return;
        }

        writeFileAtomically(target, expected);
        Logger.logInfo(LOG_TAG, "Runtime V2 manifest deployed to " + target.getAbsolutePath());
    }

    /** Keep the engine available so a staging failure can be explained in Runtime settings. */
    private void stageBundledRuntimeForStartup() {
        try {
            ensureRuntimeManifestCurrent();
            ensureBundledRuntimeArtifactsCurrent();
        } catch (Exception stagingError) {
            Logger.logError(LOG_TAG, "Runtime V2 staging failed; engine remains available. "
                + "Free storage and restart the app to restore bundled archives: " + stagingError.getMessage());
        }
    }

    /** Verify each cached archive against the signed APK manifest, repairing only invalid files. */
    private synchronized void ensureBundledRuntimeArtifactsCurrent() throws Exception {
        org.json.JSONObject manifest;
        try (InputStream input = getAssets().open(CoomiConstants.RUNTIME_V2_MANIFEST_ASSET)) {
            manifest = new org.json.JSONObject(new String(readFully(input), java.nio.charset.StandardCharsets.UTF_8));
        }
        ensureRuntimeArtifact(CoomiConstants.RUNTIME_V2_HOST_ASSET,
            new File(CoomiConstants.RUNTIME_V2_HOST_PATH), manifest.getJSONObject("host"));
        ensureRuntimeArtifact(CoomiConstants.RUNTIME_V2_ROOTFS_ASSET,
            new File(CoomiConstants.RUNTIME_V2_ROOTFS_PATH), manifest.getJSONObject("rootfs"));
        Logger.logInfo(LOG_TAG, "Bundled Runtime V2 artifacts are ready for offline installation");
    }

    private void ensureRuntimeArtifact(String assetName, File target, org.json.JSONObject metadata) throws Exception {
        boolean repaired = CoomiRuntimeArtifacts.ensure(target, metadata.getLong("size"), metadata.getString("sha256"),
            () -> getAssets().open(assetName), (temporary, destination) -> {
                try { Os.rename(temporary.getAbsolutePath(), destination.getAbsolutePath()); }
                catch (ErrnoException error) { throw new java.io.IOException("cannot replace bundled runtime cache", error); }
            });
        if (repaired) {
            Logger.logInfo(LOG_TAG, "Restored verified bundled runtime archive: " + target.getName());
        }
    }

    /** Start the persistent Rust installation state machine once the local API is healthy. */
    private void startBundledRuntimeInstallWhenReady(Process process, int port, String token) {
        Thread previous = mRuntimeInstallThread;
        // The previous process's health/HTTP worker may still be exiting. It
        // must not suppress installation for this new engine and its new token.
        if (previous != null) previous.interrupt();
        Thread installThread = new Thread(() -> {
            for (int attempt = 0; attempt < 180; attempt++) {
                if (Thread.currentThread().isInterrupted() || mDestroyed
                    || mEngineProcess != process || !CoomiProcessRunner.isAliveCompat(process)) return;
                if (checkHealth(port)) break;
                try {
                    Thread.sleep(500);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (Thread.currentThread().isInterrupted() || mDestroyed
                || mEngineProcess != process || !CoomiProcessRunner.isAliveCompat(process)) return;
            if (!checkHealth(port)) {
                Logger.logError(LOG_TAG, "Runtime V2 auto-install skipped because the engine did not become healthy");
                return;
            }
            HttpURLConnection connection = null;
            try {
                byte[] body = "{\"action\":\"install\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                connection = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + port + "/api/runtime/v2").openConnection();
                connection.setRequestMethod("POST");
                connection.setConnectTimeout(3000);
                connection.setReadTimeout(5000);
                connection.setRequestProperty("Authorization", "Bearer " + token);
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                try (java.io.OutputStream output = connection.getOutputStream()) {
                    output.write(body);
                }
                int code = connection.getResponseCode();
                if (code >= 200 && code < 300) {
                    Logger.logInfo(LOG_TAG, "Runtime V2 automatic installation requested");
                } else {
                    Logger.logError(LOG_TAG, "Runtime V2 auto-install request failed with HTTP " + code);
                }
            } catch (Exception error) {
                Logger.logError(LOG_TAG, "Runtime V2 auto-install request failed: " + error.getMessage());
            } finally {
                if (connection != null) connection.disconnect();
            }
        }, "coomi-runtime-v2-install");
        mRuntimeInstallThread = installThread;
        installThread.start();
    }

    public void stopEngine(Consumer<CommandResult> callback) {
        mExecutor.execute(() -> {
            stopEngineSync();
            if (callback != null) callback.accept(new CommandResult(true, "stopped", "", 0));
        });
    }

    private void stopEngineSync() {
        Thread installThread = mRuntimeInstallThread;
        if (installThread != null) installThread.interrupt();
        Process process = mEngineProcess;
        if (process != null) {
            process.destroy();
            try { CoomiProcessRunner.waitForCompat(process, 5, TimeUnit.SECONDS); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (CoomiProcessRunner.isAliveCompat(process)) CoomiProcessRunner.destroyForciblyCompat(process);
        }
        purgeOwnedEngines();
        mEngineProcess = null;
        mIsEngineRunning = false;
        mIsEngineStarting = false;
    }

    private String ownedEngineStartTime(File proc) {
        try {
            if (Os.stat(proc.getAbsolutePath()).st_uid != android.os.Process.myUid()) return "";
            String[] args = new String(readFileBytes(new File(proc, "cmdline")),
                java.nio.charset.StandardCharsets.UTF_8).split("\\x00");
            if (!CoomiEngineProcessIdentity.matches(args, CoomiConstants.COOMI_CONFIG_DIR)) return "";
            return CoomiEngineProcessIdentity.startTime(readText(new File(proc, "stat")));
        } catch (Exception unavailable) { return ""; }
    }

    private void purgeOwnedEngines() {
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        java.util.Map<Integer, String> owned = new java.util.HashMap<>();
        for (File entry : entries) {
            int pid;
            try { pid = Integer.parseInt(entry.getName()); }
            catch (NumberFormatException invalid) { continue; }
            if (pid <= 1 || pid == android.os.Process.myPid()) continue;
            String start = ownedEngineStartTime(entry);
            if (start.isEmpty()) continue;
            owned.put(pid, start);
            try { Os.kill(pid, OsConstants.SIGTERM); } catch (Exception ignored) {}
        }
        if (owned.isEmpty()) return;
        long deadline = android.os.SystemClock.elapsedRealtime() + 1500;
        while (android.os.SystemClock.elapsedRealtime() < deadline && !Thread.currentThread().isInterrupted()) {
            owned.entrySet().removeIf(entry -> !entry.getValue().equals(ownedEngineStartTime(new File("/proc/" + entry.getKey()))));
            if (owned.isEmpty()) return;
            try { Thread.sleep(100); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
        }
        for (java.util.Map.Entry<Integer, String> entry : owned.entrySet()) {
            if (entry.getValue().equals(ownedEngineStartTime(new File("/proc/" + entry.getKey())))) {
                try { Os.kill(entry.getKey(), OsConstants.SIGKILL); } catch (Exception ignored) {}
            }
        }
    }

    public void restartEngine(Consumer<CommandResult> callback) {
        mExecutor.execute(() -> {
            stopEngineSync();
            CommandResult result = startEngineSync();
            reportStartupFailureIfNeeded(result);
            callback.accept(result);
        });
    }

    public void getEngineStatus(Consumer<CommandResult> callback) {
        mExecutor.execute(() -> {
            // 启动流程进行中（无论进程是否已拉起）都报 starting，控制台显示「引擎启动中」。
            if (mIsEngineStarting) {
                callback.accept(new CommandResult(true, "starting", "", 0));
                return;
            }
            boolean alive = mIsEngineRunning && mEngineProcess != null && CoomiProcessRunner.isAliveCompat(mEngineProcess);
            String status = alive ? (checkHealth(mEnginePort) ? "running" : "starting") : "stopped";
            callback.accept(new CommandResult(true, status, "", 0));
        });
    }

    public boolean isUpdateInProgress() { return mUpdateInProgress; }
    public int getEnginePort() { return mEnginePort; }

    public void refreshRegistryCache() {
        mExecutor.execute(() -> {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + mEnginePort + "/api/registry/refresh").openConnection();
                connection.setRequestMethod("POST");
                connection.setConnectTimeout(2000);
                connection.setReadTimeout(2000);
                connection.setRequestProperty("Authorization", "Bearer " + mEngineToken);
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(0);
                connection.getOutputStream().close();
                connection.getResponseCode();
            } catch (Exception error) {
                Logger.logDebug(LOG_TAG, "Registry refresh skipped: " + error.getMessage());
            } finally {
                if (connection != null) connection.disconnect();
            }
        });
    }

    public static String readEngineLogTail(int count) {
        File log = new File(CoomiConstants.ENGINE_LOG_PATH);
        if (!log.isFile() || count <= 0) return "";
        try (java.io.RandomAccessFile input = new java.io.RandomAccessFile(log, "r")) {
            long offset = Math.max(0, input.length() - 12_000);
            input.seek(offset);
            byte[] bytes = new byte[(int) (input.length() - offset)];
            input.readFully(bytes);
            String[] lines = new String(bytes, java.nio.charset.StandardCharsets.UTF_8).split("\n");
            StringBuilder tail = new StringBuilder();
            for (int i = Math.max(offset > 0 ? 1 : 0, lines.length - count); i < lines.length; i++) tail.append(lines[i]).append('\n');
            return tail.toString().trim();
        } catch (Exception unavailable) { return ""; }
    }

    private static int findFreePort() {
        // 随机高位端口（缩小同设备其它 app 枚举命中的概率）。
        java.util.Random random = new java.util.Random();
        for (int attempt = 0; attempt < 50; attempt++) {
            int port = 20000 + random.nextInt(40000);
            try (java.net.ServerSocket socket = new java.net.ServerSocket(port)) {
                return socket.getLocalPort();
            } catch (Exception ignored) {}
        }
        return CoomiConstants.DEFAULT_ENGINE_PORT;
    }

    /** 生成 128 位十六进制随机令牌（Android 端与 WebView 共享，不落盘不写 JS）。 */
    private static String generateToken() {
        byte[] bytes = new byte[64];
        new java.security.SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    public String getEngineToken() { return mEngineToken; }

    /** Loopback authenticated submit; does not require the Activity/WebView to remain foreground. */
    public String submitControlTask(String session, String provider, String model, String text) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL("http://127.0.0.1:" + mEnginePort + "/api/control/tasks").openConnection();
            connection.setConnectTimeout(3000); connection.setReadTimeout(10000);
            connection.setRequestMethod("POST"); connection.setDoOutput(true);
            connection.setRequestProperty("Authorization", "Bearer " + mEngineToken);
            connection.setRequestProperty("Content-Type", "application/json");
            org.json.JSONObject body = new org.json.JSONObject().put("session_id", session)
                .put("provider_id", provider).put("model", model).put("text", text);
            try (java.io.OutputStream out = connection.getOutputStream()) { out.write(body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
            int status = connection.getResponseCode();
            if (status >= 200 && status < 300) return null;
            String message = "任务提交失败 HTTP " + status;
            InputStream err = connection.getErrorStream();
            if (err != null) try (BufferedReader reader = new BufferedReader(new InputStreamReader(err, java.nio.charset.StandardCharsets.UTF_8))) {
                String line = reader.readLine(); if (line != null) message = new org.json.JSONObject(line).optString("error", message);
            }
            return message;
        } catch (Exception error) { return "引擎连接失败：" + error.getMessage(); }
        finally { if (connection != null) connection.disconnect(); }
    }

    private boolean checkHealth(int port) {
        try {
            // health 端点已由引擎免认证放行（仅返回最小字段），无需携带令牌。
            HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + CoomiConstants.HEALTH_ENDPOINT).openConnection();
            connection.setConnectTimeout(HEALTH_CHECK_TIMEOUT_MS);
            connection.setReadTimeout(HEALTH_CHECK_TIMEOUT_MS);
            int responseCode = connection.getResponseCode();
            connection.disconnect();
            return responseCode == 200;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
