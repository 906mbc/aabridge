package com.giga.aabridge.core;

import android.os.Binder;
import android.os.IBinder;

/**
 * 以 root 身份（{@code app_process}）为虚拟屏补输入视口。
 *
 * <p>为什么必须单独开 root 进程：
 * <ul>
 *   <li>{@code InputManager.monitorGestureInput} 会往系统服务发请求，系统侧
 *       {@code enforceCallingOrSelfPermission(MONITOR_INPUT)} 检查调用方权限。
 *       {@code MONITOR_INPUT} 是 signature|privileged 权限，普通 app 拿不到（{@code pm grant}
 *       直接报 "not a changeable permission type"）。</li>
 *   <li>root 进程 uid=0，{@code ActivityManager.checkComponentPermission} 对 uid 0 直接放行，
 *       所以以 root 跑就能过权限检查；同时 root 进程不受隐藏 API 反射限制。</li>
 * </ul>
 *
 * <p>monitorGestureInput 一旦注册，系统就会为该 display 建一个输入视口；只要本进程常驻
 * （InputMonitor/Binder token 活着），视口就一直在。随后桥 app 用 root 执行
 * {@code input -d <displayId> ...} 就能把触摸派发到该虚拟屏上的高德窗口。
 *
 * <p>用 {@code IInputManager} binder 直连（而不是公开 InputManager），因为这里没有 Context，
 * 拿不到 getSystemService；binder 接口签名在本 ROM 上是
 * {@code monitorGestureInput(IBinder token, String name, int displayId) -> InputMonitor}。
 */
public final class RootGateway {

    public static void main(String[] args) {
        int displayId = args != null && args.length > 0 ? parseInt(args[0], -1) : -1;
        if (displayId < 0) {
            System.out.println("ROOT_GW 参数缺失：需要 displayId");
            return;
        }
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) sm.getMethod("getService", String.class)
                    .invoke(null, "input");
            if (binder == null) {
                System.out.println("ROOT_GW 拿不到 input 服务");
                return;
            }
            Class<?> stub = Class.forName("android.hardware.input.IInputManager$Stub");
            Object iim = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
            Class<?> iimCls = Class.forName("android.hardware.input.IInputManager");
            java.lang.reflect.Method m = iimCls.getMethod(
                    "monitorGestureInput", IBinder.class, String.class, int.class);
            Object monitor = m.invoke(iim, new Binder(), "aabridge-input", displayId);
            System.out.println("ROOT_GW 输入视口已建立 display=" + displayId + " monitor=" + monitor);
            // 常驻：保持 InputMonitor/Binder token 存活，视口才不会消失。
            while (true) {
                Thread.sleep(60_000L);
            }
        } catch (Throwable t) {
            System.out.println("ROOT_GW 失败: " + t);
            t.printStackTrace();
        }
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }
}
