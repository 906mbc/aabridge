package com.giga.aabridge.priv;

import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.input.InputManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * 跑在 <b>shell 身份</b>下的建屏服务（由 Shizuku 的 UserService 机制加载）。
 *
 * <p>这个进程能做三件普通 app 做不到的事，全都依赖 shell 身份持有的系统权限：
 * <ul>
 *   <li>建一块 {@code TRUSTED} 虚拟屏 —— 需要 ADD_TRUSTED_DISPLAY；</li>
 *   <li>建带 OWN_CONTENT_ONLY 的屏，避免空窗期镜像 display0（AA 套 AA）—— 需要 ADD_TRUSTED_DISPLAY；</li>
 *   <li>往这块屏注入触摸、把 Activity 搬过去 —— 需要 INJECT_EVENTS / MANAGE_ACTIVITY_TASKS。</li>
 * </ul>
 * 结果是：目标的完整界面（含搜索栏等手机端 UI）由系统直接合成到 AA 的 Surface 上，
 * 全程没有录屏、没有编解码 —— 这是「presentation 副屏只投地图」之外唯一正确的路子。
 *
 * <p>两个坑记在这里：
 * <ol>
 *   <li>Android 14+ 校验「packageName 属于调用 uid」。Shizuku 可能传入 AABridge 的
 *       应用 Context，但其 UserService 实际以 shell/root UID 运行；直接使用应用包名会被
 *       {@code SecurityException: packageName must match the owner uid} 顶回来。
 *       shell 身份必须覆写为 {@code com.android.shell}，root 身份按系统惯例传 {@code null}。</li>
 *   <li>不能加 SUPPORTS_TOUCH（本 ROM 上该位被当作 SHOW_WHEN_LOCKED_INSECURE，
 *       PUBLIC 屏配它直接抛 IllegalArgumentException）。触摸改由 {@code input -d} 注入。</li>
 * </ol>
 */
public final class TaskUserService extends ITaskService.Stub {

    /** VIRTUAL_DISPLAY_FLAG_TRUSTED，@hide，值 1<<10。 */
    private static final int FLAG_TRUSTED = 1 << 10;
    /** VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY，值 1<<3。只显示本屏自己的内容，不镜像 display0。 */
    private static final int FLAG_OWN_CONTENT_ONLY = 1 << 3;
    /** VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP，@hide，值 1<<11。独立 display group，否则 ALWAYS_UNLOCKED 不生效。 */
    private static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    /** VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED，@hide，值 1<<12。手机锁屏后虚拟屏仍显示，必须先有 OWN_DISPLAY_GROUP。 */
    private static final int FLAG_ALWAYS_UNLOCKED = 1 << 12;

    /**
     * 触摸注入器：在 shell 进程内用 InputManager.injectInputEvent 直接发 MotionEvent。
     *
     * <p>为什么不走 {@code input} 命令：那条路每帧都 fork 一个 sh + java 进程，
     * AA 的 onScroll 几十 Hz，进程堆积导致滑动一顿一顿。这里用同一个 HandlerThread
     * 串行注入，无 fork、顺序确定、时间戳可控。
     *
     * <p>三个 API 都是 public 但带 @hide，编译期 android.jar 里看不到，所以反射取：
     * <ul>
     *   <li>InputManager.injectInputEvent(InputEvent, int)</li>
     *   <li>MotionEvent.setDisplayId(int)</li>
     *   <li>MotionEvent.obtain(...14 参数带 displayId 的重载)</li>
     * </ul>
     * shell uid (2000) 持有 INJECT_EVENTS，能往任意 display 注入。
     */
    private static final class Injector {
        private final InputManager im;
        private final Method inject;
        private final Method setDisplayId;
        private final Method obtainMulti;
        private final Method setNativeFlags;
        private final java.lang.reflect.Field nativePtrField;
        private final Handler handler;
        private final Runnable consume = this::drain;

        private int displayId = -1;
        private long downTime;
        /** 待注入的事件队列；binder 线程只入队，HandlerThread 出队注入。 */
        private final java.util.ArrayDeque<Runnable> queue = new java.util.ArrayDeque<>();
        private boolean draining;

        Injector(Context ctx) throws Exception {
            im = (InputManager) ctx.getSystemService(Context.INPUT_SERVICE);
            if (im == null) {
                throw new IllegalStateException("拿不到 INPUT_SERVICE");
            }
            inject = InputManager.class.getMethod("injectInputEvent", InputEvent.class, int.class);
            setDisplayId = MotionEvent.class.getMethod("setDisplayId", int.class);
            // 14 参数重载：downTime, eventTime, action, count, PointerProperties[], PointerCoords[],
            // metaState, buttonState, xPrecision, yPrecision, deviceId, edgeFlags, source, displayId
            obtainMulti = MotionEvent.class.getMethod("obtain",
                    long.class, long.class, int.class, int.class,
                    MotionEvent.PointerProperties[].class, MotionEvent.PointerCoords[].class,
                    int.class, int.class, float.class, float.class,
                    int.class, int.class, int.class, int.class);

            Method flagsMethod = null;
            java.lang.reflect.Field ptrField = null;
            try {
                // Android 17 的 InputVerifier 会拒绝部分历史/厂商 MotionEvent flag，
                // 直接让 system_server 原生 abort。注入前清成标准事件。
                flagsMethod = MotionEvent.class.getDeclaredMethod(
                        "nativeSetFlags", long.class, int.class);
                flagsMethod.setAccessible(true);
                ptrField = MotionEvent.class.getDeclaredField("mNativePtr");
                ptrField.setAccessible(true);
            } catch (Throwable t) {
                android.util.Log.w("AABRIDGE_SH",
                        "无法访问 MotionEvent flags 清理入口: " + t);
            }
            setNativeFlags = flagsMethod;
            nativePtrField = ptrField;

            HandlerThread ht = new HandlerThread("aabridge-input");
            ht.setDaemon(true);
            ht.start();
            handler = new Handler(ht.getLooper());
        }

        void attach(int id) {
            displayId = id;
        }

        /** 非同步入队：保证 binder 线程不被 injectInputEvent 阻塞。 */
        void post(Runnable r) {
            synchronized (queue) {
                queue.addLast(r);
            }
            handler.post(consume);
        }

        private void drain() {
            for (;;) {
                Runnable r;
                synchronized (queue) {
                    r = queue.pollFirst();
                    if (r == null) {
                        draining = false;
                        return;
                    }
                    draining = true;
                }
                try {
                    r.run();
                } catch (Throwable t) {
                    android.util.Log.e("AABRIDGE_SH", "注入事件失败: " + t, t);
                }
            }
        }

        private void send(MotionEvent ev) {
            try {
                int flagsBefore = ev.getFlags();
                if (flagsBefore != 0) {
                    android.util.Log.i("AABRIDGE_SH", "注入前非零 flags=0x"
                            + Integer.toHexString(flagsBefore)
                            + " action=" + ev.getActionMasked()
                            + " display=" + displayId);
                }
                clearMotionFlags(ev);
                setDisplayId.invoke(ev, displayId);
                // ASYNC(0)：不阻塞、不等待 app 消费；顺序由单线程队列保证。
                boolean ok = (Boolean) inject.invoke(im, ev, 0);
                if (!ok) {
                    android.util.Log.i("AABRIDGE_SH", "injectInputEvent 返回 false display="
                            + displayId + " action=" + ev.getAction());
                }
            } catch (Throwable t) {
                android.util.Log.e("AABRIDGE_SH", "injectInputEvent 抛错: " + t, t);
            } finally {
                ev.recycle();
            }
        }

        private void clearMotionFlags(MotionEvent ev) {
            if (setNativeFlags == null || nativePtrField == null) {
                return;
            }
            try {
                long nativePtr = nativePtrField.getLong(ev);
                setNativeFlags.invoke(null, nativePtr, 0);
            } catch (Throwable t) {
                android.util.Log.w("AABRIDGE_SH", "清理 MotionEvent flags 失败: " + t);
            }
        }

        private static MotionEvent.PointerProperties[] props(int n) {
            MotionEvent.PointerProperties[] p = new MotionEvent.PointerProperties[n];
            for (int i = 0; i < n; i++) {
                p[i] = new MotionEvent.PointerProperties();
                p[i].id = i;
                p[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            }
            return p;
        }

        private static MotionEvent.PointerCoords[] coords(float... xy) {
            MotionEvent.PointerCoords[] c = new MotionEvent.PointerCoords[xy.length / 2];
            for (int i = 0; i < c.length; i++) {
                c[i] = new MotionEvent.PointerCoords();
                c[i].x = xy[i * 2];
                c[i].y = xy[i * 2 + 1];
                c[i].pressure = 1f;
                c[i].size = 1f;
            }
            return c;
        }

        /** 构造并注入一个事件；downTime 由调用方传，同一手势共用。 */
        private void event(long dt, int action, int n, float... xy) {
            try {
                long now = SystemClock.uptimeMillis();
                MotionEvent ev = (MotionEvent) obtainMulti.invoke(null,
                        dt, now, action, n, props(n), coords(xy),
                        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, displayId);
                send(ev);
            } catch (Throwable t) {
                android.util.Log.e("AABRIDGE_SH", "构造 MotionEvent 失败: " + t, t);
            }
        }

        // ---- 单指 ----
        void tap(float x, float y) {
            post(() -> {
                long dt = SystemClock.uptimeMillis();
                event(dt, MotionEvent.ACTION_DOWN, 1, x, y);
                event(dt, MotionEvent.ACTION_UP, 1, x, y);
            });
        }

        void down(float x, float y) {
            post(() -> {
                downTime = SystemClock.uptimeMillis();
                event(downTime, MotionEvent.ACTION_DOWN, 1, x, y);
            });
        }

        void move(float x, float y) {
            post(() -> event(downTime, MotionEvent.ACTION_MOVE, 1, x, y));
        }

        void up(float x, float y) {
            post(() -> {
                event(downTime, MotionEvent.ACTION_UP, 1, x, y);
                downTime = 0;
            });
        }

        // ---- 双指 ----
        void down2(float x1, float y1, float x2, float y2) {
            post(() -> {
                downTime = SystemClock.uptimeMillis();
                event(downTime, MotionEvent.ACTION_DOWN, 1, x1, y1);
                event(downTime, MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        2, x1, y1, x2, y2);
            });
        }

        void move2(float x1, float y1, float x2, float y2) {
            post(() -> event(downTime, MotionEvent.ACTION_MOVE, 2, x1, y1, x2, y2));
        }

        void up2(float x1, float y1, float x2, float y2) {
            post(() -> {
                event(downTime, MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        2, x1, y1, x2, y2);
                event(downTime, MotionEvent.ACTION_UP, 1, x1, y1);
                downTime = 0;
            });
        }
    }

    private final Context base;
    private volatile Injector injector;
    private VirtualDisplay vd;
    private volatile int displayId = -1;
    /** 最近一次手势落点（app 侧 onScroll 从这里起手，抬起时也要给坐标）。 */
    private volatile float lastX, lastY, lastX1, lastY1, lastX2, lastY2;

    public TaskUserService() {
        this(null);
    }

    /** Shizuku 会优先用这个构造器，把 shell 的 Context 传进来。 */
    public TaskUserService(Context context) {
        base = context;
    }

    @Override
    public int create(Surface out, int width, int height, int dpi) {
        try {
            destroy();
            killStalePeers();
            Context ctx = base != null ? base : systemContext();
            // Shizuku 可能传入 AABridge 的应用 Context，但 UserService 实际运行在
            // shell/root UID 下。DMS 会校验 packageName 与 Binder 调用方 UID 一致，
            // 因此不能直接使用 Context 里的应用包名。
            int processUid = Process.myUid();
            String pkg;
            if (processUid == Process.SHELL_UID) {
                pkg = "com.android.shell";
            } else if (processUid == Process.ROOT_UID) {
                // root 没有普通应用包归属；Android 自身的 root 建屏路径传 null。
                pkg = null;
            } else {
                pkg = ctx.getPackageName();
            }
            final String usePkg = pkg;
            Context renamed = new ContextWrapper(ctx) {
                @Override
                public String getPackageName() {
                    return usePkg;
                }
            };
            android.util.Log.i("AABRIDGE_SH",
                    "建屏请求 uid=" + processUid + " package=" + usePkg
                            + " size=" + Math.max(320, width) + "x" + Math.max(240, height));
            Constructor<DisplayManager> ctor =
                    DisplayManager.class.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            DisplayManager dm = ctor.newInstance(renamed);

            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | FLAG_TRUSTED
                    | FLAG_OWN_CONTENT_ONLY | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED;
            vd = dm.createVirtualDisplay("aabridge-task",
                    Math.max(320, width), Math.max(240, height), dpi > 0 ? dpi : 160,
                    out, flags);
            if (vd == null || vd.getDisplay() == null) {
                return -1;
            }
            displayId = vd.getDisplay().getDisplayId();
            if (injector == null) {
                try {
                    injector = new Injector(ctx);
                    injector.attach(displayId);
                    android.util.Log.i("AABRIDGE_SH", "触摸注入器就绪 display=" + displayId);
                } catch (Throwable t) {
                    android.util.Log.e("AABRIDGE_SH", "触摸注入器初始化失败: " + t, t);
                }
            } else {
                injector.attach(displayId);
            }
            return displayId;
        } catch (Throwable t) {
            android.util.Log.e("AABRIDGE_SH", "建屏失败: " + t, t);
            return -1;
        }
    }

    /**
     * 自适应 AA 的布局变化（分屏 / 全屏 / 侧栏）。
     *
     * <p>顺序很重要：<b>先 resize 再 setSurface</b>。反过来的话，新 Surface 会先按旧尺寸
     * 被配置一次，画面会抖一帧；先改 display 几何，新 Surface 接管时尺寸已经是对的。
     *
     * <p>这里绝不能 release + create：display 一没，搬上去的 Activity 就被系统退回主屏，
     * 再 {@code am start} 回来要一两秒，用户看到的就是黑屏。
     */
    @Override
    public int resize(Surface out, int width, int height, int dpi) {
        if (vd == null) {
            return create(out, width, height, dpi);
        }
        try {
            int w = Math.max(320, width);
            int h = Math.max(240, height);
            int d = dpi > 0 ? dpi : 160;
            vd.resize(w, h, d);
            if (out != null && out.isValid()) {
                vd.setSurface(out);
            }
            android.util.Log.i("AABRIDGE_SH",
                    "自适应 " + w + "x" + h + " dpi=" + d + " id=" + displayId);
            return displayId;
        } catch (Throwable t) {
            android.util.Log.e("AABRIDGE_SH", "自适应失败: " + t, t);
            return -1;
        }
    }

    /**
     * 搬 app 上屏。用 ActivityTaskManager.startActivity + setLaunchDisplayId（进程内 binder 调用，
     * 比 fork shell 跑 am 脚本快），且已存在的 task 会自动移到目标屏 —— 目标 app 把自己重定向回
     * 主屏时也能拉回来。失败时回退到 am start，保证兼容性。
     */
    @Override
    public void launch(String component, String extras) {
        if (displayId < 0 || component == null || component.isEmpty()) {
            return;
        }
        try {
            ComponentName cn = ComponentName.unflattenFromString(component);
            if (cn == null) {
                throw new IllegalArgumentException("组件名非法: " + component);
            }
            Intent intent = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(cn)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            Bundle extra = parseExtras(extras);
            if (extra != null && !extra.isEmpty()) {
                intent.putExtras(extra);
            }
            Bundle options = ActivityOptions.makeBasic()
                    .setLaunchDisplayId(displayId).toBundle();
            Object atm = Class.forName("android.app.ActivityTaskManager")
                    .getMethod("getService").invoke(null);
            Method startActivity = null;
            Object[] args = null;
            for (Method m : atm.getClass().getMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (!m.getName().equals("startActivity")) {
                    continue;
                }
                if (p.length == 11 && p[3] == Intent.class) {
                    // API 30+: (caller, callingPackage, callingFeatureId, intent, resolvedType,
                    //          resultTo, resultWho, requestCode, flags, profilerInfo, options)
                    args = new Object[]{null, "com.android.shell", null, intent,
                            null, null, null, 0, 0, null, options};
                    startActivity = m;
                    break;
                }
                if (p.length == 10 && p[2] == Intent.class) {
                    // API 29: 没有 callingFeatureId
                    args = new Object[]{null, "com.android.shell", intent,
                            null, null, 0, 0, null, options};
                    startActivity = m;
                    break;
                }
            }
            if (startActivity == null) {
                throw new NoSuchMethodException("startActivity 签名不匹配");
            }
            int res = (Integer) startActivity.invoke(atm, args);
            if (res < 0) {
                throw new IllegalStateException("startActivity 返回 " + res);
            }
            android.util.Log.i("AABRIDGE_SH", "搬屏(binder) " + component
                    + " → display " + displayId + " extras=[" + extras + "]");
            return;
        } catch (Throwable t) {
            android.util.Log.i("AABRIDGE_SH", "binder 启动失败，回退 am start: " + t);
        }
        String line = "am start --display " + displayId + " -n " + component;
        if (extras != null && !extras.trim().isEmpty()) {
            line += " " + extras.trim();
        }
        android.util.Log.i("AABRIDGE_SH", "搬屏 " + line);
        exec(line);
    }

    /** 解析 am start 风格的 extras："--ez isUcarMode true --ei screenMode 0"。 */
    private static Bundle parseExtras(String extras) {
        Bundle b = new Bundle();
        if (extras == null || extras.trim().isEmpty()) {
            return b;
        }
        String[] tok = extras.trim().split("\\s+");
        for (int i = 0; i + 2 < tok.length; i += 3) {
            String flag = tok[i];
            String key = tok[i + 1];
            String value = tok[i + 2];
            try {
                switch (flag) {
                    case "--ez":
                        b.putBoolean(key, Boolean.parseBoolean(value));
                        break;
                    case "--ei":
                        b.putInt(key, Integer.parseInt(value));
                        break;
                    case "--el":
                        b.putLong(key, Long.parseLong(value));
                        break;
                    case "--ef":
                        b.putFloat(key, Float.parseFloat(value));
                        break;
                    case "--es":
                        b.putString(key, value);
                        break;
                    default:
                        android.util.Log.i("AABRIDGE_SH", "未识别的 extra: " + flag);
                        break;
                }
            } catch (Throwable t) {
                android.util.Log.i("AABRIDGE_SH", "extra 解析失败 " + key + "=" + value + ": " + t);
            }
        }
        return b;
    }

    @Override
    public void tap(float x, float y) {
        Injector in = injector;
        if (in == null || displayId < 0) {
            return;
        }
        lastX = x;
        lastY = y;
        in.tap(x, y);
    }

    @Override
    public void down(float x, float y) {
        Injector in = injector;
        if (in == null || displayId < 0) {
            return;
        }
        lastX = x;
        lastY = y;
        in.down(x, y);
    }

    @Override
    public void move(float x, float y) {
        Injector in = injector;
        if (in == null || displayId < 0) {
            return;
        }
        lastX = x;
        lastY = y;
        in.move(x, y);
    }

    @Override
    public void up() {
        Injector in = injector;
        if (in == null || displayId < 0) {
            return;
        }
        in.up(lastX, lastY);
    }

    @Override
    public void down2(float x1, float y1, float x2, float y2) {
        Injector in = injector;
        if (in == null || displayId < 0) {
            return;
        }
        lastX1 = x1; lastY1 = y1; lastX2 = x2; lastY2 = y2;
        in.down2(x1, y1, x2, y2);
    }

    @Override
    public void move2(float x1, float y1, float x2, float y2) {
        Injector in = injector;
        if (in == null || displayId < 0) {
            return;
        }
        lastX1 = x1; lastY1 = y1; lastX2 = x2; lastY2 = y2;
        in.move2(x1, y1, x2, y2);
    }

    @Override
    public void up2() {
        Injector in = injector;
        if (in == null || displayId < 0) {
            return;
        }
        in.up2(lastX1, lastY1, lastX2, lastY2);
    }

    @Override
    public void key(int keyCode) {
        if (displayId < 0) {
            return;
        }
        exec("input -d " + displayId + " keyevent " + keyCode);
    }

    @Override
    public void destroy() {
        if (vd != null) {
            try {
                vd.release();
            } catch (Throwable ignored) {
            }
            vd = null;
        }
        displayId = -1;
    }

    private static void exec(String line) {
        try {
            new ProcessBuilder("/system/bin/sh", "-c", line).start();
        } catch (Throwable t) {
            android.util.Log.e("AABRIDGE_SH", "执行失败: " + line, t);
        }
    }

    /**
     * 清掉上一代 UserService 进程。
     *
     * <p>宿主 app 进程被杀/覆盖安装后，Shizuku 只摘掉 binder 连接，:task 进程本身不会退出。
     * 它们各自还攥着一块 aabridge-task 虚拟屏 —— 越积越多，SurfaceFlinger 每帧都在
     * {@code dequeueBuffer failed -19}，旧屏还占着 displayId 不放。建屏前先扫一遍 /proc，
     * 把除自己以外的同名进程全干掉（本进程有 root，能杀）。
     */
    private static void killStalePeers() {
        int self = android.os.Process.myPid();
        // 一条 ps + awk 解决：逐条遍历 /proc 再 fork tr 会跑上几秒，把 binder 线程堵死（ANR）。
        // 异步执行，不 waitFor —— 旧进程晚几百毫秒被杀也没关系，新屏已经在建了。
        // 顺带把已废弃路线留下的 app_process 调试进程（MirrorHost / TaskProbe / RootGateway）
        // 一起清掉，它们各自还攥着一块虚拟屏不放。
        exec("for p in $(ps -A -o PID,ARGS 2>/dev/null | awk '"
                + "$2==\"com.giga.aabridge:task\" "
                + "|| ($2==\"app_process\" "
                + "&& $0 ~ /giga\\.aabridge\\.core\\.(MirrorHost|TaskProbe|RootGateway)/)"
                + "{print $1}'); do "
                + "[ \"$p\" = \"" + self + "\" ] || kill -9 $p 2>/dev/null; done");
    }

    private static Context systemContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Method systemMain = at.getDeclaredMethod("systemMain");
        systemMain.setAccessible(true);
        Object thread = systemMain.invoke(null);
        Method getSystemContext = at.getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        return (Context) getSystemContext.invoke(thread);
    }
}
