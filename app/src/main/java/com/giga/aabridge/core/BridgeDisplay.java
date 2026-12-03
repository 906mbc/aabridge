package com.giga.aabridge.core;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.view.Display;
import android.view.Surface;

import com.giga.aabridge.priv.Priv;

/**
 * 显示核心：把一块宿主给的 Surface 变成一块虚拟显示屏。
 *
 * <p>两个 flag 管的是两件事，缺一不可：
 * <ul>
 *   <li>{@code PUBLIC}：别的 app 的窗口能不能放到这块屏上。
 *       播放器版没设它（私有屏），所以只有自己的 View 能显示。</li>
 *   <li>{@code OWN_CONTENT_ONLY}：不自动镜像主屏。Android 14+ 把「不带这个 flag
 *       的虚拟屏」一律判定为 screen sharing，要求 ADD_MIRROR_DISPLAY /
 *       CAPTURE_VIDEO_OUTPUT 或 MediaProjection token，普通 app 拿不到，
 *       createVirtualDisplay 直接抛 SecurityException。</li>
 * </ul>
 * 两者同时设置 = 一块「对外可见、但内容由我们指定」的虚拟屏，正是跨进程投屏需要的。
 *
 * <p>第三个 flag {@code PRESENTATION} 是给「自带副屏渲染」的底包用的（例如高德飞屏版）：
 * 它们通过 {@code DisplayManager.getDisplays(DISPLAY_CATEGORY_PRESENTATION)} 找副屏，
 * 找到后直接把地图像素写进副屏 Surface，根本不移动自己的 Activity。
 * 对普通 app 这个 flag 无副作用，所以默认开启；需要纯 task 模式时可 {@link #setPresentation(boolean)}。
 *
 * <p>输出的 Surface 由调用方持有（AA 宿主给的 Surface，或自检页 TextureView 的 Surface），
 * 本类只负责 VirtualDisplay 的生命周期，不 release 那个 Surface。
 *
 * <p><b>输入视口：</b>App 自建虚拟屏默认 {@code touch NONE}，不在 {@code dumpsys input} 的
 * Viewport 列表里，{@code input -d <本屏>} 的事件会被输入分发器丢弃。要让它可触摸，必须在该
 * display 上注册一个手势监视器（monitorGestureInput）以强制生成输入视口。而该调用需要
 * {@code MONITOR_INPUT}（签名权限），普通 app 无论怎么放行 hidden API 都拿不到、{@code pm grant}
 * 也拒绝。因此改为由 root 跑一个常驻的 {@link RootGateway}（app_process）来建视口，
 * 桥 app 再用 root 的 {@code input -d} 注入触摸即可。
 */
public final class BridgeDisplay {

    private final Context app;
    private VirtualDisplay vd;
    private int displayId = Display.INVALID_DISPLAY;
    private boolean presentation = true;
    private boolean ownContent = true;
    private boolean trusted;
    /** 当前已为之启动 root 视口守护的 displayId；INVALID 表示未启动。 */
    private int helperDisplay = Display.INVALID_DISPLAY;

    public BridgeDisplay(Context ctx) {
        app = ctx.getApplicationContext();
    }

    /** 关掉后虚拟屏不再出现在 getDisplays(PRESENTATION) 里，用于对比两种上屏方式。 */
    public BridgeDisplay setPresentation(boolean on) {
        presentation = on;
        return this;
    }

    /**
     * 是否独占内容（OWN_CONTENT_ONLY）。
     *
     * <p><b>这个 flag 决定虚拟屏能不能承载 Activity：</b>系统里
     * {@code canHostTasks = (flags & OWN_CONTENT_ONLY) == 0}，带了这个 flag 的屏
     * task 一律被拒（Activity 会落回主屏）。所以「把目标 app 整个搬上虚拟屏」必须关掉它，
     * 这样虚拟屏就是一块真正可承载窗口的副屏，目标 app 在里面按自己的横/竖屏布局完整渲染，
     * 搜索栏、快捷入口这些 UI 一个都不会少。
     */
    public BridgeDisplay setOwnContent(boolean on) {
        ownContent = on;
        return this;
    }

    /** 标记为可信副屏：只有 trusted display 才允许承载 activity task。 */
    public BridgeDisplay setTrusted(boolean on) {
        trusted = on;
        return this;
    }

    /** @return 虚拟屏的 displayId，供 ActivityOptions.setLaunchDisplayId 使用 */
    public int attach(Surface out, int width, int height, int dpi) {
        detach();
        int w = Math.max(320, width);
        int h = Math.max(240, height);
        int d = dpi > 0 ? dpi : 160;
        DisplayManager dm = (DisplayManager) app.getSystemService(Context.DISPLAY_SERVICE);
        int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC;
        if (ownContent) {
            flags |= DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
        }
        if (presentation) {
            flags |= DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION;
        }
        if (trusted) {
            // VIRTUAL_DISPLAY_FLAG_TRUSTED（@hide，值为 1<<10）：可信副屏。
            // WindowManager 只让 trusted display 承载 activity task。配合 OWN_CONTENT_ONLY
            // （免掉 Android 14+ 的「screen sharing 需录屏权限」检查），就能在不申请
            // MediaProjection 的前提下建出一块能跑完整界面的屏 —— 全程零录制、零编码。
            flags |= 1 << 10;
        }
        vd = dm.createVirtualDisplay("aabridge", w, h, d, out, flags);
        if (vd == null || vd.getDisplay() == null) {
            throw new IllegalStateException("createVirtualDisplay 返回 null");
        }
        displayId = vd.getDisplay().getDisplayId();
        BridgeLog.i("虚拟屏建立 id=" + displayId + " " + w + "x" + h
                + " dpi=" + d + " flags=PUBLIC"
                + (ownContent ? "|OWN_CONTENT_ONLY" : "|SUPPORTS_TOUCH(可承载 task)")
                + (presentation ? "|PRESENTATION" : ""));
        // 补输入视口：由 root 常驻进程建 monitorGestureInput，之后 input -d 才能送达高德。
        startRootViewport(displayId);
        return displayId;
    }

    public int displayId() {
        return displayId;
    }

    public boolean attached() {
        return vd != null;
    }

    public void detach() {
        stopRootViewport();
        if (vd != null) {
            try {
                vd.release();
            } catch (Throwable ignored) {
            }
            vd = null;
        }
        displayId = Display.INVALID_DISPLAY;
    }

    // ------------------------------------------------------------------
    // root 输入视口：以 root 跑 RootGateway（app_process），为该 display 注册手势监视器。
    // ------------------------------------------------------------------

    private void startRootViewport(int displayId) {
        helperDisplay = displayId;
        String apk = app.getPackageCodePath();
        // 清掉可能残留的旧守护，避免多个 monitor 占着不同/同名 display。
        Priv.runLine("pkill -f com.giga.aabridge.core.RootGateway 2>/dev/null");
        // 用 app_process 以 root 跑 RootGateway，常驻；输出重定向到文件便于排查。
        // ANDROID_ROOT/ANDROID_DATA 显式给出，避免某些 su 环境缺省导致 app_process 起不来。
        String env = "ANDROID_ROOT=/system ANDROID_DATA=/data CLASSPATH=" + apk;
        String line = env + " app_process /system/bin com.giga.aabridge.core.RootGateway "
                + displayId + " </dev/null >/data/local/tmp/aabridge_rootgw.log 2>&1 &";
        Priv.runLine(line);
        BridgeLog.i("已启动 root 输入视口守护（display=" + displayId
                + "），日志 /data/local/tmp/aabridge_rootgw.log");
    }

    private void stopRootViewport() {
        if (helperDisplay == Display.INVALID_DISPLAY) {
            return;
        }
        helperDisplay = Display.INVALID_DISPLAY;
        Priv.runLine("pkill -f com.giga.aabridge.core.RootGateway 2>/dev/null");
    }
}
