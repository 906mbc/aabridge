package com.giga.aabridge.input;

import android.os.Handler;
import android.os.Looper;

import com.giga.aabridge.core.BridgeLog;
import com.giga.aabridge.priv.ShizukuBridge;

/**
 * 触摸回注：由 shell 身份的 {@code TaskUserService} 用 InputManager 直接注入 MotionEvent。
 *
 * <p>和 {@link ShellInput} 的区别只在「谁去执行命令」：这条路径不需要 root，
 * 权限来自 Shizuku（uid 2000 shell 持有 INJECT_EVENTS）。
 *
 * <p>坐标系最简单：虚拟屏尺寸就是 AA 画布尺寸，AA 传来的坐标原样送进去即可，
 * 不需要按主屏比例换算，也不存在黑边偏移。
 *
 * <p><b>手势状态机</b>：AA 的 SurfaceCallback 只给 onClick/onScroll/onFling/onScale，
 * 没有明确的 DOWN/UP。所以这里把一次连续滑动拼成一个手势：
 * <ol>
 *   <li>第一次 onScroll → {@code down(起点)}，之后每帧 {@code move(累积位置)}；</li>
 *   <li>用一个 idle Runnable 在静止 120ms 后补 {@code up()} —— 这是 AA 回调模型里
 *       唯一能推断「手抬起」的时机；</li>
 *   <li>onFling 视为手势尾段：先续一小段 move 再立刻 up；</li>
 *   <li>onScale 是双指，走独立的 down2/move2/up2，同样靠 idle 收尾。</li>
 * </ol>
 * 这样 shell 侧同一串事件共用一个 downTime，Map 才认这是连续拖动而不是一堆点按。
 */
public final class ShizukuInput implements InputChannel {

    private static final String TAG = "shizuku-input";
    /** 静止多久算手抬起（AA 没有 UP 回调，只能靠超时推断）。 */
    private static final long IDLE_UP_MS = 120;
    /** fling 速度 px/s → 位移 px 的系数。 */
    private static final float FLING_K = 0.06f;
    /** 双指初始半距（px），按屏幕短边取。 */
    private static final float PINCH_BASE_RATIO = 0.18f;

    private final Handler main = new Handler(Looper.getMainLooper());

    private int displayId = -1;
    private int width = 1;
    private int height = 1;

    /** 单指当前落点（虚拟屏坐标）；-1 表示手势未开始。 */
    private float curX = -1, curY = -1;
    /** 双指当前落点。 */
    private float x1 = -1, y1 = -1, x2 = -1, y2 = -1;
    private boolean multi;

    private final Runnable idleUp = () -> {
        if (multi) {
            ShizukuBridge.up2();
        } else if (curX >= 0) {
            ShizukuBridge.up();
        }
        reset();
    };

    public boolean active() {
        return displayId >= 0 && ShizukuBridge.ready();
    }

    @Override
    public void attach(int id, int w, int h) {
        displayId = id;
        width = Math.max(1, w);
        height = Math.max(1, h);
        reset();
        BridgeLog.i("触摸通道(Shizuku/inject) display=" + id + " 画布=" + w + "x" + h);
    }

    @Override
    public void detach() {
        displayId = -1;
        reset();
    }

    private void reset() {
        main.removeCallbacks(idleUp);
        curX = -1;
        curY = -1;
        x1 = y1 = x2 = y2 = -1;
        multi = false;
    }

    private void scheduleIdleUp() {
        main.removeCallbacks(idleUp);
        main.postDelayed(idleUp, IDLE_UP_MS);
    }

    @Override
    public void onClick(float x, float y) {
        // 点击前先把可能悬着的手势收掉，避免 DOWN 未 UP 就发新的 DOWN。
        if (curX >= 0) {
            main.removeCallbacks(idleUp);
            if (multi) {
                ShizukuBridge.up2();
            } else {
                ShizukuBridge.up();
            }
            reset();
        }
        ShizukuBridge.tap(clamp(x, width), clamp(y, height));
    }

    @Override
    public void onScroll(float distanceX, float distanceY) {
        if (curX < 0) {
            // 首帧没有落点信息，用画面中心起手（和旧版一样，点击区域不受影响）。
            curX = width / 2f;
            curY = height / 2f;
            curX = clamp(curX - distanceX, width);
            curY = clamp(curY - distanceY, height);
            ShizukuBridge.down(curX, curY);
        } else {
            curX = clamp(curX - distanceX, width);
            curY = clamp(curY - distanceY, height);
            ShizukuBridge.move(curX, curY);
        }
        scheduleIdleUp();
    }

    @Override
    public void onFling(float velocityX, float velocityY) {
        if (curX < 0) {
            // 只有 fling 没有 scroll：用中心起手再补一段位移。
            curX = width / 2f;
            curY = height / 2f;
            ShizukuBridge.down(curX, curY);
        }
        float nx = clamp(curX - velocityX * FLING_K, width);
        float ny = clamp(curY - velocityY * FLING_K, height);
        ShizukuBridge.move(nx, ny);
        curX = nx;
        curY = ny;
        // fling 是尾段，立即收手，不再等 idle。
        main.removeCallbacks(idleUp);
        ShizukuBridge.up();
        reset();
    }

    @Override
    public void onScale(float focusX, float focusY, float scaleFactor) {
        float fx = clamp(focusX, width);
        float fy = clamp(focusY, height);
        float base = Math.min(width, height) * PINCH_BASE_RATIO;

        if (!multi) {
            // 双指起手：两指对称落在焦点两侧。
            x1 = clamp(fx - base, width);
            y1 = fy;
            x2 = clamp(fx + base, width);
            y2 = fy;
            ShizukuBridge.down2(x1, y1, x2, y2);
            multi = true;
        } else {
            // 以焦点为中心按 scaleFactor 张开/收拢两指。
            float half = (x2 - x1) / 2f * scaleFactor;
            half = Math.max(12f, Math.min(half, Math.min(width, height) * 0.45f));
            x1 = clamp(fx - half, width);
            x2 = clamp(fx + half, width);
            y1 = fy;
            y2 = fy;
            ShizukuBridge.move2(x1, y1, x2, y2);
        }
        scheduleIdleUp();
    }

    private static float clamp(float v, float max) {
        if (v < 0) return 0;
        if (v > max - 1) return max - 1;
        return v;
    }
}
