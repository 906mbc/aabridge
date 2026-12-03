package com.giga.aabridge.priv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.giga.aabridge.core.BridgeLog;

import java.io.File;

/**
 * 飞屏版布局覆盖助手（调试用）。
 *
 * <p>桥已获得 KernelSU root。本接收器在 root 上下文把 sdcard 上的
 * MultipleScreen.json 写进高德私有目录（root 可写），实现「地图铺满全屏」等
 * 布局定制，<b>无需重签高德 APK</b>。触发命令本身不需要 PC 端 root：
 *
 * <pre>
 * adb shell am broadcast -n com.giga.aabridge/.priv.FlyscreenReceiver \
 *     -a com.giga.aabridge.FLY --es cmd inspect
 * adb shell am broadcast -n com.giga.aabridge/.priv.FlyscreenReceiver \
 *     -a com.giga.aabridge.FLY --es cmd apply \
 *     --es path /sdcard/Download/aabridge/MultipleScreen_fullscreen.json
 * </pre>
 *
 * <p>注意：Android 8+ 禁止隐式广播给清单静态接收器，必须显式指定组件（-n）。
 * 结果通过 AABRIDGE 日志输出，PC 端用 {@code adb logcat -d -s AABRIDGE} 读取。
 */
public final class FlyscreenReceiver extends BroadcastReceiver {

    private static final String PKG = "com.autonavi.amapauto";
    /** 本机 /data/data 不是 /data/user/0 的软链，必须用真实 dataDir 路径。 */
    private static final String DATA = "/data/user/0/" + PKG;
    private static final String DIR = DATA + "/files/flyscreen";
    private static final String DEST = DIR + "/MultipleScreen.json";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (intent == null) {
            return;
        }
        String cmd = intent.getStringExtra("cmd");
        new Thread(() -> {
            if ("inspect".equals(cmd)) {
                inspect();
            } else if ("apply".equals(cmd)) {
                apply(intent.getStringExtra("path"));
            } else if ("probe".equals(cmd)) {
                probe(ctx, intent.getIntExtra("w", 360), intent.getIntExtra("h", 780));
            } else {
                BridgeLog.i("FLY: 未知 cmd=" + cmd);
            }
        }, "flyscreen-rx").start();
    }

    /**
     * 以 root 跑镜像探针，验证 AUTO_MIRROR 虚拟屏能否建立。
     *
     * <p>adb shell 下 su 不可用（KernelSU 只授权了本 app），所以必须借 app 的 root 通道
     * 起 app_process。日志写文件，PC 端 {@code adb shell cat} 读结果。
     */
    private void probe(Context ctx, int w, int h) {
        String apk = ctx.getPackageCodePath();
        String line = "ANDROID_ROOT=/system ANDROID_DATA=/data CLASSPATH=" + apk
                + " app_process /system/bin com.giga.aabridge.core.MirrorProbe "
                + w + " " + h + " /data/local/tmp/probe.png"
                + " </dev/null >/data/local/tmp/probe.log 2>&1 &";
        BridgeLog.i("PROBE 启动: " + w + "x" + h);
        Priv.runLine(line);
        BridgeLog.i("PROBE 已提交，结果见 /data/local/tmp/probe.log");
    }

    private void inspect() {        CommandRunner.Result t = Priv.runLine("test -f " + DEST + " && echo YES || echo NO");
        boolean exists = t.ok() && t.out.contains("YES");
        BridgeLog.i("FLY inspect: 运行时覆盖文件存在=" + exists);
        if (exists) {
            CommandRunner.Result head = Priv.runLine("head -c 200 " + DEST + " 2>/dev/null");
            BridgeLog.i("FLY inspect dest 前200字: " + head.out.replace("\n", " ").trim());
        }
        CommandRunner.Result uid = Priv.runLine("stat -c %u " + DATA + " 2>/dev/null");
        BridgeLog.i("FLY inspect amap uid=[" + uid.out.trim() + "] err=[" + uid.err.trim() + "]");
    }

    private void apply(String path) {
        if (path == null || path.isEmpty()) {
            BridgeLog.i("FLY apply: 缺少 path 参数");
            return;
        }
        File src = new File(path);
        if (!src.exists()) {
            BridgeLog.i("FLY apply: 源文件不存在 " + path);
            return;
        }
        BridgeLog.i("FLY apply: 源=" + path);
        // 先用 stat 取 uid，取不到则回退到已确认的 app uid（来自窗口记录 A=10145）
        CommandRunner.Result uidR = Priv.runLine("stat -c %u " + DATA);
        String uid = uidR.out.trim();
        if (uid.isEmpty()) {
            uid = "10145";
            BridgeLog.i("FLY apply: stat 取 uid 失败，回退 10145（err=" + uidR.err.trim() + "）");
        }
        CommandRunner.Result mk = Priv.runLine("mkdir -p " + DIR + "; echo MK=$?");
        CommandRunner.Result cp = Priv.runLine("cp '" + path + "' " + DEST + "; echo CP=$?");
        CommandRunner.Result own = Priv.runLine("chown -R " + uid + ":" + uid + " " + DIR + "; echo OW=$?");
        CommandRunner.Result pm = Priv.runLine("chmod 755 " + DIR + "; chmod 644 " + DEST + "; echo PM=$?");
        CommandRunner.Result verify = Priv.runLine(
                "wc -c " + DEST + "; head -c 40 " + DEST);
        BridgeLog.i("FLY apply: mkdir=[" + mk.out.trim() + "] cp=[" + cp.out.trim() + "]");
        BridgeLog.i("FLY apply: chown=[" + own.out.trim() + "] chmod=[" + pm.out.trim() + "] uid=" + uid);
        BridgeLog.i("FLY apply 落盘校验: " + verify.out.replace("\n", " ").trim());
        BridgeLog.i("FLY apply 完成，重启高德生效: am force-stop " + PKG + " 然后经桥启动");
    }
}
