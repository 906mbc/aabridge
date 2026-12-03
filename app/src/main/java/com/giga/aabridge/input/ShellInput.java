package com.giga.aabridge.input;

import android.content.Context;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.view.Display;

import com.giga.aabridge.core.BridgeLog;
import com.giga.aabridge.priv.CommandRunner;
import com.giga.aabridge.priv.Priv;

/**
 * 跨进程触摸回注。
 *
 * <p><b>为什么注入目标是主屏(display 0)而不是虚拟屏：</b>实测高德车机版（飞屏版）把
 * 真正可触摸的 {@code MainMapActivity} 固定在主屏 0，往虚拟屏只投影一个
 * {@code NOT_TOUCHABLE} 的 PRESENTATION 窗口（纯渲染）。所以把触摸注入虚拟屏没有任何
 * 窗口能接收；必须注入主屏上那个可触摸的窗口。已实测：向 display 0 注入 swipe/tap
 * 能让高德地图平移。
 *
 * <p>坐标映射：AA 宿主 Surface（= 虚拟屏）像素 → 主屏像素，按比例线性缩放。
 * 手机在车里多为横屏，横屏时主屏与虚拟屏宽高比接近，映射基本 1:1；纵屏时拖动方向正确、
 * 点击位置会按比例偏移。
 *
 * <p>拖动/缩放维护一个「当前手指位置」状态，使连续手势在主屏上平滑累积。
 * 方向约定为「跟手」（手指往哪走，注入往哪走），若实测反向，把 {@code +} 改成 {@code -} 即可。
 */
public final class ShellInput implements InputChannel {

    /** 注入目标：主屏。高德交互窗口恒在主屏（见类注释）。 */
    private static final int TARGET_DISPLAY = Display.DEFAULT_DISPLAY;

    private final Context app;
    private int vw = 1, vh = 1;   // AA 宿主 Surface / 虚拟屏尺寸（坐标来源空间）
    private int dw = 1, dh = 1;   // 主屏尺寸（注入目标空间）
    private float curX = -1, curY = -1; // 当前「手指」位置（主屏坐标）
    private boolean failureLogged;

    /** 画面是否等比居中（镜像模式）：是则先扣掉黑边、再按内容区缩放。 */
    private boolean fit;
    private float offX, offY, cw = 1, ch = 1;

    public ShellInput(Context ctx) {
        app = ctx.getApplicationContext();
    }

    /**
     * 切换坐标映射模型。
     *
     * <p>{@code false}（飞屏/搬屏）：目标把画面拉伸填满整块画布，画布坐标直接按比例映射到主屏。
     * <p>{@code true}（镜像）：画面等比居中、两侧留黑边，必须先把黑边偏移扣掉再映射，
     * 否则越靠边缘点击越偏。
     */
    public void setFit(boolean on) {
        fit = on;
        updateFit();
    }

    private void updateFit() {
        if (!fit) {
            offX = 0;
            offY = 0;
            cw = vw;
            ch = vh;
            return;
        }
        double srcRatio = (double) dw / dh;
        double dstRatio = (double) vw / vh;
        if (srcRatio > dstRatio) {
            cw = vw;
            ch = (float) (vw / srcRatio);
        } else {
            ch = vh;
            cw = (float) (vh * srcRatio);
        }
        offX = (vw - cw) / 2f;
        offY = (vh - ch) / 2f;
    }

    @Override
    public void attach(int displayId, int width, int height) {
        this.vw = Math.max(1, width);
        this.vh = Math.max(1, height);
        this.curX = -1;
        this.curY = -1;
        this.failureLogged = false;
        readTargetSize();
        updateFit();
        BridgeLog.i("触摸通道就绪 AA画布=" + vw + "x" + vh + " → 注入主屏 display="
                + TARGET_DISPLAY + " " + dw + "x" + dh + " runner=" + Priv.runner().name());
    }

    private void readTargetSize() {
        try {
            DisplayManager dm = (DisplayManager) app.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm == null ? null : dm.getDisplay(TARGET_DISPLAY);
            if (d != null) {
                Point p = new Point();
                d.getRealSize(p);
                if (p.x > 0 && p.y > 0) {
                    dw = p.x;
                    dh = p.y;
                    return;
                }
            }
        } catch (Throwable t) {
            BridgeLog.i("读取主屏尺寸失败，用画布尺寸兜底: " + t);
        }
        dw = vw;
        dh = vh;
    }

    @Override
    public void detach() {
        curX = -1;
    }

    @Override
    public void onClick(float x, float y) {
        int sx = mapX(x);
        int sy = mapY(y);
        BridgeLog.i("宿主点击 (AA " + r(x) + "," + r(y) + " → 主屏 " + sx + "," + sy + ") 注入 tap");
        run("tap", String.valueOf(sx), String.valueOf(sy));
    }

    @Override
    public void onScroll(float distanceX, float distanceY) {
        ensureCur();
        float nx = clamp(curX + distanceX * (float) dw / cw, dw);
        float ny = clamp(curY + distanceY * (float) dh / ch, dh);
        BridgeLog.i("宿主 scroll d=(" + r(distanceX) + "," + r(distanceY)
                + ") 指 (" + r(curX) + "," + r(curY) + ")->(" + r(nx) + "," + r(ny) + ")");
        run("swipe", i(curX), i(curY), i(nx), i(ny), "60");
        curX = nx;
        curY = ny;
    }

    @Override
    public void onFling(float velocityX, float velocityY) {
        ensureCur();
        float k = 0.4f; // 速度(px/s) -> 位移(px) 的粗略系数
        float nx = clamp(curX + velocityX * k * (float) dw / vw, dw);
        float ny = clamp(curY + velocityY * k * (float) dh / vh, dh);
        BridgeLog.i("宿主 fling v=(" + r(velocityX) + "," + r(velocityY)
                + ") 指 (" + r(curX) + "," + r(curY) + ")->(" + r(nx) + "," + r(ny) + ")");
        run("swipe", i(curX), i(curY), i(nx), i(ny), "120");
        curX = nx;
        curY = ny;
    }

    @Override
    public void onScale(float focusX, float focusY, float scaleFactor) {
        // 双指缩放：以焦点为中心，左右两指同时向外(放大)/向内(缩小)移动。
        int fx = mapX(focusX);
        int fy = mapY(focusY);
        float base = Math.min(dw, dh) * 0.18f;
        float d1 = clamp(base * scaleFactor, 20f, Math.min(dw, dh) * 0.45f);
        BridgeLog.i("宿主 scale focus=(AA " + r(focusX) + "," + r(focusY) + " → 主屏 " + fx + "," + fy
                + ") f=" + scaleFactor + " 双指半距 (" + r(base) + "->" + r(d1) + ")");
        run("swipe",
                String.valueOf((int) (fx - base)), String.valueOf(fy),
                String.valueOf((int) (fx - d1)), String.valueOf(fy), "120",
                String.valueOf((int) (fx + base)), String.valueOf(fy),
                String.valueOf((int) (fx + d1)), String.valueOf(fy));
    }

    private int mapX(float x) {
        return (int) clamp((x - offX) * (float) dw / cw, dw);
    }

    private int mapY(float y) {
        return (int) clamp((y - offY) * (float) dh / ch, dh);
    }

    private void ensureCur() {
        if (curX < 0) {
            curX = dw / 2f;
            curY = dh / 2f;
        }
    }

    private static float clamp(float v, int max) {
        if (v < 0) return 0;
        if (v > max) return max;
        return v;
    }

    private static float clamp(float v, float lo, float hi) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }

    private static String r(float v) {
        return String.valueOf(Math.round(v));
    }

    private static String i(float v) {
        return String.valueOf(Math.round(v));
    }

    private void run(String... args) {
        String[] cmd = new String[args.length + 3];
        cmd[0] = "input";
        cmd[1] = "-d";
        cmd[2] = String.valueOf(TARGET_DISPLAY);
        System.arraycopy(args, 0, cmd, 3, args.length);
        CommandRunner.Result res = Priv.run(cmd);
        if (!res.ok() && !failureLogged) {
            failureLogged = true;
            BridgeLog.i("触摸注入失败（KernelSU 授权 input 了吗？）: " + res.brief());
        }
    }
}
