package com.giga.aabridge.priv;

import android.content.Context;
import android.os.IBinder;
import android.os.Parcel;
import android.view.Surface;

import com.giga.aabridge.core.BridgeLog;
import com.giga.aabridge.core.MirrorHost;

/**
 * app 侧的镜像屏客户端：把一块 Surface 交给 root 进程（{@link MirrorHost}），
 * 让系统把主屏内容镜像到这块 Surface 上。
 *
 * <p>手工 Parcel 协议而不是 AIDL：只有两个调用、四个参数，加 AIDL 反而要在两端各生成
 * Stub/Proxy 还得保证版本一致；直接按 DESCRIPTOR 读写更省事，出错也容易看。
 *
 * <p>服务名带 {@code media.} 前缀的原因见 {@link MirrorHost} 类注释（SELinux 类型匹配）。
 */
public final class MirrorClient {

    private static IBinder svc;

    private MirrorClient() {
    }

    /** 让 root 建一块镜像屏，输出到 {@code out}。返回 displayId，失败 -1。 */
    public static int create(Context ctx, Surface out, int w, int h, int dpi) {
        IBinder b = service();
        if (b == null) {
            BridgeLog.i("镜像服务不可用（root 侧未注册或 SELinux 拒绝）");
            return -1;
        }
        if (out == null || !out.isValid()) {
            BridgeLog.i("镜像建屏跳过：Surface 无效");
            return -1;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(MirrorHost.DESCRIPTOR);
            data.writeInt(w);
            data.writeInt(h);
            data.writeInt(dpi);
            out.writeToParcel(data, 0);
            b.transact(MirrorHost.TX_CREATE, data, reply, 0);
            reply.readException();
            int id = reply.readInt();
            BridgeLog.i("镜像建屏 " + w + "x" + h + " dpi=" + dpi + " → displayId=" + id);
            return id;
        } catch (Throwable t) {
            BridgeLog.i("镜像建屏失败: " + t);
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public static void release(Context ctx) {
        IBinder b = svc;
        if (b == null) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(MirrorHost.DESCRIPTOR);
            b.transact(MirrorHost.TX_RELEASE, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static IBinder service() {
        if (svc != null && svc.isBinderAlive()) {
            return svc;
        }
        svc = null;
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            java.lang.reflect.Method get = sm.getMethod("getService", String.class);
            for (String name : MirrorHost.SERVICES) {
                IBinder b = (IBinder) get.invoke(null, name);
                if (b != null) {
                    svc = b;
                    BridgeLog.i("镜像服务命中: " + name);
                    break;
                }
            }
            if (svc == null) {
                BridgeLog.i("镜像服务全部探测失败（SELinux find 被拒）");
            }
        } catch (Throwable t) {
            BridgeLog.i("取镜像服务失败: " + t);
        }
        return svc;
    }
}
