package com.giga.aabridge.priv;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;

import com.giga.aabridge.core.BridgeLog;

import rikka.shizuku.Shizuku;

/**
 * app 侧的 Shizuku 通道：把 AA 的 Surface 交给跑在 shell 身份下的 {@link TaskUserService}。
 *
 * <p>为什么非要用 Shizuku：{@code ADD_TRUSTED_DISPLAY} 是 signature 权限，普通 app 建不出
 * 「可承载 Activity」的虚拟屏（见 {@link TaskUserService} 的类注释）。而 Surface 只能靠
 * binder 传，SELinux 又不让 untrusted_app 找到别人注册的服务 —— Shizuku 的 UserService
 * 恰好用一条现成的 binder 把两边接起来，Surface 直接作为 Parcelable 过河。
 */
public final class ShizukuBridge {

    /** 权限请求的 requestCode，Activity 里复用同一个值。 */
    public static final int REQ_PERMISSION = 0x5A17;

    private static volatile ITaskService service;
    private static volatile boolean binding;
    /** 正在绑定时进来的回调要排队；直接丢掉会让建屏永远不发生（预热与首次建屏并发时必现）。 */
    private static final java.util.List<Runnable> pendingDones = new java.util.ArrayList<>();

    private ShizukuBridge() {
    }

    public static boolean ready() {
        return service != null;
    }

    /** Shizuku 本体是否活着（用户启动过服务）。 */
    public static boolean alive() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean granted() {
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 弹 Shizuku 授权框（必须在 Activity 里调，结果走 onRequestPermissionsResult）。 */
    public static void requestPermission() {
        try {
            Shizuku.requestPermission(REQ_PERMISSION);
        } catch (Throwable t) {
            BridgeLog.i("请求 Shizuku 授权失败: " + t);
        }
    }

    /**
     * 绑定 UserService；已绑好则直接回调。
     *
     * @param done 绑定完成（成功或失败）后回调，调用方在里面检查 {@link #ready()}
     */
    public static void ensure(Context ctx, Runnable done) {
        if (service != null) {
            done.run();
            return;
        }
        if (!alive()) {
            BridgeLog.i("Shizuku 服务未运行：请在 Shizuku 里启动一次（无线调试或 root）");
            done.run();
            return;
        }
        if (!granted()) {
            BridgeLog.i("Shizuku 未授权给本应用");
            requestPermission();
            done.run();
            return;
        }
        if (binding) {
            // 预热和首次建屏会并发：先把回调排队，等 onServiceConnected 一起放行，
            // 不能像以前那样直接丢弃 —— 丢了这次建屏就永远不发生。
            synchronized (pendingDones) {
                pendingDones.add(done);
            }
            return;
        }
        binding = true;
        try {
            Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                    new ComponentName(ctx.getPackageName(), TaskUserService.class.getName()))
                    .daemon(false)
                    .processNameSuffix("task")
                    .debuggable(false)
                    .version(1);
            Shizuku.bindUserService(args, new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder binder) {
                    service = ITaskService.Stub.asInterface(binder);
                    binding = false;
                    BridgeLog.i("Shizuku 建屏服务已连接");
                    done.run();
                    // 放行绑定期间排队的回调（首次建屏就在这里）。
                    java.util.List<Runnable> queued;
                    synchronized (pendingDones) {
                        queued = new java.util.ArrayList<>(pendingDones);
                        pendingDones.clear();
                    }
                    for (Runnable r : queued) {
                        r.run();
                    }
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    service = null;
                    binding = false;
                    BridgeLog.i("Shizuku 建屏服务断开");
                }
            });
        } catch (Throwable t) {
            binding = false;
            BridgeLog.i("绑定 Shizuku 服务失败: " + t);
            done.run();
        }
    }

    // ------------------------------------------------------------------
    // 转发：全部在 shell 进程执行
    // ------------------------------------------------------------------

    public static int create(android.view.Surface out, int w, int h, int dpi) {
        ITaskService s = service;
        if (s == null) {
            return -1;
        }
        try {
            return s.create(out, w, h, dpi);
        } catch (Throwable t) {
            BridgeLog.i("建屏调用失败: " + t);
            return -1;
        }
    }

    /**
     * 自适应 AA 的布局变化：把新几何（必要时带新 Surface）交给 shell 侧调整虚拟屏。
     *
     * @return displayId，失败 -1（调用方据此退回重建）
     */
    public static int resize(android.view.Surface out, int w, int h, int dpi) {
        ITaskService s = service;
        if (s == null) {
            return -1;
        }
        try {
            return s.resize(out, w, h, dpi);
        } catch (Throwable t) {
            BridgeLog.i("自适应调用失败: " + t);
            return -1;
        }
    }

    public static void launch(String component, String extras) {
        ITaskService s = service;
        if (s == null) {
            return;
        }
        try {
            s.launch(component, extras == null ? "" : extras);
        } catch (Throwable t) {
            BridgeLog.i("搬屏调用失败: " + t);
        }
    }

    /** AIDL 方法都抛 RemoteException，Consumer 接不住，自定义一个允许抛的接口。 */
    private interface Call {
        void run(ITaskService s) throws Exception;
    }

    /** 统一转发：service 空或 binder 抛错都当失败，不让触摸回调把 AA 线程带崩。 */
    private static boolean call(Call op) {
        ITaskService s = service;
        if (s == null) {
            return false;
        }
        try {
            op.run(s);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean tap(float x, float y) {
        return call(s -> s.tap(x, y));
    }

    public static boolean down(float x, float y) {
        return call(s -> s.down(x, y));
    }

    public static boolean move(float x, float y) {
        return call(s -> s.move(x, y));
    }

    public static boolean up() {
        return call(s -> s.up());
    }

    public static boolean down2(float x1, float y1, float x2, float y2) {
        return call(s -> s.down2(x1, y1, x2, y2));
    }

    public static boolean move2(float x1, float y1, float x2, float y2) {
        return call(s -> s.move2(x1, y1, x2, y2));
    }

    public static boolean up2() {
        return call(s -> s.up2());
    }

    public static void release() {
        ITaskService s = service;
        if (s == null) {
            return;
        }
        try {
            s.destroy();
        } catch (Throwable ignored) {
        }
    }
}
