package com.winlator;

import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.PreferenceManager;

import com.winlator.box64.Box64Preset;
import com.winlator.container.Container;
import com.winlator.container.ContainerManager;
import com.winlator.container.DXWrappers;
import com.winlator.container.GraphicsDrivers;
import com.winlator.container.Shortcut;
import com.winlator.core.Callback;
import com.winlator.core.FileUtils;
import com.winlator.inputcontrols.ControlsProfile;
import com.winlator.inputcontrols.InputControlsManager;
import com.winlator.xenvironment.RootFS;

import org.json.JSONArray;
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
import java.io.SequenceInputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Vector;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * One-time setup screen for the HOI4 build.  The game itself is never bundled in the APK: the user
 * selects the ZIP they already own, and it is streamed directly into the container's C: drive.
 */
public class Hoi4SetupActivity extends AppCompatActivity {
    private static final String TAG = "Hoi4Setup";
    private static final String PREF_SETUP_DONE = "hoi4_setup_done";
    private static final String PREF_CONTAINER_ID = "hoi4_container_id";
    private static final String PREF_SHORTCUT_PATH = "hoi4_shortcut_path";
    private static final String PREF_LAUNCHER_PATH = "hoi4_launcher_path";
    private static final String PREF_CONTROLS_PROFILE = "hoi4_controls_profile";

    static final String GAME_SUBDIR = "Hearts of Iron IV";
    static final String GAME_EXE = "hoi4.exe";
    static final String LAUNCHER_EXE = "hoi4launcher.exe";
    static final String LAUNCHER_FONT = "wqy-microhei.ttc";
    static final String SHORTCUT_NAME = "钢铁雄心 IV.desktop";

    private SharedPreferences preferences;
    private ContainerManager containerManager;
    private Container container;
    private boolean rootfsValid;
    private boolean gameReady;
    private boolean busy;
    private volatile boolean cancelRequested;
    private int controlsProfileId;
    private boolean preparingContainer;
    private long prepareStartMs;

    private Uri gameZipUri;
    private File gameZipFile;
    private String gameZipName = "";

    private boolean embeddedBaseAvailable;
    private final ArrayList<String> embeddedBaseChunks = new ArrayList<>();
    private long embeddedBaseFiles;
    private long embeddedBaseBytes;
    private boolean dlcMetaAvailable;
    private long dlcExpectedFiles;
    private long dlcExpectedBytes;
    private boolean autoInstallPosted;

    private Button selectButton;
    private Button installButton;
    private Button modButton;
    private Button dlcButton;
    private Button launchButton;
    private Button directButton;
    private Button exportButton;
    private ProgressBar progressBar;
    private TextView progressText;
    private TextView selectedText;
    private TextView statusText;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Runnable prepareTicker = new Runnable() {
        @Override
        public void run() {
            if (!busy || !preparingContainer) return;
            long seconds = Math.max(0, (System.currentTimeMillis() - prepareStartMs) / 1000);
            String text = "正在准备 HOI4 容器… 已用时 " + seconds + " 秒";
            if (seconds >= 20) {
                text += "\n首次创建需要解压容器模板；如果超过 2 分钟没有变化，请按返回键退出并告诉我。";
            }
            statusText.setText(text);
            if (progressText != null) {
                progressText.setVisibility(View.VISIBLE);
                progressText.setText("准备中…");
            }
            uiHandler.postDelayed(this, 1000);
        }
    };

    private final ActivityResultLauncher<String[]> gamePicker = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null) onGameZipPicked(uri);
            });

    private final ActivityResultLauncher<String[]> modPicker = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null) startModImport(uri);
            });

    private final ActivityResultLauncher<String[]> dlcPicker = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null) startDlcImport(uri);
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (getSupportActionBar() != null) getSupportActionBar().hide();

        preferences = PreferenceManager.getDefaultSharedPreferences(this);
        loadEmbeddedBaseInfo();
        loadDlcMeta();
        containerManager = new ContainerManager(this);
        buildUi();
        refreshEnvironment();
        detectGameZip();
        updateUi();
        refreshStatusText();
        Hoi4LogExporter.event(this, "setup onCreate embedded=" + embeddedBaseAvailable
                + " rootfs=" + rootfsValid + " gameReady=" + gameReady);
        maybeAutoInstall();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!busy) {
            loadEmbeddedBaseInfo();
            loadDlcMeta();
            refreshEnvironment();
            detectGameZip();
            updateUi();
            refreshStatusText();
            maybeAutoInstall();
        }
    }

    private void loadEmbeddedBaseInfo() {
        embeddedBaseAvailable = false;
        embeddedBaseChunks.clear();
        embeddedBaseFiles = 0;
        embeddedBaseBytes = 0;
        try {
            JSONObject meta = new JSONObject(readAssetText("hoi4_base/meta.json"));
            JSONArray chunks = meta.getJSONArray("chunks");
            String[] present = getAssets().list("hoi4_base");
            for (int i = 0; i < chunks.length(); i++) {
                String chunk = chunks.getString(i);
                boolean found = false;
                if (present != null) {
                    for (String name : present) {
                        if (name.equals(chunk) && name.endsWith(".part")) {
                            found = true;
                            break;
                        }
                    }
                }
                if (!found) {
                    Log.w(TAG, "Missing embedded base chunk: " + chunk);
                    embeddedBaseChunks.clear();
                    return;
                }
                embeddedBaseChunks.add(chunk);
            }
            if (embeddedBaseChunks.isEmpty()) return;
            embeddedBaseFiles = meta.optLong("files", 0);
            embeddedBaseBytes = meta.optLong("uncompressed_bytes", 0);
            embeddedBaseAvailable = embeddedBaseBytes > 0;
        }
        catch (Throwable e) {
            Log.w(TAG, "No usable embedded game base", e);
        }
    }

    private void loadDlcMeta() {
        dlcMetaAvailable = false;
        dlcExpectedFiles = 0;
        dlcExpectedBytes = 0;
        try {
            JSONObject meta = new JSONObject(readAssetText("hoi4/dlc_meta.json"));
            dlcExpectedFiles = meta.optLong("files", 0);
            dlcExpectedBytes = meta.optLong("uncompressed_bytes", 0);
            dlcMetaAvailable = dlcExpectedBytes > 0;
        }
        catch (Throwable e) {
            Log.w(TAG, "No DLC metadata", e);
        }
    }

    private String readAssetText(String path) throws IOException {
        try (InputStream input = getAssets().open(path);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int length;
            while ((length = input.read(buffer)) > 0) output.write(buffer, 0, length);
            return output.toString("UTF-8");
        }
    }

    private void maybeAutoInstall() {
        if (!embeddedBaseAvailable || gameReady || busy || isFinishing() || isDestroyed()) return;
        if (!rootfsValid) return;
        if (autoInstallPosted) return;
        autoInstallPosted = true;
        uiHandler.postDelayed(() -> {
            autoInstallPosted = false;
            if (isFinishing() || isDestroyed() || busy || gameReady || !rootfsValid) return;
            Hoi4LogExporter.event(this, "autoInstall start");
            startInstall();
        }, 800);
    }

    private File gameRootDir(Container c) {
        if (c == null) return null;
        return new File(c.getRootDir(), ".wine/drive_c/HOI4/" + GAME_SUBDIR);
    }

    private boolean dlcPackPresent() {
        if (container == null) return false;
        File dlcDir = new File(gameRootDir(container), "dlc");
        File[] files = dlcDir.listFiles();
        if (files == null) return false;
        for (File file : files) {
            if (file.isDirectory()) return true;
            if (file.isFile() && file.getName().endsWith(".dlc")) return true;
        }
        return false;
    }

    @Override
    public void onBackPressed() {
        if (busy) {
            new AlertDialog.Builder(this)
                    .setTitle("正在安装")
                    .setMessage("当前操作仍在进行。退出会中止本次安装，已经解压的文件会保留。确定退出吗？")
                    .setPositiveButton("退出", (dialog, which) -> {
                        cancelRequested = true;
                        finish();
                    })
                    .setNegativeButton("继续等待", null)
                    .show();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        cancelRequested = true;
        preparingContainer = false;
        uiHandler.removeCallbacks(prepareTicker);
        executor.shutdownNow();
        super.onDestroy();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(0xFF0E1216);

        ScrollView scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        scrollView.setBackgroundColor(0xFF0E1216);
        scrollView.addView(root);
        setContentView(scrollView);

        TextView title = new TextView(this);
        title.setText("钢铁雄心 IV · Winlator 安装与维护");
        title.setTextColor(0xFFF1F5F9);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(0, dp(4), 0, dp(10));
        root.addView(title);

        TextView intro = new TextView(this);
        intro.setText("本安装包已内置《Hearts of Iron IV》1.20.2 本体和 integrated_dlc。首次打开会自动解压到 Winlator，并显示进度条。\n"
                + "请保持本页面在前台并连接电源，首次解压需要约 12 GB 可用空间。\n\n"
                + "游戏目录：C:\\HOI4\\Hearts of Iron IV，启动器：C:\\HOI4Launcher。\n"
                + "DLC 数据包可选，单独导入；MOD 仍可用下面的按钮导入。");
        intro.setTextColor(0xFFCBD5E1);
        intro.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        intro.setLineSpacing(dp(2), 1.08f);
        intro.setPadding(0, 0, 0, dp(8));
        root.addView(intro);

        TextView warning = new TextView(this);
        warning.setText("请使用你合法拥有的游戏文件；DLC 数据包和 MOD 由你自行导入。完成后在 Windows 启动器里启用/停用 MOD；游戏保持原版界面，触控按钮是可隐藏的悬浮层。遇到问题请点“导出日志并分享”。");
        warning.setTextColor(0xFFFBBF24);
        warning.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        warning.setLineSpacing(dp(2), 1.05f);
        warning.setPadding(0, 0, 0, dp(12));
        root.addView(warning);

        selectButton = makeButton("选择游戏压缩包 (ZIP)", 0xFF1F6FEB, v -> gamePicker.launch(new String[]{"*/*"}));
        root.addView(selectButton);

        selectedText = new TextView(this);
        selectedText.setText("尚未选择游戏包");
        selectedText.setTextColor(0xFF93C5FD);
        selectedText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        selectedText.setPadding(dp(2), dp(6), dp(2), dp(4));
        root.addView(selectedText);

        installButton = makeButton("安装到 Winlator", 0xFF2EA043, v -> startInstall());
        root.addView(installButton);

        modButton = makeButton("导入 MOD 压缩包", 0xFF8957E5, v -> modPicker.launch(new String[]{"*/*"}));
        root.addView(modButton);

        dlcButton = makeButton("导入 DLC 数据包（可选）", 0xFF1F6FEB, v -> dlcPicker.launch(new String[]{"*/*"}));
        root.addView(dlcButton);

        launchButton = makeButton("启动 MOD 管理器", 0xFFC2410C, v -> launchGame(true));
        root.addView(launchButton);

        directButton = makeButton("直接启动（备用，无触控配置）", 0xFF30363D, v -> launchGame(false));
        root.addView(directButton);

        exportButton = makeButton("导出日志并分享（QQ / 微信）", 0xFF475569,
                v -> Hoi4LogExporter.exportAndShare(this, container));
        root.addView(exportButton);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(true);
        progressBar.setMax(1000);
        progressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(8));
        progressParams.topMargin = dp(12);
        root.addView(progressBar, progressParams);

        progressText = new TextView(this);
        progressText.setText("");
        progressText.setTextColor(0xFF93C5FD);
        progressText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        progressText.setPadding(0, dp(6), 0, 0);
        progressText.setVisibility(View.GONE);
        root.addView(progressText);

        statusText = new TextView(this);
        statusText.setText("");
        statusText.setTextColor(0xFFE5E7EB);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusText.setLineSpacing(dp(2), 1.08f);
        statusText.setPadding(0, dp(8), 0, dp(8));
        statusText.setTextIsSelectable(true);
        root.addView(statusText);

        TextView footer = new TextView(this);
        footer.setText("遇到问题请点“导出日志并分享”，把 ZIP 发给维护者；日志含设备信息、游戏日志和 Winlator 日志。导入 MOD 时请选择包含“*.mod”和对应文件夹的 ZIP；MOD 启用/切换在 Windows 启动器中完成。");
        footer.setTextColor(0xFF8B949E);
        footer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        footer.setLineSpacing(dp(2), 1.05f);
        footer.setPadding(0, dp(8), 0, dp(18));
        root.addView(footer);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private Button makeButton(String text, int color, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextColor(Color.WHITE);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        button.setBackgroundTintList(ColorStateList.valueOf(color));
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(54));
        params.topMargin = dp(10);
        button.setLayoutParams(params);
        button.setOnClickListener(listener);
        return button;
    }

    private boolean hasGameSource() {
        return embeddedBaseAvailable || gameZipUri != null || gameZipFile != null;
    }

    private Container findManagedContainer() {
        if (containerManager == null) containerManager = new ContainerManager(this);
        for (Container c : containerManager.getContainers()) {
            if ("1".equals(c.getExtra("hoi4Managed"))) return c;
        }
        for (Container c : containerManager.getContainers()) {
            if ("HOI4".equals(c.getName())) return c;
        }
        return null;
    }

    private File gameExeFile(Container c) {
        if (c == null) return null;
        return new File(c.getRootDir(), ".wine/drive_c/HOI4/" + GAME_SUBDIR + "/" + GAME_EXE);
    }

    private void refreshEnvironment() {
        rootfsValid = RootFS.find(this).isValid();
        containerManager = new ContainerManager(this);
        container = findManagedContainer();
        if (container != null && !"1".equals(container.getExtra("hoi4Managed"))) {
            container.putExtra("hoi4Managed", "1");
            container.saveData();
        }

        File exe = gameExeFile(container);
        gameReady = exe != null && exe.isFile();

        if (gameReady) {
            preferences.edit().putBoolean(PREF_SETUP_DONE, true).apply();
            refreshLauncherAsset();
        } else if (preferences.getBoolean(PREF_SETUP_DONE, false)) {
            // The container/game may have been removed by the user. Let the next app start guide them again.
            preferences.edit().putBoolean(PREF_SETUP_DONE, false).apply();
        }

        if (container != null && gameReady) {
            controlsProfileId = preferences.getInt(PREF_CONTROLS_PROFILE, 0);
        }
    }

    private void refreshLauncherAsset() {
        if (container == null || !gameReady) return;
        if (Hoi4LauncherUpdater.refresh(this, container)) {
            Hoi4LogExporter.event(this, "launcher asset refreshed");
        }
    }

    private void refreshStatusText() {
        if (busy) return;
        if (!rootfsValid) {
            statusText.setText("Winlator 系统文件尚未安装完成。请返回主界面等待系统文件安装完成后再回来。");
        } else if (gameReady) {
            statusText.setText("游戏已安装。可以启动 MOD 管理器；DLC 数据包可选导入；MOD 在 Windows 启动器中启用/切换。");
        } else if (embeddedBaseAvailable) {
            statusText.setText("内置游戏本体已就绪，正在准备自动解压；首次安装需要约 12 GB 空间。");
        } else if (hasGameSource()) {
            statusText.setText("已选择游戏包，点击“安装到 Winlator”开始解压。");
        } else {
            statusText.setText("请选择《Hearts of Iron IV》的 ZIP 游戏包。");
        }
    }

    private void updateUi() {
        boolean canInstall = !busy && rootfsValid && hasGameSource();
        selectButton.setEnabled(!busy);
        installButton.setEnabled(canInstall);
        modButton.setEnabled(!busy && gameReady && container != null);
        dlcButton.setEnabled(!busy && gameReady && container != null);
        launchButton.setEnabled(!busy && gameReady);
        directButton.setEnabled(!busy && gameReady);
        exportButton.setEnabled(true);
        installButton.setText(gameReady ? "重新解压游戏" : "安装到 Winlator");

        // The bundled build has no external game ZIP to choose.  Keep the old controls for
        // compatibility with an external-archive build, but hide them for the normal flow.
        selectButton.setVisibility(embeddedBaseAvailable ? View.GONE : View.VISIBLE);
        directButton.setVisibility(embeddedBaseAvailable ? View.GONE : View.VISIBLE);
        installButton.setVisibility(gameReady ? View.GONE : View.VISIBLE);

        selectButton.setAlpha(selectButton.isEnabled() ? 1f : 0.45f);
        installButton.setAlpha(installButton.isEnabled() ? 1f : 0.45f);
        modButton.setAlpha(modButton.isEnabled() ? 1f : 0.45f);
        dlcButton.setAlpha(dlcButton.isEnabled() ? 1f : 0.45f);
        launchButton.setAlpha(launchButton.isEnabled() ? 1f : 0.45f);
        directButton.setAlpha(directButton.isEnabled() ? 1f : 0.45f);
        exportButton.setAlpha(1f);

        boolean dlcPresent = dlcPackPresent();
        dlcButton.setText(dlcPresent ? "重新导入 DLC 数据包（可选）" : "导入 DLC 数据包（可选）");

        if (gameReady) {
            selectedText.setText("游戏已安装：C:\\HOI4\\" + GAME_SUBDIR
                    + (dlcPresent ? "（DLC 数据包已安装）" : "（DLC 数据包未导入，可选）"));
        } else if (embeddedBaseAvailable) {
            selectedText.setText("游戏本体：已内置（约 6.96 GB，首次安装自动解压）");
        } else if (gameZipUri != null || gameZipFile != null) {
            selectedText.setText("游戏包：" + gameZipName);
        } else {
            selectedText.setText("尚未选择游戏包");
        }
    }

    private void setBusy(boolean value) {
        busy = value;
        if (value) cancelRequested = false;
        progressBar.setVisibility(value ? View.VISIBLE : View.GONE);
        progressBar.setIndeterminate(true);
        progressBar.setProgress(0);
        if (progressText != null) {
            progressText.setVisibility(value ? View.VISIBLE : View.GONE);
            progressText.setText(value ? "准备中…" : "");
        }
        updateUi();
    }

    private void onGameZipPicked(Uri uri) {
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        catch (Exception ignored) {
        }
        gameZipUri = uri;
        gameZipFile = null;
        gameZipName = displayName(uri);
        selectedText.setText("游戏包：" + gameZipName);
        refreshStatusText();
        updateUi();
    }

    private String displayName(Uri uri) {
        String name = null;
        try (Cursor cursor = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) name = cursor.getString(index);
            }
        }
        catch (Exception ignored) {
        }
        if (name == null) name = uri.getLastPathSegment();
        if (name == null) name = uri.toString();
        return name;
    }

    private void detectGameZip() {
        if (gameReady || embeddedBaseAvailable || hasGameSource()) return;
        try {
            File external = Environment.getExternalStorageDirectory();
            String[] relativePaths = {
                    "Download/www/Hearts of Iron IV(1.20.2).zip",
                    "Download/Hearts of Iron IV(1.20.2).zip",
                    "Download/www/Hearts of Iron IV.zip",
                    "Download/Hearts of Iron IV.zip",
                    "Download/www/HOI4.zip",
                    "Download/HOI4.zip",
            };
            for (String relative : relativePaths) {
                File candidate = new File(external, relative);
                if (candidate.isFile() && candidate.canRead()) {
                    gameZipFile = candidate;
                    gameZipUri = null;
                    gameZipName = candidate.getName();
                    return;
                }
            }

            File www = new File(external, "Download/www");
            File[] files = www.listFiles();
            if (files != null) {
                for (File candidate : files) {
                    String lower = candidate.getName().toLowerCase(Locale.ENGLISH);
                    if (candidate.isFile() && candidate.canRead() && lower.endsWith(".zip")
                            && (lower.contains("hearts of iron") || lower.contains("hoi4"))) {
                        gameZipFile = candidate;
                        gameZipUri = null;
                        gameZipName = candidate.getName();
                        return;
                    }
                }
            }
        }
        catch (Exception e) {
            Log.w(TAG, "Unable to auto-detect game zip", e);
        }
    }

    private void startInstall() {
        if (busy) return;
        if (!hasGameSource()) {
            Toast.makeText(this, "请先选择游戏 ZIP 压缩包", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!RootFS.find(this).isValid()) {
            rootfsValid = false;
            refreshStatusText();
            updateUi();
            Toast.makeText(this, "Winlator 系统文件尚未安装完成", Toast.LENGTH_SHORT).show();
            return;
        }

        rootfsValid = true;
        Hoi4LogExporter.event(this, "startInstall embedded=" + embeddedBaseAvailable
                + " external=" + (gameZipUri != null || gameZipFile != null));
        setBusy(true);
        statusText.setText("正在准备 HOI4 容器…");
        preparingContainer = true;
        prepareStartMs = System.currentTimeMillis();
        uiHandler.removeCallbacks(prepareTicker);
        uiHandler.post(prepareTicker);
        controlsProfileId = ensureTouchProfile();

        ensureContainer(new Callback<Container>() {
            @Override
            public void call(Container created) {
                if (created == null) {
                    setBusy(false);
                    statusText.setText("创建 HOI4 容器失败，请返回重试。");
                    Toast.makeText(Hoi4SetupActivity.this, "创建容器失败", Toast.LENGTH_LONG).show();
                    updateUi();
                    return;
                }
                container = created;
                startGameExtraction(created);
            }
        });
    }

    private void ensureContainer(Callback<Container> callback) {
        if (container != null && container.getRootDir() != null && container.getRootDir().isDirectory()) {
            callback.call(container);
            return;
        }
        containerManager = new ContainerManager(this);
        Container existing = findManagedContainer();
        if (existing != null) {
            if (!"1".equals(existing.getExtra("hoi4Managed"))) {
                existing.putExtra("hoi4Managed", "1");
                existing.saveData();
            }
            container = existing;
            callback.call(existing);
            return;
        }

        JSONObject data = new JSONObject();
        try {
            data.put("name", "HOI4");
            data.put("screenSize", Container.DEFAULT_SCREEN_SIZE);
            data.put("graphicsDriver", GraphicsDrivers.getDefaultDriver(this));
            data.put("dxwrapper", DXWrappers.DXVK);
            data.put("wincomponents", Container.DEFAULT_WINCOMPONENTS);
            data.put("drives", Container.DEFAULT_DRIVES);
            data.put("box64Preset", Box64Preset.PERFORMANCE);
            data.put("hudMode", 0);
        }
        catch (Exception e) {
            callback.call(null);
            return;
        }

        containerManager.createContainerAsync(data, created -> {
            if (isFinishing() || isDestroyed()) return;
            if (created == null) {
                callback.call(null);
                return;
            }
            created.putExtra("hoi4Managed", "1");
            created.saveData();
            container = created;
            callback.call(created);
        });
    }

    private int ensureTouchProfile() {
        try {
            InputControlsManager manager = new InputControlsManager(this);
            ArrayList<ControlsProfile> profiles = manager.getProfiles(true);
            for (ControlsProfile profile : profiles) {
                if ("HOI4".equals(profile.getName())) {
                    preferences.edit().putInt(PREF_CONTROLS_PROFILE, profile.id).apply();
                    return profile.id;
                }
            }

            String json = FileUtils.readString(this, "hoi4/controls_profile.json");
            ControlsProfile imported = manager.importProfile(new JSONObject(json));
            if (imported != null) {
                preferences.edit().putInt(PREF_CONTROLS_PROFILE, imported.id).apply();
                return imported.id;
            }

            for (ControlsProfile profile : manager.getProfiles(true)) {
                if ("RTS".equals(profile.getName())) {
                    preferences.edit().putInt(PREF_CONTROLS_PROFILE, profile.id).apply();
                    return profile.id;
                }
            }
        }
        catch (Exception e) {
            Log.e(TAG, "Unable to import HOI4 touch profile", e);
        }
        return 0;
    }

    private void startGameExtraction(final Container targetContainer) {
        preparingContainer = false;
        uiHandler.removeCallbacks(prepareTicker);
        if (isFinishing() || isDestroyed() || cancelRequested) {
            setBusy(false);
            return;
        }
        if (!hasGameSource()) {
            setBusy(false);
            statusText.setText("没有选择游戏包，请返回后重新选择。");
            return;
        }

        statusText.setText(embeddedBaseAvailable && gameZipUri == null && gameZipFile == null
                ? "正在解压内置游戏本体…" : "正在安装启动器并读取游戏包…");
        Hoi4LogExporter.event(this, "startGameExtraction");
        executor.execute(() -> {
            try {
                InstallResult result = installGameFiles(targetContainer);
                uiHandler.post(() -> onGameInstalled(result));
            }
            catch (Throwable e) {
                Log.e(TAG, "Game installation failed", e);
                uiHandler.post(() -> onGameInstallFailed(e));
            }
        });
    }

    private void onGameInstalled(InstallResult result) {
        preparingContainer = false;
        uiHandler.removeCallbacks(prepareTicker);
        if (isFinishing() || isDestroyed()) return;
        preferences.edit()
                .putBoolean(PREF_SETUP_DONE, true)
                .putBoolean("show_shortcuts_first", true)
                .putInt(PREF_CONTAINER_ID, container.id)
                .putInt(PREF_CONTROLS_PROFILE, controlsProfileId)
                .putString(PREF_SHORTCUT_PATH, result.shortcutPath)
                .putString(PREF_LAUNCHER_PATH, result.launcherPath)
                .apply();
        gameReady = true;
        gameZipUri = null;
        gameZipFile = null;
        gameZipName = "";
        container = result.container;
        setBusy(false);
        updateUi();
        statusText.setText("安装完成。共解压 " + result.files + " 个文件，"
                + formatBytes(result.bytes) + "。\n可以启动 MOD 管理器；DLC 数据包可选导入，MOD 可在启动器中启用/切换。");
        Toast.makeText(this, "HOI4 安装完成", Toast.LENGTH_LONG).show();
        Hoi4LogExporter.event(this, "install done files=" + result.files + " bytes=" + result.bytes);
    }

    private void onGameInstallFailed(Throwable error) {
        preparingContainer = false;
        uiHandler.removeCallbacks(prepareTicker);
        if (isFinishing() || isDestroyed()) return;
        setBusy(false);
        updateUi();
        String message = error.getMessage();
        if (message == null || message.isEmpty()) message = error.toString();
        statusText.setText("安装失败：" + message
                + "\n\n如果反复失败，请点“导出日志并分享”，把 ZIP 发给维护者。");
        Toast.makeText(this, "安装失败", Toast.LENGTH_LONG).show();
        Hoi4LogExporter.event(this, "install failed: " + message);
    }

    private void startModImport(final Uri uri) {
        if (busy) return;
        if (container == null) {
            Toast.makeText(this, "请先安装游戏（创建容器）再导入 MOD", Toast.LENGTH_LONG).show();
            return;
        }

        final String name = displayName(uri);
        Hoi4LogExporter.event(this, "MOD import start: " + name);
        setBusy(true);
        statusText.setText("正在导入 MOD：" + name + " …");
        executor.execute(() -> {
            try {
                int count = importModZip(uri, container);
                uiHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setBusy(false);
                    updateUi();
                    statusText.setText("MOD 已导入：" + name + "\n在 mod 目录发现 " + count
                            + " 个 .mod 文件。请启动 MOD 管理器，在列表中勾选启用。");
                    Toast.makeText(Hoi4SetupActivity.this, "MOD 导入完成", Toast.LENGTH_SHORT).show();
                    Hoi4LogExporter.event(Hoi4SetupActivity.this, "MOD import done count=" + count);
                });
            }
            catch (Throwable e) {
                Log.e(TAG, "Mod import failed", e);
                uiHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setBusy(false);
                    updateUi();
                    statusText.setText("MOD 导入失败：" + (e.getMessage() != null ? e.getMessage() : e.toString()));
                    Toast.makeText(Hoi4SetupActivity.this, "MOD 导入失败", Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void startDlcImport(final Uri uri) {
        if (busy) return;
        if (container == null || !gameReady) {
            Toast.makeText(this, "请先安装游戏本体，再导入 DLC 数据包", Toast.LENGTH_LONG).show();
            return;
        }

        final String name = displayName(uri);
        preparingContainer = false;
        uiHandler.removeCallbacks(prepareTicker);
        setBusy(true);
        statusText.setText("正在导入 DLC 数据包：" + name + " …");
        Hoi4LogExporter.event(this, "DLC import start: " + name);
        executor.execute(() -> {
            try {
                DlcImportResult result = importDlcPack(uri, container);
                uiHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setBusy(false);
                    updateUi();
                    statusText.setText("DLC 导入完成：共 " + result.files + " 个文件，"
                            + formatBytes(result.bytes) + "。\n现在可以启动游戏，DLC 内容会随游戏加载。");
                    Toast.makeText(Hoi4SetupActivity.this, "DLC 数据包导入完成", Toast.LENGTH_SHORT).show();
                    Hoi4LogExporter.event(Hoi4SetupActivity.this,
                            "DLC import done files=" + result.files + " bytes=" + result.bytes);
                });
            }
            catch (Throwable e) {
                Log.e(TAG, "DLC import failed", e);
                uiHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setBusy(false);
                    updateUi();
                    statusText.setText("DLC 导入失败：" + (e.getMessage() != null ? e.getMessage() : e.toString())
                            + "\n\n请确认选择的是 HOI4_DLC_Pack.zip，并可在失败后点“导出日志并分享”。");
                    Toast.makeText(Hoi4SetupActivity.this, "DLC 数据包导入失败", Toast.LENGTH_LONG).show();
                    Hoi4LogExporter.event(Hoi4SetupActivity.this, "DLC import failed: " + e);
                });
            }
        });
    }

    private static class DlcImportResult {
        int files;
        long bytes;
    }

    private DlcImportResult importDlcPack(Uri uri, Container targetContainer) throws IOException {
        File gameRoot = gameRootDir(targetContainer);
        if (gameRoot == null) throw new IOException("找不到游戏目录");
        File dlcDir = new File(gameRoot, "dlc");
        if (!dlcDir.isDirectory() && !dlcDir.mkdirs()) throw new IOException("无法创建 DLC 目录");

        long totalFiles = dlcMetaAvailable ? dlcExpectedFiles : -1;
        long totalBytes = dlcMetaAvailable ? dlcExpectedBytes : -1;
        postProgress("正在导入 DLC：0" + (totalFiles > 0 ? " / " + totalFiles : "") + " 个文件，0 B"
                + (totalBytes > 0 ? " / " + formatBytes(totalBytes) : ""), 0, totalBytes);

        long files = 0;
        long bytes = 0;
        byte[] buffer = new byte[1 << 20];
        long lastUpdate = 0;
        try (InputStream raw = getContentResolver().openInputStream(uri)) {
            if (raw == null) throw new IOException("无法打开 DLC 数据包");
            try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(raw, 1 << 20))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (cancelRequested) throw new IOException("导入已取消");
                    String name = entry.getName();
                    if (name != null) name = name.replace('\\', '/');
                    while (name != null && name.startsWith("/")) name = name.substring(1);
                    if (name == null || name.isEmpty()) {
                        zis.closeEntry();
                        continue;
                    }
                    if (name.startsWith("Hearts of Iron IV/")) {
                        name = name.substring("Hearts of Iron IV/".length());
                    }
                    if (!name.equals("dlc") && !name.startsWith("dlc/")) {
                        zis.closeEntry();
                        continue;
                    }
                    if (name.startsWith("__MACOSX/")) {
                        zis.closeEntry();
                        continue;
                    }

                    File outFile = new File(gameRoot, name);
                    String canonicalRoot = gameRoot.getCanonicalPath();
                    String canonicalOut = outFile.getCanonicalPath();
                    if (!canonicalOut.equals(canonicalRoot)
                            && !canonicalOut.startsWith(canonicalRoot + File.separator)) {
                        throw new IOException("DLC 数据包包含非法路径：" + name);
                    }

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
                        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(outFile), 1 << 20)) {
                            int length;
                            while ((length = zis.read(buffer)) > 0) {
                                out.write(buffer, 0, length);
                                bytes += length;
                                if (cancelRequested) throw new IOException("导入已取消");
                            }
                        }
                        files++;
                    }
                    zis.closeEntry();

                    long now = System.currentTimeMillis();
                    if (now - lastUpdate > 350) {
                        lastUpdate = now;
                        postProgress("正在导入 DLC：" + files + (totalFiles > 0 ? " / " + totalFiles : "")
                                + " 个文件，" + formatBytes(bytes)
                                + (totalBytes > 0 ? " / " + formatBytes(totalBytes) : ""),
                                bytes, totalBytes);
                    }
                }
            }
        }

        if (files == 0) throw new IOException("DLC 数据包为空或格式不正确");
        if (!dlcPackPresent()) throw new IOException("导入后没有找到 DLC 文件");

        DlcImportResult result = new DlcImportResult();
        result.files = (int) files;
        result.bytes = bytes;
        return result;
    }

    private void launchGame(boolean useShortcut) {
        if (busy) return;
        if (!gameReady) {
            Toast.makeText(this, "游戏还没有安装", Toast.LENGTH_SHORT).show();
            return;
        }
        refreshEnvironment();
        if (container == null) {
            Toast.makeText(this, "找不到 HOI4 容器", Toast.LENGTH_LONG).show();
            return;
        }
        if (!RootFS.find(this).isValid()) {
            Toast.makeText(this, "Winlator 系统文件尚未安装完成", Toast.LENGTH_LONG).show();
            return;
        }

        Intent intent = new Intent(this, XServerDisplayActivity.class);
        intent.putExtra("container_id", container.id);

        if (useShortcut) {
            String path = preferences.getString(PREF_SHORTCUT_PATH, "");
            File shortcutFile = path.isEmpty() ? null : new File(path);
            if (shortcutFile == null || !shortcutFile.isFile()) {
                shortcutFile = new File(new File(container.getUserDir(), "Desktop"), SHORTCUT_NAME);
            }
            if (shortcutFile.isFile()) {
                intent.putExtra("shortcut_path", shortcutFile.getAbsolutePath());
                startActivity(intent);
                return;
            }
        }

        File launcher = new File(container.getRootDir(), ".wine/drive_c/HOI4Launcher/" + LAUNCHER_EXE);
        if (!launcher.isFile()) {
            Toast.makeText(this, "找不到 MOD 管理器", Toast.LENGTH_LONG).show();
            return;
        }
        intent.putExtra("exec_path", launcher.getAbsolutePath());
        startActivity(intent);
    }

    private static class InstallResult {
        Container container;
        int files;
        long bytes;
        String shortcutPath;
        String launcherPath;
    }

    private static class ZipTotals {
        long files;
        long bytes;
    }

    private InstallResult installGameFiles(Container targetContainer) throws Exception {
        File launcherDir = new File(targetContainer.getRootDir(), ".wine/drive_c/HOI4Launcher");
        if (!launcherDir.isDirectory() && !launcherDir.mkdirs()) {
            throw new IOException("无法创建 HOI4Launcher 目录");
        }

        copyAsset("hoi4/" + LAUNCHER_EXE, new File(launcherDir, LAUNCHER_EXE));
        copyAsset("hoi4/" + LAUNCHER_FONT, new File(launcherDir, LAUNCHER_FONT));

        File userDir = targetContainer.getUserDir();
        File hoi4UserDir = new File(userDir, "Documents/Paradox Interactive/Hearts of Iron IV");
        File modDir = new File(hoi4UserDir, "mod");
        if (!modDir.isDirectory() && !modDir.mkdirs()) {
            throw new IOException("无法创建 MOD 目录");
        }

        postProgress("正在准备触控配置与快捷方式…");
        File shortcutFile = createShortcut(targetContainer);
        String shortcutPath = shortcutFile.getAbsolutePath();
        String launcherPath = new File(launcherDir, LAUNCHER_EXE).getAbsolutePath();

        Shortcut parsed = new Shortcut(targetContainer, shortcutFile);
        if (parsed.path == null || !parsed.path.endsWith(LAUNCHER_EXE)) {
            throw new IOException("快捷方式路径校验失败：" + parsed.path);
        }

        File gameRoot = new File(targetContainer.getRootDir(), ".wine/drive_c/HOI4");
        if (!gameRoot.isDirectory() && !gameRoot.mkdirs()) {
            throw new IOException("无法创建 HOI4 目录");
        }
        postProgress("正在读取游戏包目录…");
        ZipTotals zipTotals = readZipTotals();
        final long totalFiles = zipTotals != null ? zipTotals.files : -1;
        final long totalBytes = zipTotals != null ? zipTotals.bytes : -1;
        postProgress("正在解压游戏：0" + (totalFiles > 0 ? " / " + totalFiles : "") + " 个文件，0 B"
                + (totalBytes > 0 ? " / " + formatBytes(totalBytes) : ""), 0, totalBytes);

        long files = 0;
        long bytes = 0;
        byte[] buffer = new byte[1 << 20];
        long lastUpdate = 0;
        try (InputStream raw = openGameInput();
             ZipInputStream zis = new ZipInputStream(new BufferedInputStream(raw, 1 << 20))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (cancelRequested) throw new IOException("安装已取消");
                String name = entry.getName();
                if (name != null) name = name.replace('\\', '/');
                while (name != null && name.startsWith("/")) name = name.substring(1);
                if (name == null || name.isEmpty()) {
                    zis.closeEntry();
                    continue;
                }
                if (name.startsWith("__MACOSX/")) {
                    zis.closeEntry();
                    continue;
                }

                File outFile = new File(gameRoot, name);
                String canonicalRoot = gameRoot.getCanonicalPath();
                String canonicalOut = outFile.getCanonicalPath();
                if (!canonicalOut.equals(canonicalRoot)
                        && !canonicalOut.startsWith(canonicalRoot + File.separator)) {
                    throw new IOException("压缩包包含非法路径：" + name);
                }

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
                    try (OutputStream out = new BufferedOutputStream(new FileOutputStream(outFile), 1 << 20)) {
                        int length;
                        while ((length = zis.read(buffer)) > 0) {
                            out.write(buffer, 0, length);
                            bytes += length;
                            if (cancelRequested) throw new IOException("安装已取消");
                        }
                    }
                    files++;
                }
                zis.closeEntry();

                long now = System.currentTimeMillis();
                if (now - lastUpdate > 350) {
                    lastUpdate = now;
                    postProgress("正在解压游戏：" + files + (totalFiles > 0 ? " / " + totalFiles : "") + " 个文件，"
                            + formatBytes(bytes) + (totalBytes > 0 ? " / " + formatBytes(totalBytes) : ""),
                            bytes, totalBytes);
                }
            }
        }

        if (files == 0) throw new IOException("压缩包为空或不是有效的 ZIP 文件");
        ensureGameLayout(gameRoot);

        InstallResult result = new InstallResult();
        result.container = targetContainer;
        result.files = (int) files;
        result.bytes = bytes;
        result.shortcutPath = shortcutPath;
        result.launcherPath = launcherPath;
        return result;
    }

    private InputStream openGameInput() throws IOException {
        if (gameZipUri != null) {
            InputStream input = getContentResolver().openInputStream(gameZipUri);
            if (input == null) throw new IOException("无法打开游戏压缩包");
            return input;
        }
        if (gameZipFile != null) return new FileInputStream(gameZipFile);
        if (embeddedBaseAvailable) return openEmbeddedBaseInput();
        throw new IOException("没有选择游戏压缩包");
    }

    private InputStream openEmbeddedBaseInput() throws IOException {
        if (embeddedBaseChunks.isEmpty()) throw new IOException("内置游戏资源不完整");
        Vector<InputStream> streams = new Vector<>();
        try {
            for (String chunk : embeddedBaseChunks) {
                streams.add(getAssets().open("hoi4_base/" + chunk));
            }
            return new SequenceInputStream(streams.elements());
        }
        catch (IOException e) {
            for (InputStream stream : streams) {
                try {
                    stream.close();
                }
                catch (IOException ignored) {
                }
            }
            throw new IOException("无法读取内置游戏资源（APK 可能不完整）", e);
        }
    }

    private ZipTotals readZipTotals() {
        if (embeddedBaseAvailable && gameZipFile == null && gameZipUri == null) {
            ZipTotals totals = new ZipTotals();
            totals.files = embeddedBaseFiles;
            totals.bytes = embeddedBaseBytes;
            return totals;
        }
        ParcelFileDescriptor pfd = null;
        try {
            File file = gameZipFile;
            if (file == null && gameZipUri != null) {
                pfd = getContentResolver().openFileDescriptor(gameZipUri, "r");
                if (pfd == null) return null;
                file = new File("/proc/self/fd/" + pfd.getFd());
            }
            if (file == null) return null;

            ZipTotals totals = new ZipTotals();
            try (ZipFile zip = new ZipFile(file)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (entry.isDirectory() || name == null || name.startsWith("__MACOSX/")) continue;
                    totals.files++;
                    if (entry.getSize() > 0) totals.bytes += entry.getSize();
                }
            }
            return totals.files > 0 ? totals : null;
        }
        catch (Throwable e) {
            Log.w(TAG, "Unable to read zip totals", e);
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

    private void ensureGameLayout(File gameRoot) throws IOException {
        File expected = new File(gameRoot, GAME_SUBDIR + "/" + GAME_EXE);
        if (expected.isFile()) return;

        File found = findFile(gameRoot, GAME_EXE, 0);
        if (found != null) {
            File parent = found.getParentFile();
            File wanted = new File(gameRoot, GAME_SUBDIR);
            if (parent != null && parent.equals(gameRoot)) {
                if (!wanted.exists() && !wanted.mkdirs()) throw new IOException("无法创建游戏目录");
                File[] children = gameRoot.listFiles();
                if (children != null) {
                    for (File child : children) {
                        if (child.equals(wanted)) continue;
                        File destination = new File(wanted, child.getName());
                        if (destination.exists()) {
                            FileUtils.delete(destination);
                        }
                        if (!child.renameTo(destination)) {
                            throw new IOException("无法整理游戏目录：" + child.getName());
                        }
                    }
                }
            }
            else if (parent != null && parent.getParentFile() != null
                    && parent.getParentFile().equals(gameRoot) && !parent.equals(wanted)) {
                if (wanted.exists()) FileUtils.delete(wanted);
                if (!parent.renameTo(wanted)) throw new IOException("无法整理游戏目录");
            }
        }

        if (!expected.isFile()) {
            throw new IOException("解压后没有找到 hoi4.exe。请确认选择的是《Hearts of Iron IV》游戏包。");
        }
    }

    private static File findFile(File dir, String fileName, int depth) {
        if (depth > 4 || dir == null || !dir.isDirectory()) return null;
        File[] files = dir.listFiles();
        if (files == null) return null;
        for (File file : files) {
            if (file.isDirectory()) {
                if (file.getName().equals("__MACOSX")) continue;
                File found = findFile(file, fileName, depth + 1);
                if (found != null) return found;
            }
            else if (file.getName().equalsIgnoreCase(fileName)) {
                return file;
            }
        }
        return null;
    }

    private File createShortcut(Container targetContainer) throws IOException {
        String[] iconSizes = {"64", "256"};
        for (String size : iconSizes) {
            File iconDir = targetContainer.getIconsDir(Integer.parseInt(size));
            if (!iconDir.isDirectory() && !iconDir.mkdirs()) {
                throw new IOException("无法创建图标目录");
            }
            copyAsset("hoi4/game-icon.png", new File(iconDir, "hoi4.png"));
        }

        File desktopDir = new File(targetContainer.getUserDir(), "Desktop");
        if (!desktopDir.isDirectory() && !desktopDir.mkdirs()) {
            throw new IOException("无法创建桌面快捷方式目录");
        }
        File shortcutFile = new File(desktopDir, SHORTCUT_NAME);
        StringBuilder content = new StringBuilder();
        content.append("[Desktop Entry]\n");
        content.append("Type=Application\n");
        content.append("Name=钢铁雄心 IV\n");
        content.append("Exec=wine C:/HOI4Launcher/").append(LAUNCHER_EXE).append("\n");
        content.append("Icon=hoi4\n");
        content.append("Terminal=false\n");
        if (controlsProfileId > 0) {
            content.append("\n[Extra Data]\n");
            content.append("controlsProfile=").append(controlsProfileId).append("\n");
        }
        FileUtils.writeString(shortcutFile, content.toString());
        return shortcutFile;
    }

    private void copyAsset(String assetPath, File destination) throws IOException {
        File parent = destination.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("无法创建目录：" + parent.getAbsolutePath());
        }
        try (InputStream input = getAssets().open(assetPath);
             OutputStream output = new BufferedOutputStream(new FileOutputStream(destination), 1 << 16)) {
            byte[] buffer = new byte[1 << 16];
            int length;
            while ((length = input.read(buffer)) > 0) output.write(buffer, 0, length);
        }
    }

    private void postProgress(String message) {
        uiHandler.post(() -> {
            if (isFinishing() || isDestroyed() || !busy) return;
            statusText.setText(message);
        });
    }

    private void postProgress(String message, long done, long total) {
        uiHandler.post(() -> {
            if (isFinishing() || isDestroyed() || !busy) return;
            statusText.setText(message);
            if (progressText == null) return;
            progressText.setVisibility(View.VISIBLE);
            if (total > 0) {
                progressBar.setIndeterminate(false);
                progressBar.setProgress((int)Math.min(1000L, Math.max(0L, done * 1000L / total)));
                progressText.setText(String.format(Locale.US, "%.1f%%  ·  %s / %s",
                        done * 100.0 / total, formatBytes(done), formatBytes(total)));
            }
            else {
                progressText.setText("准备中…");
            }
        });
    }

    private int importModZip(Uri uri, Container targetContainer) throws IOException {
        File userDir = targetContainer.getUserDir();
        File modDir = new File(userDir, "Documents/Paradox Interactive/Hearts of Iron IV/mod");
        if (!modDir.isDirectory() && !modDir.mkdirs()) throw new IOException("无法创建 MOD 目录");

        ContentResolver resolver = getContentResolver();
        byte[] buffer = new byte[1 << 20];
        int files = 0;
        try (InputStream raw = resolver.openInputStream(uri)) {
            if (raw == null) throw new IOException("无法打开 MOD 压缩包");
            try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(raw, 1 << 20))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (cancelRequested) throw new IOException("导入已取消");
                    String name = entry.getName();
                    if (name != null) name = name.replace('\\', '/');
                    while (name != null && name.startsWith("/")) name = name.substring(1);
                    if (name == null || name.isEmpty()) {
                        zis.closeEntry();
                        continue;
                    }
                    if (name.startsWith("__MACOSX/")) {
                        zis.closeEntry();
                        continue;
                    }

                    File outFile = new File(modDir, name);
                    String canonicalRoot = modDir.getCanonicalPath();
                    String canonicalOut = outFile.getCanonicalPath();
                    if (!canonicalOut.equals(canonicalRoot)
                            && !canonicalOut.startsWith(canonicalRoot + File.separator)) {
                        throw new IOException("MOD 压缩包包含非法路径：" + name);
                    }

                    if (entry.isDirectory() || name.endsWith("/")) {
                        if (!outFile.isDirectory() && !outFile.mkdirs()) throw new IOException("无法创建目录：" + name);
                    }
                    else {
                        File parent = outFile.getParentFile();
                        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                            throw new IOException("无法创建目录：" + parent.getAbsolutePath());
                        }
                        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(outFile), 1 << 20)) {
                            int length;
                            while ((length = zis.read(buffer)) > 0) {
                                out.write(buffer, 0, length);
                                if (cancelRequested) throw new IOException("导入已取消");
                            }
                        }
                        files++;
                    }
                    zis.closeEntry();
                }
            }
        }
        if (files == 0) throw new IOException("MOD 压缩包为空或格式不正确");

        flattenSingleModFolder(modDir);
        int count = 0;
        File[] modFiles = modDir.listFiles();
        if (modFiles != null) {
            for (File file : modFiles) {
                if (file.isFile() && file.getName().endsWith(".mod")) count++;
            }
        }
        if (count == 0) throw new IOException("没有在 MOD 压缩包中找到 .mod 文件");
        return count;
    }

    private void flattenSingleModFolder(File modDir) {
        File[] rootMods = modDir.listFiles((dir, name) -> name.endsWith(".mod"));
        if (rootMods != null && rootMods.length > 0) return;

        File[] entries = modDir.listFiles();
        if (entries == null) return;
        File candidate = null;
        int candidates = 0;
        for (File entry : entries) {
            if (!entry.isDirectory()) continue;
            File[] nested = entry.listFiles((dir, name) -> name.endsWith(".mod"));
            if (nested != null && nested.length > 0) {
                candidate = entry;
                candidates++;
            }
        }
        if (candidates != 1 || candidate == null) return;

        File[] children = candidate.listFiles();
        if (children == null) return;
        try {
            for (File child : children) {
                File destination = new File(modDir, child.getName());
                if (destination.exists()) FileUtils.delete(destination);
                if (!child.renameTo(destination)) throw new IOException("无法整理 MOD 目录");
            }
            candidate.delete();
        }
        catch (IOException e) {
            Log.w(TAG, "Unable to flatten mod folder", e);
        }
    }

    private static String formatBytes(long bytes) {
        if (bytes >= (1L << 30)) {
            return String.format(Locale.US, "%.2f GB", bytes / (double)(1L << 30));
        }
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
