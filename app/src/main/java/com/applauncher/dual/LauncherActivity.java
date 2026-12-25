package com.applauncher.dual;

import com.carlos.R;
import com.carlos.common.App;
import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ActivityInfo;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Looper;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.lody.virtual.client.core.VirtualCore;
import com.lody.virtual.client.ipc.VActivityManager;
import com.lody.virtual.client.ipc.VPackageManager;
import com.lody.virtual.os.VUserManager;
import com.lody.virtual.remote.InstalledAppInfo;
import com.lody.virtual.remote.VAppInstallerParams;
import com.lody.virtual.remote.VAppInstallerResult;

/**
 * 启动器主界面：
 *  - 记住上次选择的 App 和 SO，进入即可直接点“启动双开”
 *  - 单分身：只启动 user0 一个虚拟进程，绝不创建 user1 / 第二个克隆
 *  - 启动后延迟执行 SO 热加载（root: TInjector ptrace；无 root: VA 进程内 System.load 降级）
 *  - Toast 只在最终结果弹一次，中间过程全部写 files/log.txt
 */
public class LauncherActivity extends Activity {

    private static final int REQ_SELECT_APP = 2001;
    private static final int REQ_SELECT_SO = 2002;
    public static final int REQ_PICK_SO = 2003;
    public static final int REQ_PICK_SO_SYSTEM = 2004;
    private static final int REQ_PERMS = 3001;
    private static final String PKG = "com.mojang.minecraftpe";
    private static final String PREFS = "launcher_prefs";
    private static final String KEY_PKG = "saved_package";
    private static final String KEY_LABEL = "saved_label";
    private static final String KEY_SO_NAME = "saved_so_name";
    private static final String KEY_APK_PATH = "saved_apk_path";
    private static final String KEY_DISCLAIMER = "disclaimer_accepted";

    private TextView tvSelected, tvSo, tvInfo, tvInjectState, tvLspState, tvVlocState;
    private View busyOverlay; private TextView tvBusy;
    private View launchOverlay; private TextView tvLaunchStatus, tvLaunchSub;
    private LogTickerView tvLaunchLog;
    private android.widget.ScrollView svLaunchLog; // 旧的 ScrollView 容器已废弃（改为自绘 LogTickerView）
    private volatile boolean consoleRunning;
    private Thread consoleThread;
    private Button btnLaunch;
    private View rowInject, rowLspSwitch;
    private final AtomicBoolean launchInFlight = new AtomicBoolean(false);
    /** 本次启动临时不加载库（库把游戏干崩时的兜底纯净启动） */
    private volatile boolean skipInjectThisLaunch = false;
    private volatile long lastLaunchAt = 0L;
    private String selectedPkg, selectedLabel, soName;
    /** 当前选中的分身：selectedUserId = VA userId（多开时每个分身各不相同） */
    private int selectedUserId = 0;
    private int selectedCloneId = -1;
    private SharedPreferences prefs;

    // ===== 多开：启动页 5 列分身网格 + 启动配置页 =====
    private GridLayout gridClones;
    private TextView tvCloneEmpty, tvCloneSummary, tvCfgUser;
    private ImageView ivCfgIcon;
    private View panelConfig;

    // ===== 内嵌四页 + 固定底部导航 =====
    private static final int PAGE_LAUNCH = 0, PAGE_LIBS = 1, PAGE_LSP = 2, PAGE_SETTINGS = 3;
    private View[] pages;
    private int currentPage = PAGE_LAUNCH;
    private SoLibPage soLibPage;
    private LspPage lspPage;
    private SettingsPage settingsPage;

    /** 整个界面（尤其启动日志滚动）用设备支持的最高刷新率 */
    private void enableMaxRefreshRate() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 23) return;
            android.view.Window w = getWindow();
            android.view.Display d = w.getWindowManager().getDefaultDisplay();
            android.view.Display.Mode best = null;
            android.view.Display.Mode[] modes = d.getSupportedModes();
            float bestRate = 0f;
            if (modes != null) {
                for (android.view.Display.Mode m : modes) {
                    if (m.getRefreshRate() > bestRate) { bestRate = m.getRefreshRate(); best = m; }
                }
            }
            if (best == null) bestRate = d.getRefreshRate();
            if (android.os.Build.VERSION.SDK_INT >= 23 && best != null) {
                android.view.WindowManager.LayoutParams lp = w.getAttributes();
                lp.preferredDisplayModeId = best.getModeId();
                w.setAttributes(lp);
            }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                // View#setFrameRate 是 API 30 的隐藏/新方法，编译期没有符号，用反射兜底
                final float rate = Math.max(bestRate, 60f);
                final android.view.View decor = w.getDecorView();
                new Thread(() -> {
                    try {
                        java.lang.reflect.Method m = android.view.View.class
                                .getDeclaredMethod("setFrameRate", float.class, int.class);
                        m.setAccessible(true);
                        m.invoke(decor, rate, 1);
                        App.log("display: decor.setFrameRate(" + rate + ") ok");
                    } catch (Throwable ignore) {
                        App.log("display: decor.setFrameRate 不可用，仅依赖 preferredDisplayModeId");
                    }
                }).start();
            }
            App.log("display: maxRefreshRate=" + bestRate + "Hz");
        } catch (Throwable t) {
            App.log("display: 设置最高刷新率失败（不影响功能）", t);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.launcher_main);
        enableMaxRefreshRate();
        LogStore.ensure(this);
        // LSPlant 引擎自检（借鉴 fxx64 的 liblsplant.so 方案；失败不影响启动）
        try { LsPlant.ensureLoaded(getApplicationContext()); } catch (Throwable ignored) { }
        // 每次打开 App 刷新一次捐赠者名单（后台线程，走国内镜像）
        Donors.refresh(this, null);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        // 极速启动内核 v3（元萝卜式）：宿主一打开就在后台预热引擎 + 缓存组件 + 完整预准备
        // （安装/存储/注入/定位/槽位进程预热），点击时只做一次 startActivity。
        FastCore.setPreparer(this::prepareFast);
        FastCore.warmup(this);
        // 多库加载：只有初始化过才用 3 秒默认，用户在设置里改过的值要保留
        if (!prefs.contains("inject_delay_ms")) {
            prefs.edit().putInt("inject_delay_ms", 3000).apply();
        }
        App.log("LauncherActivity env: " + Compat.deviceLine());

        tvSelected = findViewById(R.id.tv_selected);
        tvSo = findViewById(R.id.tv_so);
        tvInfo = findViewById(R.id.tv_info);
        tvInjectState = findViewById(R.id.tv_inject_state);
        tvLspState = findViewById(R.id.tv_lsp_state);
        btnLaunch = findViewById(R.id.btn_launch);
        rowInject = findViewById(R.id.row_inject);
        rowLspSwitch = findViewById(R.id.row_lsp_switch);
        gridClones = findViewById(R.id.grid_clones);
        tvCloneEmpty = findViewById(R.id.tv_clone_empty);
        tvCloneSummary = findViewById(R.id.tv_clone_summary);
        panelConfig = findViewById(R.id.panel_config);
        tvCfgUser = findViewById(R.id.tv_cfg_user);
        ivCfgIcon = findViewById(R.id.iv_cfg_icon);
        View btnAddClone = findViewById(R.id.btn_add_clone);
        View btnCfgBack = findViewById(R.id.btn_cfg_back);
        if (btnAddClone != null) btnAddClone.setOnClickListener(v -> {
            Intent i = new Intent(this, LauncherAppListActivity.class);
            startActivityForResult(i, REQ_SELECT_APP);
        });
        if (btnCfgBack != null) btnCfgBack.setOnClickListener(v -> closeConfigPanel());

        // 恢复上次选择
        selectedPkg = prefs.getString(KEY_PKG, null);
        selectedLabel = prefs.getString(KEY_LABEL, null);
        soName = prefs.getString(KEY_SO_NAME, null);
        if (selectedPkg == null) selectedPkg = PKG;
        // 多开：旧版单分身记录（saved_package）迁移成清单里的一条 userId=0 分身（保留 user0 的现有数据）
        try {
            CloneStore.addLegacyIfNeeded(this, prefs.getString(KEY_PKG, null), prefs.getString(KEY_LABEL, null));
            java.util.List<CloneStore.Clone> clones = CloneStore.list(this);
            if (!clones.isEmpty()) {
                CloneStore.Clone c = CloneStore.byId(this, prefs.getInt("last_clone_id", -1));
                if (c == null) c = clones.get(0);
                selectedCloneId = c.id;
                selectedPkg = c.pkg;
                selectedLabel = c.label;
                selectedUserId = c.userId;
                CloneCfg.ensureFor(this, c);
                prefs.edit().putString(KEY_PKG, c.pkg).putString(KEY_LABEL, c.label)
                        .putInt("saved_user_id", c.userId).apply();
            }
        } catch (Throwable t) { App.log("restore clone selection failed", t); }
        // 老版本 files/so 的库搬到 files/libso（目录即清单），并把内置库也放进去
        SoStore.migrateLegacy(getApplicationContext());
        BuiltinSo.ensure(getApplicationContext());
        if (!BuiltinSo.isCustom(this)) {
            // 默认就用 apk 里内置的 libchook，用户不选也能直接启动
            soName = BuiltinSo.DISPLAY;
            ensureBuiltinSoAsync(false);
        }
        updateInjectUI();
        if (rowInject != null) rowInject.setOnClickListener(v -> setInjectEnabled(!injectEnabled()));
        if (rowLspSwitch != null) rowLspSwitch.setOnClickListener(v -> {
            boolean on = !lspEnabled();
            // 每个分身独立保存：只改当前分身（userId）的 LSP 开关，不影响其它分身
            CloneCfg.setLsp(this, selectedUserId, on);
            syncCfgToStore();
            App.log("launcher: cfg lsp(uid=" + selectedUserId + ")=" + on);
            updateLspSwitchUI();
            updateInjectUI();   // 方案=LSP模块 时，LSP 关闭 → 动态库也不会加载，状态文案同步变
            onCloneConfigChanged();
        });
        updateLspSwitchUI();
        tvVlocState = findViewById(R.id.tv_vloc_state);
        View rowVloc = findViewById(R.id.row_vloc_switch);
        if (rowVloc != null) rowVloc.setOnClickListener(v -> {
            boolean on = !vlocEnabled();
            CloneCfg.setVloc(this, selectedUserId, on);
            syncCfgToStore();
            App.log("launcher: cfg vloc(uid=" + selectedUserId + ")=" + on);
            updateVlocSwitchUI();
            onCloneConfigChanged();
            toastOnce(on ? "模拟定位已开启（已保存的坐标启动时生效）" : "模拟定位已关闭（所有坐标不生效）");
        });
        updateVlocSwitchUI();
        busyOverlay = findViewById(R.id.busy_overlay);
        tvBusy = findViewById(R.id.tv_busy);
        launchOverlay = findViewById(R.id.launch_overlay);
        tvLaunchStatus = null;   // 启动界面只剩整屏日志，状态文字/转圈已移除
        tvLaunchSub = null;
        tvLaunchLog = findViewById(R.id.tv_launch_log);
        svLaunchLog = null;
        if (launchOverlay != null) {
            // 启动失败时点一下就能收起，回到启动页
            launchOverlay.setOnClickListener(v -> {
                if (launchFailed) hideLaunchOverlay();
            });
        }
        updateUI();
        renderCloneGrid();

        setupPagesAndNav();
        // 内置 MCP 服务：把本 Activity 挂给工具层；设置里开了 MCP 开关就自动起服务
        McpServer.attach(this);
        McpServer.syncFromPrefs(getApplicationContext());

        btnLaunch.setOnClickListener(v -> { healDepth = 0; launchDual(false); });
        // 长按 = 明确要重启分身；普通点击永远只保留一个
        btnLaunch.setOnLongClickListener(v -> { healDepth = 0; launchDual(true); return true; });

        requestPermissionsIfNeeded();
        showDisclaimerIfNeeded();

        // 无界面自测/自动化入口：am start ... --ez auto_launch true 时直接拉起当前目标应用
        if (getIntent() != null && getIntent().getBooleanExtra("auto_launch", false)) {
            App.log("LauncherActivity: auto_launch=true，自动启动 " + selectedPkg);
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed(() -> launchDual(true), 3000);
        }
    }

    /** 四个页面叠在 FrameLayout 里，底部导航固定不动，切换只做淡入淡出 */
    private void setupPagesAndNav() {
        pages = new View[]{
                findViewById(R.id.page_launch),
                findViewById(R.id.page_libs),
                findViewById(R.id.page_lsp),
                findViewById(R.id.page_settings)
        };
        soLibPage = new SoLibPage(this, pages[PAGE_LIBS]);
        lspPage = new LspPage(this, pages[PAGE_LSP]);
        settingsPage = new SettingsPage(this, pages[PAGE_SETTINGS]);

        View[] tabs = new View[]{
                findViewById(R.id.tab_launch),
                findViewById(R.id.tab_libs),
                findViewById(R.id.tab_lsp),
                findViewById(R.id.tab_settings)
        };
        for (int i = 0; i < tabs.length; i++) {
            final int idx = i;
            if (tabs[i] != null) tabs[i].setOnClickListener(v -> showPage(idx));
        }
        showPage(PAGE_LAUNCH);
    }

    /** 只改可见性 + 160ms 淡入淡出，不重建页面、不整屏翻转 */
    private void showPage(int idx) {
        if (pages == null || idx < 0 || idx >= pages.length) return;
        if (!pages[idx].isShown() || currentPage != idx) {
            View cur = pages[currentPage];
            View next = pages[idx];
            if (cur == next) return;
            next.setAlpha(0f);
            next.setVisibility(View.VISIBLE);
            next.animate().alpha(1f).setDuration(160).start();
            cur.animate().alpha(0f).setDuration(160).withEndAction(() -> {
                cur.setVisibility(View.GONE);
                cur.setAlpha(1f);
            });
        }
        currentPage = idx;
        paintNav(idx);
        onPageShown(idx);
    }

    private void onPageShown(int idx) {
        switch (idx) {
            case PAGE_LAUNCH:
                try { updateInjectUI(); updateUI(); } catch (Throwable ignored) { }
                break;
            case PAGE_LIBS:
                try { soLibPage.init(); } catch (Throwable t) { App.log("libs page init failed", t); }
                break;
            case PAGE_LSP:
                try { lspPage.onShow(); } catch (Throwable t) { App.log("lsp page init failed", t); }
                break;
            case PAGE_SETTINGS:
                try { settingsPage.init(); } catch (Throwable t) { App.log("settings page init failed", t); }
                break;
            default:
                break;
        }
    }

    private void paintNav(int idx) {
        int[] labels = {R.id.lbl_launch, R.id.lbl_libs, R.id.lbl_lsp, R.id.lbl_settings};
        for (int i = 0; i < labels.length; i++) {
            TextView lbl = findViewById(labels[i]);
            if (lbl == null) continue;
            lbl.setTextColor(i == idx ? 0xFFEDEFF2 : 0xFF7B828B);
            lbl.setTypeface(null, i == idx ? android.graphics.Typeface.BOLD
                    : android.graphics.Typeface.NORMAL);
        }
    }

    // ===== 多开：启动页 5 列分身网格 =====
    private android.graphics.drawable.Drawable loadAppIcon(String pkg) {
        try {
            return getPackageManager().getApplicationIcon(pkg);
        } catch (Throwable t) {
            return getPackageManager().getDefaultActivityIcon();
        }
    }

    /** 刷新启动页的分身网格：从左到右 5 列，可上下滑动；同名多开显示 应用名(序号) */
    private void renderCloneGrid() {
        if (gridClones == null) return;
        final java.util.List<CloneStore.Clone> cs = CloneStore.list(this);
        gridClones.removeAllViews();
        if (tvCloneEmpty != null) tvCloneEmpty.setVisibility(cs.isEmpty() ? View.VISIBLE : View.GONE);
        if (tvCloneSummary != null) {
            java.util.HashSet<String> pk = new java.util.HashSet<>();
            for (CloneStore.Clone c : cs) pk.add(c.pkg);
            tvCloneSummary.setText(cs.isEmpty() ? "多开分身 · 每个分身数据独立隔离"
                    : ("共 " + cs.size() + " 个分身 · " + pk.size() + " 个应用 · 数据互相隔离"));
        }
        final int cols = 5;
        // 固定每格宽度 = 可用宽度 / 5（GridLayout 的 weight 在列数固定时不会给空列留宽度，会挤成一行 1 格）
        int avail = getResources().getDisplayMetrics().widthPixels - (int) (32 * getResources().getDisplayMetrics().density);
        final int colW = Math.max(1, avail / cols);
        for (int i = 0; i < cs.size(); i++) {
            final CloneStore.Clone c = cs.get(i);
            View item = getLayoutInflater().inflate(R.layout.launcher_clone_item, gridClones, false);
            ImageView iv = item.findViewById(R.id.iv_clone_icon);
            TextView tv = item.findViewById(R.id.tv_clone_name);
            iv.setImageDrawable(loadAppIcon(c.pkg));
            tv.setText(cloneDisplayName(cs, c));
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams(
                    GridLayout.spec(i / cols), GridLayout.spec(i % cols));
            lp.width = colW;
            lp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
            lp.setMargins(0, 0, 0, 0);
            item.setLayoutParams(lp);
            item.setOnClickListener(v -> openCloneConfig(c));
            item.setOnLongClickListener(v -> { confirmDeleteClone(c); return true; });
            gridClones.addView(item);
        }
    }

    /** 点击网格里的任一分身 → 进入该分身专属的「启动配置」页 */
    private void openCloneConfig(final CloneStore.Clone c) {
        selectedCloneId = c.id;
        selectedPkg = c.pkg;
        selectedLabel = c.label;
        selectedUserId = c.userId;
        CloneCfg.ensureFor(this, c);
        prefs.edit().putInt("last_clone_id", c.id).putString(KEY_PKG, c.pkg)
                .putString(KEY_LABEL, c.label).putInt("saved_user_id", c.userId).apply();
        App.log("openCloneConfig id=" + c.id + " pkg=" + c.pkg + " user=" + c.userId
                + " cfg inject=" + CloneCfg.inject(this, c.userId) + " lsp=" + CloneCfg.lsp(this, c.userId)
                + " vloc=" + CloneCfg.vloc(this, c.userId));
        if (panelConfig != null) {
            updateUI();
            if (ivCfgIcon != null) ivCfgIcon.setImageDrawable(loadAppIcon(c.pkg));
            panelConfig.setVisibility(View.VISIBLE);
            panelConfig.setAlpha(0f);
            panelConfig.animate().alpha(1f).setDuration(140).start();
        }
        // 进入配置页就开始后台预准备（该分身自己的 pkg@userId）
        prepareFastAsync();
    }

    private void closeConfigPanel() {
        if (panelConfig != null) panelConfig.setVisibility(View.GONE);
        try { renderCloneGrid(); } catch (Throwable ignored) { }
    }

    /** 选完 App 后弹出：创建多少个分身（滑块 1~剩余名额，同一个 App 总数上限 999，默认 1） */
    private void showCreateCloneDialog(final String pkg, final String label, final String apkPath) {
        final int existing = CloneStore.countForPkg(this, pkg);
        final int remain = CloneStore.MAX_PER_PKG - existing;
        if (remain <= 0) {
            App.log("showCreateCloneDialog: pkg=" + pkg + " existing=" + existing + " -> 超出999上限");
            new android.app.AlertDialog.Builder(this)
                    .setTitle("超出999上限")
                    .setMessage("「" + (label == null ? pkg : label) + "」已有 " + existing
                            + " 个分身，已达到同一个 App 最多 " + CloneStore.MAX_PER_PKG + " 个的上限，无法继续添加。")
                    .setPositiveButton("知道了", null).show();
            toastOnce("超出999上限，无法继续添加");
            return;
        }
        final android.app.Dialog dlg = new android.app.Dialog(this);
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        dlg.setContentView(R.layout.dialog_clone_count);
        android.view.Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            int width = (int) (getResources().getDisplayMetrics().widthPixels * 0.62f);
            w.setLayout(width, android.view.WindowManager.LayoutParams.WRAP_CONTENT);
            w.setGravity(android.view.Gravity.CENTER);
        }
        TextView tvApp = dlg.findViewById(R.id.tv_dlg_app);
        final TextView tvCount = dlg.findViewById(R.id.tv_dlg_count);
        SeekBar sb = dlg.findViewById(R.id.sb_count);
        tvApp.setText((label == null ? pkg : label) + " · " + pkg
                + "（已有 " + existing + " 个分身，还可创建 " + remain + " 个）");
        sb.setMax(Math.max(0, remain - 1));
        sb.setProgress(0);
        tvCount.setText("1 个（上限 999）");
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                tvCount.setText((progress + 1) + " 个（上限 999）");
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { }
            @Override public void onStopTrackingTouch(SeekBar seekBar) { }
        });
        dlg.findViewById(R.id.btn_dlg_cancel).setOnClickListener(v -> dlg.dismiss());
        dlg.findViewById(R.id.btn_dlg_ok).setOnClickListener(v -> {
            int count = sb.getProgress() + 1;
            dlg.dismiss();
            if (existing + count > CloneStore.MAX_PER_PKG) {
                App.log("showCreateCloneDialog: existing=" + existing + " count=" + count + " -> 超出999上限");
                new android.app.AlertDialog.Builder(LauncherActivity.this)
                        .setTitle("超出999上限")
                        .setMessage("「" + (label == null ? pkg : label) + "」已有 " + existing
                                + " 个分身，本次选择 " + count + " 个，总数将超过 "
                                + CloneStore.MAX_PER_PKG + " 上限，无法添加。")
                        .setPositiveButton("知道了", null).show();
                toastOnce("超出999上限，无法继续添加");
                return;
            }
            createClonesAsync(pkg, label, apkPath, count);
        });
        dlg.show();
    }

    /** 后台创建 N 个分身：每个分身 = 一个新 VA 用户 + installPackageAsUser，各自独立数据 */
    private void createClonesAsync(final String pkg, final String label, final String apkPath, final int count) {
        int existing = CloneStore.countForPkg(this, pkg);
        if (existing + count > CloneStore.MAX_PER_PKG) {
            App.log("createClones blocked: pkg=" + pkg + " existing=" + existing + " want=" + count + " -> 超出999上限");
            toastOnce("超出999上限，无法继续添加");
            new android.app.AlertDialog.Builder(this)
                    .setTitle("超出999上限")
                    .setMessage("「" + (label == null ? pkg : label) + "」已有 " + existing
                            + " 个分身，本次选择 " + count + " 个，超过同一个 App 最多 "
                            + CloneStore.MAX_PER_PKG + " 个的上限，无法添加。")
                    .setPositiveButton("知道了", null).show();
            return;
        }
        showBusy("正在创建 " + count + " 个分身…");
        new Thread(() -> {
            try {
                ensureEngineReady();
                CloneStore.CreateResult r = CloneStore.addClones(this, pkg, label, apkPath, count);
                App.log("createClones: pkg=" + pkg + " want=" + count + " ok=" + r.ok
                        + " created=" + r.created + " err=" + r.error);
                runOnUiThread(() -> {
                    hideBusy();
                    renderCloneGrid();
                    updateUI();
                    if (r.ok) {
                        toastOnce(r.created == count ? ("已创建 " + r.created + " 个分身")
                                : ("仅创建 " + r.created + "/" + count + " 个：" + r.error));
                    } else {
                        toastOnce("创建失败：" + (r.error == null ? "未知原因" : r.error));
                        new android.app.AlertDialog.Builder(LauncherActivity.this)
                                .setTitle("创建分身失败")
                                .setMessage(String.valueOf(r.error)
                                        + "\n\n每个分身需要一个独立的 VA 用户（user0 是保底用户，同一个 App 最多 " + CloneStore.MAX_PER_PKG + " 个分身）。")
                                .setPositiveButton("知道了", null).show();
                    }
                });
            } catch (Throwable t) {
                App.log("createClones failed", t);
                runOnUiThread(() -> { hideBusy(); toastOnce("创建失败：" + t); });
            }
        }, "create-clones").start();
    }

    /** 长按网格里的分身：删除（杀掉该分身进程 → 卸载该用户的包 → 删除 VA 用户，数据一起清） */
    private void confirmDeleteClone(final CloneStore.Clone c) {
        final String name = cloneDisplayName(CloneStore.list(this), c);
        new android.app.AlertDialog.Builder(this)
                .setTitle("删除分身")
                .setMessage("删除「" + name + "」(user" + c.userId + ")？\n该分身的应用数据（存档/登录/文件）会一起清空，其它分身不受影响。")
                .setPositiveButton("删除", (d, w) -> new Thread(() -> {
                    boolean ok = CloneStore.removeClone(this, c.id);
                    App.log("removeClone id=" + c.id + " ok=" + ok);
                    runOnUiThread(() -> {
                        if (selectedCloneId == c.id) {
                            java.util.List<CloneStore.Clone> left = CloneStore.list(this);
                            if (!left.isEmpty()) {
                                CloneStore.Clone f = left.get(0);
                                selectedCloneId = f.id; selectedPkg = f.pkg; selectedLabel = f.label; selectedUserId = f.userId;
                            } else {
                                selectedCloneId = -1; selectedUserId = 0;
                            }
                        }
                        if (panelConfig != null) panelConfig.setVisibility(View.GONE);
                        renderCloneGrid();
                        updateUI();
                        toastOnce(ok ? ("已删除 " + name) : "删除失败，看日志");
                    });
                }, "remove-clone").start())
                .setNegativeButton("取消", null)
                .show();
    }
    @Override
    public void onBackPressed() {
        if (panelConfig != null && panelConfig.getVisibility() == View.VISIBLE) {
            closeConfigPanel();
            return;
        }
        if (currentPage != PAGE_LAUNCH) {
            showPage(PAGE_LAUNCH);
            return;
        }
        super.onBackPressed();
    }

    /** 全类共用的轻提示（自定义 Toast 样式，深色底） */
    static void toastOn(android.content.Context ctx, String msg) {
        App.log("TOAST: " + msg);
        if (ctx instanceof Activity) {
            Activity a = (Activity) ctx;
            a.runOnUiThread(() -> {
                try {
                    TextView tv = new TextView(a);
                    tv.setText(msg);
                    tv.setTextColor(0xFFEDEFF2);
                    tv.setTextSize(14);
                    tv.setPadding(36, 24, 36, 24);
                    tv.setBackgroundColor(android.graphics.Color.argb(238, 27, 30, 34));
                    android.widget.Toast t = new android.widget.Toast(a);
                    t.setDuration(android.widget.Toast.LENGTH_SHORT);
                    t.setView(tv);
                    t.show();
                } catch (Throwable th) {
                    android.widget.Toast.makeText(a, msg, android.widget.Toast.LENGTH_SHORT).show();
                }
            });
            return;
        }
        try { android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show(); }
        catch (Throwable ignored) { }
    }

    private boolean lspEnabled() {
        return CloneCfg.lsp(this, selectedUserId);
    }

    private boolean vlocEnabled() {
        return CloneCfg.vloc(this, selectedUserId);
    }

    /** 把当前分身的三个开关同步进 CloneStore（JSON 持久化，重启后恢复） */
    private void syncCfgToStore() {
        if (selectedCloneId >= 0) {
            CloneStore.setCfg(this, selectedCloneId,
                    CloneCfg.inject(this, selectedUserId),
                    CloneCfg.lsp(this, selectedUserId),
                    CloneCfg.vloc(this, selectedUserId));
        }
    }

    /**
     * 分身启动配置变化后：
     * 关键修复——之前后台槽位已经按旧配置预热好了（prewarmSlot 拉起的 guest 进程里
     * SoModule 已经用旧开关跑过加载），只 invalidate 不杀进程的话，点「启动」复用的
     * 还是那个旧进程 → 出现「明明关了动态库，启动后还是加载了」。
     * 所以这里必须先把该分身的 guest 进程杀掉，再按新配置重新 prepare + prewarm。
     */
    private void onCloneConfigChanged() {
        final String pkg = selectedPkg;
        final int userId = selectedUserId;
        if (selectedCloneId < 0 || pkg == null) { rePrepareFastAsync(); return; }
        FastCore.invalidate(this, pkg, userId);
        new Thread(() -> {
            try {
                App.log("cfgChange: kill guest " + pkg + "@" + userId + " (旧配置预热进程作废)");
                VActivityManager.get().killAppByPkg(pkg, userId);
            } catch (Throwable t) { App.log("cfgChange kill failed", t); }
            // 实测发现 VA 的 killAppByPkg 对「已预热槽位进程」不一定生效（进程还活着、旧配置的
            // libmcmod 还 map 着）——所以直接从 /proc 找到 guest pid 再 kill -9 兜底。
            forceKillGuest(pkg, userId);
            waitUserAppGone(pkg, userId, 3000);
            prepareFastAsync();
        }, "cfg-change-reprepare").start();
    }

    /** 直接遍历 /proc 找该分身/该包的 guest 进程并 kill -9（同 uid 进程可直接发信号） */
    private void forceKillGuest(String pkg, int userId) {
        try {
            int self = android.os.Process.myPid();
            String host = getPackageName();
            java.io.File[] ps = new java.io.File("/proc").listFiles();
            if (ps == null) return;
            for (java.io.File d : ps) {
                String name = d.getName();
                if (!name.matches("\\d+")) continue;
                int pid = Integer.parseInt(name);
                if (pid == self) continue;
                String cmd = readProcCmdline(pid);
                if (cmd == null || cmd.isEmpty()) continue;
                if (cmd.contains(":va_core") || cmd.contains(host + "\\u0000") ) continue;
                boolean hit = (pkg != null && cmd.contains(pkg))
                        || (cmd.startsWith(host + ":") && (cmd.contains(":p") || cmd.contains("(分身)")));
                if (!hit) continue;
                App.log("forceKillGuest: kill -9 pid=" + pid + " cmd=" + cmd.replace('\0', ' ').trim());
                try { android.os.Process.sendSignal(pid, 9); }
                catch (Throwable t) {
                    try { Runtime.getRuntime().exec(new String[]{"kill", "-9", String.valueOf(pid)}); } catch (Throwable ignored) { }
                }
            }
        } catch (Throwable t) { App.log("forceKillGuest failed", t); }
    }

    private static String readProcCmdline(int pid) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream("/proc/" + pid + "/cmdline");
            byte[] b = new byte[256];
            int n = in.read(b);
            if (n <= 0) return "";
            return new String(b, 0, n, "UTF-8");
        } catch (Throwable t) { return null; }
        finally { if (in != null) try { in.close(); } catch (Throwable ignored) { } }
    }

    // ===================== MCP 控制接口（McpTools 在主线程上调用） =====================

    void mcpCreateClones(String pkg, String label, int count) {
        String apk = null;
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(pkg, 0);
            apk = ai.sourceDir;
        } catch (Throwable ignored) { }
        createClonesAsync(pkg, label, apk, count);
    }

    void mcpSelectClone(CloneStore.Clone c) {
        selectedCloneId = c.id;
        selectedPkg = c.pkg;
        selectedLabel = c.label;
        selectedUserId = c.userId;
        CloneCfg.ensureFor(this, c);
        prefs.edit().putInt("last_clone_id", c.id).putString(KEY_PKG, c.pkg)
                .putString(KEY_LABEL, c.label).putInt("saved_user_id", c.userId).apply();
    }

    void mcpOpenConfig(CloneStore.Clone c) {
        openCloneConfig(c);
    }

    void mcpCloseConfig() {
        closeConfigPanel();
    }

    /** 设置某个分身的开关（null 表示不改）；改的是当前选中的分身时同步刷新界面和预热槽位 */
    boolean mcpSetCloneCfg(int userId, Boolean inject, Boolean lsp, Boolean vloc) {
        CloneStore.Clone c = CloneStore.byUser(this, userId);
        if (c == null) return false;
        CloneCfg.ensureFor(this, c);
        if (inject != null) CloneCfg.setInject(this, userId, inject);
        if (lsp != null) CloneCfg.setLsp(this, userId, lsp);
        if (vloc != null) CloneCfg.setVloc(this, userId, vloc);
        CloneStore.setCfg(this, c.id,
                CloneCfg.inject(this, userId), CloneCfg.lsp(this, userId), CloneCfg.vloc(this, userId));
        if (userId == selectedUserId) {
            updateInjectUI();
            updateLspSwitchUI();
            updateVlocSwitchUI();
            onCloneConfigChanged();
        } else {
            try { FastCore.invalidate(this, c.pkg, userId); } catch (Throwable ignored) { }
        }
        return true;
    }

    void mcpLaunch(boolean force) {
        healDepth = 0;
        launchDual(force);
    }

    void mcpShowPage(int idx) {
        showPage(idx);
    }

    String mcpPageName() {
        switch (currentPage) {
            case PAGE_LIBS: return "libs";
            case PAGE_LSP: return "lsp";
            case PAGE_SETTINGS: return "settings";
            default: return "launch";
        }
    }

    boolean mcpConfigShown() {
        return panelConfig != null && panelConfig.getVisibility() == View.VISIBLE;
    }

    int mcpSelectedCloneId() { return selectedCloneId; }
    int mcpSelectedUserId() { return selectedUserId; }
    String mcpSelectedPkg() { return selectedPkg; }
    boolean mcpBusyShown() { return busyOverlay != null && busyOverlay.getVisibility() == View.VISIBLE; }
    boolean mcpLaunchOverlayShown() { return launchOverlay != null && launchOverlay.getVisibility() == View.VISIBLE; }

    void mcpRefreshSettings() {
        try { if (settingsPage != null) settingsPage.refresh(); } catch (Throwable ignored) { }
    }

    void mcpRefreshAll() {
        try { renderCloneGrid(); } catch (Throwable ignored) { }
        try { updateUI(); } catch (Throwable ignored) { }
        try { updateInjectUI(); } catch (Throwable ignored) { }
        try { updateLspSwitchUI(); } catch (Throwable ignored) { }
        try { updateVlocSwitchUI(); } catch (Throwable ignored) { }
    }

    boolean mcpPerformClick(int viewId) {
        View v = findViewById(viewId);
        if (v == null) return false;
        v.performClick();
        return true;
    }

    void mcpTouch(float x, float y) {
        View decor = getWindow() == null ? null : getWindow().getDecorView();
        if (decor == null) return;
        long t = android.os.SystemClock.uptimeMillis();
        android.view.MotionEvent down = android.view.MotionEvent.obtain(t, t,
                android.view.MotionEvent.ACTION_DOWN, x, y, 0);
        android.view.MotionEvent up = android.view.MotionEvent.obtain(t, t + 60,
                android.view.MotionEvent.ACTION_UP, x, y, 0);
        decor.dispatchTouchEvent(down);
        decor.dispatchTouchEvent(up);
        down.recycle();
        up.recycle();
    }

    private void updateLspSwitchUI() {
        if (tvLspState == null) return;
        boolean on = lspEnabled();
        int n = 0;
        try { n = LspHooks.selectedCount(this); } catch (Throwable ignored) { }
        tvLspState.setText(on ? "已开启（" + n + "）" : "已关闭");
        tvLspState.setTextColor(on ? 0xFF6AA6FF : 0xFF7B828B);
    }

    /** 首次进入：强制阅读免责声明，10 秒倒计时结束后「确定」才从灰变蓝可点 */
    private void showDisclaimerIfNeeded() {
        if (prefs.getBoolean(KEY_DISCLAIMER, false)) {
            maybeAskAppListPermission();
            return;
        }
        final android.app.Dialog dlg = new android.app.Dialog(this);
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        dlg.setContentView(R.layout.dialog_disclaimer);
        dlg.setCancelable(false);
        dlg.setCanceledOnTouchOutside(false);
        android.view.Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            int width = (int) (getResources().getDisplayMetrics().widthPixels * 0.92f);
            w.setLayout(width, android.view.WindowManager.LayoutParams.WRAP_CONTENT);
            w.setGravity(android.view.Gravity.CENTER);
        }

        final Button agree = dlg.findViewById(R.id.btn_disc_agree);
        styleAgreeButton(agree, false);
        final android.os.Handler handler = new android.os.Handler(Looper.getMainLooper());
        final int[] left = {10};
        Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed() || !dlg.isShowing()) return;
                if (left[0] > 0) {
                    agree.setText("确定（" + left[0] + " 秒）");
                    left[0]--;
                    handler.postDelayed(this, 1000);
                } else {
                    agree.setText("确定");
                    agree.setEnabled(true);
                    styleAgreeButton(agree, true);
                }
            }
        };
        handler.post(tick);

        agree.setOnClickListener(v -> {
            prefs.edit().putBoolean(KEY_DISCLAIMER, true).apply();
            try { dlg.dismiss(); } catch (Throwable ignored) { }
            maybeAskAppListPermission();
        });
        try {
            dlg.show();
        } catch (Throwable t) {
            // 弹窗失败不能把用户卡死在首屏：直接放行，下次启动再尝试
            App.log("disclaimer show failed", t);
            maybeAskAppListPermission();
        }
    }

    private void styleAgreeButton(Button b, boolean enabled) {
        if (b == null) return;
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        g.setCornerRadius(getResources().getDisplayMetrics().density * 10);
        g.setColor(enabled ? 0xFF1E88E5 : 0xFF3C3C3C);
        b.setBackground(g);
        b.setTextColor(enabled ? 0xFFFFFFFF : 0xFF9E9E9E);
    }

    /** 首次进来自检「获取应用列表」权限，只问一次；拒绝也不影响其它功能 */
    private void maybeAskAppListPermission() {
        if (prefs.getBoolean("asked_applist_perm", false)) return;
        if (AppListPermission.canSeeOthers(this)) {
            prefs.edit().putBoolean("asked_applist_perm", true).apply();
            return;
        }
        prefs.edit().putBoolean("asked_applist_perm", true).apply();
        new android.app.AlertDialog.Builder(this)
                .setTitle("需要「获取应用列表」权限")
                .setMessage("系统现在只让本应用看到它自己，应用列表会是空的。\n"
                        + "开启「获取应用列表」权限后就能直接选应用；不开启也可以手动输入包名，"
                        + "其它功能照常。")
                .setPositiveButton("去开启", (d, w) -> {
                    if (!AppListPermission.openSettings(this))
                        toastOnce("打不开权限页，请到「设置-应用-权限」里手动开");
                })
                .setNegativeButton("以后再说", null)
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        McpServer.attach(this);
        try { updateInjectUI(); } catch (Throwable ignored) { }
        try { updateUI(); } catch (Throwable ignored) { }
        try { if (currentPage != PAGE_LAUNCH) onPageShown(currentPage); } catch (Throwable ignored) { }
        try { renderCloneGrid(); } catch (Throwable ignored) { }
        // 回到启动页（包括从设置/定位/库管理页返回）时后台刷新一次预准备，保证热槽与配置同步
        try {
            if (selectedCloneId >= 0 && selectedPkg != null && FastCore.fastMode(this)
                    && FastCore.isPrepared(this, selectedPkg, selectedUserId)) {
                prepareFastAsync();
            }
        } catch (Throwable ignored) { }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        if (req == REQ_SELECT_APP) {
            String pkg = data.getStringExtra(LauncherAppListActivity.EXTRA_PACKAGE);
            String label = data.getStringExtra(LauncherAppListActivity.EXTRA_LABEL);
            String apkPath = data.getStringExtra(LauncherAppListActivity.EXTRA_APK_PATH);
            if (pkg != null) {
                App.log("add clone: picked app " + pkg + " (" + label + ") apk=" + apkPath);
                prefs.edit().putString(KEY_APK_PATH, apkPath).apply();
                showCreateCloneDialog(pkg, label, apkPath);
            }
        } else if (req == REQ_PICK_SO) {
            // 内置文件管理器选完库 → 加进多库列表
            String path = data.getStringExtra(SoPickerActivity.EXTRA_SO_PATH);
            if (path != null && !path.isEmpty()) {
                soLibPage.addFromPath(path);
            } else if (data.getBooleanExtra(SoPickerActivity.EXTRA_BUILTIN, false)) {
                useBuiltinSo();
            }
        } else if (req == REQ_PICK_SO_SYSTEM) {
            soLibPage.addFromUri(data.getData());
        } else if (req == REQ_SELECT_SO) {
            if (data.getBooleanExtra(SoPickerActivity.EXTRA_BUILTIN, false)) {
                useBuiltinSo();
                return;
            }
            String path = data.getStringExtra(SoPickerActivity.EXTRA_SO_PATH);
            if (path != null && !path.isEmpty()) {
                copySoFromPath(path);
            } else {
                // 兼容旧的系统文件选择器返回值
                Uri uri = data.getData();
                if (uri != null) copySoToCache(uri);
            }
        }
    }

    /**
     * 数据目录开关。内部私有目录（/data/user/0/...）兼容性最好；
     * 切到 Android/media 后文件管理器能直接看到，但 media 走 FUSE，
     * Minecraft 这类用 LevelDB 存档的游戏会报 "IO error: Invalid argument (22)" 进不去世界。
     */
    private boolean extMediaDir() {
        return prefs.getBoolean("ext_media_dir", false);
    }

    private void updateDataDirUI(Button b) {
        b.setText(extMediaDir() ? "数据目录: Android/media（可见）" : "数据目录: 内部私有（兼容最佳）");
        b.setTextColor(extMediaDir() ? 0xFF80CBC4 : 0xFFFFCC80);
    }

    private void showDataDirDialog(Button b) {
        boolean on = extMediaDir();
        String cur = on
                ? "/storage/emulated/0/Android/media/com.applauncher.dual"
                : "/data/user/0/com.applauncher.dual/files/vm";
        String msg = "当前: " + cur + "\n\n"
                + "外部（Android/media）优点：文件管理器/电脑能直接打开分身数据。\n"
                + "缺点：Android/media 走 FUSE，Minecraft（及所有用 LevelDB 存档的游戏）"
                + "在外部目录下会打不开世界（IO error 22），必须用内部目录才能进游戏。\n\n"
                + "切换到外部后，新的写入落到 media；旧数据不会自动搬家，需要的话手动拷。"
                + "切换对下次启动生效。";
        new android.app.AlertDialog.Builder(this)
                .setTitle(on ? "改用内部目录？" : "改用 Android/media？")
                .setMessage(msg)
                .setPositiveButton(on ? "改用内部" : "改用外部", (d, w) -> {
                    prefs.edit().putBoolean("ext_media_dir", !on).apply();
                    App.log("ext_media_dir -> " + !on);
                    updateDataDirUI(b);
                    rePrepareFastAsync();
                    toastOnce(!on ? "已切到 Android/media，重启分身后生效"
                            : "已切回内部目录，重启分身后生效");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 注入开关：某些游戏自带 bytehook/shadowhook，和 VA 的 native hook 冲突会 SIGSEGV，可临时关掉 */
    private boolean injectEnabled() {
        return CloneCfg.inject(this, selectedUserId);
    }

    private void setInjectEnabled(boolean on) {
        // 只写当前分身的配置，不再动全局 inject_enabled（其它分身互不影响）
        CloneCfg.setInject(this, selectedUserId, on);
        syncCfgToStore();
        if (!on) clearInjectFlag();
        App.log("launcher: cfg inject(uid=" + selectedUserId + ") -> " + on);
        updateInjectUI();
        onCloneConfigChanged();
        toastOnce(on ? "动态库加载已开启（仅当前分身）" : "动态库加载已关闭（仅当前分身），本次启动不加载动态库");
    }

    private void clearInjectFlag() {
        for (File dir : new File[]{getCacheDir(), getFilesDir()}) {
            try {
                File f = new File(dir, "auto_inject.so");
                if (f.exists()) App.log("clearInjectFlag delete=" + f.delete() + " " + f.getAbsolutePath());
            } catch (Throwable t) { App.log("clearInjectFlag failed", t); }
        }
    }

    private void updateInjectUI() {
        if (tvInjectState == null) return;
        boolean on = injectEnabled();
        int n = enabledLibCount();
        boolean lspBlocked = on && !lspEnabled() && "lsp".equals(prefs.getString("so_engine", "lsp"));
        if (lspBlocked) {
            // 当前动态库方案是「LSP 模块加载」，而本分身的 LSP 开关关着 → 装载器不在，库不会加载
            tvInjectState.setText("已开启（加载 " + n + " 个 · LSP 已关，本次不加载）");
            tvInjectState.setTextColor(0xFFE0A24A);
        } else {
            tvInjectState.setText(on ? "已开启（加载 " + n + " 个）" : "已关闭");
            tvInjectState.setTextColor(on ? 0xFF6AA6FF : 0xFF7B828B);
        }
    }

    /** 只统计「启用」的库：列表里被单独关掉的库不该再算进全局开关的个数 */
    private int enabledLibCount() {
        int n = 0;
        try {
            for (SoStore.Entry e : SoStore.list(this)) if (e.enabled) n++;
        } catch (Throwable ignored) { }
        return n;
    }

    /** 启动页「模拟定位」总开关的状态文案 */
    private void updateVlocSwitchUI() {
        if (tvVlocState == null) return;
        boolean on = vlocEnabled();
        double lat = Double.longBitsToDouble(prefs.getLong("vloc_lat_bits", Double.doubleToLongBits(0)));
        double lng = Double.longBitsToDouble(prefs.getLong("vloc_lng_bits", Double.doubleToLongBits(0)));
        boolean has = lat != 0 || lng != 0;
        tvVlocState.setText(on
                ? (has ? String.format(java.util.Locale.US, "已开启 %.4f, %.4f", lat, lng) : "已开启（未选点）")
                : "已关闭");
        tvVlocState.setTextColor(on ? 0xFF6AA6FF : 0xFF7B828B);
    }

    /** 列表扫描时的居中转圈遮罩 */
    public void showBusy(String text) {
        runOnUiThread(() -> {
            if (tvBusy != null && text != null) tvBusy.setText(text);
            if (busyOverlay != null) busyOverlay.setVisibility(View.VISIBLE);
        });
    }

    public void hideBusy() {
        runOnUiThread(() -> { if (busyOverlay != null) busyOverlay.setVisibility(View.GONE); });
    }

    private volatile boolean launchFailed;

    /** 进入「启动中」界面：中间状态 + 转圈，底部左侧滚动实时启动日志 */
    private void showLaunchOverlay() {
        launchFailed = false;
        runOnUiThread(() -> {
            if (launchOverlay == null) return;
            if (tvLaunchStatus != null) tvLaunchStatus.setText("正在启动中…");
            if (tvLaunchSub != null) tvLaunchSub.setText("首次启动会慢一些，启动日志在下面滚动");
            if (tvLaunchLog != null) tvLaunchLog.clear();
            launchOverlay.setVisibility(View.VISIBLE);
            startConsole();
        });
    }

    private void hideLaunchOverlay() {
        runOnUiThread(() -> {
            stopConsole();
            if (launchOverlay != null) launchOverlay.setVisibility(View.GONE);
        });
    }

    /** 成功/失败都要能改状态，失败时保留界面让用户看到原因 */
    private void setLaunchStatus(final String status, final String sub, final boolean failed) {
        launchFailed = failed;
        runOnUiThread(() -> {
            if (tvLaunchStatus != null) tvLaunchStatus.setText(status);
            if (tvLaunchSub != null) tvLaunchSub.setText(sub);
        });
    }

    /** 实时 tail files/log.txt：新行逐条追加给 LogTickerView（自绘滚动，不再整段 setText） */
    private void startConsole() {
        stopConsole();
        consoleRunning = true;
        consoleThread = new Thread(() -> {
            File f = LogStore.currentLogTxt(this);
            long pos = f.exists() ? f.length() : 0;
            while (consoleRunning) {
                try {
                    Thread.sleep(120);
                } catch (InterruptedException e) { break; }
                try {
                    if (!f.exists()) continue;
                    long len = f.length();
                    if (len < pos) { pos = 0; }   // 日志被清空/轮转
                    if (len == pos) continue;
                    final java.util.ArrayList<String> added = new java.util.ArrayList<>();
                    java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r");
                    try {
                        raf.seek(pos);
                        byte[] buf = new byte[(int) Math.min(len - pos, 256 * 1024)];
                        int n = raf.read(buf);
                        if (n > 0) {
                            pos += n;
                            String chunk = new String(buf, 0, n, "UTF-8");
                            for (String line : chunk.split("\n")) {
                                if (line.trim().isEmpty()) continue;
                                added.add(line);
                            }
                        }
                    } finally {
                        try { raf.close(); } catch (Throwable ignored) { }
                    }
                    if (added.isEmpty()) continue;
                    runOnUiThread(() -> {
                        if (tvLaunchLog == null) return;
                        for (String line : added) tvLaunchLog.addLine(line);
                    });
                } catch (Throwable ignored) { }
            }
        }, "launch-console");
        consoleThread.start();
    }

    /** 按级别染色：错误红、警告黄、普通白 */
    private android.text.SpannableStringBuilder colorizeLog(String text) {
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
        if (text == null || text.isEmpty()) return sb;
        int normal = 0xFFE8EBEF, warn = 0xFFFFD479, err = 0xFFFF6B6B;
        for (String line : text.split("\n", -1)) {
            int start = sb.length();
            sb.append(line);
            int color = normal;
            String low = line.toLowerCase(java.util.Locale.ROOT);
            if (low.contains("failed") || low.contains("error") || low.contains("exception")
                    || low.contains("fatal") || low.contains("crash") || low.contains("abort")
                    || low.contains("失败") || low.contains("崩溃") || low.contains("异常")
                    || low.contains("ret=-") || low.contains("ret = -")) {
                color = err;
            } else if (low.contains("warn") || low.contains("skip") || low.contains("忽略")
                    || low.contains("退回") || low.contains("fallback") || low.contains("跳过")) {
                color = warn;
            }
            sb.setSpan(new android.text.style.ForegroundColorSpan(color), start, sb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append("\n");
        }
        return sb;
    }

    private void stopConsole() {        consoleRunning = false;
        Thread t = consoleThread;
        consoleThread = null;
        if (t != null) t.interrupt();
    }

    /** 启动前把已保存的坐标下发给这个包（总开关关着就确保它是关闭状态） */    private void applyVlocBeforeLaunch(String pkg, int userId) {
        try {
            boolean on = CloneCfg.vloc(this, userId);
            double lat = Double.longBitsToDouble(prefs.getLong("vloc_lat_bits", Double.doubleToLongBits(0)));
            double lng = Double.longBitsToDouble(prefs.getLong("vloc_lng_bits", Double.doubleToLongBits(0)));
            if (!on || lat == 0 || lng == 0) {
                VirtualLocationActivity.closeFor(userId, pkg);
                App.log("vloc: disabled(uid=" + userId + ") -> close for " + pkg + "@" + userId);
                return;
            }
            VirtualLocationActivity.applyToTarget(userId, pkg, lat, lng);
            InjectLog.w(this, "vloc apply pkg=" + pkg + "@" + userId + " " + lat + "," + lng);
        } catch (Throwable t) { App.log("vloc apply failed", t); }
    }

    /** 切回内置库（用户也可以随时选自己的库把内置库顶掉） */
    private void useBuiltinSo() {
        BuiltinSo.markBuiltin(this);
        soName = BuiltinSo.DISPLAY;
        updateUI();
        ensureBuiltinSoAsync(true);
    }

    /** 释放内置 libmchook.so 到 cache/temp.so + 写 auto_inject.so 标记 */
    private void ensureBuiltinSoAsync(boolean toast) {
        final Context ctx = getApplicationContext();
        new Thread(() -> {
            File f = BuiltinSo.ensure(ctx);
            App.log("ensureBuiltinSo: " + (f == null ? "null" : f.getAbsolutePath()
                    + " len=" + f.length() + " readable=" + f.canRead()));
            runOnUiThread(() -> {
                updateUI();
                if (toast) toastOnce("已使用内置库 " + BuiltinSo.ASSET);
            });
        }, "builtin-so").start();
    }

    private void copySoToCache(Uri uri) {
        final String srcDesc = String.valueOf(uri);
        final String displayName = getDisplayName(uri);
        new Thread(() -> {
            try {
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) { App.log("openInputStream null: " + uri); return; }
                doCopySo(in, displayName, srcDesc);
            } catch (Throwable t) {
                App.log("copySoToCache FAILED", t);
                runOnUiThread(() -> toastOnce("SO 复制失败，看 log.txt"));
            }
        }, "copy-so").start();
    }

    // 自带文件浏览页返回绝对路径；启动器在这里再校验一次后缀必须是 .so
    private void copySoFromPath(String path) {
        File src = new File(path);
        final String displayName = src.getName();
        if (!displayName.toLowerCase(java.util.Locale.US).endsWith(".so")) {
            App.log("copySoFromPath reject non-so: " + path);
            toastOnce("只能选择 .so 动态库文件");
            return;
        }
        if (!src.isFile() || !src.canRead()) {
            App.log("copySoFromPath unreadable: " + path);
            toastOnce("SO 文件不可读，看 log.txt");
            return;
        }
        final String srcDesc = path;
        new Thread(() -> {
            try {
                doCopySo(new java.io.FileInputStream(path), displayName, srcDesc);
            } catch (Throwable t) {
                App.log("copySoFromPath FAILED", t);
                runOnUiThread(() -> toastOnce("SO 复制失败，看 log.txt"));
            }
        }, "copy-so").start();
    }

    private void doCopySo(InputStream in, String displayName, String srcDesc) throws Exception {
        File cache = getCacheDir();
        File files = getFilesDir();
        App.log("doCopySo: cache=" + cache.getAbsolutePath() + " exists=" + cache.exists()
                + " canWrite=" + cache.canWrite() + " | files=" + files.getAbsolutePath()
                + " exists=" + files.exists() + " canWrite=" + files.canWrite());

        File target = resolveWritableTarget(cache, files);
        FileOutputStream out = new FileOutputStream(target, false);
        byte[] buf = new byte[65536];
        int n, total = 0;
        while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); total += n; }
        out.flush(); out.close(); in.close();
        target.setReadable(true, false);

        writeFlag();
        BuiltinSo.markCustom(this);   // 用户自己选了库，内置默认库让位
        prefs.edit().putString(KEY_SO_NAME, displayName).apply();
        App.log("copySoToCache: " + srcDesc + " -> " + target.getAbsolutePath()
                + " (" + total + " bytes), name=" + displayName);
        runOnUiThread(() -> { soName = displayName; updateUI(); toastOnce("SO 已保存: " + displayName); });
    }

    /** cache/temp.so 为首选（用户指定路径）；不可写时删除重建，仍失败则回退 files/temp.so */
    private File resolveWritableTarget(File cache, File files) {
        File primary = new File(cache, "temp.so");
        try {
            if (primary.exists()) {
                App.log("target exists: len=" + primary.length()
                        + " canWrite=" + primary.canWrite() + " canRead=" + primary.canRead());
                if (!primary.canWrite()) {
                    boolean deleted = primary.delete();
                    App.log("target not writable, delete=" + deleted + " (root-owned leftover?)");
                }
            }
            if (!cache.exists()) App.log("cache.mkdirs=" + cache.mkdirs());
            FileOutputStream probe = new FileOutputStream(primary, false);
            probe.close();
            App.log("primary target OK: " + primary.getAbsolutePath());
            return primary;
        } catch (Throwable t) {
            App.log("primary target FAILED -> fallback to files/", t);
        }
        File fallback = new File(files, "temp.so");
        try {
            if (fallback.exists() && !fallback.canWrite()) fallback.delete();
            FileOutputStream probe = new FileOutputStream(fallback, false);
            probe.close();
            App.log("fallback target OK: " + fallback.getAbsolutePath());
            return fallback;
        } catch (Throwable t) {
            App.log("fallback target FAILED", t);
            throw new RuntimeException("no writable directory for temp.so", t);
        }
    }

    /** 开关标记两个目录都写，保证虚拟进程无论从哪读都能看到 */
    private void writeFlag() {
        for (File dir : new File[]{getCacheDir(), getFilesDir()}) {
            try {
                File f = new File(dir, "auto_inject.so");
                if (!f.exists()) { FileOutputStream o = new FileOutputStream(f); o.write(0); o.close(); }
                App.log("writeFlag: " + f.getAbsolutePath() + " exists=" + f.exists());
            } catch (Throwable t) { App.log("writeFlag failed in " + dir, t); }
        }
    }

    /** 优先 cache（用户指定路径），若 files 里的副本更新则用 files */
    private File findSoFile() {
        File a = new File(getCacheDir(), "temp.so");
        File b = new File(getFilesDir(), "temp.so");
        if (!a.exists()) return b;
        if (!b.exists()) return a;
        return (b.lastModified() > a.lastModified()) ? b : a;
    }

    private File findFlagFile() {
        File a = new File(getCacheDir(), "auto_inject.so");
        if (a.exists()) return a;
        return new File(getFilesDir(), "auto_inject.so");
    }

    private String getDisplayName(Uri uri) {
        String name = null;
        try {
            android.database.Cursor c = getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx);
                c.close();
            }
        } catch (Throwable ignored) {}
        if (name == null) {
            String p = uri.getPath();
            name = p == null ? "temp.so" : new File(p).getName();
        }
        return name;
    }

    /** 同名多开时的显示名：应用名(序号)；只有一个分身时就是纯应用名 */
    private String cloneDisplayName(java.util.List<CloneStore.Clone> all, CloneStore.Clone target) {
        int seq = 0, total = 0;
        for (CloneStore.Clone c : all) {
            if (c.pkg.equals(target.pkg)) {
                total++;
                if (c.id == target.id) seq = total;
            }
        }
        // 同包多开统一用该包第一个分身的名字做基底，避免旧数据里名字不一致出现「我的世界(1) / Minecraft(2)」
        String base = null;
        for (CloneStore.Clone c : all) {
            if (c.pkg.equals(target.pkg) && c.label != null && !c.label.isEmpty()) { base = c.label; break; }
        }
        if (base == null) base = (target.label == null || target.label.isEmpty()) ? target.pkg : target.label;
        return total > 1 ? base + "(" + seq + ")" : base;
    }

    private String displayNameOfSelected() {
        CloneStore.Clone cur = CloneStore.byId(this, selectedCloneId);
        if (cur != null) return cloneDisplayName(CloneStore.list(this), cur);
        return (selectedLabel != null ? selectedLabel + "\n" : "") + selectedPkg;
    }

    private void updateUI() {
        if (tvSelected != null) tvSelected.setText(displayNameOfSelected());
        if (tvCfgUser != null) {
            CloneStore.Clone cur = CloneStore.byId(this, selectedCloneId);
            if (cur != null) {
                java.util.List<CloneStore.Clone> all = CloneStore.list(this);
                int seq = 0, total = 0;
                for (CloneStore.Clone c : all) if (c.pkg.equals(cur.pkg)) { total++; if (c.id == cur.id) seq = total; }
                tvCfgUser.setText("分身 " + seq + " / 共 " + total + " 个 · 独立空间 user" + cur.userId + " · " + cur.pkg);
            } else {
                tvCfgUser.setText(selectedPkg);
            }
        }
        int libCount = 0;
        String primary = null;
        int enabledCount = 0;
        try {
            java.util.List<SoStore.Entry> libs = SoStore.list(this);
            libCount = libs.size();
            for (SoStore.Entry e : libs) {
                if (e.enabled) {
                    enabledCount++;
                    if (primary == null) primary = e.name;
                }
            }
        } catch (Throwable ignored) { }
        if (libCount > 0) {
            tvSo.setText("已启用 " + enabledCount + " 个动态库");
        } else {
            tvSo.setText(soName != null ? soName : "未选择动态库");
        }
        if (tvInfo != null) {
            // 发布版：不再显示 temp.so / 延迟等内部细节
            tvInfo.setVisibility(View.GONE);
        }
        updateLspSwitchUI();
        updateInjectUI();
    }

    private int injectDelayMs() {
        try { return prefs.getInt("inject_delay_ms", 3000); } catch (Throwable ignored) { return 3000; }
    }

    private int soLibCount() {
        try { return SoStore.list(this).size(); } catch (Throwable t) { return 0; }
    }

    // ===== 最终只弹一次 Toast；中间信息全部写 log.txt =====
    private void toastOnce(String msg) {
        App.log("TOAST: " + msg);
        if (Looper.myLooper() == Looper.getMainLooper()) showDarkToast(msg);
        else runOnUiThread(() -> showDarkToast(msg));
    }

    private void showDarkToast(String msg) {
        try {
            TextView tv = new TextView(this);
            tv.setText(msg);
            tv.setTextColor(0xFFECEFF1);
            tv.setTextSize(15);
            tv.setPadding(30, 20, 30, 20);
            tv.setBackgroundColor(android.graphics.Color.argb(240, 32, 32, 32));
            Toast t = new Toast(this);
            t.setDuration(Toast.LENGTH_SHORT);
            t.setView(tv);
            t.show();
        } catch (Throwable t) {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        }
    }

    // ===== VA 引擎/用户准备 =====
    private void ensureSecondUser() {
        try {
            int count = VUserManager.get().getUserCount();
            App.log("VA user count=" + count);
            if (count < 2) {
                com.lody.virtual.os.VUserInfo u = VUserManager.get().createUser("分身", 0);
                App.log("createUser(分身) -> " + (u == null ? "null" : ("id=" + u.id)));
            }
        } catch (Throwable t) { App.log("ensureSecondUser failed", t); }
    }

    /**
     * 启动前清理旧进程 —— 关键是「等它真的死掉」。
     * VA 的 killAppByPkg 是异步的，旧进程可能还在跑 native 析构（几秒）。
     * 以前只 sleep 300ms 就 startActivity，VA 会以为该包进程还活着，
     * 只是把旧任务提到前台 → 旧进程随后死掉 → 表现就是「第一次启动没反应，回启动器再点一次就好了」。
     */
    private void cleanStale(String pkg, int userId) {
        long t0 = android.os.SystemClock.uptimeMillis();
        boolean alive = false;
        try { alive = VActivityManager.get().isAppRunning(pkg, userId, false); } catch (Throwable ignored) { }
        if (!alive) {
            App.log("cleanStale: " + pkg + "@" + userId + " not running, skip");
            return;
        }
        App.log("cleanStale: kill " + pkg + "@" + userId);
        try { VActivityManager.get().killAppByPkg(pkg, userId); } catch (Throwable t) { App.log("kill failed", t); }
        if (!waitUserAppGone(pkg, userId, 4000)) {
            App.log("cleanStale: still alive after 4s, second kill");
            try { VActivityManager.get().killAppByPkg(pkg, userId); } catch (Throwable t) { App.log("kill retry failed", t); }
            if (!waitUserAppGone(pkg, userId, 2000)) {
                App.log("cleanStale: still alive, force proceed anyway");
            }
        }
        App.log("cleanStale done in " + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
    }

    /** 等某个分身的进程真正消失（只针对 pkg@userId 这一个分身，不误伤其它分身） */
    private boolean waitUserAppGone(String pkg, int userId, long timeoutMs) {
        long t0 = android.os.SystemClock.uptimeMillis();
        while (android.os.SystemClock.uptimeMillis() - t0 < timeoutMs) {
            try { if (!VActivityManager.get().isAppRunning(pkg, userId, false)) return true; }
            catch (Throwable ignored) { return true; }
            try { Thread.sleep(150); } catch (InterruptedException ignored) { }
        }
        try { return !VActivityManager.get().isAppRunning(pkg, userId, false); } catch (Throwable ignored) { return true; }
    }

    /** 轮询直到分身进程消失；返回 true=已消失 */
    private boolean waitGuestGone(long timeoutMs) {
        long t0 = android.os.SystemClock.uptimeMillis();
        while (android.os.SystemClock.uptimeMillis() - t0 < timeoutMs) {
            if (findRunningGuestPid() <= 0) return true;
            try { Thread.sleep(200); } catch (InterruptedException ignored) { }
        }
        return findRunningGuestPid() <= 0;
    }

    /** 进程在观察窗口内消失：尽量抓死因（crash buffer / tombstone / dmesg 能读就读） */
    private void probeDeath(int pid) {
        App.log("probeDeath pid=" + pid + " begin");
        String[] cmds = {
                "logcat -d -b crash -t 40",
                "logcat -d -b main -t 60 -s libc DEBUG AndroidRuntime linker",
                "dmesg -T | grep -iE 'kill|segfault|" + pid + "' | tail -20",
                "ls -l /data/tombstones/ | tail -5"
        };
        for (String cmd : cmds) {
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", cmd});
                java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream()));
                StringBuilder sb = new StringBuilder();
                String line;
                int n = 0;
                while ((line = br.readLine()) != null && n < 40) { sb.append(line).append(" | "); n++; }
                p.waitFor();
                String out = sb.toString().trim();
                App.log("probe[" + cmd + "] => " + (out.isEmpty() ? "(empty / no permission)" : out));
            } catch (Throwable t) {
                App.log("probe[" + cmd + "] failed: " + t);
            }
        }
        // 我们自己装的原生崩溃捕获：guest 里 SIGSEGV/SIGABRT 时写下的现场
        try {
            java.io.File f = new java.io.File(getFilesDir(), "native-crash.txt");
            if (f.isFile()) {
                StringBuilder sb = new StringBuilder();
                java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(f));
                String line; int n = 0;
                while ((line = br.readLine()) != null && n < 40) { sb.append(line).append(" | "); n++; }
                br.close();
                App.log("probe[native-crash.txt] => " + sb.toString() );
            }
        } catch (Throwable t) { App.log("probe[native-crash.txt] failed: " + t); }
        App.log("probeDeath pid=" + pid + " end");
    }

    /** 轮询直到分身进程出现；返回 pid，超时返回 -1 */
    private int waitGuestPid(long timeoutMs) {
        long t0 = android.os.SystemClock.uptimeMillis();
        while (android.os.SystemClock.uptimeMillis() - t0 < timeoutMs) {
            int pid = findRunningGuestPid();
            if (pid > 0) {
                App.log("waitGuestPid: appeared pid=" + pid + " after "
                        + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
                return pid;
            }
            try { Thread.sleep(250); } catch (InterruptedException ignored) { }
        }
        return -1;
    }

    /** 观察窗口内进程是否稳定存活；返回 true=稳定 */
    /**
     * 启动成功 5 秒后：遍历 /proc/<pid>/cmdline 找到目标包名的进程，
     * 读它的 /proc/<pid>/maps 覆盖写到 cache/log/<包名>.txt（包名变了自然就是新文件名）。
     */
    private void startMapsSnapshot(final String pkg) {
        new Thread(() -> {
            sleepQuiet(5000);
            try {
                int pid = findPidByCmdline(pkg);
                if (pid <= 0) {
                    App.log("mapsSnap: 5s 后没找到进程 pkg=" + pkg + "（可能已退出）");
                    return;
                }
                LogStore.saveMaps(this, pkg, pid, "启动成功5s");
            } catch (Throwable t) {
                App.log("mapsSnap failed", t);
            }
        }, "maps-snapshot").start();
    }

    /** 按 cmdline 找进程：等于目标包名，或宿主虚拟进程（com.applauncher.dual:pN） */
    private int findPidByCmdline(String pkg) {
        File[] dirs = new File("/proc").listFiles();
        if (dirs == null) return -1;
        int fallback = -1;
        for (File d : dirs) {
            String n = d.getName();
            if (n.isEmpty() || !Character.isDigit(n.charAt(0))) continue;
            java.io.FileInputStream in = null;
            try {
                in = new java.io.FileInputStream(new File(d, "cmdline"));
                byte[] b = new byte[256];
                int len = in.read(b);
                if (len <= 0) continue;
                String cmd = new String(b, 0, len, "UTF-8");
                int z = cmd.indexOf(0);
                if (z > 0) cmd = cmd.substring(0, z);
                cmd = cmd.trim();
                if (cmd.equals(pkg) || cmd.startsWith(pkg + ":")) return Integer.parseInt(n);
                if (cmd.startsWith("com.applauncher.dual:p") && fallback < 0) fallback = Integer.parseInt(n);
            } catch (Throwable ignored) {
            } finally {
                if (in != null) try { in.close(); } catch (Throwable ignored) { }
            }
        }
        return fallback;
    }

    // ===== 自动修复（自愈）：启动成功后盯 30 秒，崩了就识别特征、降级注入、自动重启 =====
    private volatile int healDepth = 0;
    private static final int MAX_HEAL_DEPTH = 2;

    /** 当前所有 guest 进程（com.applauncher.dual:pN / 改名后的 xxx(分身)） */
    private java.util.Set<Integer> guestPids() {
        java.util.Set<Integer> s = new java.util.HashSet<>();
        File[] ds = new File("/proc").listFiles((d, n) -> n.matches("\\d+"));
        if (ds == null) return s;
        for (File d : ds) {
            String cmd = readCmdline(new File(d, "cmdline"));
            if (cmd.startsWith("com.applauncher.dual:p") || cmd.startsWith("com.applauncher.dual(分身)")) {
                try { s.add(Integer.parseInt(d.getName())); } catch (Throwable ignored) { }
            }
        }
        return s;
    }

    /** 极速模式的后台存活确认：只记日志，不阻塞、不改界面 */
    private void verifyAsync(final int gen) {
        new Thread(() -> {
            try {
                long t0 = android.os.SystemClock.uptimeMillis();
                int pid = waitGuestPid(12000);
                if (pid > 0) {
                    App.log("FastCore: 后台确认 进程已出现 pid=" + pid + " 用时="
                            + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
                    sleepQuiet(4000);
                    App.log("FastCore: 后台确认 pid=" + pid + " 存活=" + isPidAlive(pid));
                } else {
                    App.log("FastCore: 后台确认 12 秒内未见分身进程（可能仍在冷启动或被拒）");
                }
            } catch (Throwable t) {
                App.log("FastCore: 后台确认异常", t);
            }
        }, "fast-verify").start();
    }

    /** 发布版已移除崩溃自愈，这里不再做任何监视/重启 */
    private void startAutoHealWatch(final String pkg, final int gen) { }

    private boolean watchGuestStable(int pid, long windowMs, int gen) {
        long t0 = android.os.SystemClock.uptimeMillis();
        while (android.os.SystemClock.uptimeMillis() - t0 < windowMs) {
            if (launchGen != gen) {
                App.log("watchGuestStable: cancelled by user action");
                return true; // 用户手动接管了，不当作失败
            }
            int now = findRunningGuestPid();
            if (now <= 0) {
                App.log("watchGuestStable: pid=" + pid + " disappeared after "
                        + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
                probeDeath(pid);
                return false;
            }
            try { Thread.sleep(300); } catch (InterruptedException ignored) { }
        }
        App.log("watchGuestStable: alive after " + windowMs + "ms, ok");
        return true;
    }

    /** 指定 pid 是否还活着（读 /proc/<pid>/cmdline，能读到就还活着） */
    private boolean isPidAlive(int pid) {
        if (pid <= 0) return false;
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(new java.io.File("/proc/" + pid + "/cmdline"));
            return in.read() >= 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    /** 引擎没就绪时先等它，别一上来就 startActivity（极速模式下预热过就直接放行） */
    private boolean ensureEngineReady() {
        if (FastCore.engineReady()) {
            App.log("ensureEngineReady: 预热已就绪，直接启动");
            return true;
        }
        for (int i = 0; i < 4; i++) {
            try { if (VirtualCore.get().isEngineLaunched()) return true; } catch (Throwable t) { App.log("isEngineLaunched failed", t); }
            try {
                App.log("ensureEngineReady: waiting engine, round " + (i + 1));
                VirtualCore.get().waitForEngine();
            } catch (Throwable t) { App.log("waitForEngine failed", t); }
            try { if (VirtualCore.get().isEngineLaunched()) return true; } catch (Throwable ignored) { }
            try { Thread.sleep(500); } catch (InterruptedException ignored) { }
        }
        App.log("ensureEngineReady: 超时，继续尝试启动（失败会重试）");
        return false;
    }

    private void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    private int launchUserDirect(int userId, String pkg) {
        // 极速内核：组件已缓存时直接按 ComponentName 拉起（任意分身 userId 通用），省掉一次包解析
        {
            String cached = FastCore.cachedComponent(this, pkg);
            if (cached != null && !cached.isEmpty() && android.content.ComponentName.unflattenFromString(cached) != null) {
                Intent fast = new Intent(Intent.ACTION_MAIN);
                fast.addCategory(Intent.CATEGORY_LAUNCHER);
                fast.setComponent(android.content.ComponentName.unflattenFromString(cached));
                fast.setFlags(0x10000000);
                int fr = VActivityManager.get().startActivity(fast, userId);
                App.log("launchUserDirect: 命中缓存组件 " + cached + " user=" + userId + " ret=" + fr);
                return fr;
            }
        }
        Context context = VirtualCore.get().getContext();
        VPackageManager pm = VPackageManager.get();
        Intent resolve = new Intent("android.intent.action.MAIN");
        resolve.addCategory("android.intent.category.INFO");
        resolve.setPackage(pkg);
        List<ResolveInfo> ris = pm.queryIntentActivities(resolve, resolve.resolveType(context), 0, userId);
        if (ris == null || ris.isEmpty()) {
            resolve = new Intent("android.intent.action.MAIN");
            resolve.addCategory("android.intent.category.LAUNCHER");
            resolve.setPackage(pkg);
            ris = pm.queryIntentActivities(resolve, resolve.resolveType(context), 0, userId);
        }
        if (ris == null || ris.isEmpty()) { App.log("resolve empty for user=" + userId); return -1; }
        ActivityInfo info = ris.get(0).activityInfo;
        App.log("resolved user=" + userId + " -> " + info.packageName + "/" + info.name);
        Intent intent = new Intent(resolve);
        intent.setFlags(0x10000000);
        intent.setClassName(info.packageName, info.name);
        int r = VActivityManager.get().startActivity(intent, userId);
        App.log("startActivity user=" + userId + " ret=" + r + " (0=START_SUCCESS)");
        return r;
    }

        private volatile int launchGen = 0;
    private static final int MAX_AUTO_RETRY = 4;

    private void setLaunchButtonEnabled(final boolean on) {
        runOnUiThread(() -> { if (btnLaunch != null) btnLaunch.setEnabled(on); });
    }

    /** 腾讯系应用每次启动都先弹风险提示（force=true 的内部重试不再弹） */
    private void askTencentRiskThenLaunch(final String pkg, final Runnable onContinue) {
        if (pkg == null || !pkg.toLowerCase(java.util.Locale.ROOT).contains("tencent")
                || !prefs.getBoolean("tencent_warn", true)) {
            onContinue.run();
            return;
        }
        App.log("tencent warn pkg=" + pkg);
        runOnUiThread(() -> new android.app.AlertDialog.Builder(LauncherActivity.this)
                .setTitle("风险提示")
                .setMessage("此程序为腾讯的APP，启动可能会导致您的账号被封号或存在风控不可控因素。\n\n仍要继续启动吗？")
                .setPositiveButton("仍要启动", (d, w) -> onContinue.run())
                .setNegativeButton("取消", (d, w) -> { })
                .setCancelable(true)
                .show());
    }

    /** 单分身启动：只保留 user0 的一个虚拟进程；失败自动重试，最多 3 次 */
    private void launchDual(boolean force) {
        if (!force) {
            askTencentRiskThenLaunch(selectedPkg, () -> launchDual(true));
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (!launchInFlight.compareAndSet(false, true)) {
            App.log("launchDual IGNORED: already in flight (fast double tap)");
            return;
        }
        if (!force && now - lastLaunchAt < 1500L) {
            App.log("launchDual IGNORED: cooldown " + (now - lastLaunchAt) + "ms");
            launchInFlight.set(false);
            return;
        }
        lastLaunchAt = now;
        final int gen = ++launchGen;   // 用户每次点击都作废上一轮自动重试
        setLaunchButtonEnabled(false);

        final String pkg = selectedPkg;
        final int userId = selectedUserId;
        final long tClick = android.os.SystemClock.uptimeMillis();
        App.log("=== launchDual begin pkg=" + pkg + "@" + userId + " force=" + force + " gen=" + gen + " fast="
                + FastCore.fastMode(this) + " ===");
        // 先切到「启动中」界面，日志从这里开始滚
        showLaunchOverlay();

        // 只在「双开用户空间(user0)」里判断：目标 App 在我们自己的 VA 里有没有在跑。
        // 不再用 root killall -9 全局查杀，否则实体机上的同名进程会被一起干掉。
        boolean already = isSelectedAppRunning(pkg, userId);
        if (!force && already) {
            App.log("launchDual: " + pkg + " already running in user" + userId + " -> ask restart");
            launchInFlight.set(false);
            hideLaunchOverlay();
            runOnUiThread(() -> {
                if (btnLaunch != null) btnLaunch.setEnabled(true);
                askRestartRunning(-1);
            });
            return;
        }

        new Thread(() -> {
            boolean ok = false;
            String why = "未知原因";
            int attempt = 0;
            try {
                // 进入工作线程就把 'in flight' 闩交出去：后续每一轮自己 CAS，
                // 用户中途手动点击会 bump gen 并 CAS 成功，自动重试自动让位。
                launchInFlight.set(false);
                ensureEngineReady();
                while (attempt < MAX_AUTO_RETRY) {
                    if (launchGen != gen) { App.log("launch loop: cancelled by user"); hideLaunchOverlay(); return; }
                    attempt++;
                    App.log("=== launch attempt " + attempt + "/" + MAX_AUTO_RETRY + " ===");
                    if (!launchInFlight.compareAndSet(false, true)) {
                        App.log("auto retry skipped: user took over");
                        hideLaunchOverlay();
                        return;
                    }
                    boolean started = launchOnce(gen, attempt);
                    launchInFlight.set(false);
                    setLaunchButtonEnabled(true);
                    if (launchGen != gen) { hideLaunchOverlay(); return; }
                    if (!started) {
                        why = "startActivity 被 VA 拒绝";
                        App.log("attempt " + attempt + ": " + why);
                        sleepQuiet(1000);
                        continue;
                    }
                    if (FastCore.fastMode(this)) {
                        // 极速内核：拉起就返回，存活确认丢到后台线程，不阻塞启动流程
                        ok = true;
                        App.log("FastCore: 极速模式命中，点击→startActivity "
                                + (android.os.SystemClock.uptimeMillis() - tClick) + "ms，跳过阻塞校验");
                        verifyAsync(gen);
                        break;
                    }
                    // 兜底：等进程真的出现，再观察一段时间确认它没被秒杀
                    int pid = waitGuestPid(8000);
                    if (pid <= 0) {
                        why = "8 秒内没有分身进程出现";
                        App.log("attempt " + attempt + ": " + why);
                        continue;
                    }
                    if (!watchGuestStable(pid, 8000, gen)) {
                        why = "进程起来后立刻消失（被 VA/系统杀掉或崩溃）";
                        App.log("attempt " + attempt + ": " + why);
                        sleepQuiet(1500);   // 给系统 reaper / VA 一点时间收尾，再重试
                        continue;
                    }
                    if (injectEnabled()) verifyInjected(pid);
                    // 二次确认：很多崩是"看着活了 8 秒，实际下一秒就没了"，这里再等 1.5 秒复检
                    sleepQuiet(1500);
                    if (launchGen != gen) { hideLaunchOverlay(); return; }
                    if (!isPidAlive(pid)) {
                        why = "确认存活时进程已消失（崩溃或被清理）";
                        App.log("attempt " + attempt + ": " + why + " pid=" + pid);
                        sleepQuiet(1200);
                        continue;
                    }
                    ok = true;
                    break;
                }
                // 所有尝试都失败：如果你开了库注入，那大概率是库把游戏干掉了，
                // 这里再用"纯净模式"（本次不加载任何库）启动一次，至少让你能进游戏。
                if (!ok && injectEnabled() && launchGen == gen) {
                    App.log("=== 全部尝试失败，改用纯净模式（不加载库）启动一次 ===");
                    InjectLog.w(this, "fallback: 关闭本次库注入，纯净启动");
                    skipInjectThisLaunch = true;
                    attempt++;
                    try {
                        if (launchOnce(gen, attempt)) {
                            int pid = waitGuestPid(8000);
                            if (pid > 0 && watchGuestStable(pid, 8000, gen)) {
                                ok = true;
                                why = "INJECT_CRASH_FALLBACK";
                            }
                        }
                    } catch (Throwable t) {
                        App.log("纯净模式启动失败", t);
                    } finally {
                        skipInjectThisLaunch = false;
                    }
                }
            } catch (Throwable t) {
                App.log("launchDual FAILED", t);
                why = "异常 " + t;
            } finally {
                launchInFlight.set(false);
                setLaunchButtonEnabled(true);
            }

            final boolean fok = ok;
            final int fattempt = attempt;
            final String fwhy = why;
            App.log("launch result: ok=" + fok + " attempts=" + fattempt + " why=" + fwhy);

            if (fok) {
                final String fpkg = pkg;
                // 自动修复：启动成功后盯 30 秒，进程崩了自动识别特征 + 降级注入 + 重启
                startAutoHealWatch(fpkg, gen);
                // 启动完成后在后台重新预热一次（保持槽位热着），让下一次点击也是极速路径
                prepareFastAsync();
                final boolean pureMode = "INJECT_CRASH_FALLBACK".equals(fwhy);
                // 记下这次成功的注入延迟，下次直接从这个值起步（纯净模式不算）
                if (!pureMode) {
                    try {
                        int used = getSharedPreferences("launcher_prefs", MODE_PRIVATE)
                                .getInt("inject_delay_used", 0);
                        if (used > 0) getSharedPreferences("launcher_prefs", MODE_PRIVATE)
                                .edit().putInt("inject_delay_ok", used).apply();
                        InjectLog.w(this, "成功，记住 inject_delay_ok=" + used);
                    } catch (Throwable ignored) { }
                }
                if (!pureMode) {
                    new Thread(() -> {
                        sleepQuiet(2000);
                        doSoInject(fpkg);
                    }, "inject-after-launch").start();
                }
                // 启动成功后等 5 秒（等所有 so 加载完），把目标进程的 maps 存成 cache/log/<包名>.txt
                startMapsSnapshot(fpkg);
                runOnUiThread(() -> {
                    if (pureMode) {
                        toastOnce("库注入把游戏弄崩了，已用纯净模式启动（本次未加载任何库）");
                        setLaunchStatus("已启动（未加载库）",
                                "库导致崩溃，已纯净启动。检查库本身后再试。", false);
                    } else {
                        toastOnce("已启动 " + selectedLabel + " (user" + userId + ")");
                        setLaunchStatus("已启动", "正在进入 " + (selectedLabel == null ? fpkg : selectedLabel) + " …", false);
                    }
                    updateUI();
                });
                // 让用户先看到启动完毕的状态，再收起界面
                new android.os.Handler(android.os.Looper.getMainLooper())
                        .postDelayed(LauncherActivity.this::hideLaunchOverlay, 1500);
            } else {
                runOnUiThread(() -> {
                    toastOnce("启动失败（自动重试 " + fattempt + " 次）：" + fwhy + "，请再手动点一次");
                    setLaunchStatus("启动失败", "自动重试 " + fattempt + " 次仍失败：" + fwhy + "\n点任意位置返回", true);
                });
            }
        }, "dual-launch").start();
    }

    /** 单次尝试：确认引擎 -> 清理旧克隆 -> 免拷贝安装 -> 清理残留进程 -> 拉起 */
    private void applyVirtualStorage(String pkg, int userId) {
        try {
            boolean on = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("vs_enabled", true);
            // 四路径隔离：先把该分身的内部沙盒目录建好
            // files/clones/u<uid>/{data/<pkg>, storage/Android/{data,obb,media}/<pkg>}
            String root = CloneSandbox.prepare(this, pkg, userId);
            if (!on) {
                App.log("VS: vs_enabled=false, skip VS setVirtualStorage (sandbox still at " + root + ")");
                return;
            }
            ExtRoot.sweepDupAsync(root);
            App.log("VS root mode=" + (ExtRoot.isCustom(this) ? "custom"
                    : (getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("ext_media_dir", false)
                    ? "media" : "sandbox")) + " -> " + root);
            java.io.File dir = new java.io.File(root);
            if (!dir.exists() && !dir.mkdirs()) {
                App.log("VS: mkdirs failed -> " + root);
            }
            com.lody.virtual.client.ipc.VirtualStorageManager vsm =
                    com.lody.virtual.client.ipc.VirtualStorageManager.get();
            vsm.setVirtualStorage(pkg, userId, root);
            vsm.setVirtualStorageState(pkg, userId, true);
            String got = vsm.getVirtualStorage(pkg, userId);
            boolean vsOn = vsm.isVirtualStorageEnable(pkg, userId);
            App.log("VS enabled? " + vsOn + " uid=" + userId + " path=" + got);
            InjectLog.w(this, "VS pkg=" + pkg + "@" + userId + " on=" + vsOn + " root=" + got);
        } catch (Throwable t) {
            App.log("VS setup failed", t);
            InjectLog.w(this, "VS setup failed: " + t);
        }
    }

    /**
     * 元萝卜式「点击之前做完全部重活」（后台线程调用）：
     * 安装/转 dynamic → 缓存启动组件 → LSP 清单 → 注入准备 → 虚拟定位 → 虚拟存储 →
     * 标记已预准备 → 把 guest 进程槽（:pN）提前拉起来（FastCore.prewarmSlot）。
     * 全部成功后，点击「启动双开」的路径里就只剩一次 startActivity。
     */
    private boolean prepareFast(String pkg, int userId) {
        if (pkg == null || pkg.isEmpty() || !FastCore.fastMode(this)) return false;
        long t0 = android.os.SystemClock.uptimeMillis();
        App.log("FastCore.prepare begin pkg=" + pkg + "@" + userId);
        try {
            if (!ensureEngineReady()) { App.log("FastCore.prepare: 引擎未就绪，放弃本次预准备"); return false; }
            boolean installed = VirtualCore.get().isAppInstalled(pkg);
            boolean dynamic = false;
            if (installed) {
                InstalledAppInfo info = VirtualCore.get().getInstalledAppInfo(pkg, 0);
                dynamic = info != null && info.dynamic;
            }
            if (!installed || !dynamic) {
                App.log("FastCore.prepare: install(dynamic/no-copy) pkg=" + pkg
                        + " installed=" + installed + " dynamic=" + dynamic);
                VAppInstallerParams params =
                        new VAppInstallerParams(VAppInstallerParams.MODE_FULL_INSTALL);
                if (installed) params.addInstallFlags(VAppInstallerParams.FLAG_INSTALL_OVERRIDE_NO_CHECK);
                VAppInstallerResult res =
                        VirtualCore.get().installPackage(Uri.parse("package:" + pkg), params);
                App.log("FastCore.prepare: install status=" + (res == null ? "null" : res.status));
                if (res == null || res.status != VAppInstallerResult.STATUS_SUCCESS) return false;
            }
            // 该分身（userId）必须已经安装了此包；没有就补装一次
            boolean installedAsUser = false;
            try { installedAsUser = VirtualCore.get().isAppInstalledAsUser(userId, pkg); } catch (Throwable ignored) { }
            if (!installedAsUser) {
                boolean ok = false;
                try { ok = VirtualCore.get().installPackageAsUser(userId, pkg); } catch (Throwable t) { App.log("installPackageAsUser failed", t); }
                App.log("FastCore.prepare: installPackageAsUser(" + userId + "," + pkg + ")=" + ok);
                if (!ok) { App.log("FastCore.prepare: 该分身未安装此包"); return false; }
            }
            String comp = FastCore.resolveAndCache(this, pkg);
            if (comp == null) { App.log("FastCore.prepare: 解析不到启动组件"); return false; }
            // LSP 模块：按该分身自己的 lsp 开关写 per-user 清单（modules_<uid>.txt）
            LspHooks.prepare(this, pkg, userId);
            final boolean cfgInject = CloneCfg.inject(this, userId);
            final boolean cfgLsp = CloneCfg.lsp(this, userId);
            final boolean cfgVloc = CloneCfg.vloc(this, userId);
            try {
                if (cfgInject) {
                    int learned = prefs.getInt("inject_delay_ok", 0);
                    int delay = Math.max(3000, learned);   // 与 attempt=1 时的取值保持一致
                    prefs.edit().putInt("inject_delay_ms", delay)
                            .putInt("inject_delay_used", delay).apply();
                }
            } catch (Throwable ignored) { }
            App.log("FastCore.prepare cfg uid=" + userId + " inject=" + cfgInject + " lsp=" + cfgLsp + " vloc=" + cfgVloc);
            if (!skipInjectThisLaunch) prepareInjectBeforeLaunch(userId);
            applyVlocBeforeLaunch(pkg, userId);
            applyVirtualStorage(pkg, userId);
            FastCore.markPrepared(this, pkg, userId);
            // 槽位预热放最后：前面全 OK 再把该分身的 guest 进程（:pN）提前拉起来（元萝卜的“后台保活”）
            FastCore.prewarmSlot(this, pkg, userId);
            App.log("FastCore.prepare done pkg=" + pkg + "@" + userId + " 用时="
                    + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
            return true;
        } catch (Throwable t) {
            App.log("FastCore.prepare FAILED pkg=" + pkg + "@" + userId, t);
            return false;
        }
    }

    /** 配置变化（换库 / 开关 / 改目录 / 改定位）后：作废当前分身的预准备并在后台重新做一遍 */
    private void rePrepareFastAsync() {
        final String pkg = selectedPkg;
        final int userId = selectedUserId;
        if (selectedCloneId < 0 || pkg == null || !FastCore.fastMode(this)) return;
        FastCore.invalidate(this, pkg, userId);
        prepareFastAsync();
    }

    /** 后台重新做一遍预准备（不作废 prepared 标记，避免准备期间点击掉回旧流程） */
    private void prepareFastAsync() {
        final String pkg = selectedPkg;
        final int userId = selectedUserId;
        if (selectedCloneId < 0 || pkg == null || !FastCore.fastMode(this)) return;
        Thread t = new Thread(() -> prepareFast(pkg, userId), "fastcore-reprepare");
        t.setDaemon(true);
        t.start();
    }

    private boolean launchOnce(int gen, int attempt) {
        final String pkg = selectedPkg;
        final int userId = selectedUserId;
        FastCore.markGuestPkg(this, pkg);
        // 元萝卜式极速路径：所有重活（安装/存储/注入/定位/槽位预热）已在点击前做完，
        // 点击这里只剩一次 VActivityManager.startActivity —— 和元萝卜「点一下 → 直接
        // startActivity(STUB)」一致，不做任何阻塞/等待/现场准备。
        if (attempt == 1 && FastCore.fastMode(this) && FastCore.isPrepared(this, pkg, userId)) {
            long t0 = android.os.SystemClock.uptimeMillis();
            int r = FastCore.start(this, pkg, userId);
            App.log("FastCore: 已预热直启 pkg=" + pkg + "@" + userId + " ret=" + r + " 耗时="
                    + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
            return r == 0;
        }
        try {
            App.log("VA user count=" + VUserManager.get().getUserCount() + " launching pkg=" + pkg + "@" + userId);

            String apkPath = resolveApkPath(pkg);
            App.log("apkPath=" + apkPath);

            boolean installed = VirtualCore.get().isAppInstalled(pkg);
            boolean dynamic = false;
            if (installed) {
                InstalledAppInfo info = VirtualCore.get().getInstalledAppInfo(pkg, 0);
                dynamic = info != null && info.dynamic;
                App.log("existing install: dynamic=" + dynamic);
            }
            if (!installed || !dynamic) {
                if (!installed) {
                    App.log("install(dynamic/no-copy) begin pkg=" + pkg);
                } else {
                    App.log("convert to dynamic(no-copy) pkg=" + pkg);
                }
                VAppInstallerParams params =
                        new VAppInstallerParams(VAppInstallerParams.MODE_FULL_INSTALL);
                if (installed) {
                    // 已装过（旧版本是拷贝模式）：跳过版本比较，强制转成 dynamic，数据目录保留
                    params.addInstallFlags(VAppInstallerParams.FLAG_INSTALL_OVERRIDE_NO_CHECK);
                }
                VAppInstallerResult res =
                        VirtualCore.get().installPackage(Uri.parse("package:" + pkg), params);
                App.log("install result: pkg=" + (res == null ? "null" : res.packageName)
                        + " status=" + (res == null ? "null" : res.status));
                if (res == null || res.status != VAppInstallerResult.STATUS_SUCCESS) {
                    final int st = res == null ? -1 : res.status;
                    runOnUiThread(() -> toastOnce("安装失败 status=" + st + "，看 log.txt"));
                    return false;
                }
            } else {
                App.log("already installed in VA as dynamic (no copy)");
            }

            // 该分身（userId）必须安装了此包；没有就补装（多开时新建的 VA 用户）
            boolean installedAsUser = false;
            try { installedAsUser = VirtualCore.get().isAppInstalledAsUser(userId, pkg); } catch (Throwable ignored) { }
            if (!installedAsUser) {
                boolean okAsUser = false;
                try { okAsUser = VirtualCore.get().installPackageAsUser(userId, pkg); }
                catch (Throwable t) { App.log("installPackageAsUser failed", t); }
                App.log("installPackageAsUser(" + userId + "," + pkg + ")=" + okAsUser);
                if (!okAsUser) {
                    runOnUiThread(() -> toastOnce("分身 user" + userId + " 安装失败，看 log.txt"));
                    return false;
                }
            }

            // LSP 模块开关按当前分身（userId）读取，不再使用全局开关
            LspHooks.prepare(this, pkg, userId);

            // 注入延迟自适应：库在 MC 初始化早期 hook 容易把它弄崩，
            // 首次用 max(3s, 上次成功的延迟)，重试时每次再 +1.5s（最多 12s）。
            // 上次成功用的延迟会记进 inject_delay_ok，避免每次开游戏都要先崩两次才起来。
            try {
                if (CloneCfg.inject(this, userId)) {
                    int learned = prefs.getInt("inject_delay_ok", 0);
                    int base = Math.max(3000, learned);
                    int delay = Math.min(base + (attempt - 1) * 1500, 12000);
                    prefs.edit().putInt("inject_delay_ms", delay)
                            .putInt("inject_delay_used", delay).apply();
                    InjectLog.w(this, "attempt=" + attempt + " inject_delay_ms=" + delay
                            + " (learned=" + learned + ")");
                }
            } catch (Throwable ignored) { }

            // 注入库：必须在 guest 进程创建之前把 flag/temp.so 备好，否则 guest 的 2s 检查点看不到
            if (!skipInjectThisLaunch) prepareInjectBeforeLaunch(userId);
            // 虚拟定位：按该分身自己的 vloc 开关 + 坐标下发，否则确保关闭
            applyVlocBeforeLaunch(pkg, userId);

            cleanStale(pkg, userId);
            if (launchGen != gen) { App.log("launchOnce: cancelled before start"); return false; }

            // 外部存储：用 VA 自带的 NativeEngine 目录重定向（不建软链接），
            // 把该分身 guest 看到的 /storage/emulated/0 整体映射到它专属的 Android_va/<userId>
            applyVirtualStorage(pkg, userId);

            int r = launchUserDirect(userId, pkg);
            App.log("launch result: user" + userId + "=" + (r == 0) + " ret=" + r);
            return r == 0;
        } catch (Throwable t) {
            App.log("launchOnce FAILED", t);
            return false;
        }
    }
    private boolean restartDialogShown = false;

    /** 已有同名分身进程在跑时的二次确认：确定=杀掉重启，取消=什么都不做 */
    private void askRestartRunning(final int pidHint) {
        if (isFinishing() || isDestroyed() || restartDialogShown) return;
        restartDialogShown = true;
        final String who = displayNameOfSelected();
        final String pkg = selectedPkg;
        final int userId = selectedUserId;
        int guestPid = pidHint > 0 ? pidHint : -1;
        final String pidText = guestPid > 0 ? ("pid=" + guestPid) : ("user" + userId + " 内");
        try {
            new android.app.AlertDialog.Builder(this)
                    .setTitle("分身已经在运行")
                    .setMessage("「" + who + "」的分身进程正在 " + pidText + " 运行。\n\n"
                            + "是否杀掉当前正在运行的这个分身，然后重新启动？\n"
                            + "（只处理这个分身，不会影响其它分身，也不会碰实体机上的同名 App）")
                    .setPositiveButton("杀掉并重启", (d, w) -> {
                        restartDialogShown = false;
                        App.log("askRestartRunning: confirmed -> kill " + pkg + "@" + userId + " & relaunch");
                        try {
                            VActivityManager.get().killAppByPkg(pkg, userId);
                        } catch (Throwable t) { App.log("askRestartRunning kill failed", t); }
                        new Thread(() -> {
                            waitUserAppGone(pkg, userId, 4000);
                            runOnUiThread(() -> launchDual(true));
                        }, "kill-then-relaunch").start();
                    })
                    .setNegativeButton("取消", (d, w) -> {
                        restartDialogShown = false;
                        App.log("askRestartRunning: cancelled by user, keep running one");
                    })
                    .setOnCancelListener(d -> restartDialogShown = false)
                    .show();
        } catch (Throwable t) {
            restartDialogShown = false;
            App.log("askRestartRunning: show dialog failed", t);
        }
    }

    /** 目标 App 在这个分身（userId）里到底有没有在跑（别的分身/模块界面不算） */
    private boolean isSelectedAppRunning(String pkg, int userId) {
        try {
            boolean r = VActivityManager.get().isAppRunning(pkg, userId, false);
            App.log("isAppRunning(" + pkg + "," + userId + ")=" + r);
            return r;
        } catch (Throwable t) {
            App.log("isAppRunning query failed, assume not running", t);
            return false;
        }
    }

    /** 找到正在运行的 VA 客户进程（普通点击时据此直接复用，绝不新建第二个） */
    private int findRunningGuestPid() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            List<android.app.ActivityManager.RunningAppProcessInfo> ps = am.getRunningAppProcesses();
            if (ps != null) {
                for (android.app.ActivityManager.RunningAppProcessInfo i : ps) {
                    String n = i.processName;
                    if (n != null && n.matches(".*:p\\d+.*")) {
                        App.log("findRunningGuestPid: " + n + " pid=" + i.pid);
                        return i.pid;
                    }
                }
            }
        } catch (Throwable t) { App.log("findRunningGuestPid failed", t); }
        try {
            File[] dirs = new File("/proc").listFiles((d, n) -> n.matches("\\d+"));
            if (dirs != null) {
                for (File d : dirs) {
                    String cmd = readCmdline(new File(d, "cmdline"));
                    // 只认我们自己的双开进程（com.applauncher.dual:p0 …），绝不碰实体机上的同名 App
                    if (cmd.startsWith("com.applauncher.dual:p")
                            || cmd.startsWith("com.applauncher.dual(分身)")) {
                        int pid = Integer.parseInt(d.getName());
                        App.log("findRunningGuestPid via /proc: " + cmd + " pid=" + pid);
                        return pid;
                    }
                }
            }
        } catch (Throwable t) { App.log("proc scan failed", t); }
        return -1;
    }

    private String readCmdline(File f) {
        java.io.FileInputStream in = null;
        try {
            byte[] b = new byte[256];
            in = new java.io.FileInputStream(f);
            int n = in.read(b);
            if (n <= 0) return "";
            return new String(b, 0, n, "UTF-8").replace('\0', ' ').trim();
        } catch (Throwable t) { return ""; }
        finally { if (in != null) try { in.close(); } catch (Throwable ignored) { } }
    }


    /** 主通道：系统 PackageManager（宿主进程未 hook）直接给 sourceDir */
    private String resolveApkPath(String pkg) {
        try {
            ApplicationInfo ai = VirtualCore.get().getHostPackageManager().getApplicationInfo(pkg, 0);
            if (ai != null && ai.sourceDir != null && new File(ai.sourceDir).isFile()) {
                App.log("resolveApkPath by host PM: " + ai.sourceDir);
                return ai.sourceDir;
            }
        } catch (Throwable t) {
            App.log("resolveApkPath host PM failed: " + t);
        }
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(pkg, 0);
            if (ai != null && ai.sourceDir != null && new File(ai.sourceDir).isFile()) {
                App.log("resolveApkPath by pm: " + ai.sourceDir);
                return ai.sourceDir;
            }
        } catch (Throwable t) {
            App.log("resolveApkPath pm failed: " + t);
        }
        String saved = prefs.getString(KEY_APK_PATH, null);
        String found = InstalledAppScanner.findApkPath(this, pkg, saved);
        if (found != null) return found;
        App.log("resolveApkPath: scanner returned null, fallback to inline scan");
        String[] roots = {"/data/app", "/system/app", "/system/priv-app",
                "/system_ext/app", "/system_ext/priv-app", "/vendor/app",
                "/vendor/priv-app", "/product/app", "/product/priv-app"};
        for (String root : roots) {
            File top = new File(root);
            File[] l1 = top.listFiles();
            if (l1 == null) continue;
            for (File d : l1) {
                if (d.isDirectory() && d.getName().startsWith("~~")) {
                    File[] l2 = d.listFiles();
                    if (l2 == null) continue;
                    for (File inner : l2) {
                        String hit = matchApkDir(inner, pkg);
                        if (hit != null) { App.log("resolveApkPath by dir: " + hit); return hit; }
                    }
                } else {
                    String hit = matchApkDir(d, pkg);
                    if (hit != null) { App.log("resolveApkPath by dir: " + hit); return hit; }
                }
            }
        }
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(pkg, 0);
            if (ai != null && ai.sourceDir != null) {
                App.log("resolveApkPath by PackageManager: " + ai.sourceDir);
                return ai.sourceDir;
            }
        } catch (Throwable t) { App.log("getApplicationInfo fallback failed", t); }
        throw new IllegalStateException("cannot locate base.apk for " + pkg);
    }

    private String matchApkDir(File d, String pkg) {
        if (!d.isDirectory()) return null;
        String n = d.getName();
        if (!n.equals(pkg) && !n.startsWith(pkg + "-")) return null;
        File base = new File(d, "base.apk");
        if (base.isFile()) return base.getAbsolutePath();
        File[] apks = d.listFiles((dir, name) -> name.endsWith(".apk"));
        if (apks != null && apks.length > 0) return apks[0].getAbsolutePath();
        return null;
    }


    /** 拉起 guest 之前就把注入条件备好：库文件就绪 + auto_inject.so 标记写好 */
    private void prepareInjectBeforeLaunch() { prepareInjectBeforeLaunch(selectedUserId); }

    private void prepareInjectBeforeLaunch(int uid) {
        try {
            if (!CloneCfg.inject(this, uid)) {
                clearInjectFlag();
                InjectLog.w(this, "prepare: inject DISABLED (uid=" + uid + "), flag cleared");
                App.log("prepareInject: uid=" + uid + " inject=false -> skip all libs");
                return;
            }
            int n = soLibCount();
            if (n > 0) {
                // 多库模式：SoBootstrap 直接读 files/so_list.txt，不需要 temp.so / auto_inject.so 标记
                InjectLog.w(this, "prepare: multi-lib mode, " + n + " libs, manifest ready");
                App.log("prepareInject: multi-lib mode " + n + " libs");
                return;
            }
            if (!BuiltinSo.isCustom(this)) {
                BuiltinSo.ensure(getApplicationContext());
            }
            File so = findSoFile();
            if (!so.isFile() || so.length() <= 0) {
                InjectLog.w(this, "prepare: SKIP, temp.so missing " + so.getAbsolutePath());
                App.log("prepareInject: temp.so missing -> skip");
                return;
            }
            writeFlag();
            InjectLog.w(this, "prepare: OK so=" + so.getAbsolutePath() + " len=" + so.length()
                    + " custom=" + BuiltinSo.isCustom(this));
            App.log("prepareInject: ready so=" + so.getAbsolutePath() + " len=" + so.length());
        } catch (Throwable t) {
            InjectLog.w(this, "prepare: FAILED " + t);
            App.log("prepareInject failed", t);
        }
    }

    /** 启动后检查 guest 进程里到底有没有真的映射库（多库则逐个查 /proc/pid/maps） */
    private void verifyInjected(int pid) {
        String path = "";
        try {
            path = findSoFile().getAbsolutePath();
            java.util.List<SoStore.Entry> libs = SoStore.list(this);
            String[] needles;
            if (libs.isEmpty()) {
                needles = new String[]{"temp.so"};
            } else {
                needles = new String[libs.size()];
                for (int i = 0; i < libs.size(); i++) needles[i] = libs.get(i).file;
            }
            StringBuilder mapped = new StringBuilder();
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader("/proc/" + pid + "/maps"));
            try {
                String line;
                java.util.List<String> pending = new java.util.ArrayList<>(java.util.Arrays.asList(needles));
                while ((line = r.readLine()) != null) {
                    for (int i = pending.size() - 1; i >= 0; i--) {
                        if (line.contains(pending.get(i))) {
                            mapped.append(pending.get(i)).append(' ');
                            pending.remove(i);
                        }
                    }
                }
            } finally {
                try { r.close(); } catch (Throwable ignored) { }
            }
            InjectLog.w(this, "verify pid=" + pid + " mapped=[ " + mapped.toString().trim() + " ] "
                    + (mapped.length() > 0 ? "" : "(none)"));
            App.log("verifyInject: pid=" + pid + " mapped=" + mapped);
        } catch (Throwable t) {
            InjectLog.w(this, "verify FAILED " + t + " path=" + path);
        }
    }

    // ===== SO 热加载：优先 root + TInjector，降级 VA 进程内 System.load =====
    private void doSoInject(String pkg) {
        if (!CloneCfg.inject(this, selectedUserId)) {
            App.log("doSoInject: DISABLED by user switch, skip loading SO");
            clearInjectFlag();
            return;
        }
        if (soLibCount() > 0) {
            // 多库模式统一交给 SoBootstrap 在 guest 进程里按清单逐个 load，这里不再走单库通道
            App.log("doSoInject: multi-lib mode (" + soLibCount() + " libs) -> handled by SoBootstrap");
            return;
        }
        if (!BuiltinSo.isCustom(this)) {
            BuiltinSo.ensure(getApplicationContext());   // 数据被清过也照样有内置库
        }
        File so = findSoFile();
        File flag = findFlagFile();
        if (!flag.exists() || !so.exists()) {
            App.log("doSoInject: skip (no so selected)");
            return;
        }
        App.log("=== doSoInject begin pkg=" + pkg + " so=" + so.getAbsolutePath() + " ===");
        // 主路径：SoBootstrap 由 App.onCreate() 字节码注入触发，在虚拟进程内延迟 2 秒 System.load(temp.so)。
        // 这是唯一对 VA 沙盒进程肯定生效的路径（VA 进程由 VA 自己 fork，不经过系统 zygote）。
        App.log("doSoInject: in-process inject handled by SoBootstrap.onCreate hook (flag=" + flag.exists() + ")");
        // 附加尝试：若设备有 root，额外跑一次 TInjector 的 zygote 注入（对真实系统进程/未来新进程有效）。
        // 失败不影响主路径，纯粹多一层覆盖。
        if (hasRoot()) {
            injectViaTInjector(pkg, so);
        } else {
            App.log("doSoInject: no root, skip TInjector (in-process inject still active)");
        }
    }

    /**
     * 启动前检查：当前用户（user 0）进程里如果已经有这个包在跑，直接 killall -9。
     * 用 pidof / top 判定，root 下用 su -c 执行，没 root 就用普通 sh（大概率只能看到自己的进程）。
     */
    private boolean killAllByName(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            String cmd = "if pidof " + pkg + " >/dev/null 2>&1"
                    + " || (top -b -n 1 2>/dev/null | grep -qw " + pkg + "); then "
                    + "killall -9 " + pkg + " >/dev/null 2>&1; echo KILLED; else echo NONE; fi";
            Process p = hasRoot()
                    ? Runtime.getRuntime().exec(new String[]{"su", "-c", cmd})
                    : Runtime.getRuntime().exec(new String[]{"sh", "-c", cmd});
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append(' ');
            r.close();
            try { p.waitFor(); } catch (Throwable ignored) { }
            boolean killed = sb.toString().contains("KILLED");
            App.log("killAllByName " + pkg + " root=" + hasRoot() + " -> " + sb.toString().trim());
            return killed;
        } catch (Throwable t) {
            App.log("killAllByName failed", t);
            return false;
        }
    }

    private boolean hasRoot() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/su", "-c", "id -u"});
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            String line = r.readLine();
            r.close();
            boolean root = "0".equals(line == null ? null : line.trim());
            App.log("hasRoot=" + root + " (id -u=" + line + ")");
            return root;
        } catch (Throwable t) { App.log("hasRoot: no su (" + t.getMessage() + "), in-process inject still active"); return false; }
    }

    private void injectViaTInjector(String pkg, File so) {
        try {
            String nativeLibDir = getApplicationInfo().nativeLibraryDir;
            File tinjectorSrc = new File(nativeLibDir, "libtinjector.so");
            File work = new File(getCacheDir(), "tinjector");
            copyFile(tinjectorSrc, work);
            work.setExecutable(true, false);

            String libDir = getCacheDir().getAbsolutePath();
            String cmd = work.getAbsolutePath() + " -n " + pkg + " " + so.getAbsolutePath();
            App.log("injectViaTInjector cmd=" + cmd);
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/su", "-c",
                    "export LD_LIBRARY_PATH=" + nativeLibDir + ":" + libDir + " ; " + cmd});
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getErrorStream()));
            String line;
            while ((line = r.readLine()) != null) App.log("TInjector: " + line);
            r.close();
            int code = p.waitFor();
            App.log("injectViaTInjector exit=" + code);
        } catch (Throwable t) { App.log("injectViaTInjector FAILED", t); }
    }

    private void copyFile(File src, File dst) throws Exception {
        InputStream in = new java.io.FileInputStream(src);
        FileOutputStream out = new FileOutputStream(dst, false);
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.flush(); out.close(); in.close();
        dst.setExecutable(true, false);
    }

    // ===== 首次权限自动申请 =====
    private void requestPermissionsIfNeeded() {
        boolean first = !prefs.getBoolean("perms_done", false);
        java.util.List<String> need = new java.util.ArrayList<>();
        // 通知权限每次启动都检查（用户可能在系统里撤销），其它权限只问一次
        if (Build.VERSION.SDK_INT >= 33) {
            if (!Compat.hasPostNotification(this)) need.add(Manifest.permission.POST_NOTIFICATIONS);
            if (first && ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.READ_MEDIA_IMAGES);
        } else if (first) {
            if (!Compat.hasLegacyStorageRead(this))
                need.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        if (!need.isEmpty()) {
            ActivityCompat.requestPermissions(this, need.toArray(new String[0]), REQ_PERMS);
        }
        if (first) prefs.edit().putBoolean("perms_done", true).apply();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grant) {
        super.onRequestPermissionsResult(req, perms, grant);
        if (req == REQ_PERMS) prefs.edit().putBoolean("perms_done", true).apply();
    }
}
