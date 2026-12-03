package com.giga.aabridge.aa;

import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;

import androidx.car.app.SurfaceCallback;
import androidx.car.app.SurfaceContainer;

import com.giga.aabridge.core.BridgeDisplay;
import com.giga.aabridge.core.BridgeLog;
import com.giga.aabridge.core.MirrorAuth;
import com.giga.aabridge.core.ScreenMirror;
import com.giga.aabridge.input.InputChannel;
import com.giga.aabridge.input.ShizukuInput;
import com.giga.aabridge.input.ShellInput;
import com.giga.aabridge.priv.ShizukuBridge;
import com.giga.aabridge.target.TargetCatalog;
import com.giga.aabridge.target.TargetLauncher;
import com.giga.aabridge.target.TargetSpec;

/**
 * 编排层：宿主 Surface → 上屏 → 转发手势。
 *
 * <p>两种上屏方式，由目标的 {@code mode} 决定：
 * <ul>
 *   <li><b>mirror</b>（{@link ScreenMirror}）：root 把主屏整块镜像出来，GPU 等比合成到画布。
 *       画面与手机主屏<b>完全一致</b>，搜索框、快捷入口、底栏都在。</li>
 *   <li><b>presentation / task</b>（{@link BridgeDisplay} + {@link TargetLauncher}）：
 *       把目标 app 的窗口/副屏渲染投到虚拟屏上。高德飞屏版走这条，但它只投地图，
 *       没有手机端那些 UI 面板 —— 内容由目标 app 自己决定，桥改不了。</li>
 * </ul>
 */
public final class BridgeSurface implements SurfaceCallback {

    /** AA 会话只有一个，授权完成后要靠它把画面接回来。 */
    private static volatile BridgeSurface current;

    /**
     * 只有 Screen 真正销毁（AA 会话结束）才延迟这么久释放虚拟屏。
     *
     * <p>注意：切后台只走 Surface destroy，<b>不</b>该释放虚拟屏 —— 一释放，跑在上面的
     * 高德就被踢回主屏，切回来得重新导航。Surface 丢了只是没输出目标，虚拟屏和 Activity
     * 继续在后台跑，回来把新 Surface 接上即可。
     */
    private static final long RELEASE_GRACE_MS = 2000;

    /** 延后释放的对象（Screen 可能重建，释放要打在新旧实例中真正持有画面的那一个上）。 */
    private static volatile BridgeSurface pendingTarget;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static final Runnable PENDING_RELEASE = () -> {
        BridgeSurface bs = pendingTarget;
        pendingTarget = null;
        if (bs != null) {
            BridgeLog.i("宿主 Surface 一直没回来，释放虚拟屏");
            bs.releaseNow();
        }
    };

    /**
     * 建屏状态放在静态域：AA 切分屏/全屏时 Screen 有可能重建，
     * 但虚拟屏和跑在上面的 Activity 不该跟着重建 —— 新实例接手，只改几何。
     */
    private static volatile int taskDisplayId = -1;
    private static volatile int taskW;
    private static volatile int taskH;
    private static volatile int taskDpi;
    private static volatile String taskComponent;
    /** 上次同步时间，用来丢掉 AA 短时间内重复递上来的同一个几何。 */
    private static volatile long taskSyncedAt;
    /** 上次 Surface 销毁时间：销毁后重新递上来的 Surface 即使几何一样也必须重挂。 */
    private static volatile long surfaceDestroyedAt;
    /** 切后台后虚拟屏仍活着、只是没输出目标；回来时把新 Surface 接上即可，不重建。 */
    private static volatile boolean surfaceDetached;
    /** Screen 已销毁（AA 会话真结束），此时 onSurfaceDestroyed 不能再撤销释放。 */
    private static volatile boolean screenDestroyed;

    /**
     * AA 的可安全绘制区域（相对宿主 Surface 的坐标）。
     *
     * <p>这是决定虚拟屏高度的关键：Surface 给了 862x1813，但稳定区只到 y=1556 ——
     * 1556 以下是 AA 自己的媒体卡片/导航区，会盖在我们的画面上。目标 app 的底部弹层
     * （高德的「地图选点 / 去这里」）恰好按窗口底部定位，正正落在被盖住的那一段，
     * 表现就是「点了位置，按钮看不见」。所以虚拟屏高度必须收到稳定区底边。
     */
    private static volatile Rect stableArea;

    private final Context app;
    private final InputChannel input;
    private SurfaceContainer lastContainer;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScreenMirror mirror;
    /** 搬屏模式专用：坐标原样送进虚拟屏，不需要按主屏比例换算。 */
    private final ShizukuInput shizukuInput = new ShizukuInput();
    /** 仅 presentation 模式需要，按需创建，避免其它模式下白建一块虚拟屏。 */
    private BridgeDisplay display;

    public BridgeSurface(Context ctx, InputChannel input) {
        app = ctx.getApplicationContext();
        this.input = input;
        this.mirror = new ScreenMirror(app);
        current = this;
        screenDestroyed = false;
        // Screen 重建时虚拟屏还在，触摸通道要立刻接回同一块屏，否则第一次点击会走错通道。
        if (taskDisplayId >= 0) {
            shizukuInput.attach(taskDisplayId, taskW, taskH);
        }
    }

    @Override
    public void onSurfaceAvailable(SurfaceContainer c) {
        BridgeLog.i("宿主 Surface 可用 " + c.getWidth() + "x" + c.getHeight()
                + " dpi=" + c.getDpi());
        // 分屏切换 / 全屏切回：AA 会先 destroy 再 available，把待释放动作撤销掉。
        cancelPendingRelease();
        lastContainer = c;
        main.post(() -> {
            // 车机画面 = 主界面锁定并保存的那个 app（没锁定过则默认高德车机版）。
            TargetSpec t = TargetCatalog.forCar(app);
            BridgeLog.i("AA 锁定目标: " + t.describe()
                    + (t.hasExtras() ? " extras=[" + t.extras() + "]" : ""));
            try {
                if (t.isMirrorMode()) {
                    startMirror(c);
                } else if (t.isTaskMode()) {
                    syncTaskScreen(c, t);
                } else {
                    startPresentationScreen(c, t);
                }
            } catch (Throwable e) {
                BridgeLog.i("挂载失败: " + e);
                drawFallback(c.getSurface(), e);
            }
        });
    }

    /** AA 会话是否已经在等画面（用于授权完成后判断该把画面给谁）。 */
    public static boolean sessionReady() {
        return current != null && current.lastContainer != null;
    }

    /** 授权刚拿到时调用：把镜像输出直接接到 AA 的宿主 Surface 上。 */
    public static void resumeMirror() {
        BridgeSurface bs = current;
        if (bs == null || bs.lastContainer == null) {
            return;
        }
        bs.main.post(() -> {
            try {
                bs.startMirror(bs.lastContainer);
            } catch (Throwable t) {
                BridgeLog.i("接管 AA 画面失败: " + t);
            }
        });
    }

    /** 镜像模式：MediaProjection 整屏采集 → ImageReader → 等比合成到画布。 */
    private void startMirror(SurfaceContainer c) {
        if (!MirrorAuth.ready()) {
            BridgeLog.i("镜像未授权：先在手机自检页点「授权镜像」允许录屏");
        }
        int[] src = mainScreen();
        BridgeLog.i("镜像源 主屏 " + src[0] + "x" + src[1] + " dpi=" + src[2]
                + " → 画布 " + c.getWidth() + "x" + c.getHeight());
        mirror.start(c.getSurface(), c.getWidth(), c.getHeight(), src[0], src[1], src[2]);
        input.attach(-1, c.getWidth(), c.getHeight());
        if (input instanceof ShellInput) {
            // 画面是等比居中、两侧留黑边，坐标必须先扣掉黑边再映射。
            ((ShellInput) input).setFit(true);
        }
    }

    /**
     * 搬屏模式的核心：先看能不能「就地适配」，只有不行才重建。
     *
     * <p>AA 的 {@link SurfaceCallback} 在布局变化（进/出分屏、侧栏出现、全屏切回）时会
     * 带着新尺寸重新回调 {@code onSurfaceAvailable}。此时必须把它当成<b>同一块屏</b>，
     * 只 {@code resize} 虚拟屏让目标 Activity 收到 configuration change 就地重排；
     * 一旦销毁重建，Activity 会被系统退回主屏，再搬回来要黑屏一两秒。
     */
    private void syncTaskScreen(SurfaceContainer c, TargetSpec t) {
        String comp = component(t);
        boolean sameTarget = taskDisplayId >= 0 && comp.equals(taskComponent);
        if (sameTarget && ShizukuBridge.ready()) {
            // 有些回调给的是 dpi=0（AA 还没算出来），沿用上一次的有效值。
            int dpi = c.getDpi() > 0 ? c.getDpi() : Math.max(160, taskDpi);
            int w = fitWidth(c);
            int h = fitHeight(c);
            boolean sameGeometry = w == taskW && h == taskH && dpi == taskDpi;
            // 几何没变、虚拟屏也还接着输出 —— 是 AA 的重复回调，跳过。
            // 切后台回来 surfaceDetached=true：虚拟屏还在、只是断了输出，必须把新 Surface
            // 接回去（不重建、不重搬 app），否则高德会被重新导航。
            boolean justRebuilt = SystemClock.uptimeMillis() - surfaceDestroyedAt < 5000;
            if (sameGeometry && !justRebuilt && !surfaceDetached) {
                BridgeLog.i("几何一致且无重建，忽略");
                return;
            }
            int id = ShizukuBridge.resize(c.getSurface(), w, h, dpi);
            if (id >= 0) {
                rememberTask(id, w, h, dpi, comp);
                surfaceDetached = false;
                shizukuInput.attach(id, w, h);
                BridgeLog.i((sameGeometry ? "Surface 刷新" : "task 屏自适应")
                        + " → " + w + "x" + h + " dpi=" + dpi + " id=" + id);
                return;
            }
            BridgeLog.i("自适应失败，退回重建");
        }
        startTaskScreen(c, comp, t.extras());
    }

    /**
     * task 模式：虚拟屏必须由特权身份（这里是 Shizuku 的 root/shell 进程）建，
     * 所以走 UserService；AA 的 Surface 作为 Parcelable 直接过 binder 交过去。
     * 建出来的屏带 OWN_CONTENT_ONLY，只显示本屏自己的内容，不镜像 display0，
     * 从根上避免「AA 里套 AA 无限复制」；建屏完成立刻接 Surface，不做轮询。
     *
     * @param extras 附加到 am start 的启动参数（高德手机版车机模式需要）
     */
    private void startTaskScreen(SurfaceContainer c, String comp, String extras) {
        ShizukuBridge.ensure(app, () -> main.post(() -> {
            if (!ShizukuBridge.ready()) {
                BridgeLog.i("Shizuku 不可用，搬屏模式建不了屏 —— 先启动 Shizuku 并授权");
                drawHint(c.getSurface(), "Shizuku 未就绪", "请先在 Shizuku 里启动服务并授权本应用");
                return;
            }
            // 绑定 UserService 要一两秒，期间 AA 可能又递了一版更准确的 SurfaceContainer
            // （首次回调的 dpi 常常是 0）。建屏要用最新那份，否则 dpi 会兜底成 160。
            SurfaceContainer picked = c;
            if (c.getDpi() <= 0 && lastContainer != null && lastContainer.getDpi() > 0) {
                picked = lastContainer;
            }
            final SurfaceContainer use = picked;
            int dpi = use.getDpi() > 0 ? use.getDpi() : 160;
            int surfaceW = use.getWidth();
            int surfaceH = use.getHeight();
            int fitW = fitWidth(use);
            int fitH = fitHeight(use);
            // 建屏时直接接上宿主 Surface。屏带 OWN_CONTENT_ONLY，只显示本屏自己的内容，
            // 不会镜像 display0，所以不存在「AA 里套 AA」的窗口；无需轮询落位。
            int id = ShizukuBridge.create(use.getSurface(), surfaceW, surfaceH, dpi);
            BridgeLog.i("task 屏建立 id=" + id + " " + surfaceW + "x" + surfaceH
                    + " dpi=" + dpi + "（宿主 " + surfaceW + "x" + surfaceH
                    + "，可用 " + fitW + "x" + fitH + "）");
            if (id < 0) {
                drawHint(use.getSurface(), "建屏失败", "看 logcat 里 AABRIDGE_SH 的报错");
                return;
            }
            rememberTask(id, surfaceW, surfaceH, dpi, comp);
            surfaceDetached = false;
            shizukuInput.attach(id, surfaceW, surfaceH);
            ShizukuBridge.launch(comp, extras);
            BridgeLog.i("已把 " + comp + " 搬到 display " + id
                    + (extras != null && !extras.isEmpty() ? " extras=[" + extras + "]" : ""));
            if (fitW != surfaceW || fitH != surfaceH) {
                main.postDelayed(() -> {
                    int shrunk = ShizukuBridge.resize(null, fitW, fitH, dpi);
                    if (shrunk >= 0) {
                        rememberTask(shrunk, fitW, fitH, dpi, comp);
                        shizukuInput.attach(shrunk, fitW, fitH);
                        BridgeLog.i("收到可用区域 → " + fitW + "x" + fitH);
                    }
                }, 3000);
            }
        }));
    }

    private static void rememberTask(int id, int w, int h, int dpi, String comp) {
        taskDisplayId = id;
        taskW = w;
        taskH = h;
        taskDpi = dpi;
        taskComponent = comp;
        taskSyncedAt = SystemClock.uptimeMillis();
    }

    /**
     * 调试用：不经过 AA，直接让当前虚拟屏改成指定几何，验证 resize 链路。
     * 只改 display，不动 Surface（沿用已有的那块）。
     */
    public static void debugResize(int w, int h, int dpi) {
        if (taskDisplayId < 0 || !ShizukuBridge.ready()) {
            BridgeLog.i("调试改几何：当前没有 task 屏");
            return;
        }
        int d = dpi > 0 ? dpi : Math.max(160, taskDpi);
        int id = ShizukuBridge.resize(null, w, h, d);
        if (id < 0) {
            BridgeLog.i("调试改几何失败");
            return;
        }
        rememberTask(id, w, h, d, taskComponent);
        BridgeLog.i("调试改几何完成 → " + w + "x" + h + " dpi=" + d + " id=" + id);
    }

    private void startPresentationScreen(SurfaceContainer c, TargetSpec t) {
        if (display == null) {
            display = new BridgeDisplay(app).setPresentation(true).setOwnContent(true);
        }
        int id = display.attach(c.getSurface(), c.getWidth(), c.getHeight(), c.getDpi());
        input.attach(id, c.getWidth(), c.getHeight());
        if (input instanceof ShellInput) {
            ((ShellInput) input).setFit(false);
        }
        BridgeLog.i(TargetLauncher.launch(app, id, t));
    }

    /** 目标 Activity 的 pkg/类名，供 am start -n 使用。 */
    private String component(TargetSpec t) {
        if (t.hasExplicitActivity()) {
            return t.pkg + "/" + t.activity;
        }
        Intent it = app.getPackageManager().getLaunchIntentForPackage(t.pkg);
        if (it != null && it.getComponent() != null) {
            return it.getComponent().flattenToString();
        }
        return t.pkg;
    }

    @Override
    public void onSurfaceDestroyed(SurfaceContainer c) {
        // 切后台 / AA 分屏切换都会走这里。虚拟屏和上面的 Activity 必须留着 ——
        // 一释放，高德就被踢回主屏，切回来得重新导航。只是断开输出、标记待重挂。
        BridgeLog.i("宿主 Surface 销毁（保留虚拟屏，等待重挂）");
        surfaceDestroyedAt = SystemClock.uptimeMillis();
        surfaceDetached = true;
        // 切后台导致的销毁：撤销可能挂着的释放，Surface 马上带新对象回来。
        // 但 Screen 已销毁（会话真结束）时不能撤 —— 那是正常的收尾释放。
        if (!screenDestroyed) {
            cancelPendingRelease();
        }
    }

    /**
     * AA 的稳定区：去掉系统栏、圆角、媒体卡片预留区之后，真正属于我们的矩形。
     *
     * <p>虚拟屏高度取它的底边、宽度取它的右边，而不是宿主 Surface 的尺寸 —— 否则
     * 目标 app 贴边定位的弹层会画到被 AA 遮住的那一段里，用户看到的就是「按钮不见了」。
     * 竖屏车机裁的是上下，横屏车机可能裁右边（宽屏分栏的媒体卡片），两个方向都要跟。
     */
    @Override
    public void onStableAreaChanged(Rect area) {
        Rect old = stableArea;
        boolean changed = old == null || !old.equals(area);
        stableArea = new Rect(area);
        BridgeLog.i("稳定区 " + area + (changed ? "（已变）" : ""));
        if (!changed || lastContainer == null) {
            return;
        }
        // 分屏切换时稳定区通常先于 Surface 变化回调，这里直接把虚拟屏收进新区域。
        main.post(() -> {
            if (taskDisplayId < 0 || !ShizukuBridge.ready()) {
                return;
            }
            SurfaceContainer c = lastContainer;
            int w = fitWidth(c);
            int h = fitHeight(c);
            if (w == taskW && h == taskH) {
                return;
            }
            int dpi = c.getDpi() > 0 ? c.getDpi() : Math.max(160, taskDpi);
            int id = ShizukuBridge.resize(c.getSurface(), w, h, dpi);
            if (id >= 0) {
                rememberTask(id, w, h, dpi, taskComponent);
                shizukuInput.attach(id, w, h);
                BridgeLog.i("按稳定区收拢 → " + w + "x" + h + " dpi=" + dpi
                        + " id=" + id);
            }
        });
    }

    /**
     * 稳定区相对宿主 Surface 只裁了十几像素的边距，收与不收没区别，
     * 反而会平白触发一次 configuration change 让目标 app 重排。差值小于它就不动。
     */
    private static final int TRIM_THRESHOLD = 24;

    /**
     * 虚拟屏该用的高度：宁可矮一点也不能探进稳定区以下。
     *
     * <p>竖屏车机裁的是上下（AA 的媒体卡片/导航条在下面），横屏车机同理会被底栏盖住，
     * 所以这个方向横竖屏都必须处理 —— 目标 app 的底部弹层是按窗口底边定位的。
     */
    private static int fitHeight(SurfaceContainer c) {
        Rect sa = stableArea;
        int h = c.getHeight();
        if (sa != null && sa.bottom > 0 && sa.bottom < h
                && h - sa.bottom > TRIM_THRESHOLD) {
            return sa.bottom;
        }
        return h;
    }

    /**
     * 虚拟屏该用的宽度：稳定区的右边。
     *
     * <p>竖屏车机左右只裁内边距（862 → 848，14px），不值得为它重排，由阈值挡掉；
     * 横屏车机（AA 宽屏分栏）如果在右侧留了媒体卡片/侧栏，差值会很大，
     * 不收的话目标 app 右边的按钮（高德的图层、路况、缩放）就落在被裁掉的那一段里 ——
     * 和「去这里」按钮看不见是同一类问题，只是方向从下换到了右。
     */
    private static int fitWidth(SurfaceContainer c) {
        Rect sa = stableArea;
        int w = c.getWidth();
        if (sa != null && sa.right > 0 && sa.right < w
                && w - sa.right > TRIM_THRESHOLD) {
            return sa.right;
        }
        return w;
    }

    /** 可见区：弹窗/临时遮挡时的可视范围，只记录。 */
    @Override
    public void onVisibleAreaChanged(Rect visibleArea) {
        BridgeLog.i("可见区 " + visibleArea);
    }

    private static void schedulePendingRelease() {
        pendingTarget = current;
        MAIN.removeCallbacks(PENDING_RELEASE);
        MAIN.postDelayed(PENDING_RELEASE, RELEASE_GRACE_MS);
    }

    private static void cancelPendingRelease() {
        MAIN.removeCallbacks(PENDING_RELEASE);
        pendingTarget = null;
    }

    @Override
    public void onClick(float x, float y) {
        if (shizukuInput.active()) {
            shizukuInput.onClick(x, y);
            return;
        }
        input.onClick(x, y);
    }

    @Override
    public void onScroll(float distanceX, float distanceY) {
        if (shizukuInput.active()) {
            shizukuInput.onScroll(distanceX, distanceY);
            return;
        }
        input.onScroll(distanceX, distanceY);
    }

    @Override
    public void onFling(float velocityX, float velocityY) {
        if (shizukuInput.active()) {
            shizukuInput.onFling(velocityX, velocityY);
            return;
        }
        input.onFling(velocityX, velocityY);
    }

    @Override
    public void onScale(float focusX, float focusY, float scaleFactor) {
        if (shizukuInput.active()) {
            shizukuInput.onScale(focusX, focusY, scaleFactor);
            return;
        }
        input.onScale(focusX, focusY, scaleFactor);
    }

    /** Screen 销毁（AA 会话真结束）时调用；留一段宽限期，避免 Screen 重建把屏一起带走。 */
    public void release() {
        screenDestroyed = true;
        schedulePendingRelease();
    }

    private void releaseNow() {
        taskDisplayId = -1;
        taskComponent = null;
        surfaceDetached = false;
        input.detach();
        shizukuInput.detach();
        mirror.stop();
        ShizukuBridge.release();
        if (display != null) {
            display.detach();
        }
    }

    /** 在宿主 Surface 上写两行提示，避免用户只看到一片黑。 */
    private void drawHint(Surface surface, String title, String detail) {
        try {
            Canvas cv = surface.lockCanvas(null);
            cv.drawColor(Color.BLACK);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Color.WHITE);
            p.setTextSize(36f);
            cv.drawText(title, 40, 100, p);
            p.setColor(Color.parseColor("#FFC107"));
            p.setTextSize(22f);
            cv.drawText(detail, 40, 150, p);
            surface.unlockCanvasAndPost(cv);
        } catch (Throwable t) {
            BridgeLog.i("提示文字画不上: " + t);
        }
    }

    /** 主屏真实像素尺寸与 dpi，作镜像源参数。 */
    private int[] mainScreen() {
        DisplayMetrics m = new DisplayMetrics();
        try {
            DisplayManager dm = (DisplayManager) app.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (d != null) {
                d.getRealMetrics(m);
            }
        } catch (Throwable t) {
            BridgeLog.i("读主屏尺寸失败: " + t);
        }
        if (m.widthPixels <= 0 || m.heightPixels <= 0) {
            m.widthPixels = 1080;
            m.heightPixels = 2340;
            m.densityDpi = 440;
        }
        return new int[]{m.widthPixels, m.heightPixels, m.densityDpi};
    }

    /** 挂不上时直接在宿主 Surface 上画诊断字，避免只看到一片黑。 */
    private void drawFallback(Surface surface, Throwable cause) {
        try {
            if (display != null) {
                display.detach();
            }
            mirror.stop();
            Canvas cv = surface.lockCanvas(null);
            cv.drawColor(Color.BLACK);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Color.WHITE);
            p.setTextSize(34f);
            cv.drawText("高德车机已连上", 40, 90, p);
            p.setColor(Color.YELLOW);
            p.setTextSize(22f);
            cv.drawText("上屏失败: " + cause, 40, 140, p);
            cv.drawText("车机画面显示主界面锁定的应用", 40, 175, p);
            surface.unlockCanvasAndPost(cv);
        } catch (Throwable t) {
            BridgeLog.i("诊断文字也画不上: " + t);
        }
    }
}
