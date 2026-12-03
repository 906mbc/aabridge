package com.giga.aabridge.priv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.giga.aabridge.aa.BridgeSurface;
import com.giga.aabridge.core.BridgeLog;

/**
 * 调试入口：adb 广播手动改虚拟屏几何，用来单独验证「自适应」这条链路，
 * 不用真去车机上切分屏。
 *
 * <pre>
 * adb shell am broadcast -a com.giga.aabridge.RESIZE --ei w 862 --ei h 900 --ei dpi 190
 * </pre>
 *
 * <p>只是调试用，正式发布前应该删掉（或者加 signature 权限）。
 */
public final class DebugReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        int w = intent.getIntExtra("w", 0);
        int h = intent.getIntExtra("h", 0);
        int dpi = intent.getIntExtra("dpi", 0);
        if (w <= 0 || h <= 0) {
            BridgeLog.i("调试改几何：宽高不合法 " + w + "x" + h);
            return;
        }
        BridgeLog.i("调试改几何 → " + w + "x" + h + " dpi=" + dpi);
        BridgeSurface.debugResize(w, h, dpi);
    }
}
