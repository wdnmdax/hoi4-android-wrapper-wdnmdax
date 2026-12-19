package com.winlator;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.FeatureInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.util.DisplayMetrics;
import android.util.Log;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.preference.PreferenceManager;

import com.winlator.container.Container;
import com.winlator.core.FileUtils;
import com.winlator.xenvironment.RootFS;

import java.io.BufferedReader;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Collects the Winlator/HOI4 logs that are reachable from inside the app and packs them into a
 * small zip that can be sent through QQ, WeChat or any other file-capable app.
 *
 * Nothing here requires root or external storage access.  The zip is written under getFilesDir()
 * and exposed to the share Intent through the existing FileProvider.
 */
public final class Hoi4LogExporter {
    private static final String TAG = "Hoi4Logs";
    private static final String EVENT_FILE = "hoi4-events.log";
    private static final long MAX_LOGCAT_BYTES = 4L * 1024L * 1024L;
    private static final long MAX_GAME_LOG_BYTES = 2L * 1024L * 1024L;

    private Hoi4LogExporter() {
    }

    /** Appends a line to the durable in-app event log. */
    public static synchronized void event(Context context, String message) {
        try {
            File file = new File(context.getFilesDir(), EVENT_FILE);
            SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
            String line = format.format(new Date()) + " " + message + "\n";
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
            }
        }
        catch (Throwable ignored) {
        }
    }

    /** Start a background export and open the system share chooser with the resulting zip. */
    public static void exportAndShare(final Activity activity, final Container container) {
        if (activity == null || activity.isFinishing()) return;
        Toast.makeText(activity, "正在收集日志，请稍候…", Toast.LENGTH_SHORT).show();
        new Thread("Hoi4LogExport") {
            @Override
            public void run() {
                try {
                    final File zip = export(activity, container);
                    activity.runOnUiThread(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        share(activity, zip);
                    });
                }
                catch (Throwable e) {
                    Log.e(TAG, "Unable to export logs", e);
                    activity.runOnUiThread(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        Toast.makeText(activity, "导出日志失败：" + e, Toast.LENGTH_LONG).show();
                    });
                }
            }
        }.start();
    }

    /** Build the diagnostics zip.  This method does disk IO and must be called off the UI thread. */
    public static File export(Context context, Container container) throws IOException {
        File diagnosticsDir = new File(context.getFilesDir(), "diagnostics");
        if (!diagnosticsDir.isDirectory() && !diagnosticsDir.mkdirs()) {
            throw new IOException("无法创建日志目录");
        }

        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File zipFile = new File(diagnosticsDir, "HOI4-Winlator-logs-" + stamp + ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(zipFile), 1 << 16))) {
            addText(zip, "export-info.txt", buildExportInfo(context, container));
            addText(zip, "logcat.txt", readLogcat(false));
            addText(zip, "crash-buffer.txt", readLogcat(true));

            File events = new File(context.getFilesDir(), EVENT_FILE);
            addFileIfExists(zip, "hoi4-events.log", events, 4L * 1024L * 1024L);

            File prefFile = new File(context.getFilesDir(), "shared_prefs");
            // Shared preferences are written to shared_prefs/*.xml, but the values are also
            // available through PreferenceManager; use the readable text form below.
            addText(zip, "preferences.txt", buildPreferences(context));

            if (container != null) {
                addText(zip, "container.txt", buildContainerInfo(context, container));
                addGameLogs(zip, container);
            }
            else {
                addText(zip, "container.txt", "未找到 HOI4 容器。\n");
            }

            addText(zip, "proc-meminfo.txt", headOfFile(new File("/proc/meminfo"), 4096));
            addText(zip, "proc-cpuinfo.txt", headOfFile(new File("/proc/cpuinfo"), 8192));
        }

        pruneOldLogs(diagnosticsDir);
        return zipFile;
    }

    private static String readLogcat(boolean crashBuffer) {
        StringBuilder out = new StringBuilder();
        List<String> cmd = new ArrayList<>();
        cmd.add("/system/bin/logcat");
        if (crashBuffer) cmd.add("-b");
        if (crashBuffer) cmd.add("crash");
        cmd.add("-d");
        cmd.add("-v");
        cmd.add("threadtime");
        if (!crashBuffer) {
            cmd.add("-t");
            cmd.add("6000");
        }
        try {
            Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                long bytes = 0;
                while ((line = reader.readLine()) != null) {
                    out.append(line).append('\n');
                    bytes += line.length() + 1;
                    if (bytes >= MAX_LOGCAT_BYTES) {
                        out.append("... logcat truncated at ").append(MAX_LOGCAT_BYTES).append(" bytes ...\n");
                        break;
                    }
                }
            }
            if (!process.waitFor(8, TimeUnit.SECONDS)) process.destroy();
        }
        catch (Throwable e) {
            out.append("无法读取 logcat：").append(e).append('\n');
        }
        if (out.length() == 0) {
            out.append("logcat 没有输出（Android 可能限制了跨 UID 日志访问）。\n");
        }
        return out.toString();
    }

    private static String buildExportInfo(Context context, Container container) {
        StringBuilder s = new StringBuilder();
        s.append("HOI4 Winlator diagnostics\n");
        s.append("time=").append(new Date()).append('\n');
        s.append("package=").append(context.getPackageName()).append('\n');
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            s.append("versionName=").append(pi.versionName).append('\n');
            s.append("versionCode=").append(pi.versionCode).append('\n');
        }
        catch (Throwable e) {
            s.append("version=unknown ").append(e).append('\n');
        }
        s.append("manufacturer=").append(Build.MANUFACTURER).append('\n');
        s.append("model=").append(Build.MODEL).append('\n');
        s.append("device=").append(Build.DEVICE).append('\n');
        s.append("product=").append(Build.PRODUCT).append('\n');
        s.append("hardware=").append(Build.HARDWARE).append('\n');
        s.append("board=").append(Build.BOARD).append('\n');
        s.append("android=").append(Build.VERSION.RELEASE).append('\n');
        s.append("sdk=").append(Build.VERSION.SDK_INT).append('\n');
        s.append("securityPatch=").append(Build.VERSION.SECURITY_PATCH).append('\n');
        s.append("abis=").append(Arrays.toString(Build.SUPPORTED_ABIS)).append('\n');
        s.append("64bitAbis=").append(Arrays.toString(Build.SUPPORTED_64_BIT_ABIS)).append('\n');
        s.append("32bitAbis=").append(Arrays.toString(Build.SUPPORTED_32_BIT_ABIS)).append('\n');
        s.append("cpus=").append(Runtime.getRuntime().availableProcessors()).append('\n');
        s.append("maxHeapMB=").append(Runtime.getRuntime().maxMemory() / (1024 * 1024)).append('\n');

        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                s.append("ramTotalMB=").append(mi.totalMem / (1024 * 1024)).append('\n');
                s.append("ramAvailMB=").append(mi.availMem / (1024 * 1024)).append('\n');
                s.append("lowMemory=").append(mi.lowMemory).append('\n');
                try {
                    s.append("glEsVersion=").append(am.getDeviceConfigurationInfo().getGlEsVersion()).append('\n');
                }
                catch (Throwable ignored) {
                }
            }
        }
        catch (Throwable e) {
            s.append("activityManagerError=").append(e).append('\n');
        }

        try {
            DisplayMetrics dm = context.getResources().getDisplayMetrics();
            s.append("display=").append(dm.widthPixels).append('x').append(dm.heightPixels)
                    .append(" density=").append(dm.densityDpi).append('\n');
        }
        catch (Throwable ignored) {
        }

        appendStorage(s, "data", context.getFilesDir().getAbsolutePath());
        File external = Environment.getExternalStorageDirectory();
        if (external != null) appendStorage(s, "external", external.getAbsolutePath());

        try {
            s.append("rootfsValid=").append(RootFS.find(context).isValid()).append('\n');
        }
        catch (Throwable e) {
            s.append("rootfsCheckError=").append(e).append('\n');
        }

        try {
            PackageManager pm = context.getPackageManager();
            FeatureInfo[] features = pm.getSystemAvailableFeatures();
            if (features != null) {
                List<String> names = new ArrayList<>();
                for (FeatureInfo feature : features) {
                    if (feature.name != null && feature.name.toLowerCase(Locale.US).contains("vulkan")) {
                        names.add(feature.name);
                    }
                }
                Collections.sort(names);
                s.append("vulkanFeatures=").append(names).append('\n');
            }
        }
        catch (Throwable e) {
            s.append("featuresError=").append(e).append('\n');
        }

        s.append("embeddedBase=").append(fileExists(context, "hoi4_base/meta.json")).append('\n');
        s.append("container=").append(container != null).append('\n');
        return s.toString();
    }

    private static boolean fileExists(Context context, String asset) {
        try (InputStream in = context.getAssets().open(asset)) {
            return in != null;
        }
        catch (Throwable e) {
            return false;
        }
    }

    private static void appendStorage(StringBuilder s, String label, String path) {
        try {
            StatFs stat = new StatFs(path);
            s.append("storage.").append(label).append(".freeGB=")
                    .append(stat.getAvailableBytes() / (1024.0 * 1024.0 * 1024.0)).append('\n');
            s.append("storage.").append(label).append(".totalGB=")
                    .append(stat.getTotalBytes() / (1024.0 * 1024.0 * 1024.0)).append('\n');
        }
        catch (Throwable e) {
            s.append("storage.").append(label).append(".error=").append(e).append('\n');
        }
    }

    private static String buildPreferences(Context context) {
        StringBuilder s = new StringBuilder();
        try {
            SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
            List<String> keys = new ArrayList<>(prefs.getAll().keySet());
            Collections.sort(keys);
            for (String key : keys) {
                Object value = prefs.getAll().get(key);
                String text = value == null ? "null" : value.toString();
                if (text.length() > 500) text = text.substring(0, 500) + "…";
                s.append(key).append('=').append(text).append('\n');
            }
        }
        catch (Throwable e) {
            s.append("preferencesError=").append(e).append('\n');
        }
        return s.toString();
    }

    private static String buildContainerInfo(Context context, Container container) {
        StringBuilder s = new StringBuilder();
        try {
            s.append("containerId=").append(container.id).append('\n');
            s.append("name=").append(container.getName()).append('\n');
            s.append("rootDir=").append(container.getRootDir()).append('\n');
            s.append("userDir=").append(container.getUserDir()).append('\n');
            s.append("configFile=").append(container.getConfigFile()).append('\n');
            File gameRoot = new File(container.getRootDir(), ".wine/drive_c/HOI4/" + Hoi4SetupActivity.GAME_SUBDIR);
            s.append("gameRoot=").append(gameRoot).append('\n');
            s.append("gameExe=").append(new File(gameRoot, Hoi4SetupActivity.GAME_EXE).exists()).append('\n');
            s.append("launcherExe=").append(new File(container.getRootDir(),
                    ".wine/drive_c/HOI4Launcher/" + Hoi4SetupActivity.LAUNCHER_EXE).exists()).append('\n');
            File dlcDir = new File(gameRoot, "dlc");
            s.append("dlcDir=").append(dlcDir).append('\n');
            s.append("dlcInstalled=").append(isDlcInstalled(dlcDir)).append('\n');
            File[] dlcChildren = dlcDir.listFiles();
            if (dlcChildren != null) {
                int shown = 0;
                for (File f : dlcChildren) {
                    if (shown++ >= 80) break;
                    s.append("dlcEntry=").append(f.getName()).append('\n');
                }
            }

            File docs = new File(container.getUserDir(), "Documents/Paradox Interactive/Hearts of Iron IV");
            File modDir = new File(docs, "mod");
            s.append("modDir=").append(modDir).append('\n');
            File[] mods = modDir.listFiles();
            if (mods != null) {
                int n = 0;
                for (File f : mods) {
                    if (n++ >= 100) break;
                    s.append("modEntry=").append(f.getName()).append(f.isDirectory() ? "/" : "").append('\n');
                }
            }
            File shortcut = new File(container.getUserDir(), "Desktop/" + Hoi4SetupActivity.SHORTCUT_NAME);
            if (shortcut.isFile()) {
                s.append("\n--- shortcut ---\n");
                s.append(FileUtils.readString(shortcut));
            }
            try {
                s.append("\n--- container config ---\n");
                s.append(FileUtils.readString(container.getConfigFile()));
            }
            catch (Throwable e) {
                s.append("configReadError=").append(e).append('\n');
            }
            File settings = new File(docs, "settings.txt");
            if (settings.isFile()) {
                s.append("\n--- game settings.txt ---\n");
                s.append(FileUtils.readString(settings));
            }
        }
        catch (Throwable e) {
            s.append("containerInfoError=").append(e).append('\n');
        }
        return s.toString();
    }

    private static boolean isDlcInstalled(File dlcDir) {
        File[] children = dlcDir.listFiles();
        if (children == null) return false;
        for (File child : children) {
            if (child.isDirectory()) return true;
            if (child.isFile() && child.getName().endsWith(".dlc")) return true;
        }
        return false;
    }

    private static void addGameLogs(ZipOutputStream zip, Container container) {
        try {
            File docs = new File(container.getUserDir(), "Documents/Paradox Interactive/Hearts of Iron IV");
            File logsDir = new File(docs, "logs");
            File[] logs = logsDir.listFiles();
            if (logs != null) {
                for (File log : logs) {
                    if (log.isFile() && log.getName().toLowerCase(Locale.US).endsWith(".log")) {
                        addFileIfExists(zip, "game-logs/" + log.getName(), log, MAX_GAME_LOG_BYTES);
                    }
                }
            }
            addFileIfExists(zip, "game/settings.txt", new File(docs, "settings.txt"), 1L * 1024L * 1024L);
            addFileIfExists(zip, "game/dlc_load.json", new File(docs, "dlc_load.json"), 1L * 1024L * 1024L);

            StringBuilder mods = new StringBuilder();
            File modDir = new File(docs, "mod");
            File[] files = modDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile() && f.getName().endsWith(".mod")) {
                        mods.append("\n===== ").append(f.getName()).append(" =====\n");
                        try {
                            String content = FileUtils.readString(f);
                            if (content.length() > 100000) content = content.substring(0, 100000) + "…";
                            mods.append(content).append('\n');
                        }
                        catch (Throwable e) {
                            mods.append("readError=").append(e).append('\n');
                        }
                    }
                }
            }
            addText(zip, "mods.txt", mods.toString());
        }
        catch (Throwable e) {
            try {
                addText(zip, "game-logs-error.txt", e.toString());
            }
            catch (Throwable ignored) {
            }
        }
    }

    private static void addFileIfExists(ZipOutputStream zip, String entryName, File file, long maxBytes)
            throws IOException {
        if (file == null || !file.isFile()) return;
        zip.putNextEntry(new ZipEntry(entryName));
        long length = file.length();
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            if (length > maxBytes) {
                in.seek(length - maxBytes);
                byte[] marker = ("\n... 只保留最后 " + maxBytes + " 字节 ...\n")
                        .getBytes(StandardCharsets.UTF_8);
                zip.write(marker);
            }
            byte[] buffer = new byte[1 << 16];
            int n;
            while ((n = in.read(buffer)) > 0) zip.write(buffer, 0, n);
        }
        zip.closeEntry();
    }

    private static void addText(ZipOutputStream zip, String entryName, String text) throws IOException {
        zip.putNextEntry(new ZipEntry(entryName));
        zip.write((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static String headOfFile(File file, int maxBytes) {
        if (file == null || !file.isFile()) return "";
        byte[] buffer = new byte[maxBytes];
        int total = 0;
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            int n;
            while (total < buffer.length && (n = in.read(buffer, total, buffer.length - total)) > 0) {
                total += n;
            }
        }
        catch (Throwable e) {
            return "readError=" + e + "\n";
        }
        return new String(buffer, 0, total, StandardCharsets.UTF_8);
    }

    private static void pruneOldLogs(File dir) {
        try {
            File[] files = dir.listFiles((d, name) ->
                    name.startsWith("HOI4-Winlator-logs-") && name.endsWith(".zip"));
            if (files == null || files.length <= 5) return;
            Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (int i = 0; i < files.length - 5; i++) {
                //noinspection ResultOfMethodCallIgnored
                files[i].delete();
            }
        }
        catch (Throwable ignored) {
        }
    }

    private static void share(Activity activity, File zip) {
        if (zip == null || !zip.isFile()) {
            Toast.makeText(activity, "日志文件不存在", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(activity,
                    activity.getPackageName() + ".FileProvider", zip);
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("application/zip");
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.putExtra(Intent.EXTRA_SUBJECT, "HOI4 Winlator 日志");
            intent.putExtra(Intent.EXTRA_TEXT, "HOI4 Winlator 运行日志，请发给维护者。");
            intent.setClipData(ClipData.newUri(activity.getContentResolver(), "HOI4 logs", uri));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(Intent.createChooser(intent, "分享日志（QQ / 微信）"));
        }
        catch (Throwable e) {
            Log.e(TAG, "Unable to share logs", e);
            Toast.makeText(activity, "无法打开分享面板：" + e, Toast.LENGTH_LONG).show();
        }
    }
}
