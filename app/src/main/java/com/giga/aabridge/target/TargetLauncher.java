package com.giga.aabridge.target;

import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.util.LruCache;

import com.giga.aabridge.core.BridgeLog;
import com.giga.aabridge.priv.CommandRunner;
import com.giga.aabridge.priv.Priv;

/**
 * 把目标 app 的 Activity 启动到指定虚拟屏上。
 *
 * <p>这是「跨进程」的核心动作：Activity 属于高德进程，窗口会被 WindowManager
 * 合成到那块 VirtualDisplay 上，进而输出到 AA 宿主给的 Surface。
 * 我们不需要高德配合、不需要它声明任何 AA 能力。
 */
public final class TargetLauncher {

    /** LAUNCHER 入口解析结果缓存：抽屉里点 app 时不必每次走一次 PackageManager 跨进程。 */
    private static final LruCache<String, Intent> LAUNCH_INTENTS = new LruCache<>(64);

    private TargetLauncher() {
    }

    /** 返回副本，调用方随意加 flag/extras，不会污染缓存里的原始 Intent。 */
    private static Intent cachedLaunchIntent(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return null;
        }
        synchronized (LAUNCH_INTENTS) {
            Intent cached = LAUNCH_INTENTS.get(pkg);
            if (cached != null) {
                return new Intent(cached);
            }
        }
        Intent it = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
        if (it == null) {
            return null;
        }
        synchronized (LAUNCH_INTENTS) {
            LAUNCH_INTENTS.put(pkg, it);
        }
        return new Intent(it);
    }

    /**
     * 丢掉一个包的入口缓存。app 更新换了 LAUNCHER Activity、或卸载重装后，缓存里的
     * component 会一直启动失败，所以失败路径必须能把它踢掉重新解析。
     */
    private static void forgetLaunchIntent(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        synchronized (LAUNCH_INTENTS) {
            LAUNCH_INTENTS.remove(pkg);
        }
    }

    /**
     * 启动失败后的重试入口：清缓存重新解析 LAUNCHER，并把 extras 重新套上。
     * 显式配置了 activity 的 spec 不适用（入口来自配置，重试结果一样），返回 null。
     */
    private static Intent relaunchAfterFailure(Context ctx, TargetSpec spec) {
        if (spec.hasExplicitActivity()) {
            return null;
        }
        forgetLaunchIntent(spec.pkg);
        Intent retry = cachedLaunchIntent(ctx, spec.pkg);
        if (retry == null) {
            BridgeLog.i("入口缓存已失效，重解析仍找不到 launcher: " + spec.pkg);
            return null;
        }
        retry.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (spec.hasExtras()) {
            applyExtras(retry, spec.extras());
        }
        return retry;
    }

    public static String launch(Context ctx, int displayId, TargetSpec spec) {
        if (spec == null || spec.pkg.isEmpty()) {
            return "未配置目标 app";
        }
        if (displayId < 0) {
            return "虚拟屏还没建立";
        }
        // 两种模式走完全不同的上屏路径，详见 TargetSpec 的类注释。
        return spec.isTaskMode()
                ? launchTask(ctx, displayId, spec)
                : launchPresentation(ctx, displayId, spec);
    }

    /**
     * presentation 模式：目标 app 自带副屏渲染（如高德飞屏版）。
     * 虚拟屏带 PRESENTATION 标记后被它发现，它自己把内容画到副屏 Surface；
     * 主 Activity 留在默认屏即可，<b>不搬 task</b> —— 否则反而会把主界面也拽到副屏。
     */
    private static String launchPresentation(Context ctx, int displayId, TargetSpec spec) {
        Intent it = launchIntent(ctx, spec);
        if (it == null) {
            return "找不到启动入口: " + spec.pkg;
        }
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (spec.hasExtras()) {
            // presentation 模式走的是 ctx.startActivity，没有 shell 命令行可拼 extras；
            // 把 am start 的 "--ez k v" 形式转成 Intent.putExtra（仅布尔/整型，够车机参数用）。
            applyExtras(it, spec.extras());
        }
        try {
            ctx.startActivity(it);
        } catch (Throwable t) {
            Intent retry = relaunchAfterFailure(ctx, spec);
            if (retry != null) {
                try {
                    ctx.startActivity(retry);
                    String ok = "已重解析入口并启动 " + spec.describe()
                            + "（原缓存入口失效，displayId=" + displayId + "）";
                    BridgeLog.i(ok);
                    return ok;
                } catch (Throwable t2) {
                    BridgeLog.i("重试仍失败 [" + spec.pkg + "]: " + t2);
                }
            }
            String msg = "启动失败 [" + spec.pkg + "]: " + t;
            BridgeLog.i(msg);
            return msg;
        }
        String msg = "已普通启动 " + spec.describe()
                + "（副屏由底包自渲染，displayId=" + displayId + "；无需 root）";
        BridgeLog.i(msg);
        return msg;
    }

    /**
     * task 模式：把目标 Activity 整个搬到虚拟屏。普通 app 调 setLaunchDisplayId 会被
     * ActivityTaskManager 拒绝，必须由 root/shell 代发命令；高德车机版内部还会做 Activity
     * 重定向，新窗口可能又落回主屏，所以启动后再用 move-stack 兜底。
     *
     * <p>注意：Android 16 上 OWN_CONTENT_ONLY 虚拟屏的 canHostTasks=false，系统层直接拒绝
     * 承载 task，这条路在普通底包上不可用，仅作为兼容/对比保留。
     */
    private static String launchTask(Context ctx, int displayId, TargetSpec spec) {
        String comp = component(ctx, spec);
        String id = String.valueOf(displayId);
        if (comp != null) {
            CommandRunner.Result r = Priv.run("am", "start", "--display", id, "-n", comp);
            if (!r.ok() && !spec.hasExplicitActivity()) {
                // 和 startActivity 一样：缓存里的入口可能已过期（app 更新换了 Activity），
                // 丢缓存重新解析，换到新 component 再发一次。
                forgetLaunchIntent(spec.pkg);
                String resolved = component(ctx, spec);
                if (resolved != null && !resolved.equals(comp)) {
                    BridgeLog.i("am start 失败(" + r.brief() + ")，换入口重试: " + resolved);
                    comp = resolved;
                    r = Priv.run("am", "start", "--display", id, "-n", comp);
                }
            }
            if (r.ok()) {
                // taskId 每次启动都会变，这里每次都从 dumpsys 动态查，不存在缓存失效的问题；
                // 已经在目标 display 上的 task 再 move-stack 只会刷一条 harmless 错误，跳过更干净。
                for (String tid : findTaskIds(spec.pkg)) {
                    if (taskOnDisplay(tid, id)) {
                        BridgeLog.i("task " + tid + " 已在 display " + id + "，跳过");
                        continue;
                    }
                    CommandRunner.Result mv = Priv.run("am", "display", "move-stack", tid, id);
                    BridgeLog.i("move-stack " + tid + " → " + id + " : "
                            + (mv.ok() ? "OK" : mv.brief()));
                }
                String msg = "已(" + Priv.runner().name() + ")启动 " + spec.describe()
                        + " → display " + id + " [" + r.brief() + "]";
                BridgeLog.i(msg);
                return msg;
            }
            BridgeLog.i("特权启动失败: " + r.brief() + "；回退普通启动");
        }

        // 无 root 时的兜底：多半会被系统拒上虚拟屏，但至少给出明确日志。
        Intent it = launchIntent(ctx, spec);
        if (it == null) {
            return "找不到启动入口: " + spec.pkg;
        }
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ActivityOptions opts = ActivityOptions.makeBasic();
            opts.setLaunchDisplayId(displayId);
            ctx.startActivity(it, opts.toBundle());
            String msg = "已请求启动 " + spec.describe() + " → display " + displayId;
            BridgeLog.i(msg);
            return msg;
        } catch (Throwable t) {
            Intent retry = relaunchAfterFailure(ctx, spec);
            if (retry != null) {
                try {
                    ActivityOptions opts = ActivityOptions.makeBasic();
                    opts.setLaunchDisplayId(displayId);
                    ctx.startActivity(retry, opts.toBundle());
                    String ok = "已重解析入口并请求启动 " + spec.describe()
                            + " → display " + displayId + "（原缓存入口失效）";
                    BridgeLog.i(ok);
                    return ok;
                } catch (Throwable t2) {
                    BridgeLog.i("重试仍失败 [" + spec.pkg + "]: " + t2);
                }
            }
            String msg = "启动失败 [" + spec.pkg + "]: " + t;
            BridgeLog.i(msg);
            return msg;
        }
    }

    /**
     * 车机模式（SelfTestActivity 收到 {@code --ez isUcarMode true}）下点图标：
     * 直接在主屏把这个 app 打开，不走 SharedPreferences 锁定、也不搬虚拟屏。
     * 目标仍过一遍 {@link TargetCatalog#normalize}，高德手机版会进 UcarMapActivity
     * 并带上车机参数 —— 和「锁定后 AA 里显示」走的是同一套入口，只是不投屏。
     *
     * <p>刻意用副本 normalize，避免改到抽屉列表里那一份 spec。
     */
    public static String openOnMain(Context ctx, TargetSpec spec) {
        if (spec == null || spec.pkg.isEmpty()) {
            return "未配置目标 app";
        }
        TargetSpec t = TargetCatalog.normalize(new TargetSpec(spec));
        Intent it = launchIntent(ctx, t);
        if (it == null) {
            return "找不到启动入口: " + t.pkg;
        }
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (t.hasExtras()) {
            applyExtras(it, t.extras());
        }
        try {
            ctx.startActivity(it);
            String msg = "已打开 " + t.describe()
                    + (t.hasExtras() ? " extras=[" + t.extras() + "]" : "");
            BridgeLog.i(msg);
            return msg;
        } catch (Throwable e) {
            Intent retry = relaunchAfterFailure(ctx, t);
            if (retry != null) {
                try {
                    ctx.startActivity(retry);
                    String ok = "已重解析入口并打开 " + t.describe() + "（原缓存入口失效）";
                    BridgeLog.i(ok);
                    return ok;
                } catch (Throwable e2) {
                    BridgeLog.i("重试仍失败 [" + t.pkg + "]: " + e2);
                }
            }
            String msg = "打开失败 [" + t.pkg + "]: " + e;
            BridgeLog.i(msg);
            return msg;
        }
    }

    /**
     * 车机抽屉模式（ucar）：把目标 app 启动到抽屉当前所在的 display（车机虚拟屏）。
     *
     * <p>和 {@link #openOnMain} 的唯一区别是多带了 {@code setLaunchDisplayId}：抽屉本身
     * 跑在车机那块虚拟屏上，普通 {@code startActivity} 会让 app 落到主屏，车机屏上看不到。
     * 显式指定 display 后 app 与抽屉同屏，返回键回到抽屉。
     *
     * <p>目标 display 承载不了 task（如 Android 16 的 OWN_CONTENT_ONLY 屏）时，
     * {@code setLaunchDisplayId} 会被系统拒绝。捕获后回退到 {@link #openOnMain}，
     * 保证车机抽屉不会因点一下图标就崩掉。
     */
    public static String openOnDisplay(Context ctx, int displayId, TargetSpec spec) {
        if (displayId < 0) {
            return openOnMain(ctx, spec);
        }
        if (spec == null || spec.pkg.isEmpty()) {
            return "未配置目标 app";
        }
        TargetSpec t = TargetCatalog.normalize(new TargetSpec(spec));
        Intent it = launchIntent(ctx, t);
        if (it == null) {
            return "找不到启动入口: " + t.pkg;
        }
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (t.hasExtras()) {
            applyExtras(it, t.extras());
        }
        try {
            ActivityOptions opts = ActivityOptions.makeBasic();
            opts.setLaunchDisplayId(displayId);
            ctx.startActivity(it, opts.toBundle());
            String msg = "已打开 " + t.describe() + " → display " + displayId;
            BridgeLog.i(msg);
            return msg;
        } catch (Throwable e) {
            BridgeLog.i("同屏启动失败(display " + displayId + ")，回退主屏: " + e);
            return openOnMain(ctx, spec);
        }
    }

    /**
     * 把 "[-e|--es] k v  [-ei|--ez] k v" 形式的 extras 转成 Intent.putExtra。
     * 只在 presentation 模式（ctx.startActivity）用到；task 模式由 shell 侧直接拼命令行。
     */
    public static void applyExtras(Intent it, String extras) {
        String[] tok = extras.split("\\s+");
        for (int i = 0; i + 2 < tok.length; ) {
            String flag = tok[i];
            String key = tok[i + 1];
            String val = tok[i + 2];
            if ("--ez".equals(flag) || "-ez".equals(flag)) {
                it.putExtra(key, Boolean.parseBoolean(val));
                i += 3;
            } else if ("--ei".equals(flag) || "-ei".equals(flag)) {
                try {
                    it.putExtra(key, Integer.parseInt(val));
                } catch (NumberFormatException ignored) {
                }
                i += 3;
            } else if ("--es".equals(flag) || "-es".equals(flag)
                    || "-e".equals(flag) || "--es".equals(flag)) {
                it.putExtra(key, val);
                i += 3;
            } else {
                i++;
            }
        }
    }

    /** 供其它模块复用：解析出 am -n 需要的 pkg/类名。 */
    public static String componentOf(Context ctx, TargetSpec spec) {
        return component(ctx, spec);
    }

    /** 构造启动 Intent：显式 Activity 优先，否则用 LAUNCHER 入口。 */
    private static Intent launchIntent(Context ctx, TargetSpec spec) {
        if (spec.hasExplicitActivity()) {
            return new Intent(Intent.ACTION_MAIN)
                    .setComponent(new ComponentName(spec.pkg, spec.activity))
                    .addCategory(Intent.CATEGORY_LAUNCHER);
        }
        return cachedLaunchIntent(ctx, spec.pkg);
    }

    /** 该 task 是否已经位于目标 display 上（避免重复 move-stack 刷屏）。 */
    private static boolean taskOnDisplay(String tid, String displayId) {
        // dumpsys activity displays 里 Task 记录会带 "displayId=" + n
        CommandRunner.Result r = Priv.runLine(
                "dumpsys activity displays | grep -E 'Task.*#" + tid + " '");
        return r.out != null && r.out.contains("displayId=" + displayId);
    }

    /** 从 dumpsys 里找出目标包所有 task 的 id，供 move-stack 搬运。 */
    private static java.util.List<String> findTaskIds(String pkg) {
        java.util.List<String> ids = new java.util.ArrayList<>();
        CommandRunner.Result r = Priv.runLine(
                "dumpsys activity activities | grep 'A=.*:" + pkg + "'");
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("#(\\d+)\\s").matcher(r.out);
        while (m.find()) {
            ids.add(m.group(1));
        }
        return ids;
    }

    /** 把目标解析成 am -n 需要的 pkg/完整类名；解析不出来就走普通启动。 */
    private static String component(Context ctx, TargetSpec spec) {
        if (spec.hasExplicitActivity()) {
            return spec.pkg + "/" + spec.activity;
        }
        Intent it = cachedLaunchIntent(ctx, spec.pkg);
        if (it != null && it.getComponent() != null) {
            return it.getComponent().flattenToString();
        }
        return null;
    }
}
