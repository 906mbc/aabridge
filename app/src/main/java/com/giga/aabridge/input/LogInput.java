package com.giga.aabridge.input;

import com.giga.aabridge.core.BridgeLog;

/**
 * 第一阶段占位实现：只把收到的手势记进日志，不注入。
 *
 * <p>目的是先确认「AA 宿主到底会不会把触摸回调过来 / 坐标是否就是虚拟屏坐标」，
 * 再决定要不要接 Shizuku。等显示链路验证通过，换成 ShizukuInput 即可，
 * BridgeScreen / BridgeSurface 一行都不用改。
 */
public final class LogInput implements InputChannel {

    private int displayId = -1;
    private boolean firstClickLogged;

    @Override
    public void attach(int displayId, int width, int height) {
        this.displayId = displayId;
        BridgeLog.i("输入通道就绪（仅记录）display=" + displayId + " 视口=" + width + "x" + height);
    }

    @Override
    public void detach() {
        displayId = -1;
    }

    @Override
    public void onClick(float x, float y) {
        if (!firstClickLogged) {
            firstClickLogged = true;
            BridgeLog.i("宿主点击坐标 (" + x + ", " + y + ") display=" + displayId);
        }
    }

    @Override
    public void onScroll(float distanceX, float distanceY) {
        BridgeLog.i("宿主 scroll (" + distanceX + ", " + distanceY + ")");
    }

    @Override
    public void onFling(float velocityX, float velocityY) {
        BridgeLog.i("宿主 fling (" + velocityX + ", " + velocityY + ")");
    }

    @Override
    public void onScale(float focusX, float focusY, float scaleFactor) {
        BridgeLog.i("宿主 scale focus=(" + focusX + ", " + focusY + ") f=" + scaleFactor);
    }
}
