package com.horizon.home;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.text.TextUtils;
import android.widget.Toast;

import java.io.File;

public final class IconPackInstallReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirmation = (Intent) intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirmation != null) {
                confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(confirmation);
            }
            return;
        }

        String stagedPath = intent.getStringExtra("staged_apk");
        if (!TextUtils.isEmpty(stagedPath)) new File(stagedPath).delete();
        if (status == PackageInstaller.STATUS_SUCCESS) {
            String packageName = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME);
            IconPacks.clearCache(packageName);
            if (IconPacks.supportsPackage(context, packageName)) {
                U.prefs(context).edit().putString(IconPacks.PREF_PACK, packageName).apply();
                Toast.makeText(context, "Icon pack installed and applied", Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(context, "App installed, but it doesn't include a compatible icon pack", Toast.LENGTH_LONG).show();
            }
        } else {
            String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            Toast.makeText(context, TextUtils.isEmpty(message) ? "Icon pack installation failed" : message,
                    Toast.LENGTH_LONG).show();
        }
    }
}
