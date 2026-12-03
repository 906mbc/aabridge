package com.giga.aabridge.input;

/**
 * 触摸回注通道。AA 宿主把车机屏上的手势通过 SurfaceCallback 传成坐标，
 * 由某个 InputChannel 把这些坐标送进目标 app 所在的虚拟屏。
 *
 * <p>故意做成接口：本进程内的 View 可以直接 dispatchTouchEvent（播放器版），
 * 跨进程的高德则必须借助特权注入（Shizuku / shell 的 input -d DISPLAY_ID）。
 * 换注入方式不影响显示层和目标层。
 */
public interface InputChannel {

    /**
     * 把通道绑到目标所在的虚拟屏，并传入该屏的像素尺寸。
     * 尺寸用于：① 拖动/缩放以「屏幕中心」为基准计算落点；② 把越界坐标夹回屏内。
     *
     * @param displayId 虚拟屏 displayId（高德窗口所在屏）
     * @param width    虚拟屏宽（px，= AA 宿主 Surface 宽）
     * @param height   虚拟屏高（px，= AA 宿主 Surface 高）
     */
    void attach(int displayId, int width, int height);

    void detach();

    void onClick(float x, float y);

    void onScroll(float distanceX, float distanceY);

    void onFling(float velocityX, float velocityY);

    void onScale(float focusX, float focusY, float scaleFactor);
}
