package com.giga.aabridge.core;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;

import java.nio.ByteBuffer;

/**
 * 把主屏镜像画面等比合成到 AA 宿主的 Surface 上。
 *
 * <p><b>为什么要过一道合成：</b>主屏是 1080×2340（竖屏），AA 画布往往不同比例。
 * AUTO_MIRROR 的虚拟屏会把源画面<b>非等比拉伸</b>到输出尺寸，直接连过去就是压扁变形。
 * 所以 root 先把主屏镜像进一块 Surface，我们再按原始宽高比等比缩放画到画布中间，两侧补黑。
 *
 * <p><b>为什么是 Canvas 而不是 GL：</b>先按常规写了 EGL + SurfaceTexture 的零拷贝版本，
 * 实测 TextureView 的 Surface 能建 EGLSurface，但 <b>AA 宿主给的 Surface 一律
 * {@code eglCreateWindowSurface} 失败（0x3003 BAD_ALLOC）</b>：换 config、去 alpha、放宽
 * 属性都不行，说明那块 Surface 不接受外部 EGL producer。而 {@code lockHardwareCanvas}
 * 是通的，所以退回 Canvas 合成：ImageReader 收帧 → Bitmap → 硬件 Canvas 缩放。
 * 多一次 CPU 拷贝（1080×2340 RGBA 约 10MB/帧），但链路最短、兼容性最好。
 */
public final class ScreenMirror {

    /**
     * 全局只留一个活动实例：同一个 MediaProjection token 上同时挂两块虚拟屏会互相抢帧，
     * 而且自检页和 AA 会话是两条独立路径，谁后启动谁接管输出。
     */
    private static volatile ScreenMirror active;

    private final Context app;
    private final HandlerThread thread = new HandlerThread("aabridge-mirror");
    private Handler handler;

    private ImageReader reader;
    private VirtualDisplay vd;
    private Surface out;
    private int outW = 1, outH = 1;
    private int srcW = 1, srcH = 1;
    private Bitmap frame;
    private volatile boolean live;
    private long lastLogAt;

    public ScreenMirror(Context ctx) {
        app = ctx.getApplicationContext();
    }

    /** 启动镜像：{@code surface} 是 AA 宿主 Surface，{@code sw/sh/dpi} 是手机主屏参数。 */
    public void start(Surface surface, int ow, int oh, int sw, int sh, int dpi) {
        ScreenMirror prev = active;
        if (prev != null && prev != this) {
            prev.stop();
        }
        active = this;
        stop();
        if (surface == null || !surface.isValid()) {
            BridgeLog.i("镜像启动跳过：输出 Surface 无效");
            return;
        }
        this.out = surface;
        this.outW = Math.max(1, ow);
        this.outH = Math.max(1, oh);
        this.srcW = Math.max(1, sw);
        this.srcH = Math.max(1, sh);
        if (!thread.isAlive()) {
            thread.start();
        }
        handler = new Handler(thread.getLooper());
        live = true;
        final int d = dpi;
        handler.post(() -> setup(d));
    }

    public void stop() {
        live = false;
        if (active == this) {
            active = null;
        }
        Handler h = handler;
        if (h == null) {
            return;
        }
        h.post(this::teardown);
    }

    // ------------------------------------------------------------------

    private void setup(int dpi) {
        try {
            if (!live) {
                return;
            }
            MediaProjection proj = MirrorAuth.get();
            if (proj == null) {
                BridgeLog.i("镜像未授权：先在自检页点「授权镜像」"
                        + (MirrorAuth.lastError() == null ? "" : "（" + MirrorAuth.lastError() + "）"));
                return;
            }
            reader = ImageReader.newInstance(srcW, srcH, PixelFormat.RGBA_8888, 3);
            reader.setOnImageAvailableListener(this::onFrame, handler);
            vd = proj.createVirtualDisplay("aabridge-mirror", srcW, srcH, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(), null, handler);
            BridgeLog.i("镜像通道就绪 源 " + srcW + "x" + srcH
                    + " → 画布 " + outW + "x" + outH);
        } catch (Throwable t) {
            BridgeLog.i("镜像初始化失败: " + t);
            teardown();
        }
    }

    private void onFrame(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) {
                return;
            }
            if (!live) {
                return;
            }
            draw(toBitmap(img));
        } catch (Throwable t) {
            BridgeLog.i("镜像绘帧失败: " + t);
        } finally {
            if (img != null) {
                img.close();
            }
        }
    }

    /** Image → 复用 Bitmap（尺寸不变就不重建，避免每帧分配 10MB）。 */
    private Bitmap toBitmap(Image img) {
        Image.Plane[] planes = img.getPlanes();
        ByteBuffer buf = planes[0].getBuffer();
        int rowStride = planes[0].getRowStride();
        int pixelStride = planes[0].getPixelStride();
        int strideW = rowStride / Math.max(1, pixelStride);
        int h = img.getHeight();
        if (frame == null || frame.getWidth() != strideW || frame.getHeight() != h) {
            frame = Bitmap.createBitmap(strideW, h, Bitmap.Config.ARGB_8888);
        }
        buf.rewind();
        frame.copyPixelsFromBuffer(buf);
        return frame;
    }

    private void draw(Bitmap bmp) {
        Canvas cv;
        try {
            cv = out.lockHardwareCanvas();
        } catch (Throwable t) {
            try {
                cv = out.lockCanvas(null);
            } catch (Throwable t2) {
                BridgeLog.i("画布锁定失败: " + t2);
                return;
            }
        }
        try {
            cv.drawColor(Color.BLACK);
            Rect dst = fitCenter(bmp.getWidth(), bmp.getHeight(), outW, outH);
            cv.drawBitmap(bmp, new Rect(0, 0, bmp.getWidth(), bmp.getHeight()), dst, null);
        } finally {
            try {
                out.unlockCanvasAndPost(cv);
            } catch (Throwable t) {
                BridgeLog.i("画布提交失败: " + t);
            }
        }
        long now = System.currentTimeMillis();
        if (now - lastLogAt > 5000) {
            lastLogAt = now;
            BridgeLog.i("镜像出帧中 画布 " + outW + "x" + outH);
        }
    }

    private static Rect fitCenter(int sw, int sh, int dw, int dh) {
        if (sw <= 0 || sh <= 0) {
            return new Rect(0, 0, dw, dh);
        }
        double srcRatio = (double) sw / sh;
        double dstRatio = (double) dw / dh;
        int w, h;
        if (srcRatio > dstRatio) {
            w = dw;
            h = (int) Math.round(dw / srcRatio);
        } else {
            h = dh;
            w = (int) Math.round(dh * srcRatio);
        }
        int left = (dw - w) / 2;
        int top = (dh - h) / 2;
        return new Rect(left, top, left + w, top + h);
    }

    private void teardown() {
        try {
            if (vd != null) {
                vd.release();
                vd = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (reader != null) {
                reader.setOnImageAvailableListener(null, null);
                reader.close();
                reader = null;
            }
        } catch (Throwable ignored) {
        }
        frame = null;
    }
}
