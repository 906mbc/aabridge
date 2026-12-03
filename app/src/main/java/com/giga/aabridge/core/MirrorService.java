package com.giga.aabridge.core;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * 只为满足「MediaProjection 必须挂在 mediaProjection 类型前台服务上」这条系统要求。
 *
 * <p>Android 10 起 {@code getMediaProjection} 之后的 {@code createVirtualDisplay} 会校验
 * 调用进程有没有前台服务、且服务类型必须是 {@code FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION}，
 * 否则直接抛 SecurityException。这里不承载业务，建屏和合成都在 {@link ScreenMirror} 里做。
 */
public final class MirrorService extends Service {

    private static final String CHANNEL = "aabridge_mirror";
    private static final int NOTIFY_ID = 0x5AB1;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "屏幕镜像",
                        NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CHANNEL)
                    : new Notification.Builder(this);
            b.setContentTitle("高德车机")
                    .setContentText("正在把手机主屏镜像到车机")
                    .setSmallIcon(android.R.drawable.ic_menu_view)
                    .setOngoing(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFY_ID, b.build(),
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIFY_ID, b.build());
            }
        } catch (Throwable t) {
            BridgeLog.i("镜像前台服务启动失败: " + t);
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
