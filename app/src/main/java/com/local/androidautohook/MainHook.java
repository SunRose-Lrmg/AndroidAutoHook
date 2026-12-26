package com.local.androidautohook;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IInterface;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "AndroidAutoHook";
    private static final String SETTINGS_PKG = "com.android.settings";
    private static final String VIVO_DAEMON_PKG = "com.vivo.daemonService";
    private static final String GEARHEAD_PKG = "com.google.android.projection.gearhead";

    private static final AtomicBoolean SETTINGS_HOOKED = new AtomicBoolean(false);
    private static final AtomicBoolean DAEMON_HOOKED = new AtomicBoolean(false);
    private static final Set<String> HOOKED_CONTROLLER_METHODS =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private static volatile WeakReference<Activity> currentActivityRef = new WeakReference<>(null);
    private static volatile long lastLaunchTime = 0L;
    private static volatile long lastAutoTapTime = 0L;

    private static final String[] FALLBACK_ACTIVITIES = new String[]{
            GEARHEAD_PKG + ".companion.settings.DefaultSettingsActivity",
            GEARHEAD_PKG + ".companion.settings.Material3SettingsActivity",
            GEARHEAD_PKG + ".companion.settings.CarSettingsActivity",
            GEARHEAD_PKG + ".companion.settings.SettingsActivity",
            "com.google.android.apps.auto.components.settings.ui.CarSettingsActivity"
    };

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || lpparam.packageName == null) {
            return;
        }
        if (VIVO_DAEMON_PKG.equals(lpparam.packageName)) {
            if (DAEMON_HOOKED.compareAndSet(false, true)) {
                hookVivoDaemonActivityController();
                XposedBridge.log(TAG + ": v1.4.0 active in " + lpparam.packageName + " (" + lpparam.processName + ")");
            }
            return;
        }
        if (SETTINGS_PKG.equals(lpparam.packageName)) {
            if (SETTINGS_HOOKED.compareAndSet(false, true)) {
                hookActivityTracker();
                hookAndroidAutoEntry(lpparam.classLoader);
                hookAndroidAutoRowViewClick();
                hookRegionRestrictionDialog();
                XposedBridge.log(TAG + ": v1.4.0 active in " + lpparam.packageName + " (" + lpparam.processName + ")");
            }
        }
    }

    // ==================== 1. 解除 com.vivo.daemonService 底层启动拦截 (error 102) ====================

    private void hookVivoDaemonActivityController() {
        XC_MethodHook attachHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!(param.thisObject instanceof Binder)) {
                    return;
                }
                String descriptor = (param.args != null && param.args.length >= 2 && param.args[1] instanceof String)
                        ? (String) param.args[1] : "";
                inspectAndHookControllerBinder(param.thisObject.getClass(), descriptor);
            }
        };
        try {
            XposedBridge.hookAllMethods(Binder.class, "attachInterface", attachHook);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook Binder.attachInterface failed: " + t);
        }

        // 兜底：若某些控制器实现未调用 attachInterface，构造 Binder 子类时同步检查
        try {
            XposedBridge.hookAllMethods(Binder.class, "getInterfaceDescriptor", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject instanceof Binder) {
                        Object res = param.getResult();
                        String desc = (res instanceof String) ? (String) res : "";
                        if (desc.toLowerCase(Locale.ROOT).contains("activitycontroller")) {
                            inspectAndHookControllerBinder(param.thisObject.getClass(), desc);
                        }
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void inspectAndHookControllerBinder(Class<?> binderCls, String descriptor) {
        if (binderCls == null) {
            return;
        }
        String descLow = descriptor != null ? descriptor.toLowerCase(Locale.ROOT) : "";
        boolean isControllerDesc = descLow.contains("activitycontroller") || descLow.contains("slservice");

        int hookedCount = 0;
        Class<?> cur = binderCls;
        while (cur != null && cur != Binder.class && cur != Object.class) {
            String clsName = cur.getName();
            if (clsName.startsWith("android.os.") || clsName.startsWith("java.")) {
                break;
            }
            Method[] methods;
            try {
                methods = cur.getDeclaredMethods();
            } catch (Throwable t) {
                cur = cur.getSuperclass();
                continue;
            }
            for (Method m : methods) {
                String mName = m.getName();
                String mLow = mName.toLowerCase(Locale.ROOT);
                Class<?> ret = m.getReturnType();
                boolean returnsBool = (ret == boolean.class || ret == Boolean.class);
                if (returnsBool && mLow.contains("activitystarting")) {
                    String sigKey = clsName + "#" + mName;
                    if (HOOKED_CONTROLLER_METHODS.add(sigKey)) {
                        hookActivityStartingMethod(cur, mName);
                        hookedCount++;
                    }
                }
            }
            cur = cur.getSuperclass();
        }

        if (isControllerDesc && hookedCount == 0) {
            StringBuilder sb = new StringBuilder();
            try {
                for (Method m : binderCls.getDeclaredMethods()) {
                    sb.append(m.getName()).append('(').append(m.getParameterTypes().length).append(")->")
                            .append(m.getReturnType().getSimpleName()).append(", ");
                }
            } catch (Throwable ignored) {
            }
            XposedBridge.log(TAG + ": saw controller binder " + binderCls.getName()
                    + " desc=" + descriptor + " methods=[" + sb + "]");
        }
    }

    private void hookActivityStartingMethod(final Class<?> targetCls, final String methodName) {
        try {
            XposedBridge.hookAllMethods(targetCls, methodName, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (argsMentionGearhead(param.args)) {
                        XposedBridge.log(TAG + ": bypassed " + targetCls.getSimpleName() + "." + methodName
                                + " for " + GEARHEAD_PKG + " -> return true");
                        param.setResult(Boolean.TRUE);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (Boolean.FALSE.equals(param.getResult()) && argsMentionGearhead(param.args)) {
                        XposedBridge.log(TAG + ": forced true in afterHookedMethod "
                                + targetCls.getSimpleName() + "." + methodName + " for " + GEARHEAD_PKG);
                        param.setResult(Boolean.TRUE);
                    }
                }
            });
            XposedBridge.log(TAG + ": hooked " + targetCls.getName() + "." + methodName);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook " + targetCls.getName() + "." + methodName + " failed: " + t);
        }
    }

    private static boolean argsMentionGearhead(Object[] args) {
        if (args == null) {
            return false;
        }
        for (Object arg : args) {
            if (arg == null) {
                continue;
            }
            if (arg instanceof String) {
                if (GEARHEAD_PKG.equals(arg) || ((String) arg).contains(GEARHEAD_PKG)) {
                    return true;
                }
            } else if (arg instanceof Intent) {
                Intent intent = (Intent) arg;
                if (GEARHEAD_PKG.equals(intent.getPackage())) {
                    return true;
                }
                ComponentName cn = intent.getComponent();
                if (cn != null && GEARHEAD_PKG.equals(cn.getPackageName())) {
                    return true;
                }
            } else if (arg instanceof Bundle) {
                try {
                    String s = arg.toString();
                    if (s != null && s.contains(GEARHEAD_PKG)) {
                        return true;
                    }
                } catch (Throwable ignored) {
                }
            } else if (!(arg instanceof Number) && !(arg instanceof Boolean) && !(arg instanceof IInterface)) {
                try {
                    String s = arg.toString();
                    if (s != null && s.contains(GEARHEAD_PKG)) {
                        return true;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return false;
    }

    // ==================== 2. 系统设置入口拦截与直达 Android Auto 设置页 ====================

    private void hookActivityTracker() {
        try {
            XposedBridge.hookAllMethods(Instrumentation.class, "callActivityOnResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length > 0 && param.args[0] instanceof Activity) {
                        currentActivityRef = new WeakReference<>((Activity) param.args[0]);
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void hookAndroidAutoEntry(ClassLoader classLoader) {
        String[] prefClasses = new String[]{
                "androidx.preference.Preference",
                "android.preference.Preference"
        };

        XC_MethodHook performClickHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.thisObject != null && tryHandleAndroidAutoPreference(param.thisObject, "performClick")) {
                    param.setResult(null);
                }
            }
        };

        XC_MethodHook onClickHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.thisObject != null && tryHandleAndroidAutoPreference(param.thisObject, "onClick")) {
                    param.setResult(null);
                }
            }
        };

        for (String className : prefClasses) {
            Class<?> prefClass = XposedHelpers.findClassIfExists(className, classLoader);
            if (prefClass == null) {
                continue;
            }
            try {
                XposedBridge.hookAllMethods(prefClass, "performClick", performClickHook);
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": hook performClick failed on " + className + ": " + t);
            }
            try {
                XposedBridge.hookAllMethods(prefClass, "onClick", onClickHook);
            } catch (Throwable ignored) {
            }
        }

        String[] fragClasses = new String[]{
                "androidx.preference.PreferenceFragmentCompat",
                "android.preference.PreferenceFragment"
        };
        XC_MethodHook treeClickHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args == null) {
                    return;
                }
                for (Object arg : param.args) {
                    if (arg != null && arg.getClass().getName().contains("Preference")) {
                        if (tryHandleAndroidAutoPreference(arg, "onPreferenceTreeClick")) {
                            param.setResult(Boolean.TRUE);
                            return;
                        }
                    }
                }
            }
        };
        for (String fragName : fragClasses) {
            Class<?> fragClass = XposedHelpers.findClassIfExists(fragName, classLoader);
            if (fragClass == null) {
                continue;
            }
            try {
                XposedBridge.hookAllMethods(fragClass, "onPreferenceTreeClick", treeClickHook);
            } catch (Throwable ignored) {
            }
        }
    }

    private void hookAndroidAutoRowViewClick() {
        try {
            XposedBridge.hookAllMethods(View.class, "performClick", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof ViewGroup)) {
                        return;
                    }
                    ViewGroup row = (ViewGroup) param.thisObject;
                    int h = row.getHeight();
                    if (h <= 0 || h > 420) {
                        return;
                    }
                    List<String> texts = new ArrayList<>();
                    collectTexts(row, texts, 8);
                    if (texts.isEmpty() || texts.size() > 5) {
                        return;
                    }
                    boolean hasAutoTitle = false;
                    for (int i = 0; i < texts.size(); i++) {
                        if (isAndroidAutoTitle(texts.get(i))) {
                            hasAutoTitle = true;
                            break;
                        }
                    }
                    if (!hasAutoTitle) {
                        return;
                    }

                    Activity act = unwrapActivity(row.getContext());
                    if (act == null) {
                        act = currentActivityRef.get();
                    }
                    if (isNonTargetAppListPage(act)) {
                        return;
                    }

                    long now = SystemClock.elapsedRealtime();
                    lastAutoTapTime = now;
                    if (now - lastLaunchTime < 650L) {
                        param.setResult(Boolean.TRUE);
                        return;
                    }

                    Context launchCtx = (act != null) ? act : row.getContext();
                    if (launchCtx != null && launchAndroidAutoSettings(launchCtx, "viewRowClick")) {
                        lastLaunchTime = now;
                        param.setResult(Boolean.TRUE);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook View.performClick failed: " + t);
        }
    }

    private boolean tryHandleAndroidAutoPreference(Object pref, String source) {
        String title = safeCallString(pref, "getTitle");
        if (!isAndroidAutoTitle(title)) {
            return false;
        }

        Object ctxObj = safeCall(pref, "getContext");
        Context ctx = (ctxObj instanceof Context) ? (Context) ctxObj : currentActivityRef.get();
        Activity act = unwrapActivity(ctx);
        if (act == null) {
            act = currentActivityRef.get();
        }

        String key = safeCallString(pref, "getKey").toLowerCase(Locale.ROOT);
        String summary = safeCallString(pref, "getSummary").toLowerCase(Locale.ROOT);

        if (isNonTargetAppListPage(act)) {
            XposedBridge.log(TAG + ": ignored Android Auto in app-list page act="
                    + (act != null ? act.getClass().getSimpleName() : "null"));
            return false;
        }

        long now = SystemClock.elapsedRealtime();
        lastAutoTapTime = now;
        if (now - lastLaunchTime < 650L) {
            return true;
        }

        Context launchCtx = (ctx != null) ? ctx : act;
        if (launchCtx == null) {
            return false;
        }

        XposedBridge.log(TAG + ": matched Android Auto (" + source + ") key=" + key
                + " summary=" + summary + " act=" + (act != null ? act.getClass().getSimpleName() : "null"));

        if (launchAndroidAutoSettings(launchCtx, source)) {
            lastLaunchTime = now;
            return true;
        }
        return false;
    }

    private void hookRegionRestrictionDialog() {
        try {
            XposedBridge.hookAllMethods(Dialog.class, "show", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof Dialog)) {
                        return;
                    }
                    final Dialog dialog = (Dialog) param.thisObject;
                    Window w = dialog.getWindow();
                    if (w == null) {
                        return;
                    }
                    final View decor = w.getDecorView();
                    if (decor == null) {
                        return;
                    }
                    if (!checkAndBypassRegionDialog(dialog, decor)) {
                        decor.post(new Runnable() {
                            @Override
                            public void run() {
                                if (dialog.isShowing()) {
                                    checkAndBypassRegionDialog(dialog, decor);
                                }
                            }
                        });
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook Dialog.show failed: " + t);
        }
    }

    private boolean checkAndBypassRegionDialog(Dialog dialog, View decor) {
        try {
            List<String> texts = new ArrayList<>();
            collectTexts(decor, texts, 24);
            if (texts.isEmpty()) {
                return false;
            }
            StringBuilder all = new StringBuilder();
            for (String s : texts) {
                all.append(s).append(' ');
            }
            String low = all.toString().toLowerCase(Locale.ROOT);
            boolean mentionsRegionLimit = low.contains("该地方")
                    || low.contains("该地区")
                    || low.contains("当前地区")
                    || low.contains("此地区")
                    || low.contains("中国大陆")
                    || low.contains("大陆地区")
                    || low.contains("无法使用")
                    || low.contains("暂不支持")
                    || low.contains("not available");
            if (!mentionsRegionLimit) {
                return false;
            }
            boolean mentionsAuto = low.contains("android auto") || low.contains("androidauto") || low.contains("安卓auto");
            boolean recentlyTappedAuto = (SystemClock.elapsedRealtime() - lastAutoTapTime) < 2500L;
            if (!mentionsAuto && !recentlyTappedAuto) {
                return false;
            }

            XposedBridge.log(TAG + ": bypassed region dialog [" + all.toString().trim() + "]");
            decor.setAlpha(0f);
            dialog.dismiss();

            long now = SystemClock.elapsedRealtime();
            if (now - lastLaunchTime >= 650L) {
                Context launchCtx = currentActivityRef.get();
                if (launchCtx == null) {
                    launchCtx = dialog.getContext();
                }
                if (launchCtx != null && launchAndroidAutoSettings(launchCtx, "dialogBypass")) {
                    lastLaunchTime = now;
                }
            }
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": dialog bypass error: " + t);
            return false;
        }
    }

    private boolean launchAndroidAutoSettings(Context context, String trigger) {
        Intent primary = new Intent("com.android.settings.action.IA_SETTINGS");
        primary.setPackage(GEARHEAD_PKG);
        primary.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (tryStart(context, primary, trigger + "->direct:IA_SETTINGS")) {
            return true;
        }

        for (String cls : FALLBACK_ACTIVITIES) {
            Intent explicit = new Intent();
            explicit.setClassName(GEARHEAD_PKG, cls);
            explicit.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (tryStart(context, explicit, trigger + "->explicit:" + cls)) {
                return true;
            }
        }

        Intent appPrefs = new Intent("android.intent.action.APPLICATION_PREFERENCES");
        appPrefs.setPackage(GEARHEAD_PKG);
        appPrefs.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (tryStart(context, appPrefs, trigger + "->direct:APPLICATION_PREFERENCES")) {
            return true;
        }

        try {
            PackageManager pm = context.getPackageManager();
            if (pm != null) {
                Intent q = new Intent("com.android.settings.action.IA_SETTINGS");
                q.setPackage(GEARHEAD_PKG);
                List<ResolveInfo> list = pm.queryIntentActivities(q, PackageManager.MATCH_ALL);
                if (list != null) {
                    for (ResolveInfo ri : list) {
                        if (ri.activityInfo != null) {
                            Intent comp = new Intent("com.android.settings.action.IA_SETTINGS");
                            comp.setComponent(new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name));
                            comp.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            if (tryStart(context, comp, trigger + "->resolved:" + ri.activityInfo.name)) {
                                return true;
                            }
                        }
                    }
                }
                Intent launchIntent = pm.getLaunchIntentForPackage(GEARHEAD_PKG);
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    if (tryStart(context, launchIntent, trigger + "->launcherIntent")) {
                        return true;
                    }
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": fallback resolve error: " + t);
        }

        XposedBridge.log(TAG + ": all launch attempts failed for " + GEARHEAD_PKG);
        return false;
    }

    private boolean tryStart(Context ctx, Intent intent, String label) {
        try {
            ctx.startActivity(intent);
            XposedBridge.log(TAG + ": launched Android Auto via " + label);
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": launch failed (" + label + "): " + t.getClass().getSimpleName() + ": " + t.getMessage());
            return false;
        }
    }

    private static boolean isAndroidAutoTitle(String title) {
        if (title == null || title.isEmpty()) {
            return false;
        }
        String norm = title.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        return "androidauto".equals(norm) || "安卓auto".equals(norm);
    }

    private static boolean isNonTargetAppListPage(Activity act) {
        if (act == null) {
            return false;
        }
        String cls = act.getClass().getName().toLowerCase(Locale.ROOT);
        if (cls.contains("manageapplications")
                || cls.contains("installedapp")
                || cls.contains("applist")
                || cls.contains("applicationlist")
                || cls.contains("appmanagement")
                || cls.contains("notification")
                || cls.contains("permission")
                || cls.contains("battery")) {
            return true;
        }
        Window w = act.getWindow();
        View decor = (w != null) ? w.getDecorView() : null;
        if (decor != null && decor.getHeight() > 0) {
            int maxY = (int) (decor.getHeight() * 0.22f);
            List<TextView> topTvs = new ArrayList<>();
            collectTopTextViews(decor, maxY, topTvs);
            for (TextView tv : topTvs) {
                CharSequence cs = tv.getText();
                if (cs != null) {
                    String t = cs.toString().trim();
                    if ("应用管理".equals(t) || "全部应用".equals(t) || "应用信息".equals(t)
                            || "权限管理".equals(t) || "通知管理".equals(t) || "系统应用设置".equals(t)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static Activity unwrapActivity(Context ctx) {
        Context cur = ctx;
        for (int i = 0; i < 6 && cur != null; i++) {
            if (cur instanceof Activity) {
                return (Activity) cur;
            }
            if (cur instanceof ContextWrapper) {
                cur = ((ContextWrapper) cur).getBaseContext();
            } else {
                break;
            }
        }
        return null;
    }

    private static Object safeCall(Object target, String methodName) {
        try {
            return XposedHelpers.callMethod(target, methodName);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String safeCallString(Object target, String methodName) {
        Object res = safeCall(target, methodName);
        return res != null ? res.toString().trim() : "";
    }

    private static void collectTopTextViews(View node, int maxY, List<TextView> out) {
        if (node == null || node.getVisibility() != View.VISIBLE || out.size() >= 30) {
            return;
        }
        if (node instanceof TextView) {
            int[] loc = new int[2];
            node.getLocationOnScreen(loc);
            if (loc[1] >= 0 && loc[1] <= maxY) {
                out.add((TextView) node);
            }
            return;
        }
        if (node instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) node;
            for (int i = 0; i < vg.getChildCount() && out.size() < 30; i++) {
                collectTopTextViews(vg.getChildAt(i), maxY, out);
            }
        }
    }

    private static void collectTexts(View node, List<String> out, int limit) {
        if (node == null || out.size() >= limit) {
            return;
        }
        if (node instanceof TextView) {
            CharSequence cs = ((TextView) node).getText();
            if (cs != null) {
                String s = cs.toString().trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
            return;
        }
        if (node instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) node;
            for (int i = 0; i < vg.getChildCount() && out.size() < limit; i++) {
                collectTexts(vg.getChildAt(i), out, limit);
            }
        }
    }
}
