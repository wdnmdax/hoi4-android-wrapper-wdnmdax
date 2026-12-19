package com.winlator;

import android.content.Context;
import android.util.Log;

import com.winlator.container.Container;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/** Keeps the Windows-side mod launcher in an already-installed container up to date. */
final class Hoi4LauncherUpdater {
    private static final String TAG = "Hoi4LauncherUpdater";
    private static final String ASSET = "hoi4/hoi4launcher.exe";

    private Hoi4LauncherUpdater() {
    }

    static boolean refresh(Context context, Container container) {
        if (context == null || container == null) return false;
        File launcherDir = new File(container.getRootDir(), ".wine/drive_c/HOI4Launcher");
        if (!launcherDir.isDirectory() && !launcherDir.mkdirs()) return false;

        File target = new File(launcherDir, Hoi4SetupActivity.LAUNCHER_EXE);
        File temp = new File(launcherDir, "hoi4launcher.new");
        try (InputStream in = context.getAssets().open(ASSET);
             FileOutputStream out = new FileOutputStream(temp)) {
            byte[] buffer = new byte[16 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
            out.getFD().sync();
        }
        catch (Exception e) {
            Log.w(TAG, "Unable to copy launcher asset", e);
            temp.delete();
            return false;
        }

        if (!temp.renameTo(target)) {
            if (target.delete() && temp.renameTo(target)) return true;
            temp.delete();
            return false;
        }
        return true;
    }
}
