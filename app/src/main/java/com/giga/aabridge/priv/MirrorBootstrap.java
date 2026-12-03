package com.giga.aabridge.priv;

import android.content.Context;

import com.giga.aabridge.core.BridgeLog;

/**
 * 拉起 root 侧的镜像屏宿主进程（{@link com.giga.aabridge.core.MirrorHost}）。
 *
 * <p>和 {@link com.giga.aabridge.core.RootGateway} 同样的启动方式：{@code app_process} 以
 * root 身份跑一个常驻 JVM。镜像宿主一旦挂掉，AA 上的画面会立刻冻结，所以这里先看进程在不在，
 * 不在才重启。
 */
public final class MirrorBootstrap {

    private static final String TAG = "com.giga.aabridge.core.MirrorHost";

    private MirrorBootstrap() {
    }

    public static boolean ensureHost(Context ctx) {
        // 不做「已在跑就直接复用」的短路：宿主代码会随版本变（比如从 binder 换成广播通道），
        // 复用老进程会静默失效。每次连上 Surface 重拉一次，代价只有一次进程启动。
        String apk = ctx.getPackageCodePath();
        Priv.runLine("pkill -f " + TAG + " 2>/dev/null");
        // 与 RootGateway 相同的环境变量：某些 su 环境缺省 ANDROID_DATA 会让 app_process 起不来。
        String env = "ANDROID_ROOT=/system ANDROID_DATA=/data CLASSPATH=" + apk;
        Priv.runLine(env + " app_process /system/bin " + TAG
                + " </dev/null >/data/local/tmp/aabridge_mirror.log 2>&1 &");
        BridgeLog.i("已启动镜像宿主（日志 /data/local/tmp/aabridge_mirror.log）");

        // 等它把广播接收器注册上，否则紧接着发的建屏广播会丢。
        for (int i = 0; i < 25; i++) {
            if (alive()) {
                BridgeLog.i("镜像宿主已就绪");
                return true;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        BridgeLog.i("镜像宿主未就绪（KernelSU 授权被拒？）");
        return false;
    }

    private static boolean alive() {
        CommandRunner.Result r = Priv.runLine("pgrep -f " + TAG);
        return r.ok() && r.out != null && !r.out.trim().isEmpty();
    }
}
