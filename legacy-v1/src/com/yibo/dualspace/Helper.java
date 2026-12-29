package com.yibo.dualspace;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;
import android.os.UserHandle;
import android.util.Log;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 双开空间的共享逻辑：管理员组件、跨空间通道、克隆应用。 */
public final class Helper {
    private static final String TAG = "DualSpace";

    public static final String ACTION_CLONE = "com.yibo.dualspace.action.CLONE";
    public static final String EXTRA_PACKAGE = "package";
    /** 跨空间请求要执行的操作，见 OP_* 常量；缺省为 OP_CLONE。 */
    public static final String EXTRA_OP = "op";
    public static final String OP_CLONE = "clone";
    public static final String OP_FREEZE = "freeze";
    public static final String OP_UNFREEZE = "unfreeze";
    public static final String OP_UNINSTALL = "uninstall";
    public static final String OP_DELETE_SPACE = "delete_space";
    public static final String PROFILE_NAME = "双开";

    private Helper() {
    }

    public static ComponentName adminComponent(Context context) {
        return new ComponentName(context, AdminReceiver.class);
    }

    public static DevicePolicyManager dpm(Context context) {
        return (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
    }

    /** 当前这份应用是否运行在双开空间（工作资料）里、且是资料所有者。 */
    public static boolean isInWorkProfile(Context context) {
        DevicePolicyManager dpm = dpm(context);
        return dpm != null && dpm.isProfileOwnerApp(context.getPackageName());
    }

    /**
     * 打开跨空间通道：允许个人空间向双开空间发送“双开某应用”的请求。
     * 只应在双开空间（资料所有者）里调用，重复调用无害。
     *
     * 标志位命名很反直觉（v4 修复的关键）：个人空间（parent）→ 双开空间
     * （managed）的转发对应 FLAG_MANAGED_CAN_ACCESS_PARENT；反方向才是
     * FLAG_PARENT_CAN_ACCESS_MANAGED。v1~v3 只注册了后者，所以个人版
     * 发出的请求永远进不了双开空间（v1 选择框只有个人版，v2/v3 禁用
     * 个人版 CloneActivity 后直接 ActivityNotFound）。这里两个方向都注册。
     */
    public static void setupCrossProfileChannel(Context context) {
        try {
            DevicePolicyManager dpm = dpm(context);
            if (dpm == null || !dpm.isProfileOwnerApp(context.getPackageName())) {
                return;
            }
            IntentFilter filter = new IntentFilter(ACTION_CLONE);
            filter.addCategory(Intent.CATEGORY_DEFAULT);
            dpm.addCrossProfileIntentFilter(adminComponent(context), filter,
                    DevicePolicyManager.FLAG_MANAGED_CAN_ACCESS_PARENT
                            | DevicePolicyManager.FLAG_PARENT_CAN_ACCESS_MANAGED);
        } catch (Exception e) {
            Log.w(TAG, "setupCrossProfileChannel failed", e);
        }
        // v1.4 直达路径授权（API 30+）：作为资料所有者，把本应用加入
        // 可跨资料交互的包名单，个人版即可用 CrossProfileApps 直接在
        // 双开空间里拉起 CloneActivity，绕开隐式 Intent 的跨空间解析
        // （真机上隐式路径一直 ActivityNotFound，疑似 setPackage 把系统
        // 的 IntentForwarderActivity 跳板过滤掉了）。保留名单里已有的
        // 其他包，只追加自己；重复调用无害。
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                DevicePolicyManager dpm = dpm(context);
                if (dpm == null || !dpm.isProfileOwnerApp(context.getPackageName())) {
                    return;
                }
                Set<String> packages = new HashSet<String>();
                try {
                    Set<String> existing =
                            dpm.getCrossProfilePackages(adminComponent(context));
                    if (existing != null) {
                        packages.addAll(existing);
                    }
                } catch (Exception ignored) {
                    // 读不到旧名单就只写自己
                }
                if (packages.add(context.getPackageName())) {
                    dpm.setCrossProfilePackages(adminComponent(context), packages);
                }
            } catch (Exception e) {
                Log.w(TAG, "setCrossProfilePackages failed", e);
            }
        }
    }

    /**
     * 同步 CloneActivity 的启用状态，消除跨空间 Intent 的选择框歧义（v2 核心修复）。
     *
     * 组件启用状态是按用户（资料）分别存储的：个人空间把 CloneActivity 禁用后，
     * 个人空间发出的 CLONE Intent 在本空间找不到可解析的组件，只能经跨空间
     * Intent 过滤器落到双开空间里那份（保持启用）；反之工作版显式启用自己那份，
     * 即使新建资料时状态被复制/默认异常也能恢复。MainActivity 不受影响，
     * 桌面图标照常。两个空间的 MainActivity 启动时、以及资料创建完成时
     * 都幂等调用本方法。
     */
    public static void syncCloneActivityState(Context context) {
        try {
            boolean work = isInWorkProfile(context);
            int state = work
                    ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
            context.getPackageManager().setComponentEnabledSetting(
                    new ComponentName(context, CloneActivity.class),
                    state,
                    PackageManager.DONT_KILL_APP);
        } catch (Exception e) {
            Log.w(TAG, "syncCloneActivityState failed", e);
        }
    }

    /**
     * 个人空间视角下找出我们的双开空间用户（里面装有本应用的那个资料）。
     * 找不到（还没创建，或本应用不在资料里）返回 null。
     */
    public static UserHandle findWorkUser(Context context) {
        try {
            LauncherApps la = (LauncherApps) context.getSystemService(
                    Context.LAUNCHER_APPS_SERVICE);
            if (la == null) {
                return null;
            }
            UserHandle mine = Process.myUserHandle();
            for (UserHandle profile : la.getProfiles()) {
                if (profile.equals(mine)) {
                    continue;
                }
                try {
                    if (!la.getActivityList(context.getPackageName(), profile).isEmpty()) {
                        return profile;
                    }
                } catch (Exception ignored) {
                    // 查不到就当不是我们的
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "findWorkUser failed", e);
        }
        return null;
    }

    /**
     * 从个人空间打开双开空间里的管理版（带公文包角标的那份 MainActivity）。
     * 这是跨空间 Intent 万一在某些 ROM 上不听话时的可靠兜底路径。
     * 成功返回 true。
     */
    public static boolean launchWorkManager(Context context) {
        try {
            UserHandle workUser = findWorkUser(context);
            if (workUser == null) {
                return false;
            }
            LauncherApps la = (LauncherApps) context.getSystemService(
                    Context.LAUNCHER_APPS_SERVICE);
            if (la == null) {
                return false;
            }
            ComponentName main = new ComponentName(
                    context.getPackageName(), MainActivity.class.getName());
            // 优先用资料里实际查到的入口组件，查不到再用写死的主界面组件。
            try {
                List<LauncherActivityInfo> activities =
                        la.getActivityList(context.getPackageName(), workUser);
                if (activities != null && !activities.isEmpty()) {
                    main = activities.get(0).getComponentName();
                }
            } catch (Exception ignored) {
                // 用默认组件继续尝试
            }
            la.startMainActivity(main, workUser, null, null);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "launchWorkManager failed", e);
            return false;
        }
    }

    /** 某包名在当前空间是否被冻结（隐藏）。只在双开空间里有意义。 */
    public static boolean isHiddenHere(Context context, String packageName) {
        try {
            DevicePolicyManager dpm = dpm(context);
            return dpm != null && dpm.isApplicationHidden(
                    adminComponent(context), packageName);
        } catch (Exception e) {
            return false;
        }
    }

    /** 在双开空间里冻结/解冻分身，返回给用户看的中文结果。 */
    public static CloneResult setFrozen(Context context, String packageName, boolean freeze) {
        String label = labelFor(context, packageName);
        try {
            DevicePolicyManager dpm = dpm(context);
            if (dpm == null || !dpm.isProfileOwnerApp(context.getPackageName())) {
                return new CloneResult(false,
                        "当前这份「双开空间」不在双开空间里，无法" + (freeze ? "冻结" : "解冻")
                                + "。请打开带公文包角标的「双开空间」再操作。");
            }
            boolean ok = dpm.setApplicationHidden(
                    adminComponent(context), packageName, freeze);
            return new CloneResult(ok,
                    ok ? (freeze ? "已冻结「" + label + "」分身，图标已隐藏、通知已停止，数据保留。"
                            : "已解冻「" + label + "」分身。")
                            : (freeze ? "冻结" : "解冻") + "「" + label
                                    + "」失败，这个应用可能不允许冻结/解冻。");
        } catch (SecurityException e) {
            return new CloneResult(false, "没有权限" + (freeze ? "冻结" : "解冻")
                    + "「" + label + "」。");
        } catch (Exception e) {
            return new CloneResult(false,
                    (freeze ? "冻结" : "解冻") + "失败：" + e.getMessage());
        }
    }

    /** 某包名是否已安装在当前空间（个人空间或双开空间）里。 */
    public static boolean isInstalledHere(Context context, String packageName) {
        try {
            ApplicationInfo info = context.getPackageManager().getApplicationInfo(
                    packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES);
            return (info.flags & ApplicationInfo.FLAG_INSTALLED) != 0;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    public static String labelFor(Context context, String packageName) {
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(
                    packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES);
            CharSequence label = pm.getApplicationLabel(info);
            if (label != null && label.length() > 0) {
                return label.toString();
            }
        } catch (Exception ignored) {
            // 拿不到名称就用包名兜底
        }
        return packageName;
    }

    /**
     * 在双开空间里克隆一个已在个人空间安装的应用。
     * 返回给用户看的中文结果说明；成功与否用 {@link CloneResult#success} 判断。
     */
    public static CloneResult clonePackage(Context context, String packageName) {
        if (packageName == null || packageName.length() == 0) {
            return new CloneResult(false, "没有指定要双开的应用。");
        }
        if (packageName.equals(context.getPackageName())) {
            return new CloneResult(false, "双开空间本身不需要双开。");
        }
        DevicePolicyManager dpm = dpm(context);
        if (dpm == null || !dpm.isProfileOwnerApp(context.getPackageName())) {
            return new CloneResult(false,
                    "当前这份「双开空间」不在双开空间里，无法克隆。\n"
                            + "请打开带公文包角标的「双开空间」再操作。");
        }
        if (isInstalledHere(context, packageName)) {
            return new CloneResult(true, "「" + labelFor(context, packageName) + "」已经双开过了。");
        }
        ComponentName admin = adminComponent(context);
        // 普通应用：把个人空间已装的包安装到双开空间（数据不复制，是全新的一份）。
        try {
            if (dpm.installExistingPackage(admin, packageName)) {
                return new CloneResult(true,
                        "已双开「" + labelFor(context, packageName) + "」，"
                                + "在桌面/应用抽屉里找带公文包角标的图标打开。");
            }
        } catch (SecurityException e) {
            Log.w(TAG, "installExistingPackage denied: " + packageName, e);
        } catch (Exception e) {
            Log.w(TAG, "installExistingPackage failed: " + packageName, e);
        }
        // 系统应用在双开空间里默认是停用状态，需要先启用。
        try {
            dpm.enableSystemApp(admin, packageName);
            if (isInstalledHere(context, packageName)) {
                return new CloneResult(true,
                        "已双开系统应用「" + labelFor(context, packageName) + "」。");
            }
        } catch (Exception e) {
            Log.w(TAG, "enableSystemApp failed: " + packageName, e);
        }
        return new CloneResult(false,
                "双开「" + labelFor(context, packageName) + "」失败。\n"
                        + "可能原因：该应用不允许装入工作资料，或它在个人空间还没安装完成。");
    }

    public static final class CloneResult {
        public final boolean success;
        public final String message;

        CloneResult(boolean success, String message) {
            this.success = success;
            this.message = message;
        }
    }
}
