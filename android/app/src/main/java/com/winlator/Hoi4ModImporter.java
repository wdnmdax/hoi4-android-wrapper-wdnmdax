package com.winlator;

import android.content.ContentResolver;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import com.winlator.container.Container;
import com.winlator.core.FileUtils;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Transactional MOD ZIP importer.
 *
 * A ZIP is first extracted into a private staging directory.  Only after the structure has been
 * validated is it committed to the real mod directory.  Commit writes a journal and backs up any
 * files it will replace, so an interrupted import can be rolled back on the next app start.
 */
final class Hoi4ModImporter {
    private static final String TAG = "Hoi4ModImporter";
    private static final String HEARTS_OF_IRON_USER = "Documents/Paradox Interactive/Hearts of Iron IV";
    private static final String TRANSACTION_ROOT = ".hoi4_mod_import";
    private static final String JOURNAL_NAME = "journal.json";
    private static final String BACKUP_DIR = "backup";

    private static final String STATE_STAGING = "STAGING";
    private static final String STATE_COMMITTING = "COMMITTING";
    private static final String STATE_COMMITTED = "COMMITTED";

    private static final int MAX_MOD_DESCRIPTOR_BYTES = 2 * 1024 * 1024;
    private static final int MAX_JOURNAL_BYTES = 8 * 1024 * 1024;
    private static final long PROGRESS_INTERVAL_MS = 350;

    private static final Pattern PATH_LINE = Pattern.compile(
            "^\\s*path\\s*=\\s*(?:\"([^\"]+)\"|([^#\\r\\n]+?))\\s*(?:#.*)?$",
            Pattern.CASE_INSENSITIVE);

    private static final Object IO_LOCK = new Object();

    private Hoi4ModImporter() {
    }

    interface CancelCheck {
        boolean isCancelled();
    }

    interface ProgressListener {
        void update(String message, long done, long total);
    }

    static final class Result {
        int files;
        long bytes;
        int modCount;
    }

    static final class RecoveryResult {
        boolean rolledBack;
        boolean cleaned;
        boolean failed;

        boolean hasWork() {
            return rolledBack || cleaned || failed;
        }

        String messageForUser() {
            if (failed) {
                return "上次的 MOD 导入自动恢复没有完成，下次启动会继续尝试；如果反复出现，请导出日志。";
            }
            if (rolledBack) {
                return "检测到上次未完成的 MOD 导入，已自动回滚，原有 MOD 保持不变。";
            }
            if (cleaned) {
                return "已清理上次 MOD 导入留下的临时文件。";
            }
            return null;
        }
    }

    private static final class ImportRecoveryPendingException extends IOException {
        ImportRecoveryPendingException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class ZipTotals {
        long files;
        long bytes;
        long modFiles;
    }

    private static final class FileTarget {
        final String path;
        final boolean backup;

        FileTarget(String path, boolean backup) {
            this.path = path;
            this.backup = backup;
        }
    }

    private static final class DirTarget {
        final String path;
        final boolean existed;

        DirTarget(String path, boolean existed) {
            this.path = path;
            this.existed = existed;
        }
    }

    private static final class Manifest {
        final ArrayList<FileTarget> files = new ArrayList<>();
        final ArrayList<DirTarget> dirs = new ArrayList<>();
    }

    private static final class Journal {
        String state;
        final Manifest manifest = new Manifest();
    }

    private static final class Extraction {
        long files;
        long bytes;
    }

    static File modDir(Container container) {
        return new File(gameUserDir(container), "mod");
    }

    private static File gameUserDir(Container container) {
        return new File(container.getUserDir(), HEARTS_OF_IRON_USER);
    }

    private static File transactionRoot(Container container) {
        return new File(gameUserDir(container), TRANSACTION_ROOT);
    }

    /** Cleans transactions left behind by a previous process. Must not run on the UI thread. */
    static RecoveryResult recover(Container container) {
        synchronized (IO_LOCK) {
            return recoverLocked(container);
        }
    }

    /**
     * Extracts and validates a MOD ZIP into staging, then commits it transactionally.
     * Callers must invoke this off the UI thread. Existing MOD files are never modified until
     * extraction and validation have both completed.
     */
    static Result importZip(ContentResolver resolver, Uri uri, Container container,
                            CancelCheck cancelCheck, ProgressListener listener) throws IOException {
        synchronized (IO_LOCK) {
            if (container == null) throw new IOException("找不到 HOI4 容器");

            RecoveryResult previous = recoverLocked(container);
            if (previous.failed) {
                throw new IOException("上次未完成的 MOD 导入无法自动恢复，请重新打开 App 再试");
            }

            File modDir = modDir(container);
            File session = null;
            try {
                if (!modDir.isDirectory() && !modDir.mkdirs()) {
                    throw new IOException("无法创建 MOD 目录");
                }
                File root = transactionRoot(container);
                if (!root.isDirectory() && !root.mkdirs()) {
                    throw new IOException("无法创建 MOD 导入临时目录");
                }

                String sessionName = "import-" + System.currentTimeMillis() + "-"
                        + UUID.randomUUID().toString().substring(0, 8);
                session = new File(root, sessionName);
                File payload = new File(session, "payload");
                if (!payload.mkdirs()) throw new IOException("无法创建 MOD 解压暂存目录");
                writeJournal(session, STATE_STAGING, null);

                notifyProgress(listener, "正在读取 MOD 压缩包目录…", 0, 0);
                checkCancelled(cancelCheck);
                ZipTotals totals = readZipTotals(resolver, uri);
                if (totals != null && totals.modFiles == 0) {
                    throw new IOException("MOD 压缩包里没有 .mod 文件，已判定为无效 MOD");
                }
                final long totalFiles = totals != null ? totals.files : -1;
                final long totalBytes = totals != null ? totals.bytes : -1;

                notifyProgress(listener, "正在解压 MOD：0"
                        + (totalFiles > 0 ? " / " + totalFiles : "") + " 个文件，0 B"
                        + (totalBytes > 0 ? " / " + formatBytes(totalBytes) : ""), 0, totalBytes);

                Extraction extraction = extractZip(resolver, uri, payload, cancelCheck, listener,
                        totalFiles, totalBytes);
                if (extraction.files == 0) {
                    throw new IOException("MOD 压缩包为空或格式不正确");
                }

                notifyProgress(listener, "正在检查 MOD 结构…", extraction.bytes, totalBytes);
                flattenSingleModFolder(payload);
                int modCount = validateMods(payload, cancelCheck);

                checkCancelled(cancelCheck);
                notifyProgress(listener, "正在安装 MOD…", extraction.bytes, totalBytes);
                commit(session, payload, modDir, cancelCheck);

                Result result = new Result();
                result.files = (int)extraction.files;
                result.bytes = extraction.bytes;
                result.modCount = modCount;
                return result;
            }
            catch (Throwable error) {
                String state = readStateQuiet(session);
                boolean journalPresent = session != null
                        && new File(session, JOURNAL_NAME).isFile();
                boolean stateKnown = state != null;
                boolean keepSession = false;
                if (session != null && session.exists()) {
                    if (STATE_COMMITTING.equals(state) || STATE_COMMITTED.equals(state)) {
                        // A rollback failure is reported explicitly.  COMMITTING means the
                        // journal and backups must be kept for the next app start.
                        keepSession = true;
                    }
                    else if (journalPresent && !stateKnown) {
                        // Do not destroy a journal we cannot parse: it may belong to a commit.
                        keepSession = true;
                    }
                    else if (!FileUtils.delete(session)) {
                        keepSession = true;
                    }
                }

                if (error instanceof ImportRecoveryPendingException) {
                    throw (IOException)error;
                }
                String message = errorMessage(error);
                if (keepSession) {
                    message += "（本次导入的临时文件尚未清理，下次打开 App 会自动继续处理）";
                }
                else {
                    message += "（已自动清理本次导入，现有 MOD 未改动）";
                }
                if (error instanceof IOException) {
                    throw new IOException(message, error);
                }
                throw new IOException(message, error);
            }
        }
    }

    private static RecoveryResult recoverLocked(Container container) {
        RecoveryResult result = new RecoveryResult();
        if (container == null) {
            result.failed = true;
            return result;
        }

        File root = transactionRoot(container);
        if (!root.isDirectory()) return result;

        File[] sessions = root.listFiles();
        if (sessions == null) {
            result.failed = true;
            return result;
        }

        File modDir = modDir(container);
        for (File session : sessions) {
            if (!session.isDirectory()) {
                if (!FileUtils.delete(session)) result.failed = true;
                else result.cleaned = true;
                continue;
            }

            File journalFile = new File(session, JOURNAL_NAME);
            Journal journal = null;
            if (journalFile.isFile()) {
                try {
                    journal = readJournal(session);
                }
                catch (Throwable e) {
                    Log.e(TAG, "Unable to read MOD import journal: " + session, e);
                    result.failed = true;
                    continue;
                }
            }

            if (journal == null) {
                // No journal means no live MOD file was touched yet.
                if (FileUtils.delete(session)) result.cleaned = true;
                else result.failed = true;
                continue;
            }

            if (STATE_COMMITTED.equals(journal.state)) {
                if (FileUtils.delete(session)) result.cleaned = true;
                else result.failed = true;
                continue;
            }

            if (STATE_COMMITTING.equals(journal.state)) {
                try {
                    rollback(session, modDir, journal.manifest);
                    result.rolledBack = true;
                    if (!FileUtils.delete(session)) result.failed = true;
                }
                catch (Throwable e) {
                    Log.e(TAG, "Unable to roll back MOD import: " + session, e);
                    result.failed = true;
                }
                continue;
            }

            // STAGING (or an unknown pre-commit state) cannot have modified the real mod dir.
            if (FileUtils.delete(session)) result.cleaned = true;
            else result.failed = true;
        }

        File[] left = root.listFiles();
        if (left != null && left.length == 0) root.delete();
        return result;
    }

    private static Extraction extractZip(ContentResolver resolver, Uri uri, File payload,
                                         CancelCheck cancelCheck, ProgressListener listener,
                                         long totalFiles, long totalBytes) throws IOException {
        Extraction extraction = new Extraction();
        byte[] buffer = new byte[1 << 20];
        long lastUpdate = 0;
        try (InputStream raw = resolver.openInputStream(uri)) {
            if (raw == null) throw new IOException("无法打开 MOD 压缩包");
            try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(raw, 1 << 20))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    checkCancelled(cancelCheck);
                    String name = entry.getName();
                    if (name != null) name = name.replace('\\', '/');
                    while (name != null && name.startsWith("/")) name = name.substring(1);
                    while (name != null && name.endsWith("/")) {
                        name = name.substring(0, name.length() - 1);
                    }
                    if (name == null || name.isEmpty() || name.equals("__MACOSX")
                            || name.startsWith("__MACOSX/")) {
                        zis.closeEntry();
                        continue;
                    }

                    File outFile = safeTarget(payload, name);
                    if (entry.isDirectory() || name.endsWith("/")) {
                        if (!outFile.isDirectory() && !outFile.mkdirs()) {
                            throw new IOException("无法创建目录：" + name);
                        }
                    }
                    else {
                        File parent = outFile.getParentFile();
                        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                            throw new IOException("无法创建目录：" + parent.getAbsolutePath());
                        }
                        try (OutputStream out = new BufferedOutputStream(
                                new FileOutputStream(outFile), 1 << 20)) {
                            int length;
                            while ((length = zis.read(buffer)) > 0) {
                                checkCancelled(cancelCheck);
                                out.write(buffer, 0, length);
                                extraction.bytes += length;
                            }
                        }
                        extraction.files++;
                    }
                    zis.closeEntry();

                    long now = System.currentTimeMillis();
                    if (now - lastUpdate > PROGRESS_INTERVAL_MS) {
                        lastUpdate = now;
                        notifyProgress(listener, "正在解压 MOD：" + extraction.files
                                + (totalFiles > 0 ? " / " + totalFiles : "") + " 个文件，"
                                + formatBytes(extraction.bytes)
                                + (totalBytes > 0 ? " / " + formatBytes(totalBytes) : ""),
                                extraction.bytes, totalBytes);
                    }
                }
            }
        }
        return extraction;
    }

    private static void flattenSingleModFolder(File modRoot) throws IOException {
        if (countRootMods(modRoot) > 0) return;

        File[] entries = modRoot.listFiles();
        if (entries == null) return;
        File candidate = null;
        int candidates = 0;
        for (File entry : entries) {
            if (!entry.isDirectory()) continue;
            if (countRootMods(entry) > 0) {
                candidate = entry;
                candidates++;
            }
        }
        if (candidates != 1 || candidate == null) return;

        File[] children = candidate.listFiles();
        if (children == null) return;
        for (File child : children) {
            File destination = new File(modRoot, child.getName());
            if (destination.exists()) {
                throw new IOException("MOD 压缩包目录结构与现有文件冲突：" + child.getName());
            }
            if (!child.renameTo(destination)) {
                throw new IOException("无法整理 MOD 目录：" + child.getName());
            }
        }
        if (candidate.exists() && !candidate.delete()) {
            throw new IOException("无法移除多余的 MOD 外层目录：" + candidate.getName());
        }
    }

    private static int countRootMods(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return 0;
        int count = 0;
        for (File file : files) {
            if (file.isFile() && isModDescriptor(file)) count++;
        }
        return count;
    }

    private static boolean isModDescriptor(File file) {
        return file != null && file.isFile()
                && file.getName().toLowerCase(Locale.ROOT).endsWith(".mod");
    }

    private static int validateMods(File modRoot, CancelCheck cancelCheck) throws IOException {
        File[] files = modRoot.listFiles();
        if (files == null) throw new IOException("无法读取 MOD 暂存目录");

        int count = 0;
        for (File file : files) {
            checkCancelled(cancelCheck);
            if (!isModDescriptor(file)) continue;
            count++;

            String text = readTextLimited(file, MAX_MOD_DESCRIPTOR_BYTES);
            if (text == null) throw new IOException("无法读取 " + file.getName());
            String path = extractModPath(text);
            if (path == null || path.trim().isEmpty()) {
                throw new IOException(file.getName() + " 缺少有效的 path= 字段");
            }
            File referencedDir = resolveModPath(modRoot, path, file.getName());
            if (!referencedDir.isDirectory()) {
                throw new IOException(file.getName() + " 指向的目录不存在：" + path);
            }
        }

        if (count == 0) {
            throw new IOException("MOD 压缩包中没有 .mod 文件");
        }
        return count;
    }

    private static String extractModPath(String text) {
        if (text == null) return null;
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        String[] lines = text.split("\\r?\\n");
        String found = null;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            Matcher matcher = PATH_LINE.matcher(line);
            if (!matcher.matches()) continue;
            String value = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            if (value != null && !value.trim().isEmpty()) found = value.trim();
        }
        return found;
    }

    private static File resolveModPath(File modRoot, String rawPath, String descriptorName)
            throws IOException {
        String path = rawPath.trim().replace('\\', '/');
        if (path.startsWith("/") || path.contains("\0")
                || path.matches("^[A-Za-z]:.*")) {
            throw new IOException(descriptorName + " 的 path 不是安全相对路径：" + rawPath);
        }

        String[] parts = path.split("/");
        ArrayList<String> safeParts = new ArrayList<>();
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part)) continue;
            if ("..".equals(part)) {
                throw new IOException(descriptorName + " 的 path 包含上级目录：" + rawPath);
            }
            safeParts.add(part);
        }
        if (safeParts.isEmpty()) {
            throw new IOException(descriptorName + " 的 path 为空");
        }
        if ("mod".equalsIgnoreCase(safeParts.get(0))) safeParts.remove(0);
        if (safeParts.isEmpty()) {
            throw new IOException(descriptorName + " 的 path 没有指向具体 MOD 目录：" + rawPath);
        }

        StringBuilder relative = new StringBuilder();
        for (String part : safeParts) {
            if (relative.length() > 0) relative.append('/');
            relative.append(part);
        }
        return safeTarget(modRoot, relative.toString());
    }

    private static void commit(File session, File payload, File modDir, CancelCheck cancelCheck)
            throws IOException {
        Manifest manifest = new Manifest();
        ArrayList<String> filePaths = new ArrayList<>();
        ArrayList<String> dirPaths = new ArrayList<>();
        collectPayload(payload, payload, filePaths, dirPaths);
        if (filePaths.isEmpty()) throw new IOException("MOD 暂存目录中没有可安装的文件");

        Collections.sort(filePaths);
        Collections.sort(dirPaths, new Comparator<String>() {
            @Override
            public int compare(String left, String right) {
                int depth = Integer.compare(depth(left), depth(right));
                return depth != 0 ? depth : left.compareTo(right);
            }
        });

        for (String path : filePaths) {
            File target = safeTarget(modDir, path);
            if (target.exists()) {
                if (!target.isFile() || FileUtils.isSymlink(target)) {
                    throw new IOException("MOD 文件与已有目录/符号链接冲突：" + path);
                }
                manifest.files.add(new FileTarget(path, true));
            }
            else {
                checkParentNotFile(modDir, target, path);
                manifest.files.add(new FileTarget(path, false));
            }
        }
        for (String path : dirPaths) {
            File target = safeTarget(modDir, path);
            if (target.exists() && !target.isDirectory()) {
                throw new IOException("MOD 目录与已有文件冲突：" + path);
            }
            if (target.isDirectory() && FileUtils.isSymlink(target)) {
                throw new IOException("MOD 目录不能是符号链接：" + path);
            }
            manifest.dirs.add(new DirTarget(path, target.isDirectory()));
        }

        File backupDir = new File(session, BACKUP_DIR);
        for (FileTarget target : manifest.files) {
            if (!target.backup) continue;
            checkCancelled(cancelCheck);
            File source = safeTarget(modDir, target.path);
            File backup = safeTarget(backupDir, target.path);
            File parent = backup.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("无法创建 MOD 备份目录：" + parent.getAbsolutePath());
            }
            copyFile(source, backup);
        }

        checkCancelled(cancelCheck);
        writeJournal(session, STATE_COMMITTING, manifest);

        try {
            for (DirTarget target : manifest.dirs) {
                checkCancelled(cancelCheck);
                if (target.existed) continue;
                File dir = safeTarget(modDir, target.path);
                if (!dir.isDirectory() && !dir.mkdirs()) {
                    throw new IOException("无法创建 MOD 目录：" + target.path);
                }
            }

            for (FileTarget target : manifest.files) {
                checkCancelled(cancelCheck);
                File source = safeTarget(payload, target.path);
                File destination = safeTarget(modDir, target.path);
                if (!source.isFile()) throw new IOException("暂存的 MOD 文件不存在：" + target.path);
                File parent = destination.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException("无法创建 MOD 目录：" + parent.getAbsolutePath());
                }
                moveReplace(source, destination);
            }

            writeJournal(session, STATE_COMMITTED, null);
            if (!FileUtils.delete(session)) {
                Log.w(TAG, "MOD import committed but temporary session could not be removed: "
                        + session);
            }
        }
        catch (Throwable error) {
            try {
                rollback(session, modDir, manifest);
                if (!FileUtils.delete(session)) {
                    Log.w(TAG, "MOD import rolled back but temporary session remains: " + session);
                }
            }
            catch (Throwable rollbackError) {
                Log.e(TAG, "MOD import rollback failed", rollbackError);
                throw new ImportRecoveryPendingException(
                        "MOD 导入自动回滚失败，下次打开 App 会继续尝试恢复。原始错误："
                                + errorMessage(error), rollbackError);
            }
            throw asIOException(error);
        }
    }

    private static void rollback(File session, File modDir, Manifest manifest) throws IOException {
        File backupDir = new File(session, BACKUP_DIR);

        for (FileTarget target : manifest.files) {
            File destination = safeTarget(modDir, target.path);
            if (target.backup) {
                File backup = safeTarget(backupDir, target.path);
                if (!backup.isFile()) {
                    throw new IOException("找不到 MOD 备份：" + target.path);
                }
                if (destination.isDirectory()) {
                    throw new IOException("无法恢复 MOD，目标已是目录：" + target.path);
                }
                File parent = destination.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException("无法创建 MOD 恢复目录：" + parent.getAbsolutePath());
                }
                copyFile(backup, destination);
            }
            else if (destination.exists()) {
                if (!FileUtils.delete(destination)) {
                    throw new IOException("无法删除未完成的 MOD 文件：" + target.path);
                }
            }
        }

        ArrayList<DirTarget> dirs = new ArrayList<>(manifest.dirs);
        Collections.sort(dirs, new Comparator<DirTarget>() {
            @Override
            public int compare(DirTarget left, DirTarget right) {
                int depth = Integer.compare(depth(right.path), depth(left.path));
                return depth != 0 ? depth : right.path.compareTo(left.path);
            }
        });
        for (DirTarget target : dirs) {
            if (target.existed) continue;
            File dir = safeTarget(modDir, target.path);
            if (dir.isDirectory() && !FileUtils.delete(dir)) {
                throw new IOException("无法清理未完成的 MOD 目录：" + target.path);
            }
        }
    }

    private static void collectPayload(File payloadRoot, File dir, List<String> files,
                                       List<String> dirs) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) throw new IOException("无法读取 MOD 暂存目录：" + dir);
        for (File child : children) {
            String relative = relativePath(payloadRoot, child);
            if (child.isDirectory()) {
                dirs.add(relative);
                collectPayload(payloadRoot, child, files, dirs);
            }
            else if (child.isFile()) {
                files.add(relative);
            }
            else {
                throw new IOException("MOD 暂存目录包含不支持的文件类型：" + relative);
            }
        }
    }

    private static String relativePath(File root, File file) throws IOException {
        String rootPath = root.getCanonicalPath();
        String filePath = file.getCanonicalPath();
        if (!filePath.startsWith(rootPath + File.separator)) {
            throw new IOException("MOD 暂存文件路径异常");
        }
        return filePath.substring(rootPath.length() + 1).replace(File.separatorChar, '/');
    }

    private static void checkParentNotFile(File root, File target, String relative)
            throws IOException {
        File rootCanonical = root.getCanonicalFile();
        File parent = target.getParentFile();
        while (parent != null && !parent.equals(rootCanonical)) {
            if (parent.exists() && !parent.isDirectory()) {
                throw new IOException("MOD 路径的上级是文件：" + relative);
            }
            parent = parent.getParentFile();
        }
    }

    private static void moveReplace(File source, File destination) throws IOException {
        try {
            Files.move(source.toPath(), destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        catch (AtomicMoveNotSupportedException e) {
            Files.move(source.toPath(), destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void copyFile(File source, File destination) throws IOException {
        File parent = destination.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("无法创建 MOD 备份目录：" + parent.getAbsolutePath());
        }
        try (InputStream input = new BufferedInputStream(new FileInputStream(source), 1 << 20);
             OutputStream output = new BufferedOutputStream(
                     new FileOutputStream(destination), 1 << 20)) {
            byte[] buffer = new byte[1 << 20];
            int length;
            while ((length = input.read(buffer)) > 0) {
                output.write(buffer, 0, length);
            }
            output.flush();
            if (output instanceof FileOutputStream) {
                ((FileOutputStream)output).getFD().sync();
            }
        }
    }

    private static File safeTarget(File root, String relativePath) throws IOException {
        String path = relativePath == null ? "" : relativePath.replace('\\', '/');
        if (path.isEmpty() || path.startsWith("/") || path.contains("\0")
                || path.matches("^[A-Za-z]:.*")) {
            throw new IOException("MOD 路径不安全：" + relativePath);
        }
        String[] parts = path.split("/");
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new IOException("MOD 路径不安全：" + relativePath);
            }
        }

        File canonicalRoot = root.getCanonicalFile();
        File target = new File(canonicalRoot, path);
        String canonicalTarget = target.getCanonicalPath();
        String rootPrefix = canonicalRoot.getPath() + File.separator;
        if (!canonicalTarget.startsWith(rootPrefix)) {
            throw new IOException("MOD 路径超出目标目录：" + relativePath);
        }
        return target;
    }

    private static ZipTotals readZipTotals(ContentResolver resolver, Uri uri) {
        ParcelFileDescriptor pfd = null;
        try {
            pfd = resolver.openFileDescriptor(uri, "r");
            if (pfd == null) return null;
            File file = new File("/proc/self/fd/" + pfd.getFd());
            ZipTotals totals = new ZipTotals();
            try (ZipFile zip = new ZipFile(file)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (entry.isDirectory() || name == null
                            || name.startsWith("__MACOSX/")) continue;
                    totals.files++;
                    if (name.toLowerCase(Locale.ROOT).endsWith(".mod")) totals.modFiles++;
                    if (entry.getSize() > 0) totals.bytes += entry.getSize();
                }
            }
            return totals.files > 0 ? totals : null;
        }
        catch (Throwable e) {
            Log.w(TAG, "Unable to read MOD ZIP totals", e);
            return null;
        }
        finally {
            if (pfd != null) {
                try {
                    pfd.close();
                }
                catch (IOException ignored) {
                }
            }
        }
    }

    private static void writeJournal(File session, String state, Manifest manifest)
            throws IOException {
        JSONObject object = new JSONObject();
        try {
            object.put("state", state);
            if (manifest != null) {
                JSONArray files = new JSONArray();
                for (FileTarget target : manifest.files) {
                    JSONObject item = new JSONObject();
                    item.put("path", target.path);
                    item.put("backup", target.backup);
                    files.put(item);
                }
                object.put("files", files);

                JSONArray dirs = new JSONArray();
                for (DirTarget target : manifest.dirs) {
                    JSONObject item = new JSONObject();
                    item.put("path", target.path);
                    item.put("existed", target.existed);
                    dirs.put(item);
                }
                object.put("dirs", dirs);
            }
        }
        catch (JSONException e) {
            throw new IOException("无法生成 MOD 导入记录", e);
        }
        writeAtomic(new File(session, JOURNAL_NAME),
                object.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static Journal readJournal(File session) throws IOException {
        String text = readTextLimited(new File(session, JOURNAL_NAME), MAX_JOURNAL_BYTES);
        if (text == null) throw new IOException("无法读取 MOD 导入记录");
        try {
            JSONObject object = new JSONObject(text);
            Journal journal = new Journal();
            journal.state = object.optString("state", "");
            if (journal.state.isEmpty()) throw new IOException("MOD 导入记录缺少 state");

            JSONArray files = object.optJSONArray("files");
            if (files != null) {
                for (int i = 0; i < files.length(); i++) {
                    JSONObject item = files.getJSONObject(i);
                    String path = item.optString("path", "");
                    if (path.isEmpty()) throw new IOException("MOD 导入记录包含空路径");
                    journal.manifest.files.add(new FileTarget(path,
                            item.optBoolean("backup", false)));
                }
            }
            JSONArray dirs = object.optJSONArray("dirs");
            if (dirs != null) {
                for (int i = 0; i < dirs.length(); i++) {
                    JSONObject item = dirs.getJSONObject(i);
                    String path = item.optString("path", "");
                    if (path.isEmpty()) throw new IOException("MOD 导入记录包含空路径");
                    journal.manifest.dirs.add(new DirTarget(path,
                            item.optBoolean("existed", false)));
                }
            }
            return journal;
        }
        catch (JSONException e) {
            throw new IOException("MOD 导入记录格式错误", e);
        }
    }

    private static String readStateQuiet(File session) {
        if (session == null) return null;
        try {
            File journal = new File(session, JOURNAL_NAME);
            if (!journal.isFile()) return null;
            return readJournal(session).state;
        }
        catch (Throwable e) {
            return null;
        }
    }

    private static String readTextLimited(File file, int maxBytes) throws IOException {
        try (InputStream input = new BufferedInputStream(new FileInputStream(file));
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16 * 1024];
            int length;
            while ((length = input.read(buffer)) > 0) {
                if (output.size() + length > maxBytes) {
                    throw new IOException("文件过大：" + file.getName());
                }
                output.write(buffer, 0, length);
            }
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void writeAtomic(File target, byte[] data) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("无法创建目录：" + parent.getAbsolutePath());
        }
        File temporary = new File(parent, target.getName() + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            output.write(data);
            output.flush();
            output.getFD().sync();
        }
        try {
            Files.move(temporary.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        catch (AtomicMoveNotSupportedException e) {
            Files.move(temporary.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
        }
        finally {
            if (temporary.exists()) temporary.delete();
        }
    }

    private static void checkCancelled(CancelCheck cancelCheck) throws IOException {
        if (cancelCheck != null && cancelCheck.isCancelled()) {
            throw new IOException("导入已取消");
        }
    }

    private static void notifyProgress(ProgressListener listener, String message,
                                       long done, long total) {
        if (listener != null) listener.update(message, done, total);
    }

    private static IOException asIOException(Throwable error) {
        if (error instanceof IOException) return (IOException)error;
        return new IOException(errorMessage(error), error);
    }

    private static String errorMessage(Throwable error) {
        String message = error == null ? null : error.getMessage();
        return message == null || message.isEmpty() ? String.valueOf(error) : message;
    }

    private static int depth(String path) {
        if (path == null || path.isEmpty()) return 0;
        int depth = 1;
        for (int i = 0; i < path.length(); i++) {
            if (path.charAt(i) == '/') depth++;
        }
        return depth;
    }

    private static String formatBytes(long bytes) {
        if (bytes >= (1L << 30)) {
            return String.format(Locale.US, "%.2f GB", bytes / (double)(1L << 30));
        }
        if (bytes >= (1L << 20)) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        if (bytes >= (1L << 10)) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        }
        return bytes + " B";
    }
}
