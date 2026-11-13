package com.fongmi.android.tv;

import android.content.Context;

import com.fongmi.android.tv.utils.AppBackup;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

public final class BuiltinBackupTask implements Runnable {

    private static final String ASSET = "default_backup.zip";
    private static final String FLAG = ".builtin_backup_done";

    private final Context ctx;

    public BuiltinBackupTask(Context ctx) {
        this.ctx = ctx;
    }

    @Override
    public void run() {
        try {
            File flag = new File(ctx.getFilesDir(), FLAG);
            if (flag.exists()) return;
            File target = new File(ctx.getFilesDir(), ASSET);
            copy();
            if (!target.isFile() || target.length() <= 0) return;
            AppBackup.restore(target, null);
            new File(ctx.getFilesDir(), FLAG).createNewFile();
        } catch (Throwable ignored) {
        }
    }

    private void copy() throws Exception {
        try (InputStream in = ctx.getAssets().open(ASSET);
             OutputStream out = new FileOutputStream(new File(ctx.getFilesDir(), ASSET))) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        }
    }
}
