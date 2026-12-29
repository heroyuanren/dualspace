package com.yibo.dualspace;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.admin.DevicePolicyManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.CrossProfileApps;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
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

/**
 * 双开空间主界面，两种形态：
 * - 个人空间：创建双开空间（工作资料）、查看哪些应用已双开、点开分身或发起双开。
 * - 双开空间（带公文包角标的那份）：选择要双开的应用，管理分身的冻结/卸载。
 */
public class MainActivity extends Activity {
    private static final String TAG = "DualSpace";

    private static final int COLOR_BG = Color.rgb(22, 24, 31);
    private static final int COLOR_CARD = Color.rgb(35, 38, 48);
    private static final int COLOR_TEXT = Color.rgb(240, 242, 247);
    private static final int COLOR_SUB = Color.rgb(160, 166, 180);
    private static final int COLOR_ACCENT = Color.rgb(92, 124, 250);
    private static final int COLOR_GREEN = Color.rgb(46, 160, 90);
    private static final int COLOR_ORANGE = Color.rgb(214, 130, 40);
    private static final int COLOR_RED = Color.rgb(196, 60, 60);

    private boolean workMode;
    private boolean foreignManagedProfile;
    private UserHandle workUser;      // 个人空间视角下，我们的双开空间用户
    private boolean otherProfileExists;

    private TextView statusView;
    private Button primaryButton;
    private Button crossProfileButton;
    private Button deleteButton;
    private EditText searchView;
    private ListView listView;
    private AppAdapter adapter;

    private final List<AppItem> allApps = new ArrayList<AppItem>();
    private final List<AppItem> shownApps = new ArrayList<AppItem>();
    private final Map<String, Drawable> iconCache = new HashMap<String, Drawable>();

    private static final class AppItem {
        String packageName;
        String label;
        boolean cloned;       // 已装入双开空间
        boolean hidden;       // 分身已被冻结（仅双开空间内可知）
        boolean systemApp;
        Drawable icon;        // 可能为空，显示时再加载
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        workMode = Helper.isInWorkProfile(this);
        foreignManagedProfile = !workMode && isManagedProfile();
        // v2 核心修复：个人空间禁用 CloneActivity、双开空间启用它
        // （组件状态按资料分别存储），跨空间请求不再弹选择框、不会落错空间。
        Helper.syncCloneActivityState(this);
        if (workMode) {
            // 兜底：确保跨空间通道存在（创建完成时已设置，重复设置无害）。
            Helper.setupCrossProfileChannel(this);
        }
        setContentView(buildUi());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private boolean isManagedProfile() {
        if (Build.VERSION.SDK_INT >= 30) {
            UserManager um = (UserManager) getSystemService(Context.USER_SERVICE);
            return um != null && um.isManagedProfile();
        }
        return false;
    }

    // ---------------------------------------------------------------- UI 搭建

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private TextView text(String s, int sizeSp, int color) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(sizeSp);
        tv.setTextColor(color);
        return tv;
    }

    private Button button(String label, int bgColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setBackground(rounded(bgColor, 10));
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        return b;
    }

    /** 应用行右侧的小操作按钮（双开/打开/解冻/取消），不抢 ListView 的行点击焦点。 */
    private Button rowButton() {
        Button b = new Button(this);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        b.setAllCaps(false);
        b.setFocusable(false);
        b.setFocusableInTouchMode(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        return b;
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG);
        root.setPadding(dp(16), dp(20), dp(16), dp(12));

        // 标题带版本号，方便从截图确认手机上跑的是哪一版。
        TextView title = text(workMode ? "双开空间 · 分身管理 v1.4" : "双开空间 v1.4",
                24, COLOR_TEXT);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView subtitle = text(
                workMode ? "你正在双开空间里（带公文包角标的那份）"
                        : "把应用再开一份，账号数据互不干扰",
                13, COLOR_SUB);
        subtitle.setPadding(0, dp(4), 0, dp(14));
        root.addView(subtitle);

        statusView = text("", 14, COLOR_TEXT);
        statusView.setBackground(rounded(COLOR_CARD, 12));
        statusView.setPadding(dp(14), dp(12), dp(14), dp(12));
        statusView.setLineSpacing(0, 1.25f);
        root.addView(statusView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout buttonRow = new LinearLayout(this);
        buttonRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonRow.setPadding(0, dp(12), 0, dp(12));

        primaryButton = button("创建双开空间", COLOR_ACCENT);
        primaryButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onPrimaryClicked();
            }
        });
        LinearLayout.LayoutParams primaryParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        primaryParams.rightMargin = dp(10);
        buttonRow.addView(primaryButton, primaryParams);

        Button refreshButton = button("刷新", COLOR_CARD);
        refreshButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refresh();
                Toast.makeText(MainActivity.this, "已刷新", Toast.LENGTH_SHORT).show();
            }
        });
        buttonRow.addView(refreshButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(buttonRow);

        // v1.4：仅当系统允许申请、且当前还不能跨资料交互时才显示（见
        // updateStatus）。点它走系统授权页，授权后个人版可直达双开空间；
        // 不在每次点「双开」时静默弹授权。
        crossProfileButton = button("授权跨空间操作（让个人版直达双开空间）", COLOR_ORANGE);
        crossProfileButton.setVisibility(View.GONE);
        crossProfileButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestCrossProfileConsent();
            }
        });
        LinearLayout.LayoutParams crossParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crossParams.bottomMargin = dp(12);
        root.addView(crossProfileButton, crossParams);

        searchView = new EditText(this);
        searchView.setHint("搜索应用…");
        searchView.setHintTextColor(COLOR_SUB);
        searchView.setTextColor(COLOR_TEXT);
        searchView.setSingleLine(true);
        searchView.setBackground(rounded(COLOR_CARD, 10));
        searchView.setPadding(dp(14), dp(10), dp(14), dp(10));
        searchView.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                applyFilter();
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        root.addView(searchView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        listView = new ListView(this);
        listView.setDivider(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        listView.setDividerHeight(dp(8));
        listView.setPadding(0, dp(8), 0, 0);
        adapter = new AppAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < shownApps.size()) {
                    onAppClicked(shownApps.get(position));
                }
            }
        });
        listView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view,
                                           int position, long id) {
                if (position >= 0 && position < shownApps.size()) {
                    onAppLongClicked(shownApps.get(position));
                    return true;
                }
                return false;
            }
        });
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        deleteButton = button("删除整个双开空间", COLOR_RED);
        // 可见性在 updateStatus 里按状态决定（个人空间建好后也显示）。
        deleteButton.setVisibility(View.GONE);
        deleteButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (workMode) {
                    confirmDeleteProfile();
                } else {
                    // 个人空间：把删除请求发到双开空间里，由那边两次确认后执行。
                    sendCrossRequest(Helper.OP_DELETE_SPACE, null);
                }
            }
        });
        LinearLayout.LayoutParams deleteParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        deleteParams.topMargin = dp(10);
        root.addView(deleteButton, deleteParams);

        return root;
    }

    // ---------------------------------------------------------------- 状态刷新

    private void refresh() {
        detectWorkProfile();
        updateStatus();
        loadApps();
        applyFilter();
    }

    /** 个人空间视角：找出我们的双开空间用户（里面装有本应用的那个资料）。 */
    private void detectWorkProfile() {
        workUser = null;
        otherProfileExists = false;
        if (workMode) {
            return;
        }
        try {
            LauncherApps la = (LauncherApps) getSystemService(Context.LAUNCHER_APPS_SERVICE);
            if (la == null) {
                return;
            }
            UserHandle mine = Process.myUserHandle();
            for (UserHandle profile : la.getProfiles()) {
                if (profile.equals(mine)) {
                    continue;
                }
                otherProfileExists = true;
                try {
                    if (!la.getActivityList(getPackageName(), profile).isEmpty()) {
                        workUser = profile;
                    }
                } catch (Exception ignored) {
                    // 查不到就当不是我们的
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "detectWorkProfile failed", e);
        }
    }

    private void updateStatus() {
        if (foreignManagedProfile) {
            statusView.setText("这份「双开空间」运行在别人的工作资料里（比如公司下发的），"
                    + "它不是这个资料的管理者，无法用来双开。\n请回到个人空间打开「双开空间」。");
            primaryButton.setVisibility(View.GONE);
            crossProfileButton.setVisibility(View.GONE);
            deleteButton.setVisibility(View.GONE);
            return;
        }
        if (workMode) {
            statusView.setText("你正在双开空间的管理版里。"
                    + "点应用右侧的绿色「双开」按钮即可双开；"
                    + "已双开的应用点右侧「打开」打开分身、点「取消」取消双开，"
                    + "点应用行还可以冻结/解冻分身。\n"
                    + "冻结后分身图标会消失、通知停止，解冻即可恢复，数据不丢。");
            primaryButton.setVisibility(View.GONE);
            crossProfileButton.setVisibility(View.GONE);
            deleteButton.setVisibility(View.VISIBLE);
            return;
        }
        primaryButton.setVisibility(View.VISIBLE);
        crossProfileButton.setVisibility(View.GONE);
        if (workUser != null) {
            statusView.setText("双开空间已就绪 ✓\n"
                    + "首次使用（或刚更新版本）请先点上方「打开双开空间管理版」"
                    + "打开一次，激活双开通道，之后在个人版点「双开」即可。\n"
                    + "点应用右侧的绿色「双开」按钮即可双开（会在双开空间里弹确认框）；"
                    + "已双开的应用点右侧「打开」打开分身、点「取消」取消双开，"
                    + "点应用行还可以冻结分身。\n"
                    + "也可以打开桌面工作标签页里带公文包角标的「双开空间」，"
                    + "在里面直接选应用双开/取消。");
            primaryButton.setText("打开双开空间管理版");
            primaryButton.setEnabled(true);
            primaryButton.setBackground(rounded(COLOR_ACCENT, 10));
            deleteButton.setVisibility(View.VISIBLE);
            // 管理版打开过并完成 setCrossProfilePackages 授权后，
            // canInteractAcrossProfiles() 为 true，此按钮自动隐藏；
            // 还没授权时给用户一个显式的一次性授权入口。
            if (needsCrossProfileConsent()) {
                crossProfileButton.setVisibility(View.VISIBLE);
            }
        } else if (otherProfileExists) {
            statusView.setText("检测到设备上已有另一个资料（可能是其他双开软件、公司工作资料，"
                    + "或小米自带的应用双开）。\n"
                    + "安卓每台设备只能有一个工作资料：如果已有工作资料，必须先删除它才能创建双开空间，"
                    + "删除会清空那个资料里的全部应用数据。");
            primaryButton.setText("创建双开空间");
            primaryButton.setEnabled(true);
            primaryButton.setBackground(rounded(COLOR_ACCENT, 10));
            deleteButton.setVisibility(View.GONE);
        } else {
            statusView.setText("尚未创建双开空间。\n"
                    + "创建后，桌面/应用抽屉里会出现带公文包角标的分身应用，"
                    + "与原应用账号、数据完全分开。\n"
                    + "注意：安卓每台设备只能有一个工作资料；小米自带「应用双开」与本应用原理不同，"
                    + "如遇冲突请先关闭自带双开里对应的应用。");
            primaryButton.setText("创建双开空间");
            primaryButton.setEnabled(true);
            primaryButton.setBackground(rounded(COLOR_ACCENT, 10));
            deleteButton.setVisibility(View.GONE);
        }
    }

    // ---------------------------------------------------------------- 应用列表

    private void loadApps() {
        allApps.clear();
        if (foreignManagedProfile) {
            return;
        }
        try {
            if (workMode) {
                loadAppsForWorkProfile();
            } else {
                loadAppsForPersonalProfile();
            }
        } catch (Exception e) {
            Log.w(TAG, "loadApps failed", e);
            Toast.makeText(this, "读取应用列表失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
        final Collator collator = Collator.getInstance(Locale.CHINA);
        Collections.sort(allApps, new Comparator<AppItem>() {
            @Override
            public int compare(AppItem a, AppItem b) {
                if (a.cloned != b.cloned) {
                    return a.cloned ? -1 : 1;
                }
                return collator.compare(a.label, b.label);
            }
        });
    }

    private void loadAppsForPersonalProfile() {
        PackageManager pm = getPackageManager();
        Intent launcherIntent = new Intent(Intent.ACTION_MAIN);
        launcherIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        LauncherApps la = (LauncherApps) getSystemService(Context.LAUNCHER_APPS_SERVICE);
        Set<String> seen = new HashSet<String>();
        for (ResolveInfo info : pm.queryIntentActivities(launcherIntent, 0)) {
            String pkg = info.activityInfo.packageName;
            if (pkg.equals(getPackageName()) || !seen.add(pkg)) {
                continue;
            }
            AppItem item = new AppItem();
            item.packageName = pkg;
            CharSequence label = info.loadLabel(pm);
            item.label = label != null ? label.toString() : pkg;
            item.systemApp = (info.activityInfo.applicationInfo.flags
                    & ApplicationInfo.FLAG_SYSTEM) != 0;
            item.cloned = false;
            if (workUser != null && la != null) {
                try {
                    item.cloned = !la.getActivityList(pkg, workUser).isEmpty();
                } catch (Exception ignored) {
                    item.cloned = false;
                }
            }
            allApps.add(item);
        }
    }

    private void loadAppsForWorkProfile() {
        PackageManager pm = getPackageManager();
        DevicePolicyManager dpm = Helper.dpm(this);
        Map<String, AppItem> byPackage = new HashMap<String, AppItem>();
        Set<String> launcherPackages = new HashSet<String>();

        // 1) 有桌面图标的应用（包括只装在个人空间、还没双开的）。
        Intent launcherIntent = new Intent(Intent.ACTION_MAIN);
        launcherIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        try {
            int flags = PackageManager.MATCH_UNINSTALLED_PACKAGES
                    | PackageManager.MATCH_DISABLED_COMPONENTS;
            for (ResolveInfo info : pm.queryIntentActivities(launcherIntent, flags)) {
                launcherPackages.add(info.activityInfo.packageName);
            }
        } catch (Exception e) {
            Log.w(TAG, "query launcher apps failed", e);
        }

        // 2) 通过 LauncherApps 枚举其他资料（个人空间）里的可启动应用，作为补充来源。
        try {
            LauncherApps la = (LauncherApps) getSystemService(Context.LAUNCHER_APPS_SERVICE);
            if (la != null) {
                UserHandle mine = Process.myUserHandle();
                int density = getResources().getDisplayMetrics().densityDpi;
                for (UserHandle profile : la.getProfiles()) {
                    if (profile.equals(mine)) {
                        continue;
                    }
                    try {
                        for (LauncherActivityInfo info : la.getActivityList(null, profile)) {
                            String pkg = info.getComponentName().getPackageName();
                            if (pkg.equals(getPackageName())) {
                                continue;
                            }
                            launcherPackages.add(pkg);
                            if (!byPackage.containsKey(pkg)) {
                                AppItem item = new AppItem();
                                item.packageName = pkg;
                                CharSequence label = info.getLabel();
                                item.label = label != null ? label.toString() : pkg;
                                try {
                                    item.icon = info.getIcon(density);
                                } catch (Exception ignored) {
                                    item.icon = null;
                                }
                                byPackage.put(pkg, item);
                            }
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "enumerate profile apps failed", e);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "LauncherApps enumeration failed", e);
        }

        // 3) 本空间已知的全部包：判断哪些已双开、哪些是系统应用、哪些被冻结。
        List<ApplicationInfo> installed;
        try {
            installed = pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES);
        } catch (Exception e) {
            installed = new ArrayList<ApplicationInfo>();
        }
        for (ApplicationInfo info : installed) {
            String pkg = info.packageName;
            if (pkg.equals(getPackageName())) {
                continue;
            }
            boolean installedHere = (info.flags & ApplicationInfo.FLAG_INSTALLED) != 0;
            boolean systemApp = (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            // 只列有桌面图标的，或已经双开的，避免把几百个系统组件全列出来。
            if (!installedHere && !launcherPackages.contains(pkg)) {
                continue;
            }
            AppItem item = byPackage.get(pkg);
            if (item == null) {
                item = new AppItem();
                item.packageName = pkg;
                CharSequence label = pm.getApplicationLabel(info);
                item.label = label != null ? label.toString() : pkg;
                byPackage.put(pkg, item);
            }
            item.systemApp = systemApp;
            item.cloned = installedHere;
            if (installedHere && dpm != null) {
                try {
                    item.hidden = dpm.isApplicationHidden(Helper.adminComponent(this), pkg);
                } catch (Exception ignored) {
                    item.hidden = false;
                }
            }
        }

        // 4) 补充来源里有、但本空间包列表里没有的（纯个人空间应用）。
        for (AppItem item : byPackage.values()) {
            if (!item.cloned) {
                item.cloned = Helper.isInstalledHere(this, item.packageName);
            }
            allApps.add(item);
        }
    }

    private void applyFilter() {
        shownApps.clear();
        String query = searchView != null && searchView.getText() != null
                ? searchView.getText().toString().trim().toLowerCase(Locale.ROOT) : "";
        for (AppItem item : allApps) {
            if (query.length() == 0
                    || item.label.toLowerCase(Locale.ROOT).contains(query)
                    || item.packageName.toLowerCase(Locale.ROOT).contains(query)) {
                shownApps.add(item);
            }
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    // ---------------------------------------------------------------- 点击处理

    private void onPrimaryClicked() {
        if (workMode || foreignManagedProfile) {
            return;
        }
        if (workUser != null) {
            if (!Helper.launchWorkManager(this)) {
                Toast.makeText(this,
                        "打不开管理版，请在桌面工作标签页里找带公文包角标的「双开空间」。",
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (otherProfileExists) {
            new AlertDialog.Builder(this)
                    .setTitle("已有其他资料")
                    .setMessage("设备上已存在另一个资料。如果它是工作资料（其他双开软件或公司下发），"
                            + "系统会拒绝再创建一个，你需要先在系统设置里删除旧的工作资料"
                            + "（会清空其中全部数据）再回来创建。\n\n"
                            + "如果它只是小米自带的应用双开，通常可以共存，可以直接尝试创建。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("仍然尝试创建", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            startProvisioning();
                        }
                    })
                    .show();
            return;
        }
        startProvisioning();
    }

    private void startProvisioning() {
        Intent intent = new Intent(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE);
        intent.putExtra(DevicePolicyManager.EXTRA_PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME,
                Helper.adminComponent(this));
        intent.putExtra(DevicePolicyManager.EXTRA_PROVISIONING_SKIP_ENCRYPTION, true);
        intent.putExtra(DevicePolicyManager.EXTRA_PROVISIONING_SKIP_EDUCATION_SCREENS, true);

        boolean resolvable = false;
        try {
            resolvable = getPackageManager().resolveActivity(
                    intent, PackageManager.MATCH_DEFAULT_ONLY) != null;
        } catch (Exception ignored) {
            resolvable = false;
        }
        if (!resolvable) {
            new AlertDialog.Builder(this)
                    .setTitle("可能不支持工作资料")
                    .setMessage("没有找到系统的工作资料创建入口，这台设备可能不支持工作资料，"
                            + "或被系统/厂商禁用了。\n\n可以仍然尝试一次；如果失败，"
                            + "请改用小米自带的应用双开。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("仍然尝试", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            launchProvisioning(intent);
                        }
                    })
                    .show();
            return;
        }
        launchProvisioning(intent);
    }

    private void launchProvisioning(Intent intent) {
        try {
            startActivity(intent);
            Toast.makeText(this, "按系统提示完成创建，完成后回到这里刷新。",
                    Toast.LENGTH_LONG).show();
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "这台设备不支持创建工作资料。", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "创建失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void onAppClicked(final AppItem item) {
        if (workMode) {
            showWorkActions(item);
            return;
        }
        if (workUser == null) {
            Toast.makeText(this, "先点上方“创建双开空间”，创建好后再双开应用。",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (item.cloned) {
            showPersonalCloneActions(item);
        } else {
            // 直接发跨空间请求，确认框在双开空间里弹（v2 不再有选择框步骤）。
            sendCrossRequest(Helper.OP_CLONE, item);
        }
    }

    /** 应用行右侧主按钮：未双开=「双开」，已双开=「打开」，已冻结=「解冻」。 */
    private void onRowActionClicked(final AppItem item) {
        if (workMode) {
            if (item.hidden) {
                setFrozen(item, false);
            } else if (item.cloned) {
                launchHere(item);
            } else {
                confirmCloneHere(item);
            }
            return;
        }
        if (workUser == null) {
            Toast.makeText(this, "先点上方“创建双开空间”，创建好后再双开应用。",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (item.cloned) {
            launchCloneFromPersonal(item);
        } else {
            sendCrossRequest(Helper.OP_CLONE, item);
        }
    }

    /** 应用行右侧「取消」按钮：取消双开（只卸载分身）。 */
    private void onRowCancelClicked(final AppItem item) {
        if (workMode) {
            confirmUninstall(item);
            return;
        }
        if (workUser == null) {
            Toast.makeText(this, "先点上方“创建双开空间”，创建好后再操作。",
                    Toast.LENGTH_LONG).show();
            return;
        }
        sendCrossRequest(Helper.OP_UNINSTALL, item);
    }

    /** 双开空间内点「双开」按钮：先确认（message+按钮的对话框，各 ROM 都正常），再克隆。 */
    private void confirmCloneHere(final AppItem item) {
        new AlertDialog.Builder(this)
                .setTitle("双开「" + item.label + "」？")
                .setMessage("将在双开空间里安装一份全新的「" + item.label
                        + "」（" + item.packageName + "）。\n"
                        + "账号和数据与原应用完全分开，不会复制原应用的数据。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认双开", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        Helper.CloneResult result =
                                Helper.clonePackage(MainActivity.this, item.packageName);
                        Toast.makeText(MainActivity.this, result.message,
                                Toast.LENGTH_LONG).show();
                        refresh();
                    }
                })
                .show();
    }

    private void onAppLongClicked(final AppItem item) {
        if (workMode) {
            showWorkActions(item);
            return;
        }
        if (workUser == null) {
            Toast.makeText(this, "先点上方“创建双开空间”，创建好后再双开应用。",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (item.cloned) {
            showPersonalCloneActions(item);
        } else {
            // 注意：不要同时 setMessage + setItems，部分 ROM（如 MIUI）上
            // 列表项会被 message 挤掉不显示（v1.2 修复“没有克隆选项”）。
            new AlertDialog.Builder(this)
                    .setTitle(item.label)
                    .setItems(new CharSequence[]{"双开此应用", "打开双开空间管理版"},
                            new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    if (which == 0) {
                                        sendCrossRequest(Helper.OP_CLONE, item);
                                    } else if (!Helper.launchWorkManager(MainActivity.this)) {
                                        Toast.makeText(MainActivity.this,
                                                "打不开管理版，请在桌面工作标签页里找带公文包角标的「双开空间」。",
                                                Toast.LENGTH_LONG).show();
                                    }
                                }
                            })
                    .setNegativeButton("取消", null)
                    .show();
        }
    }

    /** 个人空间点已双开应用：打开 / 冻结 / 取消双开，冻结与取消经跨空间请求到双开空间执行。 */
    private void showPersonalCloneActions(final AppItem item) {
        // 同上：setItems 的对话框不要再 setMessage，否则 MIUI 上选项可能不显示。
        new AlertDialog.Builder(this)
                .setTitle(item.label + "（已双开）")
                .setItems(new CharSequence[]{
                                "打开分身",
                                "冻结分身（隐藏图标、停通知）",
                                "取消双开（卸载分身）"},
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                if (which == 0) {
                                    launchCloneFromPersonal(item);
                                } else if (which == 1) {
                                    sendCrossRequest(Helper.OP_FREEZE, item);
                                } else {
                                    sendCrossRequest(Helper.OP_UNINSTALL, item);
                                }
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 向双开空间发送跨空间请求（v1.4 三段式，依次尝试）：
     * 1) CrossProfileApps 直达（API 30+）：显式组件 + 目标用户，
     *    绕开隐式 Intent 的跨空间解析；
     * 2) 隐式 Intent（自定义 action，不设 setPackage）：经
     *    addCrossProfileIntentFilter 转发。v1.3 及以前这里 setPackage
     *    限定了本包名，但跨空间解析返回的是系统的
     *    IntentForwarderActivity 跳板（不同包名），包名限定很可能把
     *    跳板过滤掉，导致真机一直 ActivityNotFound——v1.4 去掉。
     *    防冒充靠独一无二的 action + CloneActivity 里的确认框；
     * 3) 兜底：自动打开管理版（打开一次即注册过滤器并完成
     *    setCrossProfilePackages 授权），让用户在管理版里完成操作。
     * 发送前先同步组件状态：个人空间这份 CloneActivity 已禁用，
     * 隐式请求只能落到双开空间那份。组件启用状态按用户分别存储，
     * 个人空间禁用不影响双开空间那份（那边显式启用），所以第 1 段
     * 以双开空间用户为目标拉起 CloneActivity 不受个人空间禁用影响。
     */
    private void sendCrossRequest(String op, AppItem item) {
        Helper.syncCloneActivityState(this);
        if (tryCrossProfileApps(op, item)) {
            return;
        }
        Intent intent = new Intent(Helper.ACTION_CLONE);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        // 不要 setPackage：见上方说明，会过滤掉系统跨空间跳板。
        intent.putExtra(Helper.EXTRA_OP, op);
        if (item != null) {
            intent.putExtra(Helper.EXTRA_PACKAGE, item.packageName);
        }
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            // 通道过滤器/授权要在双开空间那份应用运行过才会注册
            // （更新 APK 后工作版还没被打开过时就会走到这里）。
            // 自动打开管理版：打开一次即完成注册激活，顺便让用户
            // 直接在管理版里完成本次操作。
            if (Helper.launchWorkManager(this)) {
                Toast.makeText(this,
                        Helper.OP_CLONE.equals(op)
                                ? "通道未激活，已为你打开管理版，请在管理版里点该应用的"
                                        + "「双开」；激活后个人版也能直接双开。"
                                : "通道未激活，已为你打开管理版，请在管理版里完成本次"
                                        + "操作；激活后个人版也能直接操作。",
                        Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this,
                        "无法把请求发到双开空间。请打开桌面工作标签页里带公文包角标的"
                                + "「双开空间」打开一次激活通道，或直接在里面操作。",
                        Toast.LENGTH_LONG).show();
            }
        } catch (Exception e) {
            Toast.makeText(this, "操作失败：" + e.getMessage()
                    + "。也可以打开带公文包角标的「双开空间」在里面操作。",
                    Toast.LENGTH_LONG).show();
        }
    }

    /**
     * v1.4 直达路径：CrossProfileApps.startActivity 把显式 Intent
     * 直接送到双开空间用户下的 CloneActivity（带 op/包名 extras）。
     * 前提：清单里 crossProfile=true + INTERACT_ACROSS_PROFILES 权限，
     * 且资料所有者已 setCrossProfilePackages 把本包加入名单（管理版
     * 打开一次即完成），或用户已通过系统授权页同意。任一条件不满足
     * 就返回 false，落到隐式 Intent 路径；不在这里弹授权页。
     */
    private boolean tryCrossProfileApps(String op, AppItem item) {
        if (Build.VERSION.SDK_INT < 30) {
            return false;
        }
        try {
            UserHandle target = workUser != null ? workUser : Helper.findWorkUser(this);
            if (target == null) {
                return false;
            }
            CrossProfileApps cpa = getSystemService(CrossProfileApps.class);
            if (cpa == null || !cpa.getTargetUserProfiles().contains(target)) {
                return false;
            }
            Intent intent = new Intent(Helper.ACTION_CLONE);
            intent.setComponent(new ComponentName(
                    getPackageName(), CloneActivity.class.getName()));
            intent.putExtra(Helper.EXTRA_OP, op);
            if (item != null) {
                intent.putExtra(Helper.EXTRA_PACKAGE, item.packageName);
            }
            cpa.startActivity(intent, target, this);
            return true;
        } catch (Exception e) {
            // SecurityException（未授权）等都落到下一段路径。
            Log.w(TAG, "CrossProfileApps startActivity failed", e);
            return false;
        }
    }

    /** 是否需要显示「授权跨空间操作」按钮（API 30+，可申请但尚未授权）。 */
    private boolean needsCrossProfileConsent() {
        if (Build.VERSION.SDK_INT < 30) {
            return false;
        }
        try {
            CrossProfileApps cpa = getSystemService(CrossProfileApps.class);
            return cpa != null
                    && cpa.canRequestInteractAcrossProfiles()
                    && !cpa.canInteractAcrossProfiles();
        } catch (Exception e) {
            return false;
        }
    }

    /** 打开系统跨资料交互授权页（用户点按钮才触发，一次性）。 */
    private void requestCrossProfileConsent() {
        if (Build.VERSION.SDK_INT < 30) {
            return;
        }
        try {
            CrossProfileApps cpa = getSystemService(CrossProfileApps.class);
            if (cpa == null) {
                throw new IllegalStateException("系统服务不可用");
            }
            startActivity(cpa.createRequestInteractAcrossProfilesIntent());
            Toast.makeText(this, "在系统页面同意后，回到这里点「刷新」，"
                    + "个人版即可直达双开空间。", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "打不开系统授权页：" + e.getMessage()
                    + "。请改用顶部「打开双开空间管理版」打开一次激活，"
                    + "或直接在管理版里操作。", Toast.LENGTH_LONG).show();
        }
    }

    private void launchCloneFromPersonal(AppItem item) {
        try {
            LauncherApps la = (LauncherApps) getSystemService(Context.LAUNCHER_APPS_SERVICE);
            List<LauncherActivityInfo> activities =
                    la != null ? la.getActivityList(item.packageName, workUser) : null;
            if (activities == null || activities.isEmpty()) {
                Toast.makeText(this, "找不到分身入口，可能分身被冻结了。"
                        + "请打开带公文包角标的「双开空间」检查。", Toast.LENGTH_LONG).show();
                refresh();
                return;
            }
            ComponentName component = activities.get(0).getComponentName();
            la.startMainActivity(component, workUser, null, null);
        } catch (Exception e) {
            Toast.makeText(this, "打开分身失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void showWorkActions(final AppItem item) {
        final List<String> actions = new ArrayList<String>();
        if (!item.cloned) {
            actions.add("双开此应用");
        } else if (item.hidden) {
            actions.add("解冻分身");
            actions.add("取消双开（卸载分身）");
        } else {
            actions.add("打开分身");
            actions.add("冻结分身（隐藏图标、停通知）");
            actions.add("取消双开（卸载分身）");
        }
        String title = item.label + (item.systemApp ? "（系统应用）" : "");
        // 同上：setItems 的对话框不要再 setMessage，否则 MIUI 上选项可能不显示。
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(actions.toArray(new CharSequence[actions.size()]),
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                String action = actions.get(which);
                                if ("双开此应用".equals(action)) {
                                    Helper.CloneResult result =
                                            Helper.clonePackage(MainActivity.this, item.packageName);
                                    Toast.makeText(MainActivity.this, result.message,
                                            Toast.LENGTH_LONG).show();
                                    refresh();
                                } else if ("打开分身".equals(action)) {
                                    launchHere(item);
                                } else if (action.startsWith("冻结")) {
                                    setFrozen(item, true);
                                } else if ("解冻分身".equals(action)) {
                                    setFrozen(item, false);
                                } else if (action.startsWith("取消双开")) {
                                    confirmUninstall(item);
                                }
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void launchHere(AppItem item) {
        try {
            Intent intent = getPackageManager().getLaunchIntentForPackage(item.packageName);
            if (intent == null) {
                Toast.makeText(this, "这个分身没有可打开的界面。", Toast.LENGTH_LONG).show();
                return;
            }
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "打开分身失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void setFrozen(AppItem item, boolean freeze) {
        try {
            DevicePolicyManager dpm = Helper.dpm(this);
            boolean ok = dpm != null && dpm.setApplicationHidden(
                    Helper.adminComponent(this), item.packageName, freeze);
            Toast.makeText(this,
                    ok ? (freeze ? "已冻结「" + item.label + "」分身。"
                            : "已解冻「" + item.label + "」分身。")
                            : "操作失败，这个应用可能不允许冻结/解冻。",
                    Toast.LENGTH_LONG).show();
        } catch (SecurityException e) {
            Toast.makeText(this, "没有权限冻结/解冻这个应用。", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "操作失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
        refresh();
    }

    private void confirmUninstall(final AppItem item) {
        new AlertDialog.Builder(this)
                .setTitle("取消双开「" + item.label + "」？")
                .setMessage("只会删除双开空间里的这一份及其数据，个人空间的原应用不受影响。")
                .setNegativeButton("取消", null)
                .setPositiveButton("取消双开（卸载分身）", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        try {
                            Intent intent = new Intent(Intent.ACTION_DELETE,
                                    Uri.parse("package:" + item.packageName));
                            startActivity(intent);
                        } catch (Exception e) {
                            Toast.makeText(MainActivity.this,
                                    "无法打开卸载界面：" + e.getMessage(),
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                })
                .show();
    }

    private void confirmDeleteProfile() {
        new AlertDialog.Builder(this)
                .setTitle("删除整个双开空间？")
                .setMessage("将删除双开空间（工作资料）以及里面全部的分身应用和它们的数据，"
                        + "此操作不可恢复。\n\n个人空间的原应用和数据不受影响。")
                .setNegativeButton("取消", null)
                .setPositiveButton("我知道了，继续", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("再次确认")
                                .setMessage("真的要删除整个双开空间吗？所有分身账号都会被清掉。")
                                .setNegativeButton("不删了", null)
                                .setPositiveButton("确认删除", new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface d, int w) {
                                        deleteProfile();
                                    }
                                })
                                .show();
                    }
                })
                .show();
    }

    private void deleteProfile() {
        try {
            DevicePolicyManager dpm = Helper.dpm(this);
            if (dpm == null) {
                Toast.makeText(this, "无法删除：系统服务不可用。", Toast.LENGTH_LONG).show();
                return;
            }
            // 对资料所有者调用 wipeData，只会移除这个工作资料，不会恢复出厂设置。
            dpm.wipeData(0);
        } catch (SecurityException e) {
            Toast.makeText(this, "没有权限删除。请到系统设置里移除工作资料。",
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "删除失败：" + e.getMessage()
                    + "。请到系统设置里移除工作资料。", Toast.LENGTH_LONG).show();
        }
    }

    // ---------------------------------------------------------------- 列表适配器

    private Drawable iconFor(AppItem item) {
        if (item.icon != null) {
            return item.icon;
        }
        Drawable cached = iconCache.get(item.packageName);
        if (cached != null) {
            return cached;
        }
        try {
            Drawable icon = getPackageManager().getApplicationIcon(item.packageName);
            iconCache.put(item.packageName, icon);
            return icon;
        } catch (Exception e) {
            return getApplicationInfo().loadIcon(getPackageManager());
        }
    }

    private final class AppAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return shownApps.size();
        }

        @Override
        public Object getItem(int position) {
            return shownApps.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            ImageView iconView;
            TextView labelView;
            TextView packageView;
            TextView badgeView;
            Button actionButton;
            Button cancelButton;
            if (convertView instanceof LinearLayout
                    && convertView.getTag() instanceof Object[]
                    && ((Object[]) convertView.getTag()).length == 6) {
                row = (LinearLayout) convertView;
                Object[] holder = (Object[]) convertView.getTag();
                iconView = (ImageView) holder[0];
                labelView = (TextView) holder[1];
                packageView = (TextView) holder[2];
                badgeView = (TextView) holder[3];
                actionButton = (Button) holder[4];
                cancelButton = (Button) holder[5];
            } else {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(rounded(COLOR_CARD, 12));
                row.setPadding(dp(12), dp(10), dp(12), dp(10));
                row.setLayoutParams(new AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));

                iconView = new ImageView(MainActivity.this);
                row.addView(iconView, new LinearLayout.LayoutParams(dp(44), dp(44)));

                LinearLayout texts = new LinearLayout(MainActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                texts.setPadding(dp(12), 0, dp(8), 0);
                labelView = text("", 16, COLOR_TEXT);
                labelView.setSingleLine(true);
                labelView.setEllipsize(android.text.TextUtils.TruncateAt.END);
                packageView = text("", 11, COLOR_SUB);
                packageView.setSingleLine(true);
                packageView.setEllipsize(android.text.TextUtils.TruncateAt.END);
                texts.addView(labelView);
                texts.addView(packageView);
                row.addView(texts, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                // 右侧：状态徽标 + 明确的操作按钮（双开/打开/解冻，及取消）。
                LinearLayout right = new LinearLayout(MainActivity.this);
                right.setOrientation(LinearLayout.VERTICAL);
                right.setGravity(Gravity.CENTER_HORIZONTAL);

                badgeView = text("", 12, Color.WHITE);
                badgeView.setGravity(Gravity.CENTER);
                badgeView.setPadding(dp(10), dp(4), dp(10), dp(4));
                right.addView(badgeView, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));

                LinearLayout actionRow = new LinearLayout(MainActivity.this);
                actionRow.setOrientation(LinearLayout.HORIZONTAL);
                actionRow.setGravity(Gravity.CENTER);
                actionRow.setPadding(0, dp(6), 0, 0);

                actionButton = rowButton();
                actionRow.addView(actionButton, new LinearLayout.LayoutParams(
                        dp(68), dp(40)));

                cancelButton = rowButton();
                cancelButton.setText("取消");
                cancelButton.setBackground(rounded(COLOR_RED, 10));
                LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(
                        dp(56), dp(40));
                cancelParams.leftMargin = dp(6);
                actionRow.addView(cancelButton, cancelParams);

                right.addView(actionRow, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
                row.addView(right, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));

                row.setTag(new Object[]{iconView, labelView, packageView,
                        badgeView, actionButton, cancelButton});
            }

            final AppItem item = shownApps.get(position);
            iconView.setImageDrawable(iconFor(item));
            labelView.setText(item.label);
            packageView.setText(item.packageName);
            if (item.hidden) {
                badgeView.setText("已冻结");
                badgeView.setBackground(rounded(COLOR_ORANGE, 20));
                actionButton.setText("解冻");
                actionButton.setBackground(rounded(COLOR_ORANGE, 10));
            } else if (item.cloned) {
                badgeView.setText("已双开");
                badgeView.setBackground(rounded(COLOR_GREEN, 20));
                actionButton.setText("打开");
                actionButton.setBackground(rounded(COLOR_ACCENT, 10));
            } else {
                badgeView.setText("未双开");
                badgeView.setBackground(rounded(Color.rgb(80, 86, 100), 20));
                actionButton.setText("双开");
                actionButton.setBackground(rounded(COLOR_GREEN, 10));
            }
            cancelButton.setVisibility(item.cloned ? View.VISIBLE : View.GONE);
            // 每次 getView 都重绑监听，避免行回收后点到旧应用；
            // 按钮自己消费点击，不会触发 ListView 的行点击。
            actionButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onRowActionClicked(item);
                }
            });
            cancelButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onRowCancelClicked(item);
                }
            });
            return row;
        }
    }
}
