package com.giga.aabridge.core;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Binder;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.view.Surface;

import java.lang.reflect.Method;

/**
 * root 侧的镜像屏宿主：把主屏（display 0）镜像到调用方给的一块 Surface 上。
 *
 * <p><b>为什么非要单开一个 root 进程：</b>{@code DisplayManager.createVirtualDisplay} 对
 * AUTO_MIRROR 会检查调用方是否有 ADD_MIRROR_DISPLAY / CAPTURE_VIDEO_OUTPUT（signature 级），
 * 普通 app 拿不到；而系统权限检查对 uid 0 直接放行。
 *
 * <p><b>服务名为什么要带 {@code media.} 前缀：</b>用 {@code ServiceManager.addService} 注册
 * 自定义 binder 服务是唯一能把 Surface 传进 root 进程的通道（Surface 序列化写的是底层
 * GraphicBufferProducer 的 binder 引用，只有 binder 事务能跨进程重建它）。但服务名会决定
 * SELinux 类型：裸名字落在 {@code default_android_service}，{@code untrusted_app} 没有
 * find 权限，app 侧 {@code getService} 恒返回 null。套上 {@code media.} 前缀后服务归入
 * {@code media_service}（service_contexts 是按前缀匹配的），而 app 本来就要访问媒体框架，
 * 对该类型有 find 权限。
 *
 * <p>协议：
 * <pre>
 *   TX_CREATE  : int w, int h, int dpi, Surface out  →  int displayId（失败 -1）
 *   TX_RELEASE : 无参数                              →  void
 * </pre>
 */
public final class MirrorHost {

    /**
     * 同一份 binder 用多个前缀名注册：服务名决定 SELinux 类型，而 untrusted_app 只对
     * 少数类型有 find 权限。app 侧按顺序探测，谁通就用谁 —— 免得到处试一次编译一次。
     */
    public static final String[] SERVICES = {
            "display.aabridge_mirror",
            "media.aabridge_mirror",
            "activity.aabridge_mirror",
            "aabridge_mirror",
    };
    public static final String DESCRIPTOR = "com.giga.aabridge.IMirror";
    public static final int TX_CREATE = 1;
    public static final int TX_RELEASE = 2;

    /** system context 只初始化一次；Binder 线程里不能再调 systemMain。 */
    private static Context appCtx;
    private static VirtualDisplay vd;

    private MirrorHost() {
    }

    public static void main(String[] args) {
        Looper.prepare();
        try {
            appCtx = systemContext();
            System.out.println("MIRROR_HOST context=" + appCtx);
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method add = sm.getMethod("addService", String.class, IBinder.class);
            Host host = new Host();
            for (String name : SERVICES) {
                try {
                    add.invoke(null, name, host);
                    System.out.println("MIRROR_HOST 已注册服务 " + name);
                } catch (Throwable t) {
                    System.out.println("MIRROR_HOST 注册失败 " + name + " : " + t);
                }
            }
            Looper.loop();
        } catch (Throwable t) {
            System.out.println("MIRROR_HOST 启动失败: " + t);
            t.printStackTrace();
        }
    }

    /** app_process 里没有 Context，用系统主线程的 system context（root 下可用）。 */
    private static Context systemContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Method systemMain = at.getDeclaredMethod("systemMain");
        systemMain.setAccessible(true);
        Object thread = systemMain.invoke(null);
        Method getSystemContext = at.getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        return (Context) getSystemContext.invoke(thread);
    }

    private static final class Host extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            try {
                data.enforceInterface(DESCRIPTOR);
                if (code == TX_CREATE) {
                    int w = data.readInt();
                    int h = data.readInt();
                    int dpi = data.readInt();
                    Surface out = Surface.CREATOR.createFromParcel(data);
                    int id = create(w, h, dpi, out);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeInt(id);
                    }
                    return true;
                }
                if (code == TX_RELEASE) {
                    release();
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    return true;
                }
            } catch (Throwable t) {
                System.out.println("MIRROR_HOST transact 失败 code=" + code + " : " + t);
                t.printStackTrace();
            }
            return false;
        }
    }

    private static synchronized int create(int w, int h, int dpi, Surface out) {
        try {
            if (appCtx == null) {
                appCtx = systemContext();
            }
            release();
            DisplayManager dm = (DisplayManager) appCtx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) {
                System.out.println("MIRROR_HOST 拿不到 DisplayManager");
                return -1;
            }
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC;
            vd = dm.createVirtualDisplay("aabridge-mirror", w, h, dpi, out, flags);
            if (vd == null || vd.getDisplay() == null) {
                System.out.println("MIRROR_HOST createVirtualDisplay 返回 null");
                return -1;
            }
            int id = vd.getDisplay().getDisplayId();
            System.out.println("MIRROR_HOST 镜像屏建立 id=" + id + " " + w + "x" + h + " dpi=" + dpi);
            return id;
        } catch (Throwable t) {
            System.out.println("MIRROR_HOST 建屏失败: " + t);
            t.printStackTrace();
            return -1;
        }
    }

    private static synchronized void release() {
        if (vd == null) {
            return;
        }
        try {
            vd.release();
            System.out.println("MIRROR_HOST 镜像屏已释放");
        } catch (Throwable ignored) {
        }
        vd = null;
    }
}
