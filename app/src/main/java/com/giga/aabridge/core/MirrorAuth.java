package com.giga.aabridge.core;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.Looper;

/**
 * 持有主屏录制授权（MediaProjection）。
 *
 * <p><b>为什么最终选了 MediaProjection 而不是 root 建屏：</b>root 建 AUTO_MIRROR 虚拟屏在
 * 权限上是最干净的（uid 0 直接过 ADD_MIRROR_DISPLAY 检查），但那条路必须把 AA 的 Surface
 * 跨进程交给 root 进程，而 Surface 只能走 binder 传递。可行的 binder 通道只有
 * {@code ServiceManager}（自定义服务名落在 untrusted_app 无 find 权限的类型上，实测
 * display./media./activity./裸名四种前缀全被 SELinux 拒）和广播（root 进程没有 AMS
 * 的进程记录，收不到任何广播）。两条都堵死，又不值得为了这个去改系统 sepolicy，
 * 于是回到官方 API：授权一次，之后在应用进程内自己建镜像屏。
 *
 * <p>授权结果存在静态字段里，因为 AA 会话（CarAppService）和自检页在同一个进程，
 * 但 AA 里没有可交互的授权弹窗，必须先在手机上点一次。
 */
public final class MirrorAuth {

    private static MediaProjection projection;
    private static String lastError;

    private MirrorAuth() {
    }

    /**
     * 弹系统授权框用的 Intent（必须在 Activity 里 startActivityForResult）。
     *
     * <p>Android 14+ 的授权界面默认让用户「挑一个 app 共享」，选中的 app 一旦退到后台，
     * 采到的就是空画面 —— 对「把整块手机屏投到车机」这个需求是错的。显式用
     * {@code createConfigForDefaultDisplay()} 请求整屏采集，授权框才会给「共享屏幕」而不是
     * 「选择应用」。
     */
    public static Intent requestIntent(Context ctx) {
        MediaProjectionManager mpm = (MediaProjectionManager)
                ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            lastError = "系统没有 MediaProjectionManager";
            return null;
        }
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            try {
                android.media.projection.MediaProjectionConfig cfg =
                        android.media.projection.MediaProjectionConfig
                                .createConfigForDefaultDisplay();
                return mpm.createScreenCaptureIntent(cfg);
            } catch (Throwable t) {
                BridgeLog.i("整屏采集配置不可用，回退默认: " + t);
            }
        }
        return mpm.createScreenCaptureIntent();
    }

    /**
     * 授权回调里调用。
     *
     * <p><b>顺序很关键：</b>Android 14+ 把「必须有 mediaProjection 类型前台服务」的检查
     * 从 {@code createVirtualDisplay} 提前到了 {@code getMediaProjection} —— 先取 token
     * 再起服务会直接抛 SecurityException。所以先拉起 {@link MirrorService}，等它
     * {@code startForeground} 落地（异步，给几百毫秒）再取 token。
     *
     * @param done 授权真正完成（或失败）后回调，用来接着跑建屏。
     */
    public static void onResult(Context ctx, int resultCode, Intent data, Runnable done) {
        if (resultCode != Activity.RESULT_OK || data == null) {
            lastError = "用户取消了授权";
            BridgeLog.i("镜像授权失败: " + lastError);
            if (done != null) {
                done.run();
            }
            return;
        }
        try {
            ctx.startForegroundService(new Intent(ctx, MirrorService.class));
        } catch (Throwable t) {
            BridgeLog.i("拉起镜像前台服务失败: " + t);
        }
        final Context app = ctx.getApplicationContext();
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                MediaProjectionManager mpm = (MediaProjectionManager)
                        app.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                MediaProjection p = mpm.getMediaProjection(resultCode, data);
                if (p == null) {
                    lastError = "getMediaProjection 返回 null";
                    BridgeLog.i("镜像授权失败: " + lastError);
                    return;
                }
                // Android 14+：注册回调之后才能建虚拟屏。
                p.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        BridgeLog.i("镜像授权被系统回收");
                        projection = null;
                    }
                }, new Handler(Looper.getMainLooper()));
                projection = p;
                lastError = null;
                BridgeLog.i("镜像授权成功");
            } catch (Throwable t) {
                lastError = String.valueOf(t);
                BridgeLog.i("镜像授权异常: " + t);
            } finally {
                if (done != null) {
                    done.run();
                }
            }
        }, 500);
    }

    public static MediaProjection get() {
        return projection;
    }

    public static boolean ready() {
        return projection != null;
    }

    public static String lastError() {
        return lastError;
    }
}
