package com.nyxres.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;

public class MainActivity extends Activity {
    private boolean askedOverlay = false;
    private boolean askedNotif = false;
    private boolean launched = false;

    static Intent wirelessIntent() {
        Intent i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        Bundle b = new Bundle();
        b.putString(":settings:fragment_args_key", "toggle_adb_wireless");
        i.putExtra(":settings:fragment_args_key", "toggle_adb_wireless");
        i.putExtra(":settings:show_fragment_args", b);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    @Override
    protected void onResume() {
        super.onResume();
        proceed();
    }

    private void proceed() {
        if (launched) return;
        if (!Settings.canDrawOverlays(this)) {
            if (askedOverlay) {
                finish();
                return;
            }
            askedOverlay = true;
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && !askedNotif
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            askedNotif = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
            return;
        }
        if (askedNotif && Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            // chờ onRequestPermissionsResult
            return;
        }
        launch();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        launch();
    }

    private void launch() {
        if (launched) return;
        launched = true;
        boolean paired = getSharedPreferences("nyx", MODE_PRIVATE).getBoolean("paired", false);
        startForegroundService(new Intent(this, NyxService.class).setAction(NyxService.ACTION_START));
        if (!paired) {
            try {
                startActivity(wirelessIntent());
            } catch (Exception e) {
                try {
                    startActivity(new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (Exception ignored) { }
            }
        }
        finish();
    }
}
