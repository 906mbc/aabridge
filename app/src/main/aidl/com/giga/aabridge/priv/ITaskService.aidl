package com.giga.aabridge.priv;

import android.view.Surface;

/**
 * 跑在 shell 身份下的建屏服务。
 *
 * <p>为什么必须跨进程：{@code ADD_TRUSTED_DISPLAY} / {@code CAPTURE_VIDEO_OUTPUT}
 * 是 signature 级权限，普通 app 拿不到；而 AA 给的 Surface 又只能由持它的进程塞进
 * {@code createVirtualDisplay}。Shizuku 的 UserService 正好把「shell 身份」和
 * 「app 侧的 binder 通道」两件事凑齐了 —— Surface 作为 Parcelable 直接过 binder。
 */
interface ITaskService {

    /**
     * 建一块可承载 Activity 的虚拟屏，内容直接合成到 surface 上。
     *
     * @return displayId，失败返回 -1
     */
    int create(in Surface surface, int width, int height, int dpi);

    /**
     * AA 布局变化（分屏 / 全屏 / 侧栏出现）：只调整虚拟屏几何，不销毁、不重搬。
     *
     * <p>目标 Activity 收到 configuration change 就地重排，既不闪也不被踢回主屏；
     * 重建整块屏则要重新 {@code am start}，慢且黑屏一两秒。
     *
     * @param surface 新的宿主 Surface；null 表示沿用旧的
     * @return displayId（不变），失败 -1
     */
    int resize(in Surface surface, int width, int height, int dpi);

    /**
     * 把目标 Activity 搬到这块屏上（等价于 am start --display）。
     *
     * @param extras 附加到 am start 尾部的参数，如 "--ez isUcarMode true --ei screenMode 0"，可空
     */
    void launch(String component, String extras);

    /** 单点：一次 DOWN + UP。坐标是虚拟屏坐标系（= AA 画布坐标），无需再映射。 */
    void tap(float x, float y);

    /**
     * 手势原语：手指按下 / 移动 / 抬起。
     *
     * <p>拆成三个原语而不是一次传整条 swipe，是为了让 AA 高频 onScroll 的每一帧
     * 只发一个 MOVE —— shell 侧用 InputManager.injectInputEvent 直接注入，不再 fork
     * {@code input} 进程，滑动才跟手。同一串 down..move..up 共用 shell 侧的 downTime。
     */
    void down(float x, float y);
    void move(float x, float y);
    void up();

    /** 双指原语：缩放用。两个坐标是一左一右两根手指。 */
    void down2(float x1, float y1, float x2, float y2);
    void move2(float x1, float y1, float x2, float y2);
    void up2();

    /** 按键（返回键等），keyCode 用 KeyEvent 常量。 */
    void key(int keyCode);

    /** 释放虚拟屏。 */
    void destroy();
}
