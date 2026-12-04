package com.giga.aabridge.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.giga.aabridge.priv.ShizukuBridge;
import com.giga.aabridge.target.TargetCatalog;
import com.giga.aabridge.target.TargetLauncher;
import com.giga.aabridge.target.TargetSpec;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 手机端主界面：做成系统抽屉那样的图标网格，点选即锁定投屏目标。
 *
 * <p>图标直接取 {@link ResolveInfo#loadIcon(PackageManager)} —— 和 launcher 显示的是同一份
 * （adaptive icon 也照常渲染），不用自己画。横竖屏切换不锁方向，GridView 的列数在
 * {@link #onSizeChanged} 里按可用宽度重算，竖屏少列、横屏多列。
 *
 * <p>选择写入 SharedPreferences，AA 会话侧（{@link com.giga.aabridge.aa.BridgeSurface}）
 * 每次上屏都读这份配置，所以「主界面锁定谁，AA 里就显示谁」。高德手机版会被
 * {@link TargetCatalog#normalize} 自动换成 UcarMapActivity 车机入口。
 */
public final class SelfTestActivity extends Activity {

    /** 手机模式每格目标宽度（dp）：列数 = 可用宽度 / 它，向下取整，尽量多显示。 */
    private static final float CELL_MIN_DP = 78f;
    /** 车机模式（ucarMode）格宽：远距离观看，格子更大、列更少。 */
    private static final float CELL_MIN_DP_UCAR = 220f;
    private static final int ICON_DP = 48;
    /** 车机模式图标 144dp，配 220dp 格宽；手机模式仍 48dp。 */
    private static final int ICON_DP_UCAR = 144;

    private static final class AppItem {
        final TargetSpec spec;
        final Drawable icon;

        AppItem(TargetSpec spec, Drawable icon) {
            this.spec = spec;
            this.icon = icon;
        }
    }

    /** 按真实可用宽度定列数：横屏越宽列越多，竖屏收窄，始终尽量铺满。 */
    private static final class AutoGrid extends GridView {
        private final int cellPx;

        AutoGrid(Context ctx, float cellDp) {
            super(ctx);
            cellPx = Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                    cellDp, ctx.getResources().getDisplayMetrics()));
            setHorizontalSpacing(dp(ctx, 4));
            setVerticalSpacing(dp(ctx, 10));
            setPadding(dp(ctx, 8), dp(ctx, 4), dp(ctx, 8), dp(ctx, 8));
            setClipToPadding(false);
        }

        /**
         * 用测量阶段拿到的宽度定列数，而不是 onSizeChanged：
         * setNumColumns 会触发重新 measure，放在 onSizeChanged 里靠宽度回调不可靠
         * （实测一直卡在默认 2 列）。这里每次 measure 都按当前宽度算，横竖屏/分屏都对。
         * 向下取整保证每格不小于 cellPx；列数变化才 setNumColumns，避免重复 layout。
         */
        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int avail = width - getPaddingLeft() - getPaddingRight();
            if (avail > 0 && cellPx > 0) {
                int cols = Math.max(2, avail / cellPx);
                if (cols != getNumColumns()) {
                    setNumColumns(cols);
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }

        private static int dp(Context c, float v) {
            return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                    v, c.getResources().getDisplayMetrics()));
        }
    }

    /** 启动参数 "--ez isUcarMode true"：点图标直接打开 app，不走锁定逻辑。默认 false。 */
    private static final String EXTRA_UCAR_MODE = "isUcarMode";

    private final List<AppItem> items = new ArrayList<>();
    private AppAdapter adapter;
    private TextView lockedView;
    private String lockedPkg;
    private boolean ucarMode;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // "am start ... --ez isUcarMode true" 时切到「点图标即打开」模式；
        // 车机 AOA 拉起自绘抽屉时用，不走投屏锁定。默认 false = 原来的锁定逻辑。
        ucarMode = getIntent().getBooleanExtra(EXTRA_UCAR_MODE, false);

        // 普通模式才需要建屏：车机模式只是个本地 app 抽屉，点击直接 startActivity，
        // 不碰虚拟屏/Shizuku，省掉授权和建屏开销。
        if (!ucarMode) {
            ShizukuBridge.ensure(this, () -> {
            });
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);

        TextView title = new TextView(this);
        title.setText(ucarMode ? "选择应用" : "选择投屏应用");
        title.setTextColor(Color.BLACK);
        title.setTextSize(20f);
        title.setPadding(dp(18), dp(18), dp(18), dp(4));
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText(ucarMode
                ? "点图标即打开应用（车机模式）。"
                : "点图标即锁定，Android Auto 车机画面显示这个应用。");
        hint.setTextColor(Color.DKGRAY);
        hint.setTextSize(12f);
        hint.setPadding(dp(18), 0, dp(18), dp(6));
        root.addView(hint);

        if (!ucarMode) {
            lockedView = new TextView(this);
            lockedView.setTextColor(Color.rgb(0x16, 0x77, 0xFF));
            lockedView.setTextSize(13f);
            lockedView.setPadding(dp(18), 0, dp(18), dp(10));
            root.addView(lockedView);
        }

        buildTargetList();
        adapter = new AppAdapter();
        AutoGrid grid = new AutoGrid(this, ucarMode ? CELL_MIN_DP_UCAR : CELL_MIN_DP);
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((AdapterView<?> parent, View v, int pos, long id) -> {
            AppItem it = items.get(pos);
            if (ucarMode) {
                // 车机模式：直接把 app 打开到主屏，不改锁定配置、不搬虚拟屏。
                Toast.makeText(this, TargetLauncher.openOnMain(this, it.spec),
                        Toast.LENGTH_SHORT).show();
                return;
            }
            TargetCatalog.saveCurrent(this, it.spec);
            refreshLocked();
            String msg = "已锁定：" + it.spec.label;
            if (TargetCatalog.AMAP_PHONE_PKG.equals(it.spec.pkg)) {
                msg += "（车机模式 UcarMapActivity）";
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        });
        grid.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(grid);

        setContentView(root);
        refreshLocked();
    }

    private void buildTargetList() {
        items.clear();
        // 一次扫描拿到所有 LAUNCHER 图标，按包名索引 —— 和 launcher 用的是同一份 Drawable。
        Map<String, Drawable> icons = new HashMap<>();
        PackageManager pm = getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo ri : pm.queryIntentActivities(main, 0)) {
            if (ri.activityInfo == null) {
                continue;
            }
            Drawable icon = ri.loadIcon(pm);
            if (icon != null) {
                icons.put(ri.activityInfo.packageName, icon);
            }
        }
        Drawable fallback = pm.getDefaultActivityIcon();
        for (TargetSpec t : TargetCatalog.installed(this, getPackageName())) {
            Drawable icon = icons.get(t.pkg);
            items.add(new AppItem(t, icon != null ? icon : fallback));
        }
    }

    private void refreshLocked() {
        TargetSpec cur = TargetCatalog.forCar(this);
        lockedPkg = cur.pkg;
        if (!ucarMode && lockedView != null) {
            String extra = cur.hasExtras() ? "\n启动参数：" + cur.extras() : "";
            lockedView.setText("当前锁定：" + cur.label + " [" + cur.pkg + "]" + extra);
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                v, getResources().getDisplayMetrics()));
    }

    private static final class Holder {
        final ImageView icon;
        final TextView label;

        Holder(ImageView icon, TextView label) {
            this.icon = icon;
            this.label = label;
        }
    }

    private final class AppAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int pos) {
            return items.get(pos);
        }

        @Override
        public long getItemId(int pos) {
            return pos;
        }

        @Override
        public View getView(int pos, View reuse, ViewGroup parent) {
            LinearLayout box;
            Holder h;
            if (reuse instanceof LinearLayout && reuse.getTag() instanceof Holder) {
                box = (LinearLayout) reuse;
                h = (Holder) box.getTag();
            } else {
                box = new LinearLayout(SelfTestActivity.this);
                box.setOrientation(LinearLayout.VERTICAL);
                box.setGravity(Gravity.CENTER);
                box.setPadding(dp(4), dp(10), dp(4), dp(8));

                ImageView iv = new ImageView(SelfTestActivity.this);
                int iconDp = ucarMode ? ICON_DP_UCAR : ICON_DP;
                iv.setLayoutParams(new LinearLayout.LayoutParams(dp(iconDp), dp(iconDp)));
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                box.addView(iv);

                TextView tv = new TextView(SelfTestActivity.this);
                tv.setLayoutParams(new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
                tv.setGravity(Gravity.CENTER);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                tv.setTextColor(Color.rgb(0x33, 0x33, 0x33));
                tv.setMaxLines(1);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                box.addView(tv);

                h = new Holder(iv, tv);
                box.setTag(h);
            }

            AppItem it = items.get(pos);
            h.icon.setImageDrawable(it.icon);
            h.label.setText(it.spec.label);
            box.setBackgroundColor(!ucarMode && TextUtils.equals(it.spec.pkg, lockedPkg)
                    ? Color.rgb(0xE3, 0xF2, 0xFD) : Color.TRANSPARENT);
            return box;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == ShizukuBridge.REQ_PERMISSION) {
            boolean ok = results.length > 0
                    && results[0] == PackageManager.PERMISSION_GRANTED;
            if (ok) {
                ShizukuBridge.ensure(this, () -> {
                });
            }
        }
    }
}
