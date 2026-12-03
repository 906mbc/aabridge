package com.giga.aabridge.core;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.Looper;

import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;

/**
 * 探针：验证 root 进程能否建一块 AUTO_MIRROR 虚拟屏并拿到主屏画面。
 *
 * <p>这是「root 镜像主屏」方案的第一道门槛，也是最不确定的一环：
 * {@code DisplayManager.createVirtualDisplay} 对 AUTO_MIRROR 会检查调用方的
 * ADD_MIRROR_DISPLAY / CAPTURE_VIDEO_OUTPUT（signature 级，普通 app 拿不到），
 * 但系统权限检查对 uid 0 直接放行，所以以 root 跑 app_process 应该能过。
 *
 * <p>同时这里还要解决「root 进程没有 Context」的问题：用 {@code ActivityThread.systemMain()}
 * 拿 system context，再用它取 DisplayManager。这一步如果被 SELinux 或 hidden API 拦，
 * 就得退回直接反射 {@code DisplayManagerGlobal} + 手造 IVirtualDisplayCallback。
 *
 * <p>用法（root）：
 * <pre>
 *   CLASSPATH=/data/app/.../base.apk app_process /system/bin \
 *       com.giga.aabridge.core.MirrorProbe 360 780 /data/local/tmp/probe.png
 * </pre>
 * 输出：日志走 stdout，抓到的首帧存成 PNG，用来肉眼确认「确实是主屏画面」。
 */
public final class MirrorProbe {

    public static void main(String[] args) {
        int w = arg(args, 0, 360);
        int h = arg(args, 1, 780);
        String out = args != null && args.length > 2 ? args[2] : "/data/local/tmp/probe.png";

        Looper.prepare();
        ImageReader reader = null;
        VirtualDisplay vd = null;
        try {
            Context ctx = systemContext();
            System.out.println("PROBE context=" + ctx);

            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) {
                System.out.println("PROBE 拿不到 DisplayManager");
                return;
            }

            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC;
            vd = dm.createVirtualDisplay("aabridge-probe", w, h, 160,
                    reader.getSurface(), flags);
            if (vd == null || vd.getDisplay() == null) {
                System.out.println("PROBE createVirtualDisplay 返回 null");
                return;
            }
            System.out.println("PROBE 虚拟屏建立 id=" + vd.getDisplay().getDisplayId()
                    + " " + w + "x" + h + " flags=AUTO_MIRROR|PUBLIC");

            final VirtualDisplay fvd = vd;
            final ImageReader fr = reader;
            final String fout = out;
            final int fw = w, fh = h;
            fr.setOnImageAvailableListener(r -> {
                Image img = null;
                try {
                    img = r.acquireLatestImage();
                    if (img == null) {
                        return;
                    }
                    Bitmap bmp = toBitmap(img, fw, fh);
                    try (FileOutputStream fos = new FileOutputStream(fout)) {
                        bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
                    }
                    System.out.println("PROBE 首帧已保存 " + fout + " " + bmp.getWidth() + "x" + bmp.getHeight());
                } catch (Throwable t) {
                    System.out.println("PROBE 存帧失败: " + t);
                } finally {
                    if (img != null) {
                        img.close();
                    }
                }
                // 一帧就够了，退出让上层判断结果。
                fvd.release();
                fr.close();
                System.out.println("PROBE done");
                System.exit(0);
            }, new Handler(Looper.myLooper()));

            System.out.println("PROBE 等待首帧…");
            Looper.loop();
        } catch (Throwable t) {
            System.out.println("PROBE 失败: " + t);
            t.printStackTrace();
            if (vd != null) {
                vd.release();
            }
            if (reader != null) {
                reader.close();
            }
        }
    }

    /** app_process 里没有 Context，用 systemMain 拿 system context（root 下可用）。 */
    private static Context systemContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Method systemMain = at.getDeclaredMethod("systemMain");
        systemMain.setAccessible(true);
        Object thread = systemMain.invoke(null);
        Method getSystemContext = at.getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        return (Context) getSystemContext.invoke(thread);
    }

    private static Bitmap toBitmap(Image img, int w, int h) {
        Image.Plane[] planes = img.getPlanes();
        ByteBuffer buf = planes[0].getBuffer();
        int rowStride = planes[0].getRowStride();
        int pixelStride = planes[0].getPixelStride();
        // rowStride 可能带 padding，按实际 stride 建位图再裁掉右侧多余列。
        int strideW = rowStride / Math.max(1, pixelStride);
        Bitmap raw = Bitmap.createBitmap(strideW, h, Bitmap.Config.ARGB_8888);
        raw.copyPixelsFromBuffer(buf);
        if (strideW == w) {
            return raw;
        }
        Bitmap cut = Bitmap.createBitmap(raw, 0, 0, Math.min(w, strideW), h);
        raw.recycle();
        return cut;
    }

    private static int arg(String[] args, int i, int def) {
        try {
            return Integer.parseInt(args[i].trim());
        } catch (Throwable t) {
            return def;
        }
    }
}
