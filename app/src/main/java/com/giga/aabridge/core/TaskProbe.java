package com.giga.aabridge.core;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;

/**
 * 探针：以特权身份（shell）建一块<b>能承载 activity task</b> 的虚拟屏，把目标 app 搬上去，
 * 再把这块屏的真实画面存成 PNG —— 一次验证「建屏 / 承载 task / 完整界面」三件事。
 *
 * <p>两道坎，见 {@link #main} 注释：权限（TRUSTED + CAPTURE_VIDEO_OUTPUT）与包名校验。
 *
 * <p>用法（shell 身份）：
 * <pre>
 * CLASSPATH=/data/local/tmp/tp.apk app_process /system/bin \
 *     com.giga.aabridge.core.TaskProbe 1280 720 160 3 com.android.shell "" 0
 * </pre>
 * 参数：w h dpi flagMode pkg component dumpDelaySeconds
 */
public final class TaskProbe {

    /** VIRTUAL_DISPLAY_FLAG_TRUSTED，@hide，值 1<<10。 */
    private static final int FLAG_TRUSTED = 1 << 10;

    public static void main(String[] args) {
        Looper.prepare();
        int w = args.length > 0 ? parseInt(args[0], 1280) : 1280;
        int h = args.length > 1 ? parseInt(args[1], 720) : 720;
        int dpi = args.length > 2 ? parseInt(args[2], 160) : 160;
        int mode = args.length > 3 ? parseInt(args[3], 1) : 1;
        String pkg = args.length > 4 && !args[4].isEmpty() ? args[4] : "com.android.shell";
        String comp = args.length > 5 ? args[5] : "";
        int delay = args.length > 6 ? parseInt(args[6], 12) : 12;

        int flags;
        switch (mode) {
            case 1:
                flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                        | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                        | FLAG_TRUSTED;
                break;
            case 3:
                flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | FLAG_TRUSTED;
                break;
            case 2:
            default:
                flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC;
                break;
        }
        System.out.println("TASKPROBE mode=" + mode + " flags=0x" + Integer.toHexString(flags)
                + " " + w + "x" + h + " dpi=" + dpi + " uid=" + android.os.Process.myUid()
                + " pkg=" + pkg + " comp=" + comp);
        try {
            Context base = systemContext();
            Context renamed = new ContextWrapper(base) {
                @Override
                public String getPackageName() {
                    return pkg;
                }
            };
            Constructor<DisplayManager> ctor =
                    DisplayManager.class.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            DisplayManager dm = ctor.newInstance(renamed);

            HandlerThread ht = new HandlerThread("probe-gl");
            ht.start();
            Handler bg = new Handler(ht.getLooper());
            final ImageReader reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
            VirtualDisplay vd = dm.createVirtualDisplay(
                    "aabridge-task", w, h, dpi, reader.getSurface(), flags);
            if (vd == null || vd.getDisplay() == null) {
                System.out.println("TASKPROBE 建屏返回 null");
                return;
            }
            final int id = vd.getDisplay().getDisplayId();
            System.out.println("TASKPROBE display=" + id);
            System.out.println("TASKPROBE READY");

            if (!comp.isEmpty()) {
                String[] cmd = {"am", "start", "--display", String.valueOf(id), "-n", comp};
                Process p = Runtime.getRuntime().exec(cmd);
                System.out.println("TASKPROBE am start code=" + p.waitFor());
            }

            if (delay > 0) {
                bg.postDelayed(() -> dump(reader, id), delay * 1000L);
            }
            Looper.loop();
        } catch (Throwable t) {
            System.out.println("TASKPROBE 失败: " + t);
            t.printStackTrace();
        }
    }

    /** 把该屏最新一帧写成 PNG，用来肉眼确认「界面是否完整」。 */
    private static void dump(ImageReader reader, int displayId) {
        try {
            Image img = reader.acquireLatestImage();
            if (img == null) {
                System.out.println("TASKPROBE dump 没有帧");
                return;
            }
            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int w = img.getWidth();
            int h = img.getHeight();
            int rowPadding = rowStride - pixelStride * w;
            Bitmap bmp = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888);
            bmp.copyPixelsFromBuffer(buf);
            Bitmap out = Bitmap.createBitmap(bmp, 0, 0, w, h);
            img.close();
            String path = "/data/local/tmp/shot" + displayId + ".png";
            try (FileOutputStream fos = new FileOutputStream(path)) {
                out.compress(Bitmap.CompressFormat.PNG, 100, fos);
            }
            System.out.println("TASKPROBE 画面已存 " + path + " " + w + "x" + h);
        } catch (Throwable t) {
            System.out.println("TASKPROBE dump 失败: " + t);
        }
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    /** app_process 里没有 Context，用 ActivityThread.systemMain 拿 system context。 */
    private static Context systemContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Method systemMain = at.getDeclaredMethod("systemMain");
        systemMain.setAccessible(true);
        Object thread = systemMain.invoke(null);
        Method getSystemContext = at.getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        return (Context) getSystemContext.invoke(thread);
    }

    private TaskProbe() {
    }
}
