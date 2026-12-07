# AABridge

把**任意 Android 应用**投到 Android Auto 车机屏幕上，并让车机的触摸/滑动回传到该应用。

桥接层不改动、不重签任何目标 app 的 APK，只通过「包名 + 入口 Activity + 启动参数」描述目标。高德手机版、高德车机版、普通第三方 app 都可以作为目标。

```
手机 AABridge（AA NAVIGATION 模板，拿宿主 Surface）
        │  Surface 经 AIDL 过 binder
        ▼
Shizuku UserService（shell 身份，:task 进程）
        │  createVirtualDisplay(PUBLIC|TRUSTED|OWN_CONTENT_ONLY|OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED)
        ▼
虚拟屏 ──→ 目标 app 的窗口/副屏渲染 ──→ AA 宿主 Surface ──→ 车机屏幕
   ▲
   └── InputManager.injectInputEvent(DOWN/MOVE/UP + 双指) ← AA 手势回注
```

## 功能

- **AA 侧只做一件事**：把宿主给的 Surface 交给虚拟屏，不套娃、不镜像手机主屏。
- **主界面是应用抽屉**：图标取 launcher 的 `ResolveInfo.loadIcon` 并统一按 adaptive icon 显示；背景用手机 launcher 应用列表同款中灰色（#C6C6C6），白色图标也看得清。点击即锁定目标。
- **三种上屏模式**（`TargetSpec.mode`）：
  | 模式 | 做法 | 适用 |
  |---|---|---|
  | `task` | 把目标 Activity 整窗搬到虚拟屏 | 普通 app（含高德手机版 `UcarMapActivity`）；手机无副屏自渲染能力时唯一可用 |
  | `presentation` | 虚拟屏带 PRESENTATION 标记，目标 app 自己把内容画到副屏 | 高德飞屏版等自带副屏渲染的底包 |
  | `mirror` | MediaProjection 采集主屏，等比合成到画布 | 想原样看手机屏（含搜索框/底栏） |
- **手势回注**：AA 的 `onClick/onScroll/onFling/onScale` 被拼成连续手势，在 shell 进程用 `InputManager.injectInputEvent` 直接注入虚拟屏，单指拖动、双指缩放都可用。
- **自适应车机窗口**：AA 分屏/全屏/侧栏变化时读取稳定区（stable area），只 `resize` 虚拟屏不重建，目标 app 就地重排；切后台只断输出不释放屏，回来重挂 Surface，导航不会重新规划。
- **高德手机版特化**：自动改写为 `com.autonavi.map.activity.UcarMapActivity`，附 `--ez isUcarMode true --ei screenMode 0`，并强制走 `task` 模式。
- **车机抽屉模式**：`--ez isUcarMode true` 启动主界面时，点图标把 app 启动到抽屉当前所在的 display（车机虚拟屏），不改锁定配置、不建屏；display 承载不了 task 时自动回退主屏。图标按 display 长边 1/13 自适应（虚拟屏 1280 宽时约 98px），网格与手机模式共用一套自适应逻辑。

## 环境要求

| 项 | 要求 |
|---|---|
| 手机 | Android 8.0（API 26）及以上 |
| Android Auto | 车机端能看到 AABridge；AA 客户端需开启 **Unknown sources / 未知来源**（侧载 AA 应用必须） |
| Shizuku | 已启动（root 或无线调试），并授权给 AABridge —— `task` 模式建屏依赖它 |
| 目标 app | 已安装；主界面列表只列带 `LAUNCHER` 入口的第三方应用 |

镜像（`mirror`）模式另需一次性允许系统录屏授权，且必须在手机上先授权再去车机使用（AA 界面里没法弹授权框）。

## 构建

依赖已随仓库提供：`app/libs/*.aar`（Shizuku 13.1.5 三个 AAR）、`androidx.car.app:app:1.7.0` 从 Maven 拉取。

```bash
# 本机验证过的工具链：JDK 17 + Gradle 8.2 + Android SDK 34
export JAVA_HOME=/path/to/jdk-17
unset HTTP_PROXY HTTPS_PROXY http_proxy https_proxy ALL_PROXY all_proxy   # 代理会劫持 Gradle
gradle -p <repo> --offline :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。

当前版本 `6.21-adaptive-icon-98px`（versionCode 52）。debug 构建使用 Android Debug 签名；覆盖安装需要签名一致，换签名请先卸载旧版。

## 安装

```bash
adb install -r app-debug.apk
adb shell pm enable com.giga.aabridge
```

> **不要带 `-i com.android.vending`**：历史版本中以 vending 作为 installer 会导致 AA 侧 Customize launcher 不显示应用。安装后 `installerPackageName` 应保持 `null`。
> 不要对 AABridge 执行 `force stop` / 清数据来“刷新”——会中断正在跑的 AA 会话。

## 使用

### 1. 手机端锁定目标（默认）

从桌面打开 AABridge → 点某个应用图标 → 提示“已锁定”。该选择写入 `SharedPreferences`（`aabridge_target`），AA 会话每次上屏都读它。

### 2. 车机端显示

在车机 AA 菜单进入 AABridge（Android Auto 里显示为导航类应用）。车机拿到 Surface 后自动建虚拟屏并把锁定的 app 搬上去。首次进入车机侧会有一两秒建屏时间。

### 3. 车机抽屉（直接打开，不投屏）

```
adb shell am start -n com.giga.aabridge/.ui.SelfTestActivity --ez isUcarMode true
```

- `isUcarMode=true`：点图标 → `TargetLauncher.openOnDisplay()` 用 `setLaunchDisplayId` 把 app 启动到抽屉所在 display（车机虚拟屏，高德自动进 Ucar 车机界面），不写锁定、不建屏；失败自动回退 `openOnMain()` 到主屏。
- 默认 `false`：原来的锁定逻辑不变。

> 注意：如果 `SelfTestActivity` 已在栈顶，再次 `am start` 会复用实例且 `extra` 不更新（没有 `onNewIntent`）。测车机模式时确保它不在栈顶。

## 目标配置

预设在 `app/src/main/assets/targets.json`：

```json
{
  "default": "amapauto_task",
  "presets": [
    {
      "id": "amapauto_task",
      "label": "高德车机版 · 完整界面（搬屏）",
      "package": "com.autonavi.amapauto",
      "activity": "com.autonavi.auto.MainMapActivity",
      "mode": "task",
      "w": 1280, "h": 720, "dpi": 160
    }
  ]
}
```

字段：`package`、`activity`（留空 = 用 LAUNCHER 入口）、`mode`（`task`/`presentation`/`mirror`）、`w/h/dpi`（建议画布，主要用于自检/副屏布局）、`launchExtras`（`am start` 风格参数）。

`launchExtras` 支持 `--ez 布尔`、`--ei 整数`、`--el 长整型`、`--ef 浮点`、`--es 字符串`，例如高德手机版：

```
--ez isUcarMode true --ei screenMode 0
```

换高德底包三种方式：包名不变 → 无需操作；包名/入口变了 → 主界面点选一次（写 SharedPreferences）；批量分发 → 改 `targets.json` 重新打包。桥接层不引用高德任何类、不读高德资源、不 patch 高德 APK。

## 目录结构

```
app/src/main/
├── AndroidManifest.xml                 # AA 服务、SelfTestActivity、ShizukuProvider、广播接收器
├── assets/targets.json                 # 预设目标
├── aidl/.../ITaskService.aidl           # app ↔ shell 进程的 AIDL 接口
└── java/com/giga/aabridge/
    ├── aa/
    │   ├── BridgeCarAppService.java    # AA 入口，NAVIGATION 类目模板（唯一能拿 Surface 的模板）
    │   ├── BridgeScreen.java           # NavigationTemplate + SurfaceCallback 注册
    │   └── BridgeSurface.java          # 编排：Surface → 上屏 → 手势，稳定区/切后台处理
    ├── core/
    │   ├── BridgeDisplay.java          # 普通 presentation 虚拟屏（不常用路径）
    │   ├── ScreenMirror.java / MirrorAuth.java / MirrorService.java  # 镜像模式
    │   └── BridgeLog.java              # logcat 一行 + 内存环形缓冲
    ├── input/
    │   ├── InputChannel.java           # 输入通道抽象
    │   ├── ShizukuInput.java           # 手势状态机（DOWN/MOVE/UP、idle 120ms 抬手、双指）
    │   └── ShellInput.java             # 旧的输入通道（注入主屏，镜像/presentation 用）
    ├── priv/
    │   ├── ShizukuBridge.java          # 绑定 UserService，转发所有调用
    │   ├── TaskUserService.java        # shell 进程：建屏、resize、搬 app、注入事件
    │   ├── RootRunner.java / Priv.java / CommandRunner.java           # root 命令通道
    │   ├── DebugReceiver.java          # adb 广播改虚拟屏几何
    │   └── FlyscreenReceiver.java      # 飞屏版布局覆盖助手
    ├── target/
    │   ├── TargetSpec.java             # 目标描述（包名/入口/模式/画布/extras）
    │   ├── TargetCatalog.java          # 预设 + 动态发现 + 归一化（高德特化）
    │   └── TargetLauncher.java         # 启动/搬屏/直接打开
    └── ui/SelfTestActivity.java        # 抽屉式主界面
```

## 调试

```bash
# app 侧日志
adb logcat -d -s AABRIDGE
# shell 进程（建屏/注入/搬屏）日志
adb logcat -d -s AABRIDGE_SH

# 不接车机，手动改虚拟屏几何，验证自适应链路
adb shell am broadcast -a com.giga.aabridge.RESIZE --ei w 862 --ei h 900 --ei dpi 190

# 飞屏版布局文件检查/覆盖（需显式 -n，Android 8+ 静态接收器不收隐式广播）
adb shell am broadcast -n com.giga.aabridge/.priv.FlyscreenReceiver \
    -a com.giga.aabridge.FLY --es cmd inspect
adb shell am broadcast -n com.giga.aabridge/.priv.FlyscreenReceiver \
    -a com.giga.aabridge.FLY --es cmd apply \
    --es path /sdcard/Download/aabridge/MultipleScreen_fullscreen.json
```

## 关键实现说明

- **为什么用 Shizuku UserService**：`ADD_TRUSTED_DISPLAY` 是 signature 权限，普通 app 建不出可承载 Activity 的虚拟屏；而 AA 给的 `Surface` 只能由持有它的进程交给 `createVirtualDisplay`，且 SELinux 不允许 untrusted_app 随便找到自定义服务。Shizuku 的 UserService 同时提供「shell 身份」和「现成 binder 通道」，`Surface` 作为 Parcelable 直接过河。
- **虚拟屏 flags**：`PUBLIC`（允许别的 app 窗口上屏）| `TRUSTED`（允许承载 task）| `OWN_CONTENT_ONLY`（**必须**：只显示本屏内容，否则空窗期镜像 display0，AA 里出现无限套娃）| `OWN_DISPLAY_GROUP` + `ALWAYS_UNLOCKED`（锁屏后仍显示；`ALWAYS_UNLOCKED` 只在独立 display group 生效，缺 `OWN_DISPLAY_GROUP` 会被静默忽略）。
- **自适应**：AA 的 `SurfaceCallback` 在布局变化时重发 `onSurfaceAvailable`。同一目标只 `resize` 不重建，避免 Activity 被退回主屏导致重新导航；稳定区底边/右边用于裁掉会被 AA 媒体卡片遮住的区域（阈值 24px，避免无意义重排）。
- **切后台保活**：`onSurfaceDestroyed` 只标记 `surfaceDetached`，不释放虚拟屏；`onSurfaceAvailable` 带新 Surface 回来时 `resize(null → newSurface)` 重挂。只有 `Screen` 真正销毁（AA 会话结束）才延迟 2 秒释放。
- **触摸为什么不用 `input` 命令**：AA 的 `onScroll` 每秒几十次，旧实现每次 fork 一个 `sh + input` 进程，多条 swipe 并发交错导致卡顿。现在 down/move/up 通过 AIDL 入队，shell 侧单 `HandlerThread` 用 `InputManager.injectInputEvent` 串行注入；同一手势共用 `downTime`，同一通道下双指共用一组 `PointerProperties/Coords`。AA 没有明确的 UP 回调，靠 120ms idle 超时抬手。
- **Android 16 限制**：`OWN_CONTENT_ONLY` 虚拟屏的 `canHostTasks=false`，系统层拒绝承载 task，普通底包的 `task` 模式在这类版本上不可用；`presentation` 模式不受影响。
- **不能加 `SUPPORTS_TOUCH`**：本机 ROM 把该位当成 `SHOW_WHEN_LOCKED_INSECURE`，PUBLIC 屏加它会抛 `IllegalArgumentException`。触摸改由 `InputManager` 注入。
- **宿主 Surface 不能用 EGL**：AA 给的 Surface 执行 `eglCreateWindowSurface` 一律 `0x3003 BAD_ALLOC`，镜像模式退回 `lockHardwareCanvas` + Canvas 合成（等比居中，两侧补黑）。

## 版本历史

| 版本 | 变更 |
|---|---|
| 6.10 | 虚拟屏加 `OWN_CONTENT_ONLY`，解决 AA 套 AA 无限嵌套 |
| 6.11 | 切后台不释放虚拟屏，回来重挂 Surface，避免重新导航 |
| 6.12 | 搬屏改 binder `startActivity` + `setLaunchDisplayId` |
| 6.13 | 补 `OWN_DISPLAY_GROUP`，让 `ALWAYS_UNLOCKED` 在锁屏下真正生效 |
| 6.14 | 触摸注入改为 `InputManager.injectInputEvent`，拆 down/move/up 原语，支持双指 |
| 6.15 | 主界面改抽屉式图标网格，列数按宽度自适应 |
| 6.16 | 主界面支持 `--ez isUcarMode true`，点图标直接打开 app |
| 6.17 | 列数改在 `onMeasure` 计算（修复卡在 2 列），格宽 78dp |
| 6.18 | 车机模式格宽单独用 110dp，手机模式仍 78dp |
| 6.21 | 抽屉图标统一按 adaptive icon 显示；车机模式图标固定 98px、launcher 灰色背景 (#C6C6C6)、横纵间距均匀居中 |
| 6.21+ | 合入 master 6.20：列表剔除未安装/停用 app，锁定目标卸载后自动回退锁定自身 |
