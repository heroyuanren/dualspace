package com.yibo.dualspace;

import android.app.Activity;
import android.app.admin.DevicePolicyManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 双开空间 v2.0 主界面：Parallel Space 式使用模型。
 * 底部导航「分身 / 添加 / 设置」，主流程不出现工作资料、
 * 个人空间、管理版、通道等技术词（只在帮助/诊断里解释）。
 *
 * 同一份界面在双开空间内部打开时，显示内部版说明页，
 * 日常使用永远不需要打开带角标的那份。
 */
public class MainActivity extends Activity {
    private enum Page {HOME, ADD, SETTINGS, HELP, DIAG}

    private static final class AppItem {
        String pkg;
        String label;
        boolean system;
        Drawable icon;
        double sizeMb;
        int splits;
        String[] apkPaths;
    }

    private Ui ui;
    private Channel channel;
    private ExecutorService executor;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private FrameLayout root;
    private LinearLayout headerBox;
    private TextView headerSubtitle;
    private FrameLayout contentBox;
    private LinearLayout navBox;
    private Button fabButton;
    private final TextView[] navLabels = new TextView[3];
    private final LinearLayout[] navItems = new LinearLayout[3];
    private final TextView[] navIcons = new TextView[3];

    private static final int REQUEST_PICK_IMAGE = 4201;

    private Page page = Page.HOME;
    private boolean workInternal;
    private boolean foreignProfile;
    private boolean workExists;
    private android.os.UserHandle pausedUser;
    private boolean loading;
    private boolean refreshPending;
    private long lastRefreshMs;
    private long lastAppsLoadMs;
    private Page helpSource = Page.SETTINGS;
    private final java.util.Set<String> inFlight =
            new HashSet<String>();
    private long lastProvisionMs;
    private String searchQuery = "";

    private final List<AppItem> personalApps = new ArrayList<AppItem>();
    private final Map<String, AppItem> personalByPkg =
            new HashMap<String, AppItem>();
    private final Set<String> clonedPkgs = new HashSet<String>();
    private final Set<String> frozenPkgs = new HashSet<String>();
    private boolean cloneStateKnown;
    private boolean channelFailed;
    // v2.6 配对冲突静态恢复卡状态（不再靠抽屉反复弹出）。
    private boolean pairConflict;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DiagLog.init(this);
        ui = new Ui(this);
        channel = new Channel(this);
        executor = Executors.newSingleThreadExecutor();
        workInternal = Helper.isInWorkProfile(this);
        foreignProfile = !workInternal && Helper.isManagedProfile(this);
        Helper.syncBridgeComponentState(this);
        if (workInternal) {
            // DPM 注册放后台，不堵内部版界面/通道。
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    Helper.setupCrossProfileChannel(
                            MainActivity.this);
                }
            });
        }
        if (savedInstanceState != null) {
            String savedPage = savedInstanceState.getString("page");
            if (savedPage != null) {
                try { page = Page.valueOf(savedPage); }
                catch (Exception ignored) {}
            }
            String savedQuery = savedInstanceState.getString("query");
            if (savedQuery != null) {
                searchQuery = savedQuery;
            }
        }
        DiagLog.log("打开双开空间 " + Helper.VERSION_LABEL
                + (workInternal ? "（内部版）" : "（日常版）"));
        buildRoot();
        refreshState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从分身/系统弹窗回来时刷新状态（卸载、冻结等结果）。
        refreshState();
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!isFinishing() && !isDestroyed()) {
                    checkPendingCloneOnResume();
                }
            }
        }, 800);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("page", page.name());
        outState.putString("query", searchQuery);
    }

    @Override
    public void onConfigurationChanged(
            android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 深色模式/字体/旋转：重建主题与布局，保留页面与搜索。
        ui = new Ui(this);
        buildRoot();
        render();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        if (channel != null) {
            channel.destroy();
        }
        if (executor != null) {
            executor.shutdownNow();
        }
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_PICK_IMAGE) {
            if (resultCode == RESULT_OK && data != null) {
                java.util.List<android.net.Uri> picked =
                        new java.util.ArrayList<android.net.Uri>();
                if (data.getClipData() != null) {
                    for (int i = 0;
                            i < data.getClipData().getItemCount();
                            i++) {
                        android.net.Uri u = data.getClipData()
                                .getItemAt(i).getUri();
                        if (u != null) {
                            picked.add(u);
                        }
                    }
                } else if (data.getData() != null) {
                    picked.add(data.getData());
                }
                if (!picked.isEmpty()) {
                    shareImagesToPersonal(picked);
                }
            }
            return;
        }
        if (channel != null
                && channel.onActivityResult(requestCode, resultCode, data)) {
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    refreshState();
                }
            }, 500);
        }
    }

    @Override
    public void onBackPressed() {
        if (page == Page.HELP || page == Page.DIAG) {
            page = helpSource;
            render();
        } else if (page != Page.HOME && !workInternal && workExists) {
            page = Page.HOME;
            render();
        } else {
            super.onBackPressed();
        }
    }

    // ---------------------------------------------------------------- 根布局

    private void buildRoot() {
        root = new FrameLayout(this);
        root.setBackgroundColor(ui.bg);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);

        headerBox = new LinearLayout(this);
        headerBox.setOrientation(LinearLayout.VERTICAL);
        headerBox.setBackground(ui.headerBg());
        headerBox.setPadding(ui.dp(22), ui.dp(26), ui.dp(22), ui.dp(22));
        TextView title = ui.text(workInternal
                ? "双开空间 · 内部" : "双开空间", 26, Color.WHITE, true);
        headerBox.addView(title);
        headerSubtitle = ui.text("", 14, 0xE6FFFFFF, false);
        headerSubtitle.setPadding(0, ui.dp(4), 0, 0);
        headerBox.addView(headerSubtitle);
        column.addView(headerBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        contentBox = new FrameLayout(this);
        column.addView(contentBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        navBox = buildNav();
        column.addView(navBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        fabButton = new Button(this);
        fabButton.setText("＋ 添加分身");
        fabButton.setTextSize(16);
        fabButton.setTextColor(Color.WHITE);
        fabButton.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        fabButton.setAllCaps(false);
        android.graphics.drawable.GradientDrawable fabBg =
                new android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable
                                .Orientation.LEFT_RIGHT,
                        new int[]{ui.accent, ui.accentDark});
        fabBg.setCornerRadius(ui.dp(999));
        fabButton.setBackground(fabBg);
        fabButton.setPadding(ui.dp(22), ui.dp(14), ui.dp(22), ui.dp(14));
        fabButton.setElevation(ui.dp(6));
        fabButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                page = Page.ADD;
                render();
            }
        });
        FrameLayout.LayoutParams fabLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        fabLp.gravity = Gravity.BOTTOM | Gravity.END;
        fabLp.rightMargin = ui.dp(18);
        fabLp.bottomMargin = ui.dp(92);
        root.addView(fabButton, fabLp);

        setContentView(root);
    }

    private LinearLayout buildNav() {
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(ui.card);
        nav.setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(10));
        String[] icons = {"▦", "＋", "⚙"};
        String[] labels = {"分身", "添加", "设置"};
        final Page[] pages = {Page.HOME, Page.ADD, Page.SETTINGS};
        for (int i = 0; i < 3; i++) {
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setPadding(0, ui.dp(6), 0, ui.dp(4));
            item.setMinimumHeight(ui.dp(56));
            item.setFocusable(true);
            item.setContentDescription(labels[i]);
            TextView icon = ui.text(icons[i], 21, ui.subText, true);
            icon.setGravity(Gravity.CENTER);
            icon.setImportantForAccessibility(
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            TextView label = ui.text(labels[i], 12, ui.subText, false);
            label.setGravity(Gravity.CENTER);
            label.setImportantForAccessibility(
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            navItems[i] = item;
            navIcons[i] = icon;
            navLabels[i] = label;
            item.addView(icon);
            item.addView(label);
            final Page target = pages[i];
            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    page = target;
                    render();
                }
            });
            nav.addView(item, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        return nav;
    }

    private void updateChrome() {
        boolean showNav = !workInternal && !foreignProfile && workExists;
        navBox.setVisibility(showNav ? View.VISIBLE : View.GONE);
        fabButton.setVisibility(showNav && page == Page.HOME
                ? View.VISIBLE : View.GONE);
        Page[] pages = {Page.HOME, Page.ADD, Page.SETTINGS};
        for (int i = 0; i < 3; i++) {
            boolean selected = page == pages[i]
                    || (i == 2 && (page == Page.HELP || page == Page.DIAG));
            int color = selected ? ui.accentText : ui.subText;
            navIcons[i].setTextColor(color);
            navLabels[i].setTextColor(color);
            if (navItems[i] != null) {
                navItems[i].setSelected(selected);
            }
        }
        if (workInternal) {
            headerSubtitle.setText("这是双开空间内部，日常使用请打开"
                    + "不带角标的「双开空间」");
        } else if (foreignProfile) {
            headerSubtitle.setText("这份应用不在日常空间里");
        } else if (!workExists) {
            headerSubtitle.setText("一个应用，两个账号，互不干扰");
        } else if (!cloneStateKnown) {
            headerSubtitle.setText("正在连接双开空间…");
        } else if (clonedPkgs.isEmpty()) {
            headerSubtitle.setText("还没有分身，点 ＋ 添加第一个");
        } else {
            headerSubtitle.setText("已双开 " + clonedPkgs.size()
                    + " 个应用，点图标打开分身");
        }
    }

    // ---------------------------------------------------------------- 状态与数据

    private void refreshState() {
        // v2.6 防刷新风暴：onCreate/onResume/onActivityResult
        // 连环触发时 600ms 内只跑一次，避免反复拉起内部页、
        // 重绘与抽屉循环（用户报告一直跳/死机）。
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastRefreshMs < 600 && lastRefreshMs > 0) {
            // 刷新合并是正常防抖，不记日志防刷屏。
            return;
        }
        lastRefreshMs = nowMs;
        workInternal = Helper.isInWorkProfile(this);
        foreignProfile = !workInternal && Helper.isManagedProfile(this);
        pausedUser = workInternal ? null : Helper.pausedWorkUser(this);
        workExists = workInternal || Helper.findWorkUser(this) != null
                || pausedUser != null;
        if (workExists && !workInternal) {
            // 首次见到空间即记录时间（新建资料 10 分钟内
            // 系统忙于初始化，双开可能更慢，确认页会提示）。
            Helper.markProfileCreated(this);
            mainPrefs().edit()
                    .putBoolean(Proto.PREF_HAD_SPACE, true).apply();
        }
        if (!workExists && !workInternal && !foreignProfile) {
            // v2.5: 曾有空间现在没了（应用内删除或系统设置
            // 移除）→ 清理本地状态并提示可重新创建。暂停状态
            // 已计入 workExists，不会误判。
            boolean hadSpace = mainPrefs().getBoolean(
                    Proto.PREF_HAD_SPACE, false);
            long pendingDelete = mainPrefs().getLong(
                    Proto.PREF_PENDING_DELETE_AT, 0);
            if (hadSpace || pendingDelete > 0
                    || Helper.profileCreatedAt(this) > 0) {
                onSpaceDeleted();
            }
        }
        if (!(page == Page.ADD && !personalApps.isEmpty()
                && workExists && !workInternal)) {
            render();
        } else {
            updateChrome();
        }
        if (foreignProfile) {
            return;
        }
        loadDataAsync();
    }

    private boolean spaceDeletedShown;

    /** 双开空间已消失：清状态、禁快捷方式、提示重新创建。 */
    private void onSpaceDeleted() {
        java.util.List<String> shortcutIds =
                Helper.clearPersonalStateAfterDelete(
                        this, new ArrayList<String>(clonedPkgs));
        disableShortcuts(shortcutIds);
        clonedPkgs.clear();
        frozenPkgs.clear();
        cloneStateKnown = false;
        channelFailed = false;
        page = Page.HOME;
        DiagLog.log("检测到双开空间已删除，本地状态已清理");
        if (!spaceDeletedShown && !isFinishing() && !isDestroyed()) {
            spaceDeletedShown = true;
            showSpaceDeletedSheet();
        }
    }

    /** v3.1: 删后一站式收尾——卸载本应用恢复原样，
     *  或重新创建。直接卸载应用不会删空间，必须先删空间，
     *  所以卸载入口只在空间已删后出现在这里。 */
    private void showSpaceDeletedSheet() {
        LinearLayout content = ui.column(22);
        content.addView(ui.text("双开空间已删除", 19, ui.text, true));
        TextView body = ui.text(
                "全部分身和它们的数据已清除，原应用不受影响，"
                        + "应用抽屉的「个人 / 工作」标签应已消失。\n\n"
                        + "想彻底恢复到没装之前的样子，点下面"
                        + "「卸载双开空间」即可；需要时也可以"
                        + "重新创建（分身要重新登录）。",
                15, ui.subText, false);
        body.setPadding(0, ui.dp(10), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        content.addView(body);
        final android.app.Dialog dialog = ui.sheet(content);
        Button uninstall = ui.primaryButton("卸载双开空间（恢复原样）");
        uninstall.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                uninstallSelf();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(20);
        content.addView(uninstall, lp);
        Button recreate = ui.secondaryButton("重新创建双开空间");
        recreate.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                startProvisioning();
            }
        });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = ui.dp(10);
        content.addView(recreate, lp2);
        Button close = ui.secondaryButton("先留着，关闭");
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                render();
            }
        });
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp3.topMargin = ui.dp(10);
        content.addView(close, lp3);
        dialog.show();
    }

    /** 卸载本应用（仅空间已删后调用；空间还在时先走删除）。 */
    private void uninstallSelf() {
        try {
            Intent intent = new Intent(Intent.ACTION_DELETE,
                    android.net.Uri.parse("package:" + getPackageName()));
            startActivity(intent);
            DiagLog.log("已打开卸载双开空间确认页");
        } catch (Exception e) {
            DiagLog.log("打开卸载页失败: " + e.getMessage());
            Toast.makeText(this,
                    "打不开卸载页，请长按桌面图标选卸载",
                    Toast.LENGTH_LONG).show();
        }
    }

    /** v3.1 内部版：选一张双开空间里的截图/图片，
     *  经系统分享发到个人版应用（用户主动选择才出空间）。 */
    private void pickImageToShare() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("image/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(intent, REQUEST_PICK_IMAGE);
        } catch (Exception e) {
            DiagLog.log("打开选图失败: " + e.getMessage());
            Toast.makeText(this, "打不开选图，请在工作相册里"
                    + "打开截图点分享", Toast.LENGTH_LONG).show();
        }
    }

    private void shareImagesToPersonal(
            java.util.List<android.net.Uri> uris) {
        try {
            Intent send = new Intent(uris.size() > 1
                    ? Intent.ACTION_SEND_MULTIPLE
                    : Intent.ACTION_SEND);
            send.setType("image/*");
            if (uris.size() > 1) {
                send.putParcelableArrayListExtra(
                        Intent.EXTRA_STREAM,
                        new java.util.ArrayList<android.net.Uri>(uris));
            } else {
                send.putExtra(Intent.EXTRA_STREAM, uris.get(0));
            }
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ClipData clip = ClipData.newUri(
                    getContentResolver(), "截图", uris.get(0));
            for (int i = 1; i < uris.size(); i++) {
                clip.addItem(new ClipData.Item(uris.get(i)));
            }
            send.setClipData(clip);
            startActivity(Intent.createChooser(send,
                    "发到个人版应用"));
            DiagLog.log("已发起截图分享到个人版");
        } catch (Exception e) {
            DiagLog.log("截图分享失败: " + e.getMessage());
            Toast.makeText(this, "分享失败：" + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    private void loadDataAsync() {
        if (isDestroyed() || executor == null || executor.isShutdown()) {
            return;
        }
        if (loading) {
            refreshPending = true;
            return;
        }
        // 图标/应用列表 20 秒内复用，避免每次回前台全量重查。
        if (!workInternal && !personalApps.isEmpty()
                && System.currentTimeMillis() - lastAppsLoadMs < 20000) {
            if (workExists) {
                fetchCloneState();
            } else {
                render();
            }
            return;
        }
        loading = true;
        executor.execute(new Runnable() {
            @Override
            public void run() {
                final List<AppItem> apps = workInternal
                        ? new ArrayList<AppItem>() : loadPersonalApps();
                final Helper.Result workList = workInternal
                        ? Helper.listWorkApps(MainActivity.this) : null;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        loading = false;
                        lastAppsLoadMs = System.currentTimeMillis();
                        if (isDestroyed() || isFinishing()) {
                            return;
                        }
                        personalApps.clear();
                        personalApps.addAll(apps);
                        personalByPkg.clear();
                        for (AppItem item : apps) {
                            personalByPkg.put(item.pkg, item);
                        }
                        if (workInternal) {
                            applyWorkList(workList);
                            cloneStateKnown = true;
                            render();
                        } else if (workExists) {
                            fetchCloneState();
                        } else {
                            render();
                        }
                        if (refreshPending) {
                            refreshPending = false;
                            loadDataAsync();
                        }
                    }
                });
            }
        });
    }

    private List<AppItem> loadPersonalApps() {
        List<AppItem> result = new ArrayList<AppItem>();
        try {
            PackageManager pm = getPackageManager();
            Intent launcher = new Intent(Intent.ACTION_MAIN);
            launcher.addCategory(Intent.CATEGORY_LAUNCHER);
            Set<String> seen = new HashSet<String>();
            for (ResolveInfo info : pm.queryIntentActivities(launcher, 0)) {
                String pkg = info.activityInfo.packageName;
                if (pkg.equals(getPackageName()) || !seen.add(pkg)) {
                    continue;
                }
                AppItem item = new AppItem();
                item.pkg = pkg;
                CharSequence label = info.loadLabel(pm);
                item.label = label != null ? label.toString() : pkg;
                item.system = (info.activityInfo.applicationInfo.flags
                        & ApplicationInfo.FLAG_SYSTEM) != 0;
                try {
                    item.icon = pm.getApplicationIcon(pkg);
                } catch (Exception ignored) {
                }
                try {
                    ApplicationInfo ai =
                            info.activityInfo.applicationInfo;
                    long total = 0;
                    java.util.List<String> paths =
                            new ArrayList<String>();
                    if (ai.sourceDir != null) {
                        total += new java.io.File(ai.sourceDir).length();
                        paths.add(ai.sourceDir);
                    }
                    if (ai.splitSourceDirs != null) {
                        for (String dir : ai.splitSourceDirs) {
                            if (dir != null) {
                                total += new java.io.File(dir).length();
                                paths.add(dir);
                            }
                        }
                    }
                    item.sizeMb = total / 1048576.0;
                    item.splits = paths.size();
                    item.apkPaths = paths.toArray(
                            new String[paths.size()]);
                } catch (Exception ignored) {
                }
                result.add(item);
            }
        } catch (Exception e) {
            DiagLog.log("读取应用列表失败: " + e.getMessage());
        }
        final Collator collator = Collator.getInstance(Locale.CHINA);
        Collections.sort(result, new Comparator<AppItem>() {
            @Override
            public int compare(AppItem a, AppItem b) {
                if (a.system != b.system) {
                    return a.system ? 1 : -1;
                }
                return collator.compare(a.label, b.label);
            }
        });
        return result;
    }

    private void fetchCloneState() {
        channel.execute(Proto.OP_LIST, null, new Channel.Callback() {
            @Override
            public void onResult(Helper.Result result) {
                if (result.ok) {
                    applyWorkList(result);
                    cloneStateKnown = true;
                    channelFailed = false;
                    pairConflict = false;
                    pairConflictShown = false;
                } else {
                    channelFailed = true;
                    if (Proto.CODE_PAIR_CONFLICT.equals(result.code)) {
                        pairConflict = true;
                    }
                    DiagLog.log("获取分身状态失败 code=" + result.code
                            + " " + result.message);
                    // 兜底：用 LauncherApps 看哪些分身有入口
                    //（冻结的分身查不到，仅作降级显示）。
                    if (!cloneStateKnown) {
                        applyLauncherFallback();
                    }
                    if (Proto.CODE_PAIR_CONFLICT.equals(result.code)) {
                        showPairConflict();
                    }
                }
                if (page != Page.ADD || searchQuery.length() == 0) {
                    render();
                }
            }
        });
    }

    private void applyWorkList(Helper.Result result) {
        clonedPkgs.clear();
        frozenPkgs.clear();
        if (result == null || result.data == null) {
            return;
        }
        String[] cloned = result.data.getStringArray(Proto.KEY_CLONED);
        String[] frozen = result.data.getStringArray(Proto.KEY_FROZEN);
        if (cloned != null) {
            Collections.addAll(clonedPkgs, cloned);
        }
        if (frozen != null) {
            Collections.addAll(frozenPkgs, frozen);
        }
    }

    private void applyLauncherFallback() {
        // v2.6 放后台：逐应用 LauncherApps 是 binder 调用，
        // 在主线程跑会卡界面（配对失败时每次刷新都跑）。
        if (executor == null || executor.isShutdown()) {
            return;
        }
        final List<AppItem> appsSnapshot =
                new ArrayList<AppItem>(personalApps);
        executor.execute(new Runnable() {
            @Override
            public void run() {
                final java.util.Set<String> found =
                        new HashSet<String>();
                try {
                    android.os.UserHandle work =
                            Helper.findWorkUser(MainActivity.this);
                    android.content.pm.LauncherApps la =
                            Helper.launcherApps(MainActivity.this);
                    if (work != null && la != null) {
                        for (AppItem item : appsSnapshot) {
                            if (item.system) {
                                continue;
                            }
                            try {
                                if (!la.getActivityList(item.pkg, work)
                                        .isEmpty()) {
                                    found.add(item.pkg);
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isDestroyed() || isFinishing()
                                || cloneStateKnown) {
                            return;
                        }
                        clonedPkgs.clear();
                        clonedPkgs.addAll(found);
                        render();
                    }
                });
            }
        });
    }

    private AppItem itemForPkg(String pkg) {
        AppItem item = personalByPkg.get(pkg);
        if (item != null) {
            return item;
        }
        item = new AppItem();
        item.pkg = pkg;
        item.label = Helper.labelFor(this, pkg);
        item.system = Helper.isSystemApp(this, pkg);
        try {
            item.icon = getPackageManager().getApplicationIcon(pkg);
        } catch (Exception ignored) {
        }
        try {
            ApplicationInfo ai = getPackageManager()
                    .getApplicationInfo(pkg, 0);
            java.util.List<String> paths = new ArrayList<String>();
            long total = 0;
            if (ai.sourceDir != null) {
                paths.add(ai.sourceDir);
                total += new java.io.File(ai.sourceDir).length();
            }
            if (ai.splitSourceDirs != null) {
                for (String dir : ai.splitSourceDirs) {
                    if (dir != null) {
                        paths.add(dir);
                        total += new java.io.File(dir).length();
                    }
                }
            }
            item.apkPaths = paths.toArray(new String[paths.size()]);
            item.splits = paths.size();
            item.sizeMb = total / 1048576.0;
            item.system = (ai.flags
                    & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Exception ignored) {
        }
        return item;
    }

    // ---------------------------------------------------------------- 页面渲染

    private void render() {
        updateChrome();
        contentBox.removeAllViews();
        if (foreignProfile) {
            contentBox.addView(buildForeignPage());
        } else if (workInternal) {
            contentBox.addView(buildInternalPage());
        } else if (pausedUser != null) {
            contentBox.addView(buildPausedPage());
        } else if (!workExists) {
            contentBox.addView(buildWizardPage());
        } else if (page == Page.ADD) {
            contentBox.addView(buildAddPage());
        } else if (page == Page.SETTINGS) {
            contentBox.addView(buildSettingsPage());
        } else if (page == Page.HELP) {
            contentBox.addView(buildHelpPage());
        } else if (page == Page.DIAG) {
            contentBox.addView(buildDiagPage());
        } else {
            contentBox.addView(buildHomePage());
        }
    }

    private ScrollView scrollPage(LinearLayout content) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private LinearLayout cardColumn() {
        LinearLayout card = ui.column(18);
        card.setBackground(ui.cardBg(20));
        return card;
    }

    private void addCard(LinearLayout parent, View card, int topMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(topMarginDp);
        parent.addView(card, lp);
    }

    // ---- 分身主页：网格 ----

    private View buildHomePage() {
        if (clonedPkgs.isEmpty()) {
            LinearLayout content = ui.column(22);
            if (pairConflict && !workInternal) {
                addCard(content, buildPairRecoveryCard(), 6);
            }
            LinearLayout card = cardColumn();
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            TextView emoji = ui.text("▦", 54, ui.accent, true);
            emoji.setGravity(Gravity.CENTER);
            card.addView(emoji);
            TextView title = ui.text(channelFailed && !cloneStateKnown
                    ? "通道还没连上"
                    : !cloneStateKnown ? "正在连接双开空间…"
                    : "还没有分身", 20, ui.text, true);
            title.setGravity(Gravity.CENTER);
            title.setPadding(0, ui.dp(10), 0, 0);
            card.addView(title);
            TextView hint = ui.text(channelFailed && !cloneStateKnown
                    ? "双开空间已经创建，但日常版还没连上内部。"
                            + "点下面按钮打开内部版一次激活通道，"
                            + "回来就会自动刷新。已有分身不会丢。"
                    : "点右下角「＋ 添加分身」，选一个应用，"
                            + "就能多开一个账号。分身和原应用数据完全分开，"
                            + "需要重新登录。", 15, ui.subText, false);
            hint.setGravity(Gravity.CENTER);
            hint.setPadding(0, ui.dp(8), 0, 0);
            hint.setLineSpacing(ui.dp(3), 1f);
            card.addView(hint);
            Button add = ui.primaryButton(channelFailed && !cloneStateKnown
                    ? "打开内部版激活通道" : "＋ 添加第一个分身");
            add.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (channelFailed && !cloneStateKnown) {
                        if (!Helper.launchOtherCopy(MainActivity.this)) {
                            Toast.makeText(MainActivity.this,
                                    "请打开桌面工作标签页里带角标的"
                                            + "「双开空间」打开一次",
                                    Toast.LENGTH_LONG).show();
                        }
                    } else {
                        page = Page.ADD;
                        render();
                    }
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = ui.dp(18);
            card.addView(add, lp);
            addCard(content, card, 6);
            return scrollPage(content);
        }
        final List<AppItem> clones = new ArrayList<AppItem>();
        for (String pkg : clonedPkgs) {
            clones.add(itemForPkg(pkg));
        }
        final Collator collator = Collator.getInstance(Locale.CHINA);
        Collections.sort(clones, new Comparator<AppItem>() {
            @Override
            public int compare(AppItem a, AppItem b) {
                return collator.compare(a.label, b.label);
            }
        });
        GridView grid = new GridView(this);
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setColumnWidth(ui.dp(84));
        grid.setPadding(ui.dp(14), ui.dp(16), ui.dp(14), ui.dp(110));
        grid.setHorizontalSpacing(ui.dp(10));
        grid.setVerticalSpacing(ui.dp(10));
        grid.setClipToPadding(false);
        grid.setAdapter(new BaseAdapter() {
            @Override
            public int getCount() {
                return clones.size();
            }

            @Override
            public Object getItem(int position) {
                return clones.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView,
                                ViewGroup parent) {
                AppItem item = clones.get(position);
                if (convertView != null
                        && convertView.getTag() instanceof Object[]) {
                    Object[] h = (Object[]) convertView.getTag();
                    ImageView icon0 = (ImageView) h[0];
                    TextView label0 = (TextView) h[1];
                    TextView badge0 = (TextView) h[2];
                    if (item.icon != null) {
                        icon0.setImageDrawable(item.icon);
                    } else {
                        icon0.setImageDrawable(null);
                    }
                    label0.setText(item.label);
                    badge0.setVisibility(frozenPkgs.contains(item.pkg)
                            ? View.VISIBLE : View.GONE);
                    convertView.setContentDescription(item.label + "分身"
                            + (frozenPkgs.contains(item.pkg)
                                    ? "，已冻结" : "")
                            + "，点按打开，长按管理");
                    return convertView;
                }
                LinearLayout cell = ui.column(0);
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                cell.setPadding(ui.dp(6), ui.dp(14), ui.dp(6), ui.dp(12));
                cell.setBackground(ui.pressable(ui.cardBg(18)));
                ImageView icon = new ImageView(MainActivity.this);
                if (item.icon != null) {
                    icon.setImageDrawable(item.icon);
                }
                cell.addView(icon, new LinearLayout.LayoutParams(
                        ui.dp(52), ui.dp(52)));
                TextView label = ui.text(item.label, 13, ui.text, false);
                label.setGravity(Gravity.CENTER);
                label.setMaxLines(2);
                label.setEllipsize(android.text.TextUtils
                        .TruncateAt.END);
                label.setPadding(0, ui.dp(7), 0, 0);
                cell.addView(label);
                TextView badge = ui.pill("已冻结",
                        ui.dark ? 0xFF3A2E14 : 0xFFFFF1D6,
                        ui.dark ? 0xFFFFC766 : 0xFF8A5A00);
                LinearLayout.LayoutParams blp =
                        new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                blp.topMargin = ui.dp(5);
                blp.gravity = Gravity.CENTER_HORIZONTAL;
                badge.setVisibility(frozenPkgs.contains(item.pkg)
                        ? View.VISIBLE : View.GONE);
                cell.addView(badge, blp);
                icon.setImportantForAccessibility(
                        View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                cell.setContentDescription(item.label + "分身"
                        + (frozenPkgs.contains(item.pkg) ? "，已冻结" : "")
                        + "，点按打开，长按管理");
                cell.setTag(new Object[]{icon, label, badge});
                return cell;
            }
        });
        grid.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view,
                                    int position, long id) {
                openClone(clones.get(position));
            }
        });
        grid.setOnItemLongClickListener(
                new AdapterView.OnItemLongClickListener() {
                    @Override
                    public boolean onItemLongClick(AdapterView<?> parent,
                                                   View view, int position,
                                                   long id) {
                        showCloneMenu(clones.get(position));
                        return true;
                    }
                });
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        if (pairConflict && !workInternal) {
            LinearLayout recoveryWrap = ui.column(18);
            addCard(recoveryWrap, buildPairRecoveryCard(), 10);
            wrap.addView(recoveryWrap);
        }
        if (channelFailed && !pairConflict) {
            TextView banner = ui.text(
                    "⚠ 暂时连不上双开空间，下面可能不是最新状态，"
                            + "点这里重试", 14, ui.warning, true);
            banner.setPadding(ui.dp(18), ui.dp(12), ui.dp(18), ui.dp(4));
            banner.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    lastAppsLoadMs = 0;
                    lastRefreshMs = 0;
                    channel.clearPairConflictCache();
                    refreshState();
                }
            });
            wrap.addView(banner);
        }
        TextView hint = ui.text("长按分身可冻结、添加到桌面或取消双开",
                13, ui.subText, false);
        hint.setPadding(ui.dp(18), ui.dp(10), ui.dp(18), 0);
        wrap.addView(hint);
        wrap.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return wrap;
    }

    // ---- 添加页 ----

    private View buildAddPage() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), 0);

        EditText search = new EditText(this);
        search.setHint("搜索应用…");
        search.setText(searchQuery);
        search.setSelection(searchQuery.length());
        search.setTextSize(16);
        search.setTextColor(ui.text);
        search.setHintTextColor(ui.subText);
        search.setSingleLine(true);
        search.setContentDescription("搜索应用");
        search.setImeOptions(android.view.inputmethod.EditorInfo
                .IME_ACTION_SEARCH);
        search.setMinHeight(ui.dp(52));
        search.setBackground(ui.cardBg(16));
        search.setPadding(ui.dp(16), ui.dp(13), ui.dp(16), ui.dp(13));
        content.addView(search, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        final List<AppItem> shown = new ArrayList<AppItem>();
        String query = searchQuery.trim().toLowerCase(Locale.ROOT);
        for (AppItem item : personalApps) {
            if (query.length() == 0
                    || item.label.toLowerCase(Locale.ROOT).contains(query)
                    || item.pkg.toLowerCase(Locale.ROOT).contains(query)) {
                shown.add(item);
            }
        }
        final TextView count = ui.text("", 13, ui.subText, false);
        count.setPadding(ui.dp(4), ui.dp(12), 0, ui.dp(8));
        content.addView(count);
        final TextView emptyView = ui.text("", 15, ui.subText, false);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(ui.dp(20), ui.dp(40), ui.dp(20), ui.dp(20));
        content.addView(emptyView);

        ListView list = new ListView(this);
        list.setDivider(null);
        list.setClipToPadding(false);
        list.setPadding(0, 0, 0, ui.dp(24));
        list.setAdapter(new BaseAdapter() {
            @Override
            public int getCount() {
                return shown.size();
            }

            @Override
            public Object getItem(int position) {
                return shown.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView,
                                ViewGroup parent) {
                AppItem item = shown.get(position);
                boolean cloned = clonedPkgs.contains(item.pkg);
                boolean frozen = frozenPkgs.contains(item.pkg);
                if (convertView != null
                        && convertView.getTag() instanceof Object[]) {
                    Object[] h = (Object[]) convertView.getTag();
                    ImageView icon0 = (ImageView) h[0];
                    TextView label0 = (TextView) h[1];
                    TextView sub0 = (TextView) h[2];
                    TextView action0 = (TextView) h[3];
                    if (item.icon != null) {
                        icon0.setImageDrawable(item.icon);
                    } else {
                        icon0.setImageDrawable(null);
                    }
                    label0.setText(item.label);
                    sub0.setText(frozen ? "分身已冻结，点开恢复"
                            : cloned ? "已双开，点开分身"
                            : item.system ? "系统应用" : "点按双开");
                    action0.setText(cloned ? "已添加" : "＋ 双开");
                    action0.setBackground(ui.rounded(
                            cloned ? ui.pillBg : ui.accent, 999));
                    action0.setTextColor(cloned ? ui.subText : Color.WHITE);
                    convertView.setContentDescription(item.label
                            + (cloned ? "，已添加" : "，点按双开"));
                    return convertView;
                }
                LinearLayout row = ui.row();
                row.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
                row.setBackground(ui.pressable(ui.cardBg(18)));
                ImageView icon = new ImageView(MainActivity.this);
                if (item.icon != null) {
                    icon.setImageDrawable(item.icon);
                }
                row.addView(icon, new LinearLayout.LayoutParams(
                        ui.dp(46), ui.dp(46)));
                LinearLayout texts = new LinearLayout(MainActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                texts.setPadding(ui.dp(13), 0, ui.dp(8), 0);
                TextView label = ui.text(item.label, 16, ui.text, false);
                label.setMaxLines(1);
                label.setEllipsize(android.text.TextUtils.TruncateAt.END);
                texts.addView(label);
                TextView sub = ui.text(frozen ? "分身已冻结，点开恢复"
                        : cloned ? "已双开，点开分身"
                        : item.system ? "系统应用" : "点按双开",
                        12, ui.subText, false);
                sub.setMaxLines(1);
                sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
                texts.addView(sub);
                row.addView(texts, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                TextView action = ui.pill(cloned ? "已添加" : "＋ 双开",
                        cloned ? ui.pillBg : ui.accent,
                        cloned ? ui.subText : Color.WHITE);
                action.setTextSize(13);
                action.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8));
                row.addView(action);
                icon.setImportantForAccessibility(
                        View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                LinearLayout wrapper = new LinearLayout(MainActivity.this);
                wrapper.setOrientation(LinearLayout.VERTICAL);
                wrapper.setPadding(0, ui.dp(5), 0, ui.dp(5));
                wrapper.addView(row);
                wrapper.setContentDescription(item.label
                        + (cloned ? "，已添加" : "，点按双开"));
                wrapper.setTag(new Object[]{icon, label, sub, action});
                return wrapper;
            }
        });
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view,
                                    int position, long id) {
                AppItem item = shown.get(position);
                if (clonedPkgs.contains(item.pkg)) {
                    openClone(item);
                } else {
                    confirmClone(item);
                }
            }
        });
        content.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        updateAddCount(count, emptyView, shown.size());

        final BaseAdapter addAdapter = (BaseAdapter) list.getAdapter();
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start,
                                          int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start,
                                      int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                // 原地过滤，不重建页面，避免打字时丢焦点/键盘。
                searchQuery = s.toString();
                String q = searchQuery.trim().toLowerCase(Locale.ROOT);
                shown.clear();
                for (AppItem item : personalApps) {
                    if (q.length() == 0
                            || item.label.toLowerCase(Locale.ROOT)
                                    .contains(q)
                            || item.pkg.toLowerCase(Locale.ROOT)
                                    .contains(q)) {
                        shown.add(item);
                    }
                }
                addAdapter.notifyDataSetChanged();
                updateAddCount(count, emptyView, shown.size());
            }
        });
        return content;
    }

    private void updateAddCount(TextView count, TextView emptyView,
                                int shownCount) {
        if (personalApps.isEmpty()) {
            count.setText("正在读取应用…");
            emptyView.setText("正在读取手机上的应用，请稍等");
            emptyView.setVisibility(View.VISIBLE);
        } else if (shownCount == 0) {
            count.setText("没有找到匹配的应用");
            emptyView.setText("没有找到「" + searchQuery.trim()
                    + "」，换个关键词试试");
            emptyView.setVisibility(View.VISIBLE);
        } else {
            count.setText("共 " + shownCount
                    + " 个应用，点应用即可双开");
            emptyView.setVisibility(View.GONE);
        }
    }

    // ---- 首次创建向导 ----

    private View buildWizardPage() {
        LinearLayout content = ui.column(22);
        boolean otherExists = Helper.otherProfileExists(this);
        String[][] steps = {
                {"1", "点「开始创建」",
                        "系统会弹出创建确认，按提示点同意即可，大约半分钟。"},
                {"2", "出现带角标的分身图标",
                        "分身图标右下角有个小公文包标记，在应用抽屉的"
                                + "「工作」标签页里，和原应用区分开。"},
                {"3", "回到这里添加分身",
                        "选应用点双开，分身需要重新登录另一个账号，"
                                + "数据与原应用完全分开。"},
        };
        for (String[] step : steps) {
            LinearLayout card = cardColumn();
            LinearLayout row = ui.row();
            TextView num = ui.text(step[0], 17, Color.WHITE, true);
            num.setGravity(Gravity.CENTER);
            num.setBackground(ui.rounded(ui.accent, 999));
            row.addView(num, new LinearLayout.LayoutParams(
                    ui.dp(34), ui.dp(34)));
            TextView title = ui.text(step[1], 17, ui.text, true);
            title.setPadding(ui.dp(12), 0, 0, 0);
            row.addView(title);
            card.addView(row);
            TextView body = ui.text(step[2], 15, ui.subText, false);
            body.setPadding(0, ui.dp(10), 0, 0);
            body.setLineSpacing(ui.dp(3), 1f);
            card.addView(body);
            addCard(content, card, 12);
        }
        if (otherExists) {
            LinearLayout card = cardColumn();
            card.addView(ui.text("检测到已有其他空间", 16, ui.warning, true));
            TextView body = ui.text("这台手机上已经有另一个空间"
                    + "（可能是其他双开软件、公司工作资料，或私密空间）。"
                    + "工作空间每台手机只能有一个，创建可能会失败；"
                    + "私密空间和小米自带应用双开通常可以共存。"
                    + "如果失败，需要先在系统设置里删除旧工作空间"
                    + "（会清空其中数据）再回来创建。",
                    14, ui.subText, false);
            body.setPadding(0, ui.dp(8), 0, 0);
            body.setLineSpacing(ui.dp(3), 1f);
            card.addView(body);
            addCard(content, card, 12);
        }
        Button start = ui.primaryButton("开始创建");
        start.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startProvisioning();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(20);
        content.addView(start, lp);
        TextView note = ui.text("每个应用可双开 1 个分身。不需要联网，"
                + "也不收集你的数据。", 13, ui.subText, false);
        note.setGravity(Gravity.CENTER);
        note.setPadding(0, ui.dp(14), 0, ui.dp(8));
        content.addView(note);
        // v3.1: 空间已删/未创建时卸载与帮助入口常驻向导页，
        // 删后弹窗关掉后也能一键卸载恢复原样。
        Button uninstall = ui.secondaryButton(
                "卸载双开空间（恢复原样）");
        uninstall.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                uninstallSelf();
            }
        });
        LinearLayout.LayoutParams lpU = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lpU.topMargin = ui.dp(8);
        content.addView(uninstall, lpU);
        Button help = ui.secondaryButton("帮助与常见问题");
        help.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                helpSource = Page.HOME;
                page = Page.HELP;
                render();
            }
        });
        LinearLayout.LayoutParams lpH = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lpH.topMargin = ui.dp(10);
        lpH.bottomMargin = ui.dp(20);
        content.addView(help, lpH);
        return scrollPage(content);
    }

    private void startProvisioning() {
        long now = System.currentTimeMillis();
        if (now - lastProvisionMs < 3000) {
            return;
        }
        lastProvisionMs = now;
        Intent intent = new Intent(
                DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE);
        intent.putExtra(
                DevicePolicyManager.EXTRA_PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME,
                Helper.adminComponent(this));
        intent.putExtra("android.app.extra.DEFAULT_MANAGED_PROFILE_NAME",
                Helper.PROFILE_NAME);
        intent.putExtra(
                DevicePolicyManager.EXTRA_PROVISIONING_SKIP_ENCRYPTION, true);
        intent.putExtra(
                DevicePolicyManager.EXTRA_PROVISIONING_SKIP_EDUCATION_SCREENS,
                true);
        try {
            startActivity(intent);
            DiagLog.log("已发起创建双开空间");
            Toast.makeText(this, "按系统提示完成创建，完成后回到这里",
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            DiagLog.log("创建入口打开失败: " + e.getMessage());
            ui.confirm("这台手机可能不支持",
                    "没有找到系统的创建入口，可能被系统或厂商禁用了。"
                            + "可以看看手机自带的应用双开功能"
                            + "（小米在设置 → 应用设置 → 应用双开），"
                            + "或检查系统设置里是否已存在工作资料。",
                    "知道了", false, null);
        }
    }

    private View buildPausedPage() {
        LinearLayout content = ui.column(22);
        LinearLayout card = cardColumn();
        card.addView(ui.text("双开空间已暂停", 19, ui.text, true));
        TextView body = ui.text("双开空间被暂停了（应用抽屉「工作」"
                + "标签页底部的「暂停工作应用」开关），分身暂时打不开、"
                + "通知也停了，数据都在。点下面按钮重新开启即可。",
                15, ui.subText, false);
        body.setPadding(0, ui.dp(10), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        card.addView(body);
        Button open = ui.primaryButton("开启双开空间");
        open.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    android.os.UserManager um = (android.os.UserManager)
                            getSystemService(Context.USER_SERVICE);
                    if (um != null && pausedUser != null) {
                        um.requestQuietModeEnabled(false, pausedUser);
                    }
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this,
                            "开启失败，请在系统设置里打开工作模式",
                            Toast.LENGTH_LONG).show();
                }
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        refreshState();
                    }
                }, 1200);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(16);
        card.addView(open, lp);
        addCard(content, card, 6);
        // v2.7: 暂停时设置页被本页挡住、删除入口够不着，
        // 这里直接给删除入口（先开启再删，流程内有预检）。
        LinearLayout dangerCard = cardColumn();
        TextView deleteRow = settingRowText("关闭并删除双开空间",
                "想彻底去掉「个人 / 工作」标签就删空间，"
                        + "删完有一键卸载本应用", ui.danger);
        deleteRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmDeleteSpace();
            }
        });
        dangerCard.addView(deleteRow);
        addCard(content, dangerCard, 14);
        return scrollPage(content);
    }

    // ---- 内部版 / 异常入口 ----

    private View buildInternalPage() {
        LinearLayout content = ui.column(22);
        LinearLayout card = cardColumn();
        card.addView(ui.text("日常使用不用打开这里", 18, ui.text, true));
        TextView body = ui.text("这是双开空间内部（带公文包角标的那份）。"
                + "平时请打开不带角标的「双开空间」，在「分身」页"
                + "添加和管理分身。这里只在通道异常时作兜底。",
                15, ui.subText, false);
        body.setPadding(0, ui.dp(8), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        card.addView(body);
        Button openDaily = ui.primaryButton("打开日常版「双开空间」");
        openDaily.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!Helper.launchOtherCopy(MainActivity.this)) {
                    Toast.makeText(MainActivity.this,
                            "打不开日常版，请回桌面找不带角标的「双开空间」",
                            Toast.LENGTH_LONG).show();
                }
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(16);
        card.addView(openDaily, lp);
        addCard(content, card, 6);

        // v3.1 内部版导出截图：工作资料截图存在工作
        // Pictures，个人相册看不到；在这里选图分享出去。
        LinearLayout shareCard = cardColumn();
        TextView shareRow = settingRowText("把截图发到个人版",
                "选一张双开空间里的截图，经系统分享发到"
                        + "个人版应用（如 Muse）。个人相册里"
                        + "看不到工作截图，这样就能发出去", ui.text);
        shareRow.setFocusable(true);
        shareRow.setContentDescription("把截图发到个人版");
        shareRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickImageToShare();
            }
        });
        shareCard.addView(shareRow);
        addCard(content, shareCard, 14);

        // v2.6 内部版手动重置配对：日常版卸载重装后配对
        // 对不上、重新配对又失败时，在这里清掉旧配对，
        // 回日常版打开一次按首次配对确认即可。分身不受影响。
        LinearLayout pairCard = cardColumn();
        TextView resetRow = settingRowText("重置配对",
                "日常版连不上/配对对不上时点这里，"
                        + "清掉旧配对后回日常版重新连接。"
                        + "分身和数据不受影响", ui.text);
        resetRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ui.confirm("重置配对？",
                        "将清掉双开空间内部保存的旧配对。"
                                + "然后打开不带角标的日常版，"
                                + "按提示允许配对即可。"
                                + "分身和数据不受影响。",
                        "确认重置", false, new Ui.MenuAction() {
                            @Override
                            public void run() {
                                boolean ok = Helper.clearStoredSecret(
                                        MainActivity.this);
                                DiagLog.log("内部版手动重置配对 ok=" + ok);
                                Toast.makeText(MainActivity.this,
                                        ok ? "配对已重置，请打开日常版重新连接"
                                                : "重置失败，请重试",
                                        Toast.LENGTH_LONG).show();
                                if (ok) {
                                    Helper.launchOtherCopy(
                                            MainActivity.this);
                                }
                            }
                        });
            }
        });
        pairCard.addView(resetRow);
        addCard(content, pairCard, 14);

        // v2.5: 内部版也能直接删除整个空间（日常版通道异常
        // 时的兜底入口），同步执行、异常上屏。
        LinearLayout dangerCard = cardColumn();
        TextView deleteRow = settingRowText("关闭并删除双开空间",
                "删除全部的分身和数据，不可恢复；删完回日常版"
                        + "可一键卸载", ui.danger);
        deleteRow.setFocusable(true);
        deleteRow.setContentDescription("关闭并删除双开空间");
        deleteRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ui.confirm("删除整个双开空间？",
                        "将删除双开空间和里面全部的分身及数据，"
                                + "不可恢复。日常版的原应用不受影响。",
                        "确认删除", true, new Ui.MenuAction() {
                            @Override
                            public void run() {
                                deleteSpaceFromInternal();
                            }
                        });
            }
        });
        dangerCard.addView(deleteRow);
        addCard(content, dangerCard, 14);

        if (!clonedPkgs.isEmpty()) {
            TextView heading = ui.text("这里的分身（点打开，长按管理）",
                    15, ui.subText, true);
            heading.setPadding(ui.dp(4), ui.dp(20), 0, ui.dp(4));
            content.addView(heading);
            java.util.List<String> sortedPkgs =
                    new ArrayList<String>(clonedPkgs);
            Collections.sort(sortedPkgs);
            for (String pkg : sortedPkgs) {
                final AppItem item = itemForPkg(pkg);
                LinearLayout rowCard = cardColumn();
                rowCard.setPadding(ui.dp(16), ui.dp(13),
                        ui.dp(16), ui.dp(13));
                LinearLayout row = ui.row();
                ImageView icon = new ImageView(this);
                if (item.icon != null) {
                    icon.setImageDrawable(item.icon);
                }
                row.addView(icon, new LinearLayout.LayoutParams(
                        ui.dp(42), ui.dp(42)));
                TextView label = ui.text(item.label
                        + (frozenPkgs.contains(pkg) ? "（已冻结）" : ""),
                        16, ui.text, false);
                label.setPadding(ui.dp(12), 0, 0, 0);
                row.addView(label, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                rowCard.addView(row);
                rowCard.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (frozenPkgs.contains(item.pkg)) {
                            Helper.setFrozen(MainActivity.this,
                                    item.pkg, false);
                            refreshState();
                        }
                        if (!Helper.launchHere(MainActivity.this, item.pkg)) {
                            Toast.makeText(MainActivity.this,
                                    "这个分身打不开", Toast.LENGTH_LONG).show();
                        }
                    }
                });
                rowCard.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override
                    public boolean onLongClick(View v) {
                        showInternalMenu(item);
                        return true;
                    }
                });
                addCard(content, rowCard, 10);
            }
        }
        return scrollPage(content);
    }

    private void deleteSpaceFromInternal() {
        Toast.makeText(this, "正在删除双开空间…",
                Toast.LENGTH_LONG).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final Helper.Result result =
                        Helper.deleteSpace(MainActivity.this);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        if (result.ok) {
                            Toast.makeText(MainActivity.this,
                                    result.message,
                                    Toast.LENGTH_LONG).show();
                        } else {
                            ui.confirm("删除没成功",
                                    result.message,
                                    "打开系统设置", false,
                                    new Ui.MenuAction() {
                                        @Override
                                        public void run() {
                                            Helper.openRemoveWorkProfileSettings(
                                                    MainActivity.this);
                                        }
                                    });
                        }
                    }
                });
            }
        }, "dualspace-delete-internal").start();
    }

    private void showInternalMenu(final AppItem item) {
        boolean frozen = frozenPkgs.contains(item.pkg);
        List<Ui.MenuItem> items = new ArrayList<Ui.MenuItem>();
        items.add(new Ui.MenuItem("打开分身", null, ui.text,
                new Ui.MenuAction() {
                    @Override
                    public void run() {
                        if (frozenPkgs.contains(item.pkg)) {
                            Helper.setFrozen(MainActivity.this,
                                    item.pkg, false);
                        }
                        Helper.launchHere(MainActivity.this, item.pkg);
                        refreshState();
                    }
                }));
        items.add(new Ui.MenuItem(frozen ? "解冻分身" : "冻结分身",
                frozen ? "恢复图标和通知" : "隐藏图标、停通知，数据保留",
                ui.text, new Ui.MenuAction() {
            @Override
            public void run() {
                Helper.Result r = Helper.setFrozen(MainActivity.this,
                        item.pkg, !frozenPkgs.contains(item.pkg));
                Toast.makeText(MainActivity.this, r.message,
                        Toast.LENGTH_LONG).show();
                refreshState();
            }
        }));
        items.add(new Ui.MenuItem("取消双开", "卸载分身及其数据",
                ui.danger, new Ui.MenuAction() {
            @Override
            public void run() {
                ui.confirm("取消双开「" + item.label + "」？",
                        "将卸载分身及其数据，原应用不受影响。",
                        "取消双开", true, new Ui.MenuAction() {
                            @Override
                            public void run() {
                                // v3.2: 内部版也走前台取消双开页
                                // （政策解除+系统确认+结果核实），
                                // 不再主线程直接拉 ACTION_DELETE
                                // 后立刻刷新（记录还没清）。
                                String nonce = java.util.UUID
                                        .randomUUID().toString();
                                long sentAt = System
                                        .currentTimeMillis();
                                Intent intent = new Intent(
                                        MainActivity.this,
                                        BridgeActivity.class);
                                intent.putExtra(Proto.EXTRA_MODE,
                                        Proto.MODE_UNINSTALL);
                                intent.putExtra(Proto.EXTRA_OP,
                                        Proto.OP_UNINSTALL);
                                intent.putExtra(
                                        Proto.EXTRA_PACKAGE,
                                        item.pkg);
                                intent.putExtra(Proto.EXTRA_LABEL,
                                        item.label);
                                intent.putExtra(Proto.EXTRA_NONCE,
                                        nonce);
                                intent.putExtra(
                                        Proto.EXTRA_SENT_AT, sentAt);
                                intent.putExtra(Proto.EXTRA_AUTH,
                                        Helper.authForBridge(
                                                Helper.storedSecret(
                                                        MainActivity
                                                                .this),
                                                Proto.OP_UNINSTALL,
                                                item.pkg, nonce,
                                                sentAt, null));
                                try {
                                    startActivity(intent);
                                    DiagLog.log("内部版发起取消双开"
                                            + " pkg=" + item.pkg);
                                } catch (Exception e) {
                                    DiagLog.log("内部版发起取消双开"
                                            + "失败 pkg=" + item.pkg
                                            + ": " + e.getMessage());
                                    Toast.makeText(
                                            MainActivity.this,
                                            "打不开取消双开页："
                                                    + e.getMessage(),
                                            Toast.LENGTH_LONG)
                                            .show();
                                }
                            }
                        });
            }
        }));
        ui.showMenu(item.label, items);
    }

    private View buildForeignPage() {
        LinearLayout content = ui.column(22);
        LinearLayout card = cardColumn();
        card.addView(ui.text("入口不对", 19, ui.text, true));
        TextView body = ui.text("这份「双开空间」运行在别人的工作空间里"
                + "（比如公司下发的），没法用来双开。请回桌面打开"
                + "不带角标的「双开空间」日常版。", 15, ui.subText, false);
        body.setPadding(0, ui.dp(10), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        card.addView(body);
        Button open = ui.primaryButton("打开日常版");
        open.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!Helper.launchOtherCopy(MainActivity.this)) {
                    Toast.makeText(MainActivity.this,
                            "请回桌面找不带角标的「双开空间」",
                            Toast.LENGTH_LONG).show();
                }
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(16);
        card.addView(open, lp);
        addCard(content, card, 6);
        return scrollPage(content);
    }

    // ---- 设置 / 帮助 / 诊断 ----

    private View buildSettingsPage() {
        LinearLayout content = ui.column(18);
        LinearLayout card = cardColumn();
        card.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6));
        addSettingRow(card, "暂停双开空间（保留数据）",
                "临时关停整个空间，分身打不开、通知停，数据都在",
                new Ui.MenuAction() {
                    @Override
                    public void run() {
                        try {
                            android.os.UserManager um =
                                    (android.os.UserManager)
                                            getSystemService(
                                                    Context.USER_SERVICE);
                            android.os.UserHandle work =
                                    Helper.findWorkUser(
                                            MainActivity.this);
                            if (um != null && work != null) {
                                um.requestQuietModeEnabled(
                                        true, work);
                                DiagLog.log("用户暂停双开空间");
                                Toast.makeText(MainActivity.this,
                                        "双开空间已暂停，打开本应用"
                                                + "可重新开启",
                                        Toast.LENGTH_LONG).show();
                                mainHandler.postDelayed(
                                        new Runnable() {
                                            @Override
                                            public void run() {
                                                lastRefreshMs = 0;
                                                refreshState();
                                            }
                                        }, 1200);
                            }
                        } catch (Exception e) {
                            Toast.makeText(MainActivity.this,
                                    "暂停失败，请在应用抽屉「工作」"
                                            + "标签页点暂停",
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                });
        addSettingRow(card, "冻结全部分身", "隐藏所有分身图标、停通知，数据保留",
                new Ui.MenuAction() {
                    @Override
                    public void run() {
                        if (clonedPkgs.isEmpty()) {
                            Toast.makeText(MainActivity.this,
                                    "还没有分身", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        runChannelOp(Proto.OP_FREEZE_ALL, null,
                                "正在冻结全部分身…");
                    }
                });
        addSettingRow(card, "恢复全部分身", "解冻所有分身",
                new Ui.MenuAction() {
                    @Override
                    public void run() {
                        if (clonedPkgs.isEmpty()) {
                            Toast.makeText(MainActivity.this,
                                    "还没有分身", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        runChannelOp(Proto.OP_UNFREEZE_ALL, null,
                                "正在恢复全部分身…");
                    }
                });
        addSettingRow(card, "想要 3 个以上账号？", "看看多账号的说明和实验方案",
                new Ui.MenuAction() {
                    @Override
                    public void run() {
                        showMultiAccountInfo();
                    }
                });
        addSettingRow(card, "分身截图发到个人版",
                "工作截图个人相册看不到，这样分享出去",
                new Ui.MenuAction() {
                    @Override
                    public void run() {
                        ui.confirm("分身截图发到个人版",
                                "在分身里截的图存在双开空间的相册里，"
                                        + "个人版相册看不到。两种发法：\n\n"
                                        + "1. 在分身或工作相册打开截图，"
                                        + "点分享，选个人版应用"
                                        + "（如 Muse）发送，或选"
                                        + "「保存到日常相册」存进"
                                        + "个人相册。\n"
                                        + "2. 打开带角标的内部版「双开空间」，"
                                        + "点「把截图发到个人版」选图分享。\n\n"
                                        + "点下面按钮可直接打开内部版选截图。",
                                "打开内部版选截图", false,
                                new Ui.MenuAction() {
                                    @Override
                                    public void run() {
                                        if (!Helper.launchOtherCopy(
                                                MainActivity.this)) {
                                            Toast.makeText(
                                                    MainActivity.this,
                                                    "请到应用抽屉「工作」"
                                                            + "标签页打开带角标的"
                                                            + "「双开空间」",
                                                    Toast.LENGTH_LONG).show();
                                        }
                                    }
                                });
                    }
                });
        addSettingRow(card, "桌面快捷方式", "把分身放到桌面，一点直达",
                new Ui.MenuAction() {
                    @Override
                    public void run() {
                        ui.confirm("桌面快捷方式",
                                "在「分身」页长按某个分身，选「添加到桌面」，"
                                        + "桌面上就会多一个分身图标，点它直接"
                                        + "打开分身（冻结时会自动解冻）。\n\n"
                                        + "如果桌面不支持添加，会有提示，"
                                        + "也可以在桌面工作标签页里找带角标的"
                                        + "分身图标。",
                                "知道了", false, null);
                    }
                });
        addCard(content, card, 4);

        LinearLayout card2 = cardColumn();
        card2.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6));
        addSettingRow(card2, "帮助与常见问题", "双开失败、通知、账号安全等",
                new Ui.MenuAction() {
                    @Override
                    public void run() {
                        helpSource = Page.SETTINGS;
                        page = Page.HELP;
                        render();
                    }
                });
        addSettingRow(card2, "诊断与日志", "通道状态 " + channel.status()
                        + "，反馈问题时复制日志",
                new Ui.MenuAction() {
                    @Override
                    public void run() {
                        helpSource = Page.SETTINGS;
                        page = Page.DIAG;
                        render();
                    }
                });
        if (channel.needsConsent()) {
            addSettingRow(card2, "授权跨空间操作",
                    "点这里在系统页面同意一次，通道更稳定",
                    new Ui.MenuAction() {
                        @Override
                        public void run() {
                            channel.requestConsent();
                        }
                    });
        }
        addSettingRow(card2, "关于双开空间", Helper.VERSION_LABEL
                        + " · 不联网 · 不收集数据",
                new Ui.MenuAction() {
                    @Override
                    public void run() {
                        ui.confirm("关于双开空间",
                                "双开空间 " + Helper.VERSION_LABEL + "\n\n"
                                        + "用安卓系统自带的隔离空间双开应用："
                                        + "分身是系统正式安装的一份，签名不变，"
                                        + "通知正常，账号数据与原应用完全分开。\n\n"
                                        + "每个应用可双开 1 个分身（共 2 个账号）。"
                                        + "3 个以上账号需要虚拟多开引擎，"
                                        + "见「想要 3 个以上账号？」。",
                                "知道了", false, null);
                    }
                });
        addCard(content, card2, 14);

        // v3.1: 关闭/删除/卸载收在一个地方。直接卸载应用
        // 不会删空间（内部那份还在），必须先删空间；
        // 删完成功页有一键卸载，恢复无标签原样。
        LinearLayout dangerCard = cardColumn();
        dangerCard.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6));
        TextView deleteRow = settingRowText("关闭并删除双开空间",
                "删全部的分身和数据，去掉「个人 / 工作」标签，"
                        + "不可恢复", ui.danger);
        deleteRow.setFocusable(true);
        deleteRow.setContentDescription("关闭并删除双开空间");
        deleteRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmDeleteSpace();
            }
        });
        dangerCard.addView(deleteRow);
        TextView uninstallRow = settingRowText("卸载本应用",
                workExists
                        ? "先删空间再卸载；直接卸载空间不会消失"
                        : "空间已删，可直接卸载恢复原样", ui.text);
        uninstallRow.setFocusable(true);
        uninstallRow.setContentDescription("卸载本应用");
        uninstallRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (workExists) {
                    ui.confirm("先删空间，再卸载",
                            "直接卸载「双开空间」不会删除双开空间，"
                                    + "「个人 / 工作」标签还在，"
                                    + "分身也还在。\n\n"
                                    + "正确顺序：先在这里删掉空间，"
                                    + "删完页面上会有一键卸载，"
                                    + "点它就恢复原样。",
                            "先删除双开空间", true,
                            new Ui.MenuAction() {
                                @Override
                                public void run() {
                                    confirmDeleteSpace();
                                }
                            });
                } else {
                    uninstallSelf();
                }
            }
        });
        dangerCard.addView(uninstallRow);
        addCard(content, dangerCard, 14);
        content.addView(ui.spacer(24));
        return scrollPage(content);
    }

    private TextView settingRowText(String title, String hint, int color) {
        TextView tv = new TextView(this);
        android.text.SpannableString span =
                new android.text.SpannableString(title + "\n" + hint);
        span.setSpan(new android.text.style.RelativeSizeSpan(0.82f),
                title.length() + 1, span.length(), 0);
        span.setSpan(new android.text.style.ForegroundColorSpan(ui.subText),
                title.length() + 1, span.length(), 0);
        tv.setText(span);
        tv.setTextSize(16);
        tv.setTextColor(color);
        tv.setLineSpacing(ui.dp(3), 1f);
        tv.setPadding(ui.dp(14), ui.dp(13), ui.dp(14), ui.dp(13));
        tv.setBackground(ui.pressable(ui.rounded(
                android.graphics.Color.TRANSPARENT, 14)));
        return tv;
    }

    private void addSettingRow(LinearLayout parent, String title,
                               String hint, final Ui.MenuAction action) {
        TextView row = settingRowText(title, hint, ui.text);
        row.setFocusable(true);
        row.setContentDescription(title + "，" + hint);
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (action != null) {
                    action.run();
                }
            }
        });
        parent.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void showMultiAccountInfo() {
        ui.confirm("想要 3 个以上账号？",
                "现在这个版本用的是安卓系统隔离空间：原应用 + 1 个分身，"
                        + "共 2 个账号，优点是稳定、通知正常、签名不变。\n\n"
                        + "3 个以上账号需要「虚拟多开」引擎（Parallel Space "
                        + "那类原理）：能在应用里开很多个分身，但兼容性"
                        + "逐个应用不同，微信、银行、支付类可能检测环境"
                        + "而拒绝登录甚至有封号风险，通知也不如现在可靠。\n\n"
                        + "你已选择先用稳定的双开（2 个账号）。以后如果"
                        + "确实需要第三个账号，可以再单独做一个虚拟多开"
                        + "实验应用，不影响现在这个稳定版。",
                "知道了", false, null);
    }

    private View buildHelpPage() {
        LinearLayout content = ui.column(18);
        addBackRow(content, "帮助与常见问题");
        String[][] faqs = {
                {"双开后为什么要重新登录？",
                        "分身是全新的一份应用，数据和原应用完全分开，"
                                + "所以要登录第二个账号。原应用的数据不会被动。"},
                {"分身图标在哪？",
                        "在本应用「分身」页点图标打开；应用抽屉的"
                                + "「工作」标签页里也有带小公文包角标的"
                                + "分身图标；长按分身还能添加到桌面。"},
                {"双开失败怎么办？",
                        "少数应用不允许双开（如部分银行、支付应用）。"
                                + "先确认原应用已安装完整，再重试。"
                                + "如果一直失败，试试先双开应用商店、"
                                + "在分身商店里安装目标应用；小米系统还可"
                                + "检查「启动其他应用」权限。还不行就到"
                                + "「诊断与日志」复制日志反馈。"},
                {"冻结是什么意思？",
                        "冻结后分身图标隐藏、通知停止，像关机一样，"
                                + "数据保留。解冻即可恢复，账号不用重登。"},
                {"取消双开会删原应用吗？",
                        "不会。只卸载分身和它的数据，原应用和第一个"
                                + "账号不受影响。"},
                {"通知正常吗？",
                        "分身是系统正式安装的应用，通知走系统通道。"
                                + "如果收不到，检查带角标分身的通知权限、"
                                + "双开空间是否被暂停（应用抽屉「工作」"
                                + "标签页的开关），以及电池优化限制"
                                + "（小米还要看自启动设置）。"},
                {"能开 3 个以上账号吗？",
                        "当前稳定版每个应用 2 个账号。3 个以上需要"
                                + "虚拟多开实验版，见设置里的说明；虚拟"
                                + "环境对微信、银行类应用有检测和封号风险，"
                                + "重要账号建议只放在稳定版里。"},
                {"暂停、冻结、删除有什么区别？",
                        "冻结单个/全部分身：藏图标停通知，数据保留，"
                                + "解冻恢复。暂停双开空间：整个空间"
                                + "临时关停，分身都打不开，打开本应用"
                                + "可重新开启，数据保留。删除双开空间："
                                + "全部分身和数据清掉，不可恢复。"},
                {"分身下载的文件个人版怎么拿到？",
                        "文件在双开空间里，个人版看不到。在分身里"
                                + "打开文件点分享，选个人版应用发送；"
                                + "截图还可选「保存到日常相册」存进"
                                + "个人相册。"},
                {"分身里截的图，个人相册为什么看不到？",
                        "截图存在双开空间自己的相册里，和个人版"
                                + "分开。发出去的方法：在分身或工作"
                                + "相册打开截图点分享，选个人版应用；"
                                + "或打开带角标的内部版，点「把截图"
                                + "发到个人版」选图分享。设置页也有"
                                + "「分身截图发到个人版」入口。"},
                {"直接卸载应用，空间会一起没吗？",
                        "不会。卸载日常版后双开空间和分身还在，"
                                + "「个人 / 工作」标签也还在。正确"
                                + "顺序：设置页点「关闭并删除双开"
                                + "空间」，删完页面上点一键卸载，"
                                + "就恢复到没装之前的样子。"},
                {"删除双开空间会怎样？",
                        "全部的分身和它们的数据会被删掉，不可恢复。"
                                + "原应用不受影响。删之前请确认分身账号"
                                + "已退出或数据已备份。在设置页点"
                                + "「删除双开空间」，会跳到双开空间里"
                                + "再确认一次；删完回这里可重新创建。"},
                {"删除双开空间失败怎么办？",
                        "先看删除页上的失败原因，点「重试删除」。"
                                + "还不行就到系统设置里移除：设置 → "
                                + "密码、通行密钥和账号 → 顶部"
                                + "移除工作资料 → 删除（小米/HyperOS "
                                + "在设置里搜索「移除工作资料」）。"
                                + "删完回日常版会自动清理并可重新创建。"
                                + "仍失败请复制日志反馈。"},
        };
        for (String[] faq : faqs) {
            LinearLayout card = cardColumn();
            card.addView(ui.text(faq[0], 16, ui.text, true));
            TextView body = ui.text(faq[1], 14, ui.subText, false);
            body.setPadding(0, ui.dp(7), 0, 0);
            body.setLineSpacing(ui.dp(3), 1f);
            card.addView(body);
            addCard(content, card, 12);
        }
        content.addView(ui.spacer(24));
        return scrollPage(content);
    }

    private View buildDiagPage() {
        LinearLayout content = ui.column(18);
        addBackRow(content, "诊断与日志");
        LinearLayout card = cardColumn();
        String state = workInternal ? "内部版"
                : foreignProfile ? "异常入口"
                : workExists ? "双开空间已创建" : "尚未创建";
        card.addView(ui.text("版本：" + Helper.VERSION_LABEL, 15, ui.text, false));
        card.addView(ui.text("系统：Android " + android.os.Build.VERSION.RELEASE
                + "（API " + android.os.Build.VERSION.SDK_INT + "）"
                + android.os.Build.MANUFACTURER + " "
                + android.os.Build.MODEL, 15, ui.text, false));
        card.addView(ui.text("状态：" + state, 15, ui.text, false));
        card.addView(ui.text("通道：" + channel.status(), 15, ui.text, false));
        card.addView(ui.text(channel.pairingSummary(), 15, ui.text, false));
        // v3.0 安装政策：内部版读本地缓存，日常版读自检回传。
        String installPolicy = workInternal
                ? Helper.installPolicyDiag(this)
                : mainPrefs().getString(
                        Proto.PREF_INSTALL_POLICY_DIAG, null);
        card.addView(ui.text("安装政策："
                + (installPolicy != null ? installPolicy
                        : "尚未检查（点通道自检）"),
                15, ui.text, false));
        card.addView(ui.text("分身数量：" + clonedPkgs.size()
                + "（冻结 " + frozenPkgs.size() + "）",
                15, ui.text, false));
        String lastClone = mainPrefs()
                .getString(Proto.PREF_LAST_CLONE, null);
        card.addView(ui.text("最近双开："
                + (lastClone != null ? lastClone : "暂无记录"),
                15, ui.text, false));
        String lastDelete = mainPrefs()
                .getString(Proto.PREF_LAST_DELETE, null);
        if (lastDelete != null) {
            card.addView(ui.text("最近删除：" + lastDelete,
                    15, ui.text, false));
        }
        String pendingPkg = mainPrefs()
                .getString(Proto.PREF_PENDING_CLONE_PKG, null);
        if (pendingPkg != null) {
            card.addView(ui.text("等待中的双开：" + pendingPkg,
                    15, ui.text, false));
        }
        Button selfTest = ui.secondaryButton("通道自检");
        selfTest.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Toast.makeText(MainActivity.this, "正在自检…",
                        Toast.LENGTH_SHORT).show();
                channel.execute(Proto.OP_PING, null, new Channel.Callback() {
                    @Override
                    public void onResult(Helper.Result result) {
                        String extra = "";
                        if (result.data != null) {
                            String thread = result.data.getString(
                                    Proto.KEY_CLONE_THREAD, "");
                            String active = result.data.getString(
                                    Proto.KEY_ACTIVE_CLONE, "");
                            String workLog = result.data.getString(
                                    Proto.KEY_WORK_LOG);
                            if (workLog != null
                                    && workLog.length() > 0) {
                                mainPrefs().edit().putString(
                                        Proto.PREF_LAST_WORK_LOG,
                                        workLog).apply();
                            }
                            String policy = result.data.getString(
                                    Proto.KEY_INSTALL_POLICY);
                            if (policy != null
                                    && policy.length() > 0) {
                                mainPrefs().edit().putString(
                                        Proto.PREF_INSTALL_POLICY_DIAG,
                                        policy).apply();
                            }
                            if (active != null
                                    && active.length() > 0) {
                                extra = "（正在双开 " + active
                                        + "，线程 " + thread + "）";
                            }
                        }
                        Toast.makeText(MainActivity.this,
                                result.ok ? "通道正常 ✓" + extra
                                        : "通道异常：" + result.message,
                                Toast.LENGTH_LONG).show();
                        render();
                    }
                });
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(14);
        card.addView(selfTest, lp);
        Button fetchLog = ui.secondaryButton("获取内部日志");
        fetchLog.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Toast.makeText(MainActivity.this,
                        "正在获取内部日志…", Toast.LENGTH_SHORT).show();
                channel.fetchDiagViaBridge(new Channel.Callback() {
                    @Override
                    public void onResult(Helper.Result result) {
                        if (result.ok && result.data != null) {
                            String workLog = result.data.getString(
                                    Proto.KEY_WORK_LOG);
                            if (workLog != null
                                    && workLog.length() > 0) {
                                mainPrefs().edit().putString(
                                        Proto.PREF_LAST_WORK_LOG,
                                        workLog).apply();
                            }
                        }
                        Toast.makeText(MainActivity.this,
                                result.ok ? "内部日志已更新，点复制日志查看"
                                        : result.message,
                                Toast.LENGTH_LONG).show();
                        render();
                    }
                });
            }
        });
        LinearLayout.LayoutParams lpF =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        lpF.topMargin = ui.dp(10);
        card.addView(fetchLog, lpF);
        if (channel.needsConsent()) {
            Button consent = ui.secondaryButton("授权跨空间操作（系统页面）");
            consent.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    channel.requestConsent();
                }
            });
            LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp2.topMargin = ui.dp(10);
            card.addView(consent, lp2);
        }
        Button repair = ui.secondaryButton("重新配对通道");
        repair.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ui.confirm("重新配对通道？",
                        "双开空间内部会弹确认框，点确认后通道重新配对。"
                                + "分身和数据不受影响。",
                        "开始配对", false, new Ui.MenuAction() {
                            @Override
                            public void run() {
                                startPairReset();
                            }
                        });
            }
        });
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp3.topMargin = ui.dp(10);
        card.addView(repair, lp3);
        addCard(content, card, 4);

        LinearLayout logCard = cardColumn();
        logCard.addView(ui.text("最近日志", 16, ui.text, true));
        TextView logView = ui.text(DiagLog.dump(), 12, ui.subText, false);
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        logView.setPadding(0, ui.dp(10), 0, 0);
        logCard.addView(logView);
        TextView logNote = ui.text(
                "日志含应用名称与包名，复制时包含内部日志，"
                        + "分享前请检查",
                12, ui.subText, false);
        logNote.setPadding(0, ui.dp(8), 0, 0);
        logCard.addView(logNote);
        Button copy = ui.secondaryButton("复制日志");
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyDiagLog();
            }
        });
        LinearLayout.LayoutParams lp4 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp4.topMargin = ui.dp(14);
        logCard.addView(copy, lp4);
        Button clearLog = ui.secondaryButton("清空日志");
        clearLog.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                DiagLog.clear();
                mainPrefs().edit()
                        .remove(Proto.PREF_LAST_WORK_LOG).apply();
                render();
            }
        });
        LinearLayout.LayoutParams lp5 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp5.topMargin = ui.dp(10);
        logCard.addView(clearLog, lp5);
        addCard(content, logCard, 14);
        content.addView(ui.spacer(24));
        return scrollPage(content);
    }

    private void addBackRow(LinearLayout content, String title) {
        LinearLayout row = ui.row();
        TextView back = ui.text("‹ 返回", 16, ui.accentText, true);
        back.setPadding(ui.dp(4), ui.dp(14), ui.dp(16), ui.dp(14));
        back.setFocusable(true);
        back.setContentDescription("返回");
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                page = helpSource;
                render();
            }
        });
        row.addView(back);
        row.addView(ui.text(title, 19, ui.text, true));
        content.addView(row);
    }

    // ---------------------------------------------------------------- 分身操作

    private void openClone(final AppItem item) {
        if (frozenPkgs.contains(item.pkg)) {
            Toast.makeText(this, "正在解冻并打开分身…",
                    Toast.LENGTH_SHORT).show();
            channel.execute(Proto.OP_UNFREEZE, item.pkg,
                    new Channel.Callback() {
                        @Override
                        public void onResult(Helper.Result result) {
                            if (!result.ok) {
                                Toast.makeText(MainActivity.this,
                                        result.message,
                                        Toast.LENGTH_LONG).show();
                                refreshState();
                                return;
                            }
                            frozenPkgs.remove(item.pkg);
                            render();
                            mainHandler.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    if (!Helper.launchClone(
                                            MainActivity.this, item.pkg)) {
                                        Toast.makeText(MainActivity.this,
                                                "分身已解冻，但打不开，"
                                                        + "请到桌面工作标签页找"
                                                        + "带角标的图标",
                                                Toast.LENGTH_LONG).show();
                                    }
                                }
                            }, 500);
                        }
                    });
            return;
        }
        if (!Helper.launchClone(this, item.pkg)) {
            Toast.makeText(this, "分身打不开，正在刷新状态…",
                    Toast.LENGTH_LONG).show();
            refreshState();
        }
    }

    private void showCloneMenu(final AppItem item) {
        final boolean frozen = frozenPkgs.contains(item.pkg);
        List<Ui.MenuItem> items = new ArrayList<Ui.MenuItem>();
        items.add(new Ui.MenuItem("打开分身", null, ui.text,
                new Ui.MenuAction() {
                    @Override
                    public void run() {
                        openClone(item);
                    }
                }));
        items.add(new Ui.MenuItem(frozen ? "解冻分身" : "冻结分身",
                frozen ? "恢复图标和通知" : "隐藏图标、停通知，数据保留",
                ui.text, new Ui.MenuAction() {
            @Override
            public void run() {
                runChannelOp(frozen ? Proto.OP_UNFREEZE : Proto.OP_FREEZE,
                        item.pkg, frozen ? "正在解冻…" : "正在冻结…");
            }
        }));
        items.add(new Ui.MenuItem("添加到桌面", "桌面上生成分身快捷方式",
                ui.text, new Ui.MenuAction() {
            @Override
            public void run() {
                pinShortcut(item);
            }
        }));
        items.add(new Ui.MenuItem("取消双开", "卸载分身及其数据",
                ui.danger, new Ui.MenuAction() {
            @Override
            public void run() {
                ui.confirm("取消双开「" + item.label + "」？",
                        "将卸载分身及其数据，原应用和第一个账号不受影响。",
                        "取消双开", true, new Ui.MenuAction() {
                            @Override
                            public void run() {
                                Bundle extras = new Bundle();
                                extras.putString(Proto.EXTRA_LABEL,
                                        item.label);
                                runChannelOp(Proto.OP_UNINSTALL,
                                        item.pkg, extras,
                                        "正在取消双开…");
                            }
                        });
            }
        }));
        ui.showMenu(item.label + " · 分身", items);
    }

    private void confirmClone(final AppItem item) {
        LinearLayout content = ui.column(22);
        LinearLayout row = ui.row();
        ImageView icon = new ImageView(this);
        if (item.icon != null) {
            icon.setImageDrawable(item.icon);
        }
        row.addView(icon, new LinearLayout.LayoutParams(
                ui.dp(54), ui.dp(54)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(ui.dp(14), 0, 0, 0);
        texts.addView(ui.text("双开「" + item.label + "」？",
                19, ui.text, true));
        texts.addView(ui.text("多开一个账号，数据完全分开",
                14, ui.subText, false));
        row.addView(texts);
        content.addView(row);
        TextView body = ui.text("分身需要重新登录第二个账号，"
                + "原应用的数据不会被复制或影响。分身图标带小公文包角标，"
                + "通知正常。首次双开可能需要允许双开空间安装应用，"
                + "按进度页提示操作即可，只需一次。"
                + (item.sizeMb > 30 || item.splits > 1
                        ? "\n这是大型/分包应用（约 "
                                + String.format(Locale.ROOT, "%.0f",
                                        item.sizeMb)
                                + " MB），确认后会打开双开进度页，"
                                + "可能需要一分钟，请勿关闭。"
                        : "")
                + (System.currentTimeMillis()
                        - Helper.profileCreatedAt(this)
                        < 10 * 60 * 1000L
                        && Helper.profileCreatedAt(this) > 0
                        ? "\n双开空间刚创建不久，系统还在初始化，"
                                + "第一次双开可能更慢，请耐心等待。"
                        : ""), 15, ui.subText, false);
        body.setPadding(0, ui.dp(16), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        content.addView(body);
        final android.app.Dialog dialog = ui.sheet(content);
        Button confirm = ui.primaryButton("确认双开");
        confirm.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                doClone(item);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(20);
        content.addView(confirm, lp);
        Button cancel = ui.secondaryButton("取消");
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = ui.dp(10);
        content.addView(cancel, lp2);
        dialog.show();
    }

    // ---- v2.2 异步双开：受理后轮询真实状态，不再裸超时 ----

    private android.app.Dialog cloneDialog;
    private TextView cloneStatusText;
    private Runnable cloneTick;
    private Runnable clonePoll;
    private boolean pendingCheckedOnCreate;
    private long lastPendingCheckMs;
    private int clonePollGeneration;

    private android.content.SharedPreferences mainPrefs() {
        return getSharedPreferences(Proto.PREFS, Context.MODE_PRIVATE);
    }

    private void savePendingClone(AppItem item, long startMs) {
        mainPrefs().edit()
                .putString(Proto.PREF_PENDING_CLONE_PKG, item.pkg)
                .putString(Proto.PREF_PENDING_CLONE_LABEL, item.label)
                .putLong(Proto.PREF_PENDING_CLONE_START, startMs)
                .commit();
    }

    private void clearPendingClone(String outcome) {
        android.content.SharedPreferences.Editor e = mainPrefs().edit();
        e.remove(Proto.PREF_PENDING_CLONE_PKG);
        e.remove(Proto.PREF_PENDING_CLONE_LABEL);
        e.remove(Proto.PREF_PENDING_CLONE_START);
        if (outcome != null) {
            String time = new java.text.SimpleDateFormat(
                    "MM-dd HH:mm", Locale.ROOT)
                    .format(new java.util.Date());
            e.putString(Proto.PREF_LAST_CLONE, time + " " + outcome);
        }
        e.commit();
    }

    private void doClone(final AppItem item) {
        // 已有等待中的同一任务：恢复进度界面，不重复发起。
        String pendingPkg = mainPrefs()
                .getString(Proto.PREF_PENDING_CLONE_PKG, null);
        long pendingStart = mainPrefs()
                .getLong(Proto.PREF_PENDING_CLONE_START, 0);
        if (item.pkg.equals(pendingPkg) && pendingStart > 0
                && System.currentTimeMillis() - pendingStart
                        < 10 * 60 * 1000L) {
            showCloneProgress(item, pendingStart);
            pollCloneStatus(item, pendingStart);
            return;
        }
        if (!inFlight.add("clone:" + item.pkg)) {
            return;
        }
        final long startMs = System.currentTimeMillis();
        savePendingClone(item, startMs);
        int attempts = mainPrefs().getInt(
                Proto.PREF_PENDING_CLONE_ATTEMPTS, 0) + 1;
        mainPrefs().edit().putInt(
                Proto.PREF_PENDING_CLONE_ATTEMPTS, attempts).apply();
        DiagLog.log("双开尝试次数=" + attempts + " " + item.pkg);
        DiagLog.log("发起双开 " + item.pkg + " label=" + item.label
                + " sizeMB=" + String.format(Locale.ROOT, "%.1f",
                        item.sizeMb)
                + " splits=" + item.splits);
        DiagLog.log("v2.4 前台双开（Bridge 进度页） " + item.pkg
                + " apkPaths=" + (item.apkPaths != null
                        ? item.apkPaths.length : 0));
        boolean launched = channel.launchCloneBridge(
                item.pkg, item.label, item.sizeMb, item.splits,
                item.system, item.apkPaths);
        if (!launched) {
            inFlight.remove("clone:" + item.pkg);
            clearPendingClone("「" + item.label + "」双开失败："
                    + "打不开双开空间进度页");
            showCloneFailure(item, "打不开双开空间进度页。"
                    + "请打开应用抽屉「工作」标签页里带角标的"
                    + "「双开空间」一次，再回来重试；"
                    + "或复制日志反馈。");
            return;
        }
        Toast.makeText(this, "已打开双开进度页，完成后回到这里查看",
                Toast.LENGTH_LONG).show();
        // 回到日常版时 onResume 会核对分身是否出现并刷新列表；
        // 不再靠 Messenger 轮询（会被 cached-app freezer 缓冲）。
    }

    private void showCloneProgress(final AppItem item,
                                   final long startMs) {
        stopCloneProgress();
        final LinearLayout content = ui.column(24);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        ProgressBar progress = new ProgressBar(this);
        content.addView(progress, new LinearLayout.LayoutParams(
                ui.dp(48), ui.dp(48)));
        cloneStatusText = ui.text("", 16, ui.text, true);
        cloneStatusText.setGravity(Gravity.CENTER);
        cloneStatusText.setPadding(0, ui.dp(16), 0, 0);
        cloneStatusText.setLineSpacing(ui.dp(3), 1f);
        content.addView(cloneStatusText);
        cloneDialog = ui.sheet(content);
        cloneDialog.setCancelable(false);
        Button background = ui.secondaryButton("后台等待");
        background.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopCloneProgress();
                inFlight.remove("clone:" + item.pkg);
                Toast.makeText(MainActivity.this,
                        "双开在后台继续，完成后回到「分身」页查看",
                        Toast.LENGTH_LONG).show();
                render();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(20);
        content.addView(background, lp);
        cloneDialog.show();
        cloneTick = new Runnable() {
            @Override
            public void run() {
                if (cloneStatusText == null) {
                    return;
                }
                long sec = Math.max(0,
                        (System.currentTimeMillis() - startMs) / 1000);
                cloneStatusText.setText("正在双开「" + item.label
                        + "」…\n已等待 " + sec + " 秒"
                        + (item.sizeMb > 30 || item.splits > 1
                                ? "\n大型/分包应用可能需要一分钟，请勿关闭"
                                : "\n请勿关闭，完成后会自动提示"));
                mainHandler.postDelayed(this, 1000);
            }
        };
        cloneTick.run();
    }

    private void stopCloneProgress() {
        clonePollGeneration++;
        clonePollInFlight = false;
        if (cloneTick != null) {
            mainHandler.removeCallbacks(cloneTick);
            cloneTick = null;
        }
        if (clonePoll != null) {
            mainHandler.removeCallbacks(clonePoll);
            clonePoll = null;
        }
        if (cloneDialog != null) {
            try { cloneDialog.dismiss(); } catch (Exception ignored) {}
            cloneDialog = null;
        }
        cloneStatusText = null;
    }

    private boolean clonePollInFlight;
    private int clonePollFailures;

    private void pollCloneStatus(final AppItem item,
                                 final long startMs) {
        final int generation = ++clonePollGeneration;
        clonePollFailures = 0;
        if (clonePoll != null) {
            mainHandler.removeCallbacks(clonePoll);
        }
        clonePoll = new Runnable() {
            @Override
            public void run() {
                if (generation != clonePollGeneration
                        || clonePollInFlight) {
                    return;
                }
                clonePollInFlight = true;
                android.os.Bundle statusExtras =
                        new android.os.Bundle();
                statusExtras.putString(Proto.EXTRA_LABEL, item.label);
                channel.execute(Proto.OP_CLONE_STATUS, item.pkg,
                        statusExtras, new Channel.Callback() {
                    @Override
                    public void onResult(Helper.Result result) {
                        clonePollInFlight = false;
                        if (isFinishing() || isDestroyed()
                                || generation != clonePollGeneration) {
                            return;
                        }
                        if (result.data != null) {
                            String workLog = result.data
                                    .getString(Proto.KEY_WORK_LOG);
                            if (workLog != null
                                    && workLog.length() > 0) {
                                mainPrefs().edit().putString(
                                        Proto.PREF_LAST_WORK_LOG,
                                        workLog).apply();
                            }
                        }
                        long elapsed =
                                System.currentTimeMillis() - startMs;
                        if (result.ok
                                || Proto.CODE_CLONE_DONE
                                        .equals(result.code)) {
                            finishCloneSuccess(item, startMs);
                        } else if (Proto.CODE_CLONE_RUNNING
                                .equals(result.code)) {
                            clonePollFailures = 0;
                            if (elapsed < 180000) {
                                mainHandler.postDelayed(
                                        clonePoll, 3000);
                            } else {
                                showCloneStillRunning(item, startMs);
                            }
                        } else if ("clone_not_started"
                                .equals(result.code)
                                && elapsed > 30000) {
                            finishCloneFailure(item, startMs,
                                    "双开没有开始，可能已取消确认。"
                                            + "请重试。");
                        } else if ("timeout".equals(result.code)
                                || "disconnected".equals(result.code)
                                || "clone_not_started"
                                        .equals(result.code)) {
                            // v2.3 退避轮询 3s→5s→8s→10s，
                            // 单飞请求，不再每 3 秒叠加堵通道。
                            clonePollFailures++;
                            if (elapsed < 180000) {
                                long delay = clonePollFailures <= 1
                                        ? 3000
                                        : clonePollFailures == 2
                                                ? 5000
                                                : clonePollFailures == 3
                                                        ? 8000 : 10000;
                                DiagLog.log("状态查询未应答 failures="
                                        + clonePollFailures
                                        + " 下次间隔ms=" + delay);
                                mainHandler.postDelayed(
                                        clonePoll, delay);
                            } else {
                                showCloneStillRunning(item, startMs);
                            }
                        } else {
                            finishCloneFailure(item, startMs,
                                    result.message);
                        }
                    }
                });
            }
        };
        mainHandler.postDelayed(clonePoll, 1500);
    }

    private void finishCloneSuccess(AppItem item, long startMs) {
        stopCloneProgress();
        inFlight.remove("clone:" + item.pkg);
        long sec = Math.max(0,
                (System.currentTimeMillis() - startMs) / 1000);
        clearPendingClone("「" + item.label + "」双开成功（"
                + sec + " 秒）");
        clonedPkgs.add(item.pkg);
        frozenPkgs.remove(item.pkg);
        showCloneSuccess(item);
        render();
        fetchCloneState();
    }

    private void finishCloneFailure(AppItem item, long startMs,
                                    String message) {
        stopCloneProgress();
        inFlight.remove("clone:" + item.pkg);
        long sec = Math.max(0,
                (System.currentTimeMillis() - startMs) / 1000);
        clearPendingClone("「" + item.label + "」双开失败（"
                + sec + " 秒）");
        showCloneFailure(item, message);
        fetchCloneState();
    }

    private void showCloneStillRunning(final AppItem item,
                                       final long startMs) {
        stopCloneProgress();
        inFlight.remove("clone:" + item.pkg);
        LinearLayout content = ui.column(22);
        content.addView(ui.text("还在双开中", 19, ui.text, true));
        TextView body = ui.text("「" + item.label
                + "」已经等待超过 3 分钟，系统安装可能卡住了。"
                + "先点「重新检测」确认分身是否已出现；若没有，"
                + "请到应用抽屉「工作」标签页底部暂停再开启"
                + "工作应用，或重启手机，然后回来重试。"
                + "不要连续重复点双开。", 15, ui.subText, false);
        body.setPadding(0, ui.dp(10), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        content.addView(body);
        final android.app.Dialog dialog = ui.sheet(content);
        Button keep = ui.primaryButton("继续等待");
        keep.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                showCloneProgress(item, startMs);
                pollCloneStatus(item, startMs);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(20);
        content.addView(keep, lp);
        Button recheck = ui.secondaryButton("重新检测分身是否已出现");
        recheck.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                recheckClone(item, startMs);
            }
        });
        LinearLayout.LayoutParams lpR =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        lpR.topMargin = ui.dp(10);
        content.addView(recheck, lpR);
        Button copy = ui.secondaryButton("复制日志");
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyDiagLog();
            }
        });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = ui.dp(10);
        content.addView(copy, lp2);
        Button close = ui.secondaryButton("关闭（后台继续）");
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                render();
            }
        });
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp3.topMargin = ui.dp(10);
        content.addView(close, lp3);
        dialog.show();
    }

    /**
     * v2.3 独立核对：不走内部通道，直接看带角标分身
     * 是否已出现在双开空间（LauncherApps，个人版侧）。
     */
    private void recheckClone(final AppItem item,
                              final long startMs) {
        Toast.makeText(this, "正在重新检测…", Toast.LENGTH_SHORT)
                .show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final boolean present =
                        Helper.hasBadgedClone(MainActivity.this,
                                item.pkg);
                DiagLog.log("重新检测 " + item.pkg
                        + " badgedPresent=" + present);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        if (present) {
                            finishCloneSuccess(item, startMs);
                        } else {
                            showCloneStillRunning(item, startMs);
                            Toast.makeText(MainActivity.this,
                                    "分身还没出现。请暂停再开启"
                                            + "工作应用，或重启手机"
                                            + "后重试。",
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }, "dualspace-recheck").start();
    }

    /** 重开应用时恢复等待中的双开：查一次真实状态。 */
    private void checkPendingCloneOnResume() {
        if (workInternal || foreignProfile || !workExists
                || System.currentTimeMillis() - lastPendingCheckMs
                        < 5000) {
            return;
        }
        lastPendingCheckMs = System.currentTimeMillis();
        String pkg = mainPrefs()
                .getString(Proto.PREF_PENDING_CLONE_PKG, null);
        if (pkg == null) {
            return;
        }
        String label = mainPrefs()
                .getString(Proto.PREF_PENDING_CLONE_LABEL, pkg);
        long startMs = mainPrefs()
                .getLong(Proto.PREF_PENDING_CLONE_START,
                        System.currentTimeMillis());
        AppItem item = itemForPkg(pkg);
        if (label != null) {
            item.label = label;
        }
        long age = System.currentTimeMillis() - startMs;
        DiagLog.log("恢复等待中的双开 " + pkg + " ageMs=" + age);
        if (Helper.hasBadgedClone(this, pkg)) {
            DiagLog.log("回日常版核对：分身已出现 " + pkg);
            finishCloneSuccess(item, startMs);
            return;
        }
        if (age > 180000) {
            // 已卡住的旧任务：先恢复引导，不自动重发双开
            // 到可能已挂起的内部服务。
            showCloneStillRunning(item, startMs);
        } else {
            showCloneProgress(item, startMs);
            pollCloneStatus(item, startMs);
        }
    }

    private void copyDiagLog() {
        ClipboardManager cm = (ClipboardManager)
                getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(
                    "双开空间诊断日志",
                    "双开空间 " + Helper.VERSION_LABEL
                            + " 通道:" + channel.status() + "\n"
                            + DiagLog.dump()
                            + "\n--- 双开空间内部日志 ---\n"
                            + mainPrefs().getString(
                                    Proto.PREF_LAST_WORK_LOG,
                                    "（暂无，查一次分身状态后更新）")));
            Toast.makeText(this, "日志已复制",
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void showCloneSuccess(final AppItem item) {
        LinearLayout content = ui.column(22);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageView icon = new ImageView(this);
        if (item.icon != null) {
            icon.setImageDrawable(item.icon);
        }
        content.addView(icon, new LinearLayout.LayoutParams(
                ui.dp(64), ui.dp(64)));
        TextView title = ui.text("「" + item.label + "」双开成功",
                19, ui.text, true);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, ui.dp(14), 0, 0);
        content.addView(title);
        TextView body = ui.text("打开分身登录第二个账号即可。"
                + "分身也在「分身」页和桌面工作标签页里。",
                15, ui.subText, false);
        body.setGravity(Gravity.CENTER);
        body.setPadding(0, ui.dp(8), 0, 0);
        content.addView(body);
        final android.app.Dialog dialog = ui.sheet(content);
        Button open = ui.primaryButton("打开分身");
        open.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                page = Page.HOME;
                render();
                openClone(item);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(20);
        content.addView(open, lp);
        Button done = ui.secondaryButton("完成");
        done.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                page = Page.HOME;
                render();
            }
        });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = ui.dp(10);
        content.addView(done, lp2);
        dialog.show();
    }

    private void showCloneFailure(final AppItem item, String message) {
        LinearLayout content = ui.column(22);
        content.addView(ui.text("双开没成功", 19, ui.text, true));
        TextView body = ui.text(message, 15, ui.subText, false);
        body.setPadding(0, ui.dp(10), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        content.addView(body);
        final android.app.Dialog dialog = ui.sheet(content);
        Button retry = ui.primaryButton("重试");
        retry.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                doClone(item);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(20);
        content.addView(retry, lp);
        Button help = ui.secondaryButton("查看帮助");
        help.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                page = Page.HELP;
                render();
            }
        });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = ui.dp(10);
        content.addView(help, lp2);
        Button copyLog = ui.secondaryButton("复制日志");
        copyLog.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyDiagLog();
            }
        });
        LinearLayout.LayoutParams lpCopy =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        lpCopy.topMargin = ui.dp(10);
        content.addView(copyLog, lpCopy);
        Button close = ui.secondaryButton("关闭");
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp3.topMargin = ui.dp(10);
        content.addView(close, lp3);
        dialog.show();
    }

    private void runChannelOp(final String op, final String pkg,
                              String progressText) {
        runChannelOp(op, pkg, null, progressText);
    }

    private void runChannelOp(final String op, final String pkg,
                              final Bundle extras,
                              String progressText) {
        final String key = op + ":" + pkg;
        if (!inFlight.add(key)) {
            return;
        }
        Toast.makeText(this, progressText, Toast.LENGTH_SHORT).show();
        channel.execute(op, pkg, extras, new Channel.Callback() {
            @Override
            public void onResult(Helper.Result result) {
                inFlight.remove(key);
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                Toast.makeText(MainActivity.this, result.message,
                        Toast.LENGTH_LONG).show();
                if (result.ok && Proto.OP_UNINSTALL.equals(op)
                        && pkg != null
                        && !"uninstall_started".equals(result.code)) {
                    // 只在核实卸载完成后禁用快捷方式；刚提交
                    // 系统处理（uninstall_started/launched）时
                    // 用户可能取消，不能提前禁用。
                    disableShortcuts(java.util.Collections
                            .singletonList("clone_" + pkg));
                }
                if ("uninstall_paused".equals(result.code)) {
                    ui.confirm("工作应用已暂停",
                            result.message
                                    + "\n\n点「开启工作应用」"
                                    + "解除暂停后，再长按分身"
                                    + "取消双开。",
                            "开启工作应用", false,
                            new Ui.MenuAction() {
                                @Override
                                public void run() {
                                    unpauseWorkApps();
                                }
                            });
                    return;
                }
                if ("uninstall_launched".equals(result.code)) {
                    // 已跳到双开空间取消双开页；回来时 onResume
                    // 刷新核实，另延迟刷新兜底并禁用快捷方式。
                    DiagLog.log("取消双开已发起，等待内部确认 pkg="
                            + pkg);
                    mainHandler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            refreshState();
                            if (pkg != null
                                    && !clonedPkgs.contains(pkg)) {
                                disableShortcuts(
                                        java.util.Collections
                                                .singletonList(
                                                        "clone_"
                                                                + pkg));
                            }
                        }
                    }, 4000);
                    return;
                }
                if ("uninstall_launch_failed".equals(result.code)) {
                    ui.confirm("取消双开没打开",
                            result.message,
                            "复制日志", false,
                            new Ui.MenuAction() {
                                @Override
                                public void run() {
                                    copyDiagLog();
                                }
                            });
                    return;
                }
                if ("delete_paused".equals(result.code)) {
                    showDeletePaused(result.message);
                    return;
                }
                if ("delete_launched".equals(result.code)) {
                    // 已跳到双开空间删除页；记录待删除，回来时
                    // refreshState 检测空间消失并清理状态。
                    mainPrefs().edit().putLong(
                            Proto.PREF_PENDING_DELETE_AT,
                            System.currentTimeMillis()).apply();
                    DiagLog.log("删除空间已发起，等待内部确认");
                    pollSpaceDeleted(0);
                    return;
                }
                if ("delete_launch_failed".equals(result.code)) {
                    showDeleteLaunchFailed(result.message);
                    return;
                }
                if (Proto.CODE_PAIR_CONFLICT.equals(result.code)) {
                    showPairConflict();
                }
                if ("fallback_sent".equals(result.code)
                        || "fallback_opened_internal".equals(result.code)) {
                    mainHandler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            refreshState();
                        }
                    }, 1500);
                    return;
                }
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        refreshState();
                    }
                }, 600);
            }
        });
    }

    private void disableShortcuts(java.util.List<String> ids) {
        try {
            ShortcutManager sm = getSystemService(ShortcutManager.class);
            if (sm != null && !ids.isEmpty()) {
                sm.disableShortcuts(ids, "分身已取消双开");
            }
        } catch (Exception ignored) {
        }
    }

    private boolean pairConflictShown;

    /**
     * v2.6 配对冲突提示：每会话最多弹一次抽屉；点重新配对或
     * 取消后都不再重弹（旧版两边都把 shown 复位，刷新一回来
     * 就再弹，形成一直跳的循环）。后续入口是主页静态恢复卡。
     */
    private void showPairConflict() {
        pairConflict = true;
        if (pairConflictShown || isFinishing() || isDestroyed()
                || channel.isPairResetInFlight()) {
            return;
        }
        android.content.SharedPreferences prefs =
                getSharedPreferences(Proto.PREFS, MODE_PRIVATE);
        long last = prefs.getLong("pair_conflict_dismissed_ms", 0);
        if (System.currentTimeMillis() - last < 24L * 3600 * 1000) {
            DiagLog.log("配对提示 24 小时内已取消过，只显示恢复卡");
            return;
        }
        pairConflictShown = true;
        ui.confirm("通道需要重新配对",
                "日常版和双开空间内部的配对对不上了"
                        + "（卸载重装日常版后常见）。"
                        + "点「重新配对」，在弹出的内部页面点确认即可，"
                        + "分身和数据不受影响。取消后不会反复弹出，"
                        + "主页有恢复入口。",
                "重新配对", false, new Ui.MenuAction() {
                    @Override
                    public void run() {
                        // shown 保持 true：失败也不重弹抽屉，
                        // 改看主页恢复卡。
                        startPairReset();
                    }
                }, new Ui.MenuAction() {
                    @Override
                    public void run() {
                        DiagLog.log("配对提示已取消 "
                                + "reason=confirm_cancelled");
                        getSharedPreferences(Proto.PREFS, MODE_PRIVATE)
                                .edit().putLong(
                                        "pair_conflict_dismissed_ms",
                                        System.currentTimeMillis())
                                .apply();
                        render();
                    }
                });
    }

    /** 发起重新配对并处理结果（成功刷新，失败只更新恢复卡）。 */
    private void startPairReset() {
        channel.requestPairReset(new Channel.Callback() {
            @Override
            public void onResult(Helper.Result result) {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                Toast.makeText(MainActivity.this, result.message,
                        Toast.LENGTH_LONG).show();
                if (result.ok) {
                    pairConflict = false;
                    pairConflictShown = false;
                    channelFailed = false;
                    if (result.data != null) {
                        applyWorkList(result);
                        cloneStateKnown = true;
                    }
                    lastRefreshMs = 0;
                    refreshState();
                } else {
                    pairConflict = true;
                    render();
                }
            }
        });
        render();
    }

    /** v2.6 配对恢复卡：静态入口，失败两次后给系统移除兜底。 */
    private View buildPairRecoveryCard() {
        LinearLayout card = cardColumn();
        card.addView(ui.text("配对对不上，需要重新配对", 17, ui.text, true));
        int failures = channel.pairFailures();
        TextView body = ui.text(
                "日常版和双开空间内部的配对对不上了"
                        + "（卸载重装日常版后常见），分身和数据都在。"
                        + "点「重新配对」，在内部页面点确认即可。"
                        + (failures > 0
                                ? "已失败 " + failures + " 次，"
                                        + "不会自动反复重试。"
                                : ""),
                14, ui.subText, false);
        body.setPadding(0, ui.dp(8), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        card.addView(body);
        Button repair = ui.primaryButton(
                channel.isPairResetInFlight()
                        ? "重新配对进行中…" : "重新配对");
        repair.setEnabled(!channel.isPairResetInFlight());
        repair.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startPairReset();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(14);
        card.addView(repair, lp);
        Button internal = ui.secondaryButton("打开内部版重置配对");
        internal.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                channel.clearPairConflictCache();
                if (!Helper.launchOtherCopy(MainActivity.this)) {
                    Toast.makeText(MainActivity.this,
                            "请打开应用抽屉「工作」标签页里带角标的"
                                    + "「双开空间」，点「重置配对」",
                            Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(MainActivity.this,
                            "在内部版点「重置配对」，再回这里连接",
                            Toast.LENGTH_LONG).show();
                }
            }
        });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = ui.dp(10);
        card.addView(internal, lp2);
        Button copy = ui.secondaryButton("复制日志");
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyDiagLog();
            }
        });
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp3.topMargin = ui.dp(10);
        card.addView(copy, lp3);
        if (failures >= 2) {
            TextView warn = ui.text(
                    "多次失败的最后办法：到系统设置移除工作资料后"
                            + "重新创建。注意：这会删掉全部双开分身"
                            + "和它们的数据，原应用不受影响。",
                    13, ui.warning, false);
            warn.setPadding(0, ui.dp(12), 0, 0);
            warn.setLineSpacing(ui.dp(3), 1f);
            card.addView(warn);
            Button settings = ui.secondaryButton(
                    "打开系统设置移除工作资料");
            settings.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    ui.confirm("移除工作资料？",
                            "系统设置里移除后，全部双开分身和数据"
                                    + "会被删掉，不可恢复。原应用"
                                    + "不受影响。\n\nPixel：设置 → "
                                    + "密码、通行密钥和账号 → 顶部"
                                    + "移除工作资料。小米/HyperOS："
                                    + "设置里搜索「移除工作资料」。",
                            "打开系统设置", true, new Ui.MenuAction() {
                                @Override
                                public void run() {
                                    if (!Helper
                                            .openRemoveWorkProfileSettings(
                                                    MainActivity.this)) {
                                        Toast.makeText(
                                                MainActivity.this,
                                                "打不开系统设置，请手动打开"
                                                        + "设置搜索"
                                                        + "「移除工作资料」",
                                                Toast.LENGTH_LONG).show();
                                    }
                                }
                            });
                }
            });
            LinearLayout.LayoutParams lp4 =
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            lp4.topMargin = ui.dp(10);
            card.addView(settings, lp4);
        }
        return card;
    }

    /** 删除发起后轮询空间是否消失（最长约 60 秒）。 */
    private void pollSpaceDeleted(final int attempt) {
        if (attempt > 20 || isFinishing() || isDestroyed()) {
            return;
        }
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                boolean gone = !Helper.isInWorkProfile(
                        MainActivity.this)
                        && Helper.findWorkUser(MainActivity.this)
                                == null
                        && Helper.pausedWorkUserFresh(
                                MainActivity.this) == null;
                DiagLog.log("删除后检测 attempt=" + attempt
                        + " gone=" + gone);
                if (gone) {
                    lastRefreshMs = 0;
                    refreshState();
                } else {
                    pollSpaceDeleted(attempt + 1);
                }
            }
        }, 3000);
    }

    /** 暂停状态挡住删除：开启工作应用后继续删。 */
    /** 解除工作应用暂停（取消双开/删除前预检兜底）。 */
    private void unpauseWorkApps() {
        try {
            android.os.UserManager um =
                    (android.os.UserManager) getSystemService(
                            Context.USER_SERVICE);
            android.os.UserHandle paused =
                    Helper.pausedWorkUserFresh(this);
            if (um != null && paused != null) {
                DiagLog.log("开启工作应用（解除暂停）");
                um.requestQuietModeEnabled(false, paused);
            }
        } catch (Exception e) {
            DiagLog.log("开启工作应用失败: " + e.getMessage());
            Toast.makeText(this,
                    "开启失败，请在应用抽屉「工作」标签页"
                            + "点「取消暂停」",
                    Toast.LENGTH_LONG).show();
        }
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                lastRefreshMs = 0;
                refreshState();
            }
        }, 1500);
    }

    private void showDeletePaused(String message) {
        LinearLayout content = ui.column(22);
        content.addView(ui.text("工作应用已暂停", 19, ui.text, true));
        TextView body = ui.text(message
                + "\n\n点下面「开启工作应用」后会自动继续删除；"
                + "也可以到应用抽屉「工作」标签页点「取消暂停」，"
                + "再回来点删除。",
                15, ui.subText, false);
        body.setPadding(0, ui.dp(10), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        content.addView(body);
        final android.app.Dialog dialog = ui.sheet(content);
        Button open = ui.primaryButton("开启工作应用并继续删除");
        open.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                try {
                    android.os.UserManager um =
                            (android.os.UserManager) getSystemService(
                                    Context.USER_SERVICE);
                    android.os.UserHandle paused =
                            Helper.pausedWorkUserFresh(
                                    MainActivity.this);
                    if (um != null && paused != null) {
                        DiagLog.log("删除前开启工作应用"
                                + "（解除暂停）");
                        um.requestQuietModeEnabled(false, paused);
                    }
                } catch (Exception e) {
                    DiagLog.log("开启工作应用失败: "
                            + e.getMessage());
                    Toast.makeText(MainActivity.this,
                            "开启失败，请在应用抽屉「工作」标签页"
                                    + "点「取消暂停」",
                            Toast.LENGTH_LONG).show();
                }
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        lastRefreshMs = 0;
                        refreshState();
                        confirmDeleteSpace();
                    }
                }, 1500);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(20);
        content.addView(open, lp);
        Button copy = ui.secondaryButton("复制日志");
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyDiagLog();
            }
        });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = ui.dp(10);
        content.addView(copy, lp2);
        Button close = ui.secondaryButton("关闭");
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp3.topMargin = ui.dp(10);
        content.addView(close, lp3);
        dialog.show();
    }

    private void showDeleteLaunchFailed(String message) {
        LinearLayout content = ui.column(22);
        content.addView(ui.text("删除页打不开", 19, ui.text, true));
        TextView body = ui.text(message
                + "\n\n小米/HyperOS：打开设置，搜索「工作资料」"
                + "或「移除工作资料」。删除只清双开空间，"
                + "原应用不受影响，删完回这里即可重新创建。",
                15, ui.subText, false);
        body.setPadding(0, ui.dp(10), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        content.addView(body);
        final android.app.Dialog dialog = ui.sheet(content);
        Button retry = ui.primaryButton("重试删除");
        retry.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                DiagLog.log("用户重试删除双开空间");
                confirmDeleteSpace();
            }
        });
        LinearLayout.LayoutParams lp0 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp0.topMargin = ui.dp(20);
        content.addView(retry, lp0);
        Button settings = ui.secondaryButton("打开系统设置");
        settings.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                if (!Helper.openRemoveWorkProfileSettings(
                        MainActivity.this)) {
                    Toast.makeText(MainActivity.this,
                            "打不开系统设置，请手动打开设置 → "
                                    + "密码、通行密钥和账号，"
                                    + "点顶部「移除工作资料」",
                            Toast.LENGTH_LONG).show();
                }
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(10);
        content.addView(settings, lp);
        Button copy = ui.secondaryButton("复制日志");
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyDiagLog();
            }
        });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = ui.dp(10);
        content.addView(copy, lp2);
        Button close = ui.secondaryButton("关闭");
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp3.topMargin = ui.dp(10);
        content.addView(close, lp3);
        dialog.show();
    }

    private void confirmDeleteSpace() {
        boolean paused = Helper.pausedWorkUserFresh(this) != null;
        DiagLog.log("删除空间状态检查 clones=" + clonedPkgs.size()
                + " paused=" + paused
                + " pairConflict=" + pairConflict
                + " workExists=" + workExists);
        if (paused) {
            showDeletePaused("工作应用已暂停，暂停时删不掉"
                    + "双开空间。请先开启工作应用再删除。");
            return;
        }
        ui.confirm("删除整个双开空间？",
                "将删除 " + clonedPkgs.size()
                        + " 个分身和它们的数据，不可恢复。"
                        + "原应用和第一个账号不受影响。"
                        + "删之前请确认分身账号已退出或数据已备份。"
                        + (pairConflict
                                ? "配对对不上也不影响删除，"
                                        + "内部页确认两次即可。"
                                : ""),
                "我知道了，继续", true, new Ui.MenuAction() {
                    @Override
                    public void run() {
                        ui.confirm("再次确认",
                                "真的要删除吗？所有分身账号都会被清掉。",
                                "确认删除", true, new Ui.MenuAction() {
                                    @Override
                                    public void run() {
                                        runChannelOp(
                                                Proto.OP_DELETE_SPACE, null,
                                                "正在删除双开空间…");
                                    }
                                });
                    }
                });
    }

    // ---------------------------------------------------------------- 桌面快捷方式

    private void pinShortcut(AppItem item) {
        try {
            ShortcutManager sm = getSystemService(ShortcutManager.class);
            if (sm == null || !sm.isRequestPinShortcutSupported()) {
                Toast.makeText(this, "当前桌面不支持添加快捷方式，"
                        + "可以在桌面工作标签页里找带角标的分身",
                        Toast.LENGTH_LONG).show();
                return;
            }
            String token = java.util.UUID.randomUUID().toString();
            try {
                java.security.MessageDigest md =
                        java.security.MessageDigest.getInstance("SHA-256");
                byte[] raw = md.digest(token.getBytes("UTF-8"));
                StringBuilder sb = new StringBuilder();
                for (byte b : raw) {
                    sb.append(String.format(Locale.ROOT,
                            "%02x", b & 0xff));
                }
                getSharedPreferences(Proto.PREFS, MODE_PRIVATE).edit()
                        .putString("shortcut_" + item.pkg, sb.toString())
                        .apply();
            } catch (Exception ignored) {
            }
            Intent intent = new Intent(this, ShortcutActivity.class);
            intent.setAction(Intent.ACTION_VIEW);
            intent.putExtra(Proto.EXTRA_PACKAGE, item.pkg);
            intent.putExtra(Proto.EXTRA_SHORTCUT_TOKEN, token);
            ShortcutInfo.Builder builder = new ShortcutInfo.Builder(
                    this, "clone_" + item.pkg)
                    .setShortLabel(item.label + "分身")
                    .setLongLabel(item.label + "分身（双开空间）")
                    .setIntent(intent);
            Bitmap bitmap = drawableToBitmap(item.icon);
            if (bitmap != null) {
                builder.setIcon(Icon.createWithAdaptiveBitmap(bitmap));
            }
            boolean ok = sm.requestPinShortcut(builder.build(), null);
            DiagLog.log("添加桌面快捷方式 " + item.pkg + " ok=" + ok);
            Toast.makeText(this, ok
                    ? "已请求添加到桌面，请按桌面提示确认"
                    : "添加失败，可以在桌面工作标签页里找带角标的分身",
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            DiagLog.log("添加快捷方式失败: " + e.getMessage());
            Toast.makeText(this, "添加失败：" + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    private Bitmap drawableToBitmap(Drawable drawable) {
        if (drawable == null) {
            return null;
        }
        try {
            int size = ui.dp(108);
            Bitmap bitmap = Bitmap.createBitmap(size, size,
                    Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            android.graphics.Paint bgPaint = new android.graphics.Paint();
            bgPaint.setColor(Color.WHITE);
            canvas.drawRect(0, 0, size, size, bgPaint);
            Drawable copy = drawable.getConstantState() != null
                    ? drawable.getConstantState().newDrawable()
                    : drawable;
            int inset = ui.dp(18);
            copy.setBounds(inset, inset, size - inset, size - inset);
            copy.draw(canvas);
            // 右下角蓝色角标，与原应用区分（Pixel 桌面也看得清）。
            android.graphics.Paint badge = new android.graphics.Paint();
            badge.setAntiAlias(true);
            badge.setColor(ui.accent);
            float r = ui.dp(13);
            canvas.drawCircle(size - inset, size - inset, r, badge);
            badge.setColor(Color.WHITE);
            badge.setTextSize(ui.dp(15));
            badge.setTextAlign(android.graphics.Paint.Align.CENTER);
            badge.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            canvas.drawText("2", size - inset,
                    size - inset + ui.dp(5), badge);
            return bitmap;
        } catch (Exception e) {
            return null;
        }
    }
}
