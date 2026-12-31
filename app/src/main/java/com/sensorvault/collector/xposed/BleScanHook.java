package com.sensorvault.collector.xposed;

import android.app.Application;

import de.robv.android.xposed.AndroidAppHelper;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_LoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * LSPosed hook for MIUI/Android 12's Bluetooth scan manager.
 *
 * Android 12's ScanManager blocks *unfiltered* BLE scans while the screen is off.
 * SensorVault's normal app-side fix is a non-empty ScanFilter, but if we want to
 * capture every advertisement with LOW_LATENCY, the Bluetooth process has to be
 * bypassed. This hook only changes the decision for SensorVault's own ScanClient;
 * all other apps keep the original policy.
 *
 * Target on this ROM:
 *   com.android.bluetooth.gatt.ScanManager$ClientHandler
 *       .requiresScreenOn(com.android.bluetooth.gatt.ScanClient): boolean
 */
public class BleScanHook implements IXposedHookLoadPackage {
    private static final String SENSOR_VAULT = "com.sensorvault.collector";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!"com.android.bluetooth".equals(lpparam.packageName)) return;

        try {
            XposedHelpers.findAndHookMethod(
                "com.android.bluetooth.gatt.ScanManager$ClientHandler",
                lpparam.classLoader,
                "requiresScreenOn",
                "com.android.bluetooth.gatt.ScanClient",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object client = param.args[0];
                            Object stats = XposedHelpers.getObjectField(client, "stats");
                            String appName = stats == null ? null
                                : (String) XposedHelpers.getObjectField(stats, "appName");
                            int appUid = XposedHelpers.getIntField(client, "appUid");
                            int targetUid = -1;
                            Application app = AndroidAppHelper.currentApplication();
                            if (app != null) {
                                try {
                                    targetUid = app.getPackageManager()
                                        .getApplicationInfo(SENSOR_VAULT, 0).uid;
                                } catch (Throwable ignored) {
                                }
                            }
                            if (SENSOR_VAULT.equals(appName) || (targetUid >= 0 && appUid == targetUid)) {
                                param.setResult(false);
                                XposedBridge.log("[SensorVault] allow screen-off unfiltered BLE scan uid="
                                    + appUid + " app=" + appName);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log("[SensorVault] hook target error: " + t);
                        }
                    }
                }
            );
            XposedBridge.log("[SensorVault] hooked ScanManager$ClientHandler.requiresScreenOn");
        } catch (Throwable t) {
            XposedBridge.log("[SensorVault] hook install failed: " + t);
        }
    }
}
