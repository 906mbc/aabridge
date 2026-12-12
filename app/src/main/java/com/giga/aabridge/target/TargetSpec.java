package com.giga.aabridge.target;

import android.text.TextUtils;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * 目标 app 的描述。<b>这是换高德底包唯一需要动的东西</b>：
 * 只存包名、入口、上屏模式与画布尺寸，不引用高德任何类、不读高德资源、不 patch 高德 APK。
 *
 * <p>两个模式决定了桥接层怎么把目标投上虚拟屏：
 * <ul>
 *   <li>{@link #MODE_PRESENTATION}（默认/推荐）：目标 app 自带副屏渲染能力，
 *       通过 {@code DisplayManager.getDisplays(DISPLAY_CATEGORY_PRESENTATION)} 发现副屏，
 *       自己把内容画到副屏 Surface 上。桥接层只要给虚拟屏带上 PRESENTATION 标记，
 *       普通启动主 Activity 即可，<b>完全不需要把 task 搬到虚拟屏</b>，因此不存在
 *       Android 16 上 {@code canHostTasks=false} 被系统拒屏、或目标自己跳回主屏的问题。
 *       高德「飞屏版」就是这种。</li>
 *   <li>{@link #MODE_TASK}（兜底/对比）：目标没有副屏能力，必须把它整个 Activity 搬到
 *       虚拟屏。这需要 root/shell 代发 {@code am start --display} + {@code move-stack}。
 *       在 Android 16 上普通底包这条路被系统层硬挡（canHostTasks=false），所以仅作兼容保留。</li>
 * </ul>
 *
 * <p>w/h/dpi 是 presentation 模式建议的副屏画布尺寸：飞屏版按固定尺寸布局，给错尺寸会越界
 * 或只画一块小卡片；给对尺寸（如 1920x720/240）才铺满。AA 宿主场景下虚拟屏尺寸由车机分辨率
 * 决定（宿主 Surface 给定），配置尺寸主要服务自检页和「想要特定画布」的场景。
 *
 * <p>activity 留空时用 PackageManager.getLaunchIntentForPackage 自动找入口，对绝大多数换包够用；
 * 只有车机版这种「LAUNCHER 是辅助页、真正主界面是另一个 Activity」才需要显式指定。
 */
public final class TargetSpec {

    public static final String MODE_PRESENTATION = "presentation";
    public static final String MODE_TASK = "task";
    /** 整屏镜像：由 root 侧把主屏镜像出来走 GPU 合成，画面与手机主屏完全一致。 */
    public static final String MODE_MIRROR = "mirror";

    public String id;
    public String label;
    public String pkg;
    public String activity;
    /** @see #MODE_PRESENTATION */
    public String mode = MODE_PRESENTATION;
    /** presentation 模式建议画布宽，0 = 跟随宿主 / 默认 */
    public int w;
    /** presentation 模式建议画布高，0 = 跟随宿主 / 默认 */
    public int h;
    /** presentation 模式建议画布 dpi，0 = 跟随宿主 / 默认 */
    public int dpi;
    /** 附加到 am start 命令尾部的参数，例如 "--ez isUcarMode true --ei screenMode 0"。 */
    public String launchExtras;

    public TargetSpec(String id, String label, String pkg, String activity) {
        this(id, label, pkg, activity, MODE_PRESENTATION, 0, 0, 0, "");
    }

    public TargetSpec(String id, String label, String pkg, String activity,
                      String mode, int w, int h, int dpi) {
        this(id, label, pkg, activity, mode, w, h, dpi, "");
    }

    public TargetSpec(String id, String label, String pkg, String activity,
                      String mode, int w, int h, int dpi, String launchExtras) {
        this.id = id;
        this.label = label;
        this.pkg = pkg;
        this.activity = activity;
        if (!TextUtils.isEmpty(mode)) {
            this.mode = mode;
        }
        this.w = w;
        this.h = h;
        this.dpi = dpi;
        this.launchExtras = launchExtras == null ? "" : launchExtras;
    }

    /** 深拷贝：normalize 前用，避免改到列表/配置里那份原始 spec。 */
    public TargetSpec(TargetSpec other) {
        this(other.id, other.label, other.pkg, other.activity,
                other.mode, other.w, other.h, other.dpi, other.launchExtras);
    }

    public static TargetSpec fromJson(JSONObject o) {
        return new TargetSpec(
                o.optString("id", ""),
                o.optString("label", ""),
                o.optString("package", ""),
                o.optString("activity", ""),
                o.optString("mode", MODE_PRESENTATION),
                o.optInt("w", 0),
                o.optInt("h", 0),
                o.optInt("dpi", 0),
                o.optString("launchExtras", ""));
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("label", label);
            o.put("package", pkg);
            o.put("activity", activity);
            o.put("mode", mode);
            o.put("w", w);
            o.put("h", h);
            o.put("dpi", dpi);
            o.put("launchExtras", launchExtras == null ? "" : launchExtras);
        } catch (JSONException ignored) {
        }
        return o;
    }

    /** am start 用的完整 extras 串（可能为空）。 */
    public String extras() {
        return launchExtras == null ? "" : launchExtras.trim();
    }

    public boolean hasExtras() {
        return !extras().isEmpty();
    }

    public boolean isTaskMode() {
        return MODE_TASK.equals(mode);
    }

    public boolean isMirrorMode() {
        return MODE_MIRROR.equals(mode);
    }

    public boolean hasExplicitActivity() {
        return !TextUtils.isEmpty(activity);
    }

    /** presentation 模式建议画布尺寸是否都给出了。 */
    public boolean hasCanvas() {
        return w > 0 && h > 0 && dpi > 0;
    }

    public String describe() {
        return label + " [" + pkg
                + (hasExplicitActivity() ? " / " + activity : "")
                + " · " + mode + "]";
    }
}
