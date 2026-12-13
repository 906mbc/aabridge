package com.giga.aabridge.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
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
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 手机端主界面：做成系统抽屉那样的图标网格，点选即锁定投屏目标。
 *
 * <p>图标取自 {@link ResolveInfo#loadIcon(PackageManager)}，统一按 adaptive icon 渲染：
 * 系统已适配的直接显示，旧版图标套一层自适应容器，保证网格里形状一致。横竖屏切换不锁方向，
 * GridView 的列数在 {@link AutoGrid#onMeasure} 里按可用宽度重算，竖屏少列、横屏多列。
 *
 * <p>选择写入 SharedPreferences，AA 会话侧（{@link com.giga.aabridge.aa.BridgeSurface}）
 * 每次上屏都读这份配置，所以「主界面锁定谁，AA 里就显示谁」。高德手机版会被
 * {@link TargetCatalog#normalize} 自动换成 UcarMapActivity 车机入口。
 */
public final class SelfTestActivity extends Activity {

    /** 每格留白（dp）：格宽 = 图标宽 + 它，手机模式用。 */
    private static final float CELL_PADDING_DP = 30f;
    private static final int ICON_DP = 48;
    /** 车机模式图标宽度 = 当前 display 宽度 / 13：车机虚拟屏 1280 宽时正好约 98px，不写死像素。 */
    private static final float UCAR_ICON_WIDTH_DIVISOR = 13f;
    /** 车机模式图标占格宽的比例，其余为四周留白（0.7 = 图标 70%、留白 30%，给文字留够宽度）。 */
    private static final float UCAR_ICON_CELL_RATIO = 0.7f;
    /** 抽屉背景：取手机 launcher 应用列表同款中灰色（截图取样 #C6C6C6），白色 adaptive icon 在灰底上才看得清。 */
    private static final int LAUNCHER_BG = Color.rgb(0xC6, 0xC6, 0xC6);
    /** ucar 横屏时图标网格最多列数；列数到顶后网格不再变宽，右侧空间留给竖排「每日一句」。 */
    private static final int UCAR_LANDSCAPE_MAX_COLS = 4;
    /** 每日一句：按日期取模轮换，车机横屏右侧竖排展示。 */
    private static final String[] DAILY_QUOTES = {
            "生活不止眼前的苟且，还有诗和远方。",
            "愿你出走半生，归来仍是少年。",
            "星光不问赶路人，时光不负有心人。",
            "且将新火试新茶，诗酒趁年华。",
            "行到水穷处，坐看云起时。",
            "长风破浪会有时，直挂云帆济沧海。",
            "海内存知己，天涯若比邻。",
            "人间有味是清欢。",
            "心有山海，静而无边。",
            "念念不忘，必有回响。",
            "世上无难事，只怕有心人。",
            "路漫漫其修远兮，吾将上下而求索。"
    };

    private static final class AppItem {
        final TargetSpec spec;
        final Drawable icon;
        /** 仅用于隐藏管理界面的标记显示；平时隐藏项根本不进列表。 */
        final boolean hidden;

        AppItem(TargetSpec spec, Drawable icon, boolean hidden) {
            this.spec = spec;
            this.icon = icon;
            this.hidden = hidden;
        }
    }

    /** 按真实可用宽度定列数：横屏越宽列越多，竖屏收窄，始终尽量铺满。两种模式共用这套逻辑。 */
    private static final class AutoGrid extends GridView {
        private final int cellPx;
        /** 列数上限，>0 时生效（ucar 横屏限 4 列）；默认 0 = 不限，保持原行为。 */
        private int maxCols;

        AutoGrid(Context ctx, int cellPxArg) {
            super(ctx);
            cellPx = cellPxArg;
            setColumnWidth(cellPx);
            setHorizontalSpacing(dp(ctx, 4));
            setVerticalSpacing(dp(ctx, 10));
            setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
            setPadding(dp(ctx, 8), dp(ctx, 4), dp(ctx, 8), dp(ctx, 8));
            setClipToPadding(false);
        }

        void setMaxCols(int max) {
            maxCols = max;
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
                // 列数要把列间距算进去（与手机模式原有逻辑一致）。
                int cols;
                if (maxCols > 0) {
                    // 横屏调用方给出的宽度正好按 maxCols 列算好，这里锁定列数，
                    // STRETCH 后每列恰好 cellPx、列间距不变。
                    cols = maxCols;
                } else {
                    cols = Math.max(2, avail / (cellPx + getHorizontalSpacing()));
                }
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

    /** 传统中文竖排：文字逐列从上往下写，列从右往左推进（右起第一列）。 */
    private static final class VerticalQuoteView extends View {
        private final Paint paint;
        private final String text;
        private final int textPx;

        VerticalQuoteView(Context ctx, String text, int textPx) {
            super(ctx);
            this.text = text;
            this.textPx = textPx;
            paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(Color.rgb(0x33, 0x33, 0x33));
            paint.setTextSize(textPx);
            paint.setTextAlign(Paint.Align.CENTER);
            // 每日一句用行楷（行草风格），字体放 assets；加载失败退回系统字体不影响主界面。
            try {
                paint.setTypeface(Typeface.createFromAsset(ctx.getAssets(), "fonts/xingkai.ttf"));
            } catch (Throwable ignored) {
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0 || text == null || text.isEmpty()) {
                return;
            }
            // 整屏背景由 root 的 BitmapDrawable 提供，这里只画竖排文字。
            int padVertical = dp(getContext(), 16);
            int charStep = Math.round(textPx * 1.18f);   // 每字竖直步进
            int colWidth = Math.round(textPx * 1.6f);    // 每列占宽（含列间距，比原来宽松）
            int usableH = h - padVertical * 2;
            int perCol = Math.max(1, usableH / charStep);
            int neededCols = (text.length() + perCol - 1) / perCol;
            int cols = Math.min(neededCols, Math.max(1, w / colWidth));

            // 整块在右侧区域内水平居中；右起第一列，依次向左。
            float blockLeft = (w - cols * colWidth) / 2f;
            // 各列「列底」对齐到同一条基线：末字落在最下，其余向上排。
            // drawText 的 y 是基线，再留一个字高保证末字（含下沉标点）完整显示。
            float bottomY = h - padVertical - textPx;

            for (int c = 0; c < cols; c++) {
                int start = c * perCol;
                int end = Math.min(start + perCol, text.length());
                int count = end - start;
                float cx = blockLeft + (cols - c - 0.5f) * colWidth;
                for (int i = 0; i < count; i++) {
                    float cy = bottomY - (count - 1 - i) * charStep;
                    canvas.drawText(String.valueOf(text.charAt(start + i)), cx, cy, paint);
                }
            }
        }

        private static int dp(Context c, float v) {
            return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                    v, c.getResources().getDisplayMetrics()));
        }
    }

    /** 每日一句：按当天在一年中的序号取模，天天轮换。 */
    private static String dailyQuote() {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        int day = cal.get(java.util.Calendar.DAY_OF_YEAR);
        return DAILY_QUOTES[day % DAILY_QUOTES.length];
    }

    /** 启动参数 "--ez isUcarMode true"：点图标直接打开 app，不走锁定逻辑。默认 false。 */
    private static final String EXTRA_UCAR_MODE = "isUcarMode";

    private final List<AppItem> items = new ArrayList<>();
    private AppAdapter adapter;
    private int iconPx;
    private TextView lockedView;
    private TextView hideToggleView;
    private String lockedPkg;
    private boolean ucarMode;
    /** 手机默认界面的隐藏管理开关：开 = 显示全部 app，点图标切换隐藏标记。 */
    private boolean hidingMode;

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

        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        // ucar 横屏且背景图可用时，整屏铺竹子图（图 1280x720 与车机屏分辨率一致，
        // 直接 FILL 铺满不拉伸）；其余情况保持原灰底。
        final boolean ucarLandscape = ucarMode && metrics.widthPixels > metrics.heightPixels;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        if (ucarLandscape && setScreenBackground(root)) {
            // 整屏竹子图已铺好，root 保持透明让图透出来。
        } else {
            setLauncherBackground(root);
        }

        // 车机模式隐藏标题栏，只留图标；手机模式保留标题。
        if (!ucarMode) {
            TextView title = new TextView(this);
            title.setText("选择投屏应用");
            title.setTextColor(Color.rgb(0x21, 0x21, 0x21));
            title.setTextSize(20f);
            title.setPadding(dp(18), dp(18), dp(18), dp(4));
            root.addView(title);
        }

        // 车机模式不显示提示文字，界面更干净；手机模式保留说明。
        if (!ucarMode) {
            TextView hint = new TextView(this);
            hint.setText("点图标即锁定，Android Auto 车机画面显示这个应用。");
            hint.setTextColor(Color.rgb(0x55, 0x55, 0x55));
            hint.setTextSize(12f);
            hint.setPadding(dp(18), 0, dp(18), dp(6));
            root.addView(hint);
        }

        if (!ucarMode) {
            // 当前锁定文字和隐藏管理开关放在同一行，开关靠右，中间留出间隔，
            // 不再让开关单独占一整行，顶部区块更紧凑。
            LinearLayout statusRow = new LinearLayout(this);
            statusRow.setOrientation(LinearLayout.HORIZONTAL);
            statusRow.setGravity(Gravity.CENTER_VERTICAL);
            statusRow.setPadding(0, 0, 0, dp(8));

            lockedView = new TextView(this);
            lockedView.setTextColor(Color.rgb(0x16, 0x77, 0xFF));
            lockedView.setTextSize(13f);
            lockedView.setPadding(dp(18), 0, dp(10), 0);
            lockedView.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            statusRow.addView(lockedView);

            // 隐藏管理开关：只在默认界面出现。打开后显示全部 app（含已隐藏），
            // 点图标只切隐藏标记；关闭后隐藏项从主界面和 ucar 抽屉一起消失。
            hideToggleView = new TextView(this);
            hideToggleView.setTextSize(13f);
            hideToggleView.setPadding(dp(12), dp(7), dp(12), dp(7));
            LinearLayout.LayoutParams toggleLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            toggleLp.rightMargin = dp(18);
            hideToggleView.setLayoutParams(toggleLp);
            hideToggleView.setOnClickListener(v -> {
                hidingMode = !hidingMode;
                updateHideToggle();
                buildTargetList();
                if (adapter != null) {
                    adapter.notifyDataSetChanged();
                }
                if (hidingMode) {
                    Toast.makeText(this, "隐藏管理已开启：点图标标记/取消隐藏",
                            Toast.LENGTH_SHORT).show();
                }
            });
            statusRow.addView(hideToggleView);
            root.addView(statusRow);
            updateHideToggle();
        }

        buildTargetList();
        adapter = new AppAdapter();
        android.util.DisplayMetrics dm = metrics;
        // ucar 横屏网格限 4 列，右侧空间让给竖排每日一句；竖屏/手机模式保持原样。
        if (ucarMode) {
            // 车机模式：图标取 display 长边的 1/13（车机虚拟屏长边 1280 时约 98px）。
            // 用长边而非 widthPixels：横竖屏切换/旋转时长边不变，基准稳定；不写死像素。
            int longSide = Math.max(dm.widthPixels, dm.heightPixels);
            iconPx = Math.round(longSide / UCAR_ICON_WIDTH_DIVISOR);
        } else {
            // 手机模式保持原样：图标 48dp，格宽 78dp。
            iconPx = dp(ICON_DP);
        }
        int cellPx = ucarMode
                ? Math.round(iconPx / UCAR_ICON_CELL_RATIO)
                : dp(ICON_DP + CELL_PADDING_DP);
        AutoGrid grid = new AutoGrid(this, cellPx);
        if (ucarLandscape) {
            grid.setMaxCols(UCAR_LANDSCAPE_MAX_COLS);
        }
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((AdapterView<?> parent, View v, int pos, long id) -> {
            AppItem it = items.get(pos);
            if (!ucarMode && hidingMode) {
                // 隐藏管理：只改标记，不启动、不锁定；再次点同一个 app 取消隐藏。
                boolean nextHidden = !it.hidden;
                TargetCatalog.setHidden(this, it.spec.pkg, nextHidden);
                buildTargetList();
                adapter.notifyDataSetChanged();
                Toast.makeText(this, (nextHidden ? "已隐藏：" : "已取消隐藏：")
                        + it.spec.label, Toast.LENGTH_SHORT).show();
                return;
            }
            if (ucarMode) {
                // 车机模式：把 app 打开到抽屉当前所在的 display（车机虚拟屏），
                // 这样车机屏能看到；不改锁定配置、不弹提示。display 承载不了 task 时
                // openOnDisplay 内部自动回退主屏。
                // Window.getDisplay() 是 API 30 才有，minSdk 26 用 getWindowManager 的兼容写法。
                android.view.Display display = getWindowManager().getDefaultDisplay();
                int displayId = display != null ? display.getDisplayId() : -1;
                TargetLauncher.openOnDisplay(this, displayId, it.spec);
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
        if (ucarLandscape) {
            // 横屏：网格固定在左侧 4 列宽（列宽/间距和原来完全一致），右侧剩余空间放竖排每日一句。
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setClipChildren(false);

            int gridWidth = grid.getPaddingLeft() + grid.getPaddingRight()
                    + UCAR_LANDSCAPE_MAX_COLS * cellPx
                    + (UCAR_LANDSCAPE_MAX_COLS - 1) * grid.getHorizontalSpacing();
            grid.setLayoutParams(new LinearLayout.LayoutParams(
                    gridWidth, LinearLayout.LayoutParams.MATCH_PARENT));
            row.addView(grid);

            VerticalQuoteView quote = new VerticalQuoteView(this,
                    dailyQuote(), Math.round(iconPx * 0.62f));
            quote.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
            row.addView(quote);

            root.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        } else {
            grid.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
            root.addView(grid);
        }

        setContentView(root);
        // 车机抽屉不显示锁定文字，也不改锁定配置，没必要读 SharedPreferences/assets。
        if (!ucarMode) {
            refreshLocked();
        }
    }

    @Override
    public void onBackPressed() {
        // 车机抽屉由 launcher 拉起，back 不该把它退掉（否则露出背后内容）。
        // app 前台时 back 由系统 task 栈逐级处理，退到底露出抽屉后在这里停住；
        // 这样 MyCarlife 侧可以无脑注入 KEYCODE_BACK，无需判断 top 是否抽屉。
        if (ucarMode) {
            return;
        }
        super.onBackPressed();
    }

    /** 背景用手机 launcher 应用列表同款中灰色，不用壁纸/遮罩。 */
    private void setLauncherBackground(View root) {
        root.setBackgroundColor(LAUNCHER_BG);
    }

    /**
     * ucar 横屏整屏铺竹子背景图（assets/quote_bg.jpg，1280x720 与车机屏一致）。
     * Gravity.FILL 直接铺满整个 root，图标网格和竖排文字叠在图上；加载失败返回 false，
     * 由调用方退回灰底。手机模式/竖屏不调用这个方法。
     */
    private boolean setScreenBackground(View root) {
        Bitmap bmp = null;
        try {
            bmp = BitmapFactory.decodeStream(getAssets().open("quote_bg.jpg"));
        } catch (Throwable ignored) {
        }
        if (bmp == null) {
            return false;
        }
        android.graphics.drawable.BitmapDrawable bd =
                new android.graphics.drawable.BitmapDrawable(getResources(), bmp);
        bd.setGravity(Gravity.FILL);
        root.setBackground(bd);
        return true;
    }

    /**
     * 构建图标列表。冷启动优化：只扫一次 LAUNCHER，过滤和图标都基于同一份 ResolveInfo，
     * 「是否安装」直接用 activityInfo.applicationInfo（不再每个包做一次 binder 调用），
     * 图标只给最终要显示的包加载，隐藏集合只读一次。
     *
     * <p>这段跑在 onCreate 的主线程上，之前重复扫描 + 每包 getApplicationInfo 让
     * 老机器上冷启动到 3 秒，AMS 都报了 resume/pause timeout。
     */
    private void buildTargetList() {
        items.clear();
        PackageManager pm = getPackageManager();
        Set<String> hidden = TargetCatalog.hiddenPackages(this);
        String self = getPackageName();
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<AppItem> found = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Drawable fallback = null;
        for (ResolveInfo ri : pm.queryIntentActivities(main, 0)) {
            if (ri.activityInfo == null) {
                continue;
            }
            String pkg = ri.activityInfo.packageName;
            // 一个包可能有多个 LAUNCHER 入口，和 launcher 一样只取第一个。
            if (pkg == null || !seen.add(pkg)) {
                continue;
            }
            if (pkg.equals(self) || pkg.startsWith("com.android.")) {
                continue;
            }
            // 平时和 ucar 模式只取未隐藏的 app；隐藏管理打开时才把已隐藏的也列出来并标记。
            boolean isHidden = hidden.contains(pkg);
            if (isHidden && !hidingMode) {
                continue;
            }
            ApplicationInfo ai = ri.activityInfo.applicationInfo;
            if (ai != null) {
                // 二次确认真的还在：部分 ROM 的 queryIntentActivities 会带出幽灵/停用入口。
                // applicationInfo 是 query 时一并带回来的，不需要再 getApplicationInfo() 跨进程。
                if ((ai.flags & ApplicationInfo.FLAG_INSTALLED) == 0 || !ai.enabled) {
                    continue;
                }
            } else if (!TargetCatalog.isInstalled(this, pkg)) {
                continue;
            }
            CharSequence label = ri.loadLabel(pm);
            String name = label == null ? pkg : label.toString();
            TargetSpec spec = new TargetSpec(pkg, name, pkg, "",
                    TargetSpec.MODE_TASK, 0, 0, 0);
            Drawable icon = ri.loadIcon(pm);
            if (icon == null) {
                if (fallback == null) {
                    fallback = asAdaptiveIcon(pm.getDefaultActivityIcon());
                }
                // Drawable 带状态和回调，同一个实例塞进多个 ImageView 只有最后一个能收到刷新，
                // 按 ConstantState 各发一份。
                Drawable.ConstantState cs = fallback.getConstantState();
                icon = cs != null ? cs.newDrawable(getResources()) : fallback;
            } else {
                icon = asAdaptiveIcon(icon);
            }
            found.add(new AppItem(spec, icon, isHidden));
        }
        found.sort(Comparator.comparing(a -> a.spec.label == null ? "" : a.spec.label));
        items.addAll(found);
    }

    /** 统一按 adaptive icon 显示：已是自适应图标的原样使用，旧图标补背景层后作为前景。 */
    private static Drawable asAdaptiveIcon(Drawable raw) {
        if (raw instanceof AdaptiveIconDrawable) {
            return raw;
        }
        return new AdaptiveIconDrawable(new ColorDrawable(Color.WHITE), raw);
    }

    /** 隐藏管理开关的文案和底色的同步；开关状态不持久化，每次进默认界面都是关。 */
    private void updateHideToggle() {
        if (hideToggleView == null) {
            return;
        }
        hideToggleView.setText(hidingMode
                ? "隐藏 App：开  ·  点图标标记/取消隐藏"
                : "隐藏 App：关  ·  点此管理");
        hideToggleView.setTextColor(hidingMode
                ? Color.WHITE : Color.rgb(0x16, 0x77, 0xFF));
        hideToggleView.setBackground(hideToggleBackground(hidingMode));
    }

    private Drawable hideToggleBackground(boolean on) {
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(8));
        gd.setColor(on ? Color.rgb(0x16, 0x77, 0xFF) : Color.WHITE);
        gd.setStroke(1, Color.rgb(0x16, 0x77, 0xFF));
        return gd;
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
                // 图标尺寸按模式算好：车机随 display 宽度自适应，手机固定 48dp。
                iv.setLayoutParams(new LinearLayout.LayoutParams(iconPx, iconPx));
                // adaptive icon 按 mask 裁切，CENTER_CROP 让前景铺满图标区域。
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                box.addView(iv);

                TextView tv = new TextView(SelfTestActivity.this);
                // 文字宽度跟格子一致并居中，不再让文字溢出到列间距（会被格子裁掉首字母）。
                tv.setLayoutParams(new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
                tv.setGravity(Gravity.CENTER);
                // 车机文字按图标比例缩放（不依赖 density），手机保持 12dp。
                if (ucarMode) {
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, iconPx / 7f);
                } else {
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                }
                tv.setTextColor(Color.rgb(0x21, 0x21, 0x21));
                tv.setMaxLines(1);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                box.addView(tv);

                h = new Holder(iv, tv);
                box.setTag(h);
            }

            AppItem it = items.get(pos);
            h.icon.setImageDrawable(it.icon);
            // 已隐藏项在管理界面里淡化图标 + 红字“已隐藏”前缀，避免和普通项混淆。
            h.icon.setAlpha(it.hidden ? 0.4f : 1f);
            h.label.setText(it.hidden ? "已隐藏 · " + it.spec.label : it.spec.label);
            h.label.setTextColor(it.hidden
                    ? Color.rgb(0xB3, 0x26, 0x1E) : Color.rgb(0x21, 0x21, 0x21));
            if (it.hidden) {
                box.setBackgroundColor(Color.argb(0x22, 0xB3, 0x26, 0x1E));
            } else {
                box.setBackgroundColor(!ucarMode && TextUtils.equals(it.spec.pkg, lockedPkg)
                        ? Color.argb(0x42, 0x42, 0xA5, 0xFF) : Color.TRANSPARENT); // 锁定高亮：半透明蓝，灰底上可见
            }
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
