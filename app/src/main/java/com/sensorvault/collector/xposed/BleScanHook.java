package com.sensorvault.collector.xposed;

import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed hook for MIUI/Android 12's Bluetooth scan manager.
 *
 * On this ROM the Bluetooth stack uses:
 *   com.android.bluetooth.gatt.ScanManager$ClientHandler
 *       .requiresScreenOn(com.android.bluetooth.gatt.ScanClient): boolean
 *
 * Android refuses to start *unfiltered* BLE scans while the screen is off.
 * This hook only returns false for SensorVault's own ScanClient, leaving all
 * other apps untouched. It uses plain reflection + XposedBridge.hookMethod to
 * avoid depending on XposedHelpers method signatures that vary across LSPosed
 * versions.
 */
public class BleScanHook implements IXposedHookLoadPackage {
    private static final String SENSOR_VAULT = "com.sensorvault.collector";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!"com.android.bluetooth".equals(lpparam.packageName)) return;

        try {
            Class<?> handlerClass = Class.forName(
                "com.android.bluetooth.gatt.ScanManager$ClientHandler",
                false,
                lpparam.classLoader
            );
            Class<?> clientClass = Class.forName(
                "com.android.bluetooth.gatt.ScanClient",
                false,
                lpparam.classLoader
            );
            Method method = handlerClass.getDeclaredMethod("requiresScreenOn", clientClass);
            method.setAccessible(true);
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object client = param.args[0];
                        Object stats = getField(client, "stats");
                        String appName = stats == null ? null : (String) getField(stats, "appName");
                        if (SENSOR_VAULT.equals(appName)) {
                            param.setResult(false);
                            XposedBridge.log("[SensorVault] allow screen-off unfiltered BLE scan app=" + appName);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log("[SensorVault] hook target error: " + t);
                    }
                }
            });
            XposedBridge.log("[SensorVault] hooked ScanManager$ClientHandler.requiresScreenOn");
        } catch (Throwable t) {
            XposedBridge.log("[SensorVault] hook install failed: " + t);
        }
    }

    private static Object getField(Object target, String name) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }
}
