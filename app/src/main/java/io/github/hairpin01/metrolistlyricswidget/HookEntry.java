package io.github.hairpin01.metrolistlyricswidget;

import android.content.Intent;

import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class HookEntry implements IXposedHookLoadPackage {
    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) {
        if (!Constants.TARGET_PACKAGE.equals(lpparam.packageName)) return;

        try {
            Class<?> service = XposedHelpers.findClass(Constants.TARGET_SERVICE, lpparam.classLoader);
            Method[] starts = startMethods(service);
            XposedBridge.hookMethod(service.getDeclaredMethod("onDestroy"), new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    MetroBridge.detach(param.thisObject);
                }
            });

            XC_MethodHook attach = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!param.hasThrowable()) {
                        // MetroBridge.attach is idempotent per service instance.
                        MetroBridge.attach(param.thisObject, lpparam.classLoader);
                    }
                }
            };
            for (Method start : starts) XposedBridge.hookMethod(start, attach);
            XposedBridge.log("[MetroLyrics] hooks installed for " + lpparam.packageName);
        } catch (Throwable error) {
            XposedBridge.log("[MetroLyrics] failed to install hooks: " + error);
            XposedBridge.log(error);
        }
    }

    static Method[] startMethods(Class<?> service) throws NoSuchMethodException {
        try {
            return new Method[] { service.getDeclaredMethod("onCreate") };
        } catch (NoSuchMethodException inheritedCreate) {
            // MetroList 14.2 initializes playback lazily on either Android entry point.
            return new Method[] {
                    service.getDeclaredMethod("onBind", Intent.class),
                    service.getDeclaredMethod("onStartCommand", Intent.class, int.class, int.class)
            };
        }
    }
}
