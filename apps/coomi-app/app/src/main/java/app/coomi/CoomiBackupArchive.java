package app.coomi;

import android.content.Context;
import android.os.Build;

import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * 备份归档（API 24+ 安全，防无限写入磁盘与软链接死循环）：
 * - EOF 判断使用 `read > 0`（防止文件被追加时 read==0 无限循环写满磁盘）
 * - canonical path 目录去重 + 符号链接跳过（防目录环）
 * - 排除归档自身文件与 runtime-v2 / cache / code-tunnel / downloads
 * - 单文件 512MB、总归档 1.5GB、总时长 20 分钟三道硬上限
 */
final class CoomiBackupArchive {
    private CoomiBackupArchive() {}

    interface ProgressListener {
        void onProgress(String stage, long processedBytes, long totalBytes);
    }

    /** 单个文件最多读取 512 MB：超过视为正在增长的日志/数据库，截断当前 entry。 */
    private static final long MAX_ENTRY_BYTES = 512L * 1024 * 1024;
    /** 归档总大小上限 1.5 GB：触顶立即中止并清理半成品，绝不写满手机存储。 */
    private static final long MAX_ARCHIVE_BYTES = 1536L * 1024 * 1024;
    /** 整次备份超时上限 20 分钟。 */
    private static final long MAX_DURATION_MS = 20L * 60 * 1000;

    static File create(Context context) throws Exception {
        return create(context, null);
    }

    static File create(Context context, ProgressListener listener) throws Exception {
        File home = new File(CoomiConstants.COOMI_CONFIG_DIR);
        File virtualHome = new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
        notifyProgress(listener, "正在扫描备份内容", 0, 0);

        Set<String> scanVisited = new HashSet<>();
        long totalBytes = countDirectoryBytes(home, false, true, scanVisited)
            + countDirectoryBytes(virtualHome, true, true, scanVisited);

        notifyProgress(listener, "正在压缩备份", 0, totalBytes);
        File archive = File.createTempFile("coomi-backup-", ".zip", context.getCacheDir());
        String archivePath = archive.getCanonicalPath();
        Guard guard = new Guard(listener, totalBytes, archive, archivePath);
        boolean complete = false;
        try (ZipOutputStream output = new ZipOutputStream(new FileOutputStream(archive))) {
            addDirectory(output, home, "coomi-home", guard);
            addUserData(output, virtualHome, "user-data", true, guard);
            addMcpFiles(output, new File(home, "config/mcp_servers.json"), guard);
            complete = true;
        } finally {
            if (!complete) {
                archive.delete();
            }
        }
        notifyProgress(listener, "正在校验备份", totalBytes, totalBytes);
        verify(archive);
        return archive;
    }

    static void verify(File archive) throws Exception {
        try (ZipFile zip = new ZipFile(archive)) {
            if (!zip.entries().hasMoreElements()) throw new IllegalStateException("备份包为空");
        }
    }

    private static final class Guard {
        final ProgressListener listener;
        final long totalBytes;
        final File archive;
        final String archivePath;
        final AtomicLong processed = new AtomicLong(0);
        final Set<String> visitedDirs = new HashSet<>();
        final long startedAt = System.currentTimeMillis();

        Guard(ProgressListener listener, long totalBytes, File archive, String archivePath) {
            this.listener = listener;
            this.totalBytes = totalBytes;
            this.archive = archive;
            this.archivePath = archivePath;
        }

        void onBytes(long count) {
            long done = processed.addAndGet(count);
            if (listener != null) {
                listener.onProgress("正在压缩备份", done, totalBytes);
            }
            checkLimits();
        }

        void checkLimits() {
            if (archive.length() > MAX_ARCHIVE_BYTES) {
                throw new IllegalStateException(
                    "备份内容超过 1.5 GB 上限，已中止。请先清理下载目录或大文件后重试");
            }
            if (System.currentTimeMillis() - startedAt > MAX_DURATION_MS) {
                throw new IllegalStateException("备份超时（超过 20 分钟），已中止");
            }
        }

        boolean enterDirectory(File directory) {
            String path;
            try {
                path = directory.getCanonicalPath();
            } catch (Exception error) {
                return false;
            }
            return visitedDirs.add(path);
        }

        boolean isArchive(File file) {
            try {
                return file.getCanonicalPath().equals(archivePath);
            } catch (Exception error) {
                return false;
            }
        }
    }

    /** coomi-home 顶层不参与备份的目录：运行环境与缓存（与功能文案一致）。 */
    private static boolean isExcludedHomeEntry(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.US);
        return lower.equals("runtime-v2") || lower.equals("cache")
            || lower.equals("code-tunnel") || lower.equals("downloads");
    }

    private static void addDirectory(ZipOutputStream output, File directory, String prefix,
                                     Guard guard) throws Exception {
        if (!guard.enterDirectory(directory)) return;
        File[] children = directory.listFiles();
        if (children == null) return;
        boolean homeRoot = prefix.equals("coomi-home");
        for (File child : children) {
            guard.checkLimits();
            if (isSymbolicLink(child)) continue;
            if (guard.isArchive(child)) continue;
            if (homeRoot && isExcludedHomeEntry(child.getName())) continue;
            String name = prefix + "/" + child.getName();
            if (child.isDirectory()) {
                addDirectory(output, child, name, guard);
            } else if (child.isFile()) {
                addFile(output, name, child, guard);
            }
        }
    }

    private static boolean isSymbolicLink(File file) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                return java.nio.file.Files.isSymbolicLink(file.toPath());
            } catch (Exception ignored) { /* fall through */ }
        }
        try {
            File parent = file.getParentFile();
            File canonicalInCanonicalParent = parent == null
                ? file
                : new File(parent.getCanonicalFile(), file.getName());
            return !canonicalInCanonicalParent.getCanonicalFile()
                .equals(canonicalInCanonicalParent.getAbsoluteFile());
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void addUserData(ZipOutputStream output, File directory, String prefix, boolean root,
                                    Guard guard) throws Exception {
        if (!guard.enterDirectory(directory)) return;
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            guard.checkLimits();
            if (isSymbolicLink(child)) continue;
            String name = child.getName();
            if ((root && ".coomi".equals(name)) || isEnvironmentEntry(name)) continue;
            if (guard.isArchive(child)) continue;
            String entryName = prefix + "/" + name;
            if (child.isDirectory()) {
                addUserData(output, child, entryName, false, guard);
            } else if (child.isFile()) {
                addFile(output, entryName, child, guard);
            }
        }
    }

    private static boolean isEnvironmentEntry(String name) {
        String lower = name.toLowerCase(Locale.US);
        return lower.equals(".cache") || lower.equals(".npm") || lower.equals(".pnpm-store")
            || lower.equals(".cargo") || lower.equals(".rustup") || lower.equals(".gradle")
            || lower.equals("node_modules") || lower.equals("venv") || lower.equals(".venv")
            || lower.equals("env") || lower.equals("__pycache__") || lower.equals("tmp")
            || lower.equals(".tmp") || lower.equals(".bash_history") || lower.equals(".zsh_history")
            || lower.equals(".bashrc") || lower.equals(".zshrc") || lower.equals(".profile");
    }

    private static void addMcpFiles(ZipOutputStream output, File config, Guard guard) throws Exception {
        JSONObject root = readJson(config);
        JSONObject servers = root == null ? null : root.optJSONObject("servers");
        if (servers == null) return;
        Set<String> candidates = new LinkedHashSet<>();
        for (Iterator<String> names = servers.keys(); names.hasNext();) {
            JSONObject server = servers.optJSONObject(names.next());
            if (server == null) continue;
            candidates.add(server.optString("command", ""));
            JSONArray args = server.optJSONArray("args");
            if (args != null) {
                for (int index = 0; index < args.length(); index++) candidates.add(args.optString(index, ""));
            }
        }
        JSONArray manifest = new JSONArray();
        File termuxHome = new File(TermuxConstants.TERMUX_HOME_DIR_PATH).getCanonicalFile();
        int index = 0;
        for (String raw : candidates) {
            if (raw == null || raw.trim().isEmpty()) continue;
            File source = new File(raw.startsWith("~/") ? new File(termuxHome, raw.substring(2)).getPath() : raw);
            if (!source.exists()) continue;
            source = source.getCanonicalFile();
            if (!isInside(termuxHome, source)) continue;
            if (isIncludedInUserData(termuxHome, source)) continue;
            String archivePath = "mcp-files/files/" + index++;
            if (source.isDirectory()) {
                addDirectory(output, source, archivePath, guard);
            } else if (source.isFile()) {
                addFile(output, archivePath, source, guard);
            }
            JSONObject item = new JSONObject();
            item.put("archive", archivePath);
            item.put("original", source.getAbsolutePath());
            item.put("directory", source.isDirectory());
            manifest.put(item);
        }
        output.putNextEntry(new ZipEntry("mcp-files/manifest.json"));
        output.write(manifest.toString(2).getBytes("UTF-8"));
        output.closeEntry();
    }

    private static boolean isInside(File base, File child) throws Exception {
        String basePath = base.getCanonicalPath();
        String childPath = child.getCanonicalPath();
        return childPath.equals(basePath) || childPath.startsWith(basePath + File.separator);
    }

    private static void addFile(ZipOutputStream output, String name, File source,
                                Guard guard) throws Exception {
        if (!source.isFile() || guard.isArchive(source)) return;
        output.putNextEntry(new ZipEntry(name));
        long written = 0;
        try (InputStream input = new FileInputStream(source)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = input.read(buffer)) > 0) {
                output.write(buffer, 0, read);
                written += read;
                guard.onBytes(read);
                if (written > MAX_ENTRY_BYTES) {
                    break;
                }
            }
        }
        output.closeEntry();
    }

    private static long countDirectoryBytes(File directory, boolean userData, boolean root, Set<String> visited) {
        try {
            if (!visited.add(directory.getCanonicalPath())) return 0;
        } catch (Exception ignored) {
            return 0;
        }
        File[] children = directory.listFiles();
        if (children == null) return 0;
        long total = 0;
        for (File child : children) {
            String name = child.getName();
            if (userData && ((root && ".coomi".equals(name)) || isEnvironmentEntry(name))) continue;
            if (!userData && root && isExcludedHomeEntry(name)) continue;
            if (isSymbolicLink(child)) continue;
            if (child.isDirectory()) total += countDirectoryBytes(child, userData, false, visited);
            else if (child.isFile()) total += Math.min(MAX_ENTRY_BYTES, Math.max(0, child.length()));
        }
        return total;
    }

    /** API 24+ safe relative path calculation (avoids java.io.File.toPath() which requires API 26). */
    private static boolean isIncludedInUserData(File home, File source) throws Exception {
        String homePath = home.getCanonicalPath();
        String sourcePath = source.getCanonicalPath();
        if (sourcePath.equals(homePath)) return true;
        String prefix = homePath.endsWith(File.separator) ? homePath : homePath + File.separator;
        if (!sourcePath.startsWith(prefix)) return false;
        String relative = sourcePath.substring(prefix.length());
        if (relative.isEmpty()) return true;
        String[] parts = relative.split("[\\\\/]");
        if (parts.length == 0 || ".coomi".equals(parts[0])) return false;
        for (String part : parts) if (isEnvironmentEntry(part)) return false;
        return true;
    }

    private static void notifyProgress(ProgressListener listener, String stage, long processed, long total) {
        if (listener != null) listener.onProgress(stage, processed, total);
    }

    private static JSONObject readJson(File file) {
        if (!file.isFile()) return null;
        try (InputStream input = new FileInputStream(file)) {
            byte[] bytes = new byte[(int) Math.min(file.length(), 4 * 1024 * 1024)];
            int offset = 0;
            while (offset < bytes.length) {
                int read = input.read(bytes, offset, bytes.length - offset);
                if (read <= 0) break;
                offset += read;
            }
            return new JSONObject(new String(bytes, 0, offset, "UTF-8"));
        } catch (Exception ignored) {
            return null;
        }
    }
}
