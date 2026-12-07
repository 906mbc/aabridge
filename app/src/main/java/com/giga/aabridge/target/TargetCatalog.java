package com.giga.aabridge.target;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 目标目录：预设（assets/targets.json）+ 运行时动态发现（所有带 LAUNCHER 的已装 app）。
 *
 * <p>换高德底包的三种姿势，都不需要重新编译桥接 APK：
 * ① 包名不变 → 什么都不用做；
 * ② 包名/入口变了 → 在自检页的目标列表里点一下（存 SharedPreferences）；
 * ③ 想批量分发预设 → 改 assets/targets.json 重新打一次桥接包，高德底包依然零改动。
 */
public final class TargetCatalog {

    private static final String PREF = "aabridge_target";
    private static final String KEY_CURRENT = "current";
    /** 被用户标记隐藏的包名集合。只影响主界面/ucar 抽屉显示，不改锁定目标、不卸载、不停用。 */
    private static final String KEY_HIDDEN = "hidden_packages";

    /** 高德手机版包名。选中它时强制走车机入口，避免普通入口跳回主屏 / 锁屏。 */
    public static final String AMAP_PHONE_PKG = "com.autonavi.minimap";
    /** 高德手机版车机模式 Activity（从 com.autonavi.minimap 的 Manifest 确认，exported=true）。 */
    public static final String AMAP_UCAR_ACTIVITY = "com.autonavi.map.activity.UcarMapActivity";
    /** 高德手机版车机模式启动参数。 */
    public static final String AMAP_UCAR_EXTRAS = "--ez isUcarMode true --ei screenMode 0";

    private TargetCatalog() {
    }

    /**
     * 包是否真的已安装（且未被停用）。
     *
     * <p>{@link PackageManager#queryIntentActivities} 在部分 ROM 上会返回已卸载但残留
     * 幽灵入口、或被停用（disabled）但仍在 launcher 列表里的包。这里用
     * {@link PackageManager#getApplicationInfo} 二次确认，只有 {@code FLAG_INSTALLED}
     * 置位、且 {@code enabled} 为真才算数 —— 列表加载和锁定回退都依赖它。
     */
    public static boolean isInstalled(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(pkg, 0);
            return (ai.flags & ApplicationInfo.FLAG_INSTALLED) != 0 && ai.enabled;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /**
     * 按包名套用内置入口 / 参数。
     *
     * <p>高德手机版如果走 LAUNCHER 入口，会在虚拟屏里跳回主屏或者停到锁屏页；
     * 必须显式进 {@code UcarMapActivity} 并带上车机参数才会老老实实留在虚拟屏里。
     * 其它包保持用户选择时的入口（空 activity = 用 LAUNCHER 入口）。
     */
    public static TargetSpec normalize(TargetSpec s) {
        if (s == null) {
            return s;
        }
        if (AMAP_PHONE_PKG.equals(s.pkg)) {
            s.activity = AMAP_UCAR_ACTIVITY;
            s.launchExtras = AMAP_UCAR_EXTRAS;
            // 手机版高德没有副屏渲染，必须整屏搬进虚拟屏。
            if (!s.isTaskMode() && !s.isMirrorMode()) {
                s.mode = TargetSpec.MODE_TASK;
            }
            if (s.w <= 0 || s.h <= 0 || s.dpi <= 0) {
                s.w = 1280;
                s.h = 720;
                s.dpi = 160;
            }
        }
        return s;
    }

    /**
     * AA 会话的目标 = 主界面选中并锁定的那个 app，<b>不再写死高德车机版</b>。
     *
     * <p>主界面选包后立即 {@link #saveCurrent} 写入 SharedPreferences；这里读同一份配置，
     * 所以「主界面锁定谁，AA 侧就显示谁」。读出来再过一遍 {@link #normalize}，
     * 保证高德手机版总是走 UcarMapActivity + 车机参数。
     *
     * <p>如果锁定的包已经被卸载，回退到锁定自身（AABridge 自己），并把持久化值一并改掉，
     * 避免下一次启动还指向一个不存在的 app。
     */
    public static TargetSpec forCar(Context ctx) {
        TargetSpec cur = current(ctx);
        String self = ctx.getPackageName();
        if (cur.pkg != null && !cur.pkg.isEmpty()
                && !cur.isMirrorMode() && !isInstalled(ctx, cur.pkg)) {
            TargetSpec selfSpec = new TargetSpec(self, "AABridge（自身）", self, "",
                    TargetSpec.MODE_TASK, 0, 0, 0);
            saveCurrent(ctx, selfSpec);
            return selfSpec;
        }
        return normalize(cur);
    }

    public static List<TargetSpec> presets(Context ctx) {
        List<TargetSpec> out = new ArrayList<>();
        try (InputStream in = ctx.getAssets().open("targets.json")) {
            byte[] buf = new byte[in.available()];
            int n = in.read(buf);
            JSONObject root = new JSONObject(new String(buf, 0, Math.max(0, n), StandardCharsets.UTF_8));
            JSONArray arr = root.optJSONArray("presets");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    out.add(TargetSpec.fromJson(arr.getJSONObject(i)));
                }
            }
        } catch (Throwable t) {
            // 预设读不到也不能让桥接层起不来，动态发现仍然可用。
            android.util.Log.w("AABRIDGE", "targets.json 读取失败: " + t);
        }
        return out;
    }

    /** 所有可见的第三方应用，按显示名排序。被标记隐藏的包不返回。 */
    public static List<TargetSpec> installed(Context ctx, String selfPackage) {
        return installed(ctx, selfPackage, false);
    }

    /**
     * 所有可启动的第三方应用，按显示名排序。
     *
     * @param includeHidden true 时连已隐藏的 app 一起返回（隐藏管理界面的「显示全部」模式）；
     *                      false 用于主界面和 ucar 抽屉，隐藏项直接不出现。
     */
    public static List<TargetSpec> installed(Context ctx, String selfPackage,
                                             boolean includeHidden) {
        PackageManager pm = ctx.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
        Set<String> hidden = includeHidden ? Collections.emptySet() : hiddenPackages(ctx);
        List<TargetSpec> out = new ArrayList<>();
        for (ResolveInfo ri : ris) {
            if (ri.activityInfo == null) {
                continue;
            }
            String pkg = ri.activityInfo.packageName;
            if (pkg.equals(selfPackage) || pkg.startsWith("com.android.")) {
                continue;
            }
            if (hidden.contains(pkg)) {
                continue;
            }
            // 二次确认真的还在：部分 ROM 的 queryIntentActivities 会带出已卸载的幽灵入口。
            if (!isInstalled(ctx, pkg)) {
                continue;
            }
            CharSequence label = ri.loadLabel(pm);
            String name = label == null ? pkg : label.toString();
            // 选包 = 要把这个 app 整屏搬进虚拟屏，普通 app 没有副屏自渲染能力，
            // 一律用 task 模式（高德手机版再由 normalize 换成 UcarMapActivity 入口）。
            out.add(new TargetSpec(pkg, name, pkg, "", TargetSpec.MODE_TASK, 0, 0, 0));
        }
        out.sort(Comparator.comparing(s -> s.label == null ? "" : s.label));
        return out;
    }

    /** 该包是否已被用户标记隐藏。 */
    public static boolean isHidden(Context ctx, String pkg) {
        return pkg != null && hiddenPackages(ctx).contains(pkg);
    }

    /** 只切换隐藏标记；不动锁定目标，也不对 app 本身做任何事。 */
    public static void setHidden(Context ctx, String pkg, boolean hidden) {
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        Set<String> next = hiddenPackages(ctx);
        if (hidden) {
            next.add(pkg);
        } else {
            next.remove(pkg);
        }
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putStringSet(KEY_HIDDEN, next).apply();
    }

    /** SharedPreferences 返回的 Set 可能是不可变对象，必须复制一份再改。 */
    private static Set<String> hiddenPackages(Context ctx) {
        Set<String> saved = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getStringSet(KEY_HIDDEN, Collections.emptySet());
        return saved == null ? new HashSet<>() : new HashSet<>(saved);
    }

    /** 自检页/AA 会话共用的「当前目标」。没选过就用 targets.json 的 default。 */
    public static TargetSpec current(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String raw = sp.getString(KEY_CURRENT, null);
        if (raw != null) {
            try {
                return TargetSpec.fromJson(new JSONObject(raw));
            } catch (Throwable ignored) {
            }
        }
        String defaultId = null;
        try (InputStream in = ctx.getAssets().open("targets.json")) {
            byte[] buf = new byte[in.available()];
            int n = in.read(buf);
            defaultId = new JSONObject(new String(buf, 0, Math.max(0, n),
                    StandardCharsets.UTF_8)).optString("default", "");
        } catch (Throwable ignored) {
        }
        for (TargetSpec s : presets(ctx)) {
            if (s.id.equals(defaultId)) {
                return s;
            }
        }
        List<TargetSpec> all = presets(ctx);
        return all.isEmpty() ? new TargetSpec("", "未配置目标", "", "") : all.get(0);
    }

    public static void saveCurrent(Context ctx, TargetSpec spec) {
        normalize(spec);
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putString(KEY_CURRENT, spec.toJson().toString()).apply();
    }
}
