package com.horizon.home;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.app.PendingIntent;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

final class IconPackInstaller {
    private static final long MAX_APK_BYTES = 100L * 1024L * 1024L;
    private static final int BUFFER_SIZE = 16 * 1024;
    private static final int STATUS_REQUEST = 8311;
    // The compile SDK is API 30; PackageInstaller needs a mutable status intent on newer Android.
    private static final int FLAG_MUTABLE = 0x02000000;

    private IconPackInstaller() {}

    static File stage(Context context, InputStream source) throws IOException {
        File apk = File.createTempFile("horizon-icon-pack-", ".apk", context.getCacheDir());
        boolean valid = false;
        try (InputStream in = source; FileOutputStream out = new FileOutputStream(apk)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            long total = 0;
            int count;
            while ((count = in.read(buffer)) != -1) {
                total += count;
                if (total > MAX_APK_BYTES) throw new IOException("APK is larger than 100 MB");
                out.write(buffer, 0, count);
            }
            out.flush();
            if (total < 4) throw new IOException("The selected file is empty or not an APK");
            boolean hasZipSignature;
            try (FileInputStream check = new FileInputStream(apk)) {
                hasZipSignature = check.read() == 'P' && check.read() == 'K';
            }
            if (!hasZipSignature) throw new IOException("The selected file is not an APK");
            PackageManager pm = context.getPackageManager();
            if (pm.getPackageArchiveInfo(apk.getAbsolutePath(), 0) == null) {
                throw new IOException("The selected file is not a valid Android APK");
            }
            valid = true;
            return apk;
        } finally {
            if (!valid) apk.delete();
        }
    }

    static File download(Context context, String address) throws IOException {
        URL url = new URL(address);
        if (!"https".equalsIgnoreCase(url.getProtocol())) {
            throw new IOException("Icon-pack download links must use HTTPS");
        }
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(true);
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);
        try {
            connection.connect();
            URL finalUrl = connection.getURL();
            if (!"https".equalsIgnoreCase(finalUrl.getProtocol())) {
                throw new IOException("The download redirected to a non-HTTPS address");
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new IOException("Download failed (HTTP " + status + ")");
            long length = connection.getContentLengthLong();
            if (length > MAX_APK_BYTES) throw new IOException("APK is larger than 100 MB");
            return stage(context, connection.getInputStream());
        } finally {
            connection.disconnect();
        }
    }

    static boolean canInstall(Context context) {
        return Build.VERSION.SDK_INT < 26 || context.getPackageManager().canRequestPackageInstalls();
    }

    static void install(Context context, File apk) throws IOException {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        int sessionId = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(sessionId)) {
            try (FileInputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("base.apk", 0, apk.length())) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int count;
                while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                session.fsync(out);
            }
            Intent status = new Intent(context, IconPackInstallReceiver.class)
                    .setAction("com.horizon.home.ICON_PACK_INSTALL_STATUS")
                    .putExtra("staged_apk", apk.getAbsolutePath());
            PendingIntent pending = PendingIntent.getBroadcast(context, STATUS_REQUEST + sessionId,
                    status, PendingIntent.FLAG_UPDATE_CURRENT | FLAG_MUTABLE);
            session.commit(pending.getIntentSender());
        } catch (IOException | RuntimeException e) {
            installer.abandonSession(sessionId);
            throw e;
        }
        apk.delete();
    }
}
