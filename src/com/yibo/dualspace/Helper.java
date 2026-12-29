package com.yibo.dualspace;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 双开空间核心操作层（v2.0）：资料检测、通道注册、克隆/冻结/
 * 卸载/删除，以及双开空间内部的分身清单。
 * 所有方法都可在任意一份应用里调用，内部自行判断身份并
 * 返回通俗中文结果，不抛异常给 UI。
 */
final class Helper {
    private Helper() {
    }

    static final String PROFILE_NAME = "双开";
    static final String VERSION_LABEL = "v3.2";

    static final class Result {
        final boolean ok;
        final String message;
        final String code;
        Bundle data;

        Result(boolean ok, String message, String code) {
            this.ok = ok;
            this.message = message;
            this.code = code;
        }

        static Result ok(String message) {
            return new Result(true, message, Proto.CODE_OK);
        }

        static Result fail(String message) {
            return new Result(false, message, Proto.CODE_FAILED);
        }

        static Result fail(String message, String code) {
            return new Result(false, message, code);
        }
    }

    // ---------------------------------------------------------------- 身份与资料

    static ComponentName adminComponent(Context context) {
        return new ComponentName(context, AdminReceiver.class);
    }

    static DevicePolicyManager dpm(Context context) {
        return (DevicePolicyManager) context
                .getSystemService(Context.DEVICE_POLICY_SERVICE);
    }

    // v2.3: 身份只查一次并缓存。isProfileOwnerApp 是 DPM binder
    // 调用，克隆卡住系统包服务时它也可能跟着堵，绝不能出现在
    // Messenger 受理/状态查询路径上（真机日志：clone 受理与
    // clone_status 全部超时，通道被系统调用拖死）。
    private static volatile Boolean cachedWorkIdentity;

    static void cacheWorkIdentity(boolean value) {
        cachedWorkIdentity = value;
    }

    static Boolean cachedWorkIdentity() {
        return cachedWorkIdentity;
    }

    /** 当前这份应用是否运行在双开空间内部、且是它的管理者。 */
    static boolean isInWorkProfile(Context context) {
        Boolean cached = cachedWorkIdentity;
        if (cached != null) {
            return cached;
        }
        try {
            DevicePolicyManager dpm = dpm(context);
            boolean value = dpm != null
                    && dpm.isProfileOwnerApp(context.getPackageName());
            cachedWorkIdentity = value;
            return value;
        } catch (Exception e) {
            return false;
        }
    }

    /** 只读缓存身份，不发 binder 调用；未知返回 null。 */
    static Boolean isInWorkProfileFast() {
        return cachedWorkIdentity;
    }

    static long profileCreatedAt(Context context) {
        return prefs(context).getLong(Proto.PREF_PROFILE_CREATED_AT, 0);
    }

    static void markProfileCreated(Context context) {
        if (profileCreatedAt(context) <= 0) {
            prefs(context).edit().putLong(
                    Proto.PREF_PROFILE_CREATED_AT,
                    System.currentTimeMillis()).apply();
        }
    }

    /** 个人版独立核对：带角标分身是否已出现在双开空间。 */
    static boolean hasBadgedClone(Context context, String pkg) {
        try {
            UserHandle work = findWorkUser(context);
            LauncherApps la = launcherApps(context);
            if (work == null || la == null) {
                return false;
            }
            List<LauncherActivityInfo> activities =
                    la.getActivityList(pkg, work);
            return activities != null && !activities.isEmpty();
        } catch (Exception e) {
            DiagLog.log("独立核对分身失败 " + pkg + ": "
                    + e.getMessage());
            return false;
        }
    }

    /** 当前这份应用是否运行在某个受管理资料里（不一定是我们的）。 */
    static boolean isManagedProfile(Context context) {
        if (Build.VERSION.SDK_INT < 30) {
            return false;
        }
        try {
            UserManager um = (UserManager) context
                    .getSystemService(Context.USER_SERVICE);
            return um != null && um.isManagedProfile();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 个人版视角：找出我们的双开空间用户（里面装有本应用的资料）。
     * 找不到返回 null（还没创建，或槽位被别的资料占了）。
     */
    private static volatile UserHandle cachedWorkUser;
    private static volatile long cachedWorkUserAtMs;
    private static volatile UserHandle cachedPausedUser;
    private static volatile long cachedPausedUserAtMs;

    static UserHandle findWorkUser(Context context) {
        long now = System.currentTimeMillis();
        if (now - cachedWorkUserAtMs < 3000
                && cachedWorkUserAtMs > 0) {
            return cachedWorkUser;
        }
        UserHandle found = findWorkUserUncached(context);
        cachedWorkUser = found;
        cachedWorkUserAtMs = now;
        return found;
    }

    private static UserHandle findWorkUserUncached(Context context) {
        try {
            LauncherApps la = launcherApps(context);
            if (la == null) {
                return null;
            }
            UserHandle mine = Process.myUserHandle();
            java.util.List<UserHandle> profiles = la.getProfiles();
            // Pixel/AOSP: 优先 CrossProfileApps 认可的目标资料，
            // 避免误选私密空间/克隆资料里恰好装了本应用的副本。
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    android.content.pm.CrossProfileApps cpa = context
                            .getSystemService(
                                    android.content.pm.CrossProfileApps.class);
                    if (cpa != null) {
                        java.util.List<UserHandle> targets =
                                cpa.getTargetUserProfiles();
                        java.util.List<UserHandle> ordered =
                                new ArrayList<UserHandle>();
                        for (UserHandle p : profiles) {
                            if (targets.contains(p)) ordered.add(p);
                        }
                        for (UserHandle p : profiles) {
                            if (!ordered.contains(p)) ordered.add(p);
                        }
                        profiles = ordered;
                    }
                } catch (Exception ignored) {
                }
            }
            for (UserHandle profile : profiles) {
                if (profile.equals(mine)) {
                    continue;
                }
                try {
                    if (!la.getActivityList(
                            context.getPackageName(), profile).isEmpty()) {
                        return profile;
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 是否存在其他资料（可能占了唯一的工作资料槽位）。 */
    static boolean otherProfileExists(Context context) {
        try {
            LauncherApps la = launcherApps(context);
            return la != null && la.getProfiles().size() > 1;
        } catch (Exception e) {
            return false;
        }
    }

    /** 双开空间是否被系统暂停（quiet mode）。 */
    static UserHandle pausedWorkUser(Context context) {
        long now = System.currentTimeMillis();
        if (now - cachedPausedUserAtMs < 3000
                && cachedPausedUserAtMs > 0) {
            return cachedPausedUser;
        }
        UserHandle found = pausedWorkUserUncached(context);
        cachedPausedUser = found;
        cachedPausedUserAtMs = now;
        return found;
    }

    /** v2.7 删除前新鲜暂停检测（绕过 3 秒缓存并回填）。 */
    static UserHandle pausedWorkUserFresh(Context context) {
        UserHandle found = pausedWorkUserUncached(context);
        cachedPausedUser = found;
        cachedPausedUserAtMs = System.currentTimeMillis();
        DiagLog.log("删除前暂停检测 paused=" + (found != null));
        return found;
    }

    private static UserHandle pausedWorkUserUncached(Context context) {
        try {
            LauncherApps la = launcherApps(context);
            UserManager um = (UserManager) context
                    .getSystemService(Context.USER_SERVICE);
            if (la == null || um == null) {
                return null;
            }
            UserHandle mine = Process.myUserHandle();
            for (UserHandle profile : la.getProfiles()) {
                if (!profile.equals(mine)
                        && um.isQuietModeEnabled(profile)) {
                    return profile;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    static LauncherApps launcherApps(Context context) {
        return (LauncherApps) context
                .getSystemService(Context.LAUNCHER_APPS_SERVICE);
    }

    // ---------------------------------------------------------------- 通道注册

    /**
     * 在双开空间内部注册跨空间通道（幂等）：
     * 1) 隐式 Intent 转发过滤器，两个方向都注册。注意标志位
     *    命名反直觉：个人→双开对应 FLAG_MANAGED_CAN_ACCESS_PARENT，
     *    反方向是 FLAG_PARENT_CAN_ACCESS_MANAGED（v1.x 踩过坑）。
     * 2) API 30+ 把本包加入可跨资料交互名单，个人版可用
     *    CrossProfileApps 直达内部 BridgeActivity。
     */
    private static volatile boolean channelSetupDone;

    static void setupCrossProfileChannel(Context context) {
        DevicePolicyManager dpm = dpm(context);
        if (dpm == null || !isInWorkProfile(context)) {
            return;
        }
        // v3.0: 已有资料迁移——内部进程每次启动（日常版打开/
        // wake/bind 拉起内部服务都会走到这里）先解除安装限制，
        // 用户不用重建空间。60 秒节流，DPM 调用在后台线程。
        ensureInstallPolicy(context, "channel_setup", false);
        ensureSharingPolicy(context);
        ensureUninstallPolicy(context, "channel_setup");
        if (channelSetupDone) {
            return;
        }
        // v2.1: 过滤器与跨资料名单分别记录成功状态，任一失败
        // 下次调用重试（v2.0 部分失败后永不重试）。
        if (prefs(context).getInt("channel_setup_v", 0) < 4) {
            try {
                IntentFilter filter = new IntentFilter(Proto.ACTION_BRIDGE);
                filter.addCategory(Intent.CATEGORY_DEFAULT);
                dpm.addCrossProfileIntentFilter(adminComponent(context),
                        filter,
                        DevicePolicyManager.FLAG_MANAGED_CAN_ACCESS_PARENT
                                | DevicePolicyManager
                                        .FLAG_PARENT_CAN_ACCESS_MANAGED);
                IntentFilter legacy =
                        new IntentFilter(Proto.ACTION_CLONE_LEGACY);
                legacy.addCategory(Intent.CATEGORY_DEFAULT);
                dpm.addCrossProfileIntentFilter(adminComponent(context),
                        legacy,
                        DevicePolicyManager.FLAG_MANAGED_CAN_ACCESS_PARENT
                                | DevicePolicyManager
                                        .FLAG_PARENT_CAN_ACCESS_MANAGED);
                // v3.1: 允许用户主动把双开空间里的截图/图片
                // 分享到个人版应用。工作资料截图存在工作
                // Pictures，个人相册看不到；注册 SEND 跨资料
                // 过滤器后，系统分享面板会出现个人版应用。
                // 只注册分享动作，不注册 VIEW，避免劫持打开。
                try {
                    IntentFilter send = new IntentFilter(
                            Intent.ACTION_SEND);
                    send.addCategory(Intent.CATEGORY_DEFAULT);
                    send.addDataType("image/*");
                    // 只开工作→个人方向：个人→工作分享系统
                    // 默认已有；反方向显式开启会扩大暴露面。
                    dpm.addCrossProfileIntentFilter(
                            adminComponent(context), send,
                            DevicePolicyManager
                                    .FLAG_PARENT_CAN_ACCESS_MANAGED);
                    IntentFilter sendMulti = new IntentFilter(
                            Intent.ACTION_SEND_MULTIPLE);
                    sendMulti.addCategory(Intent.CATEGORY_DEFAULT);
                    sendMulti.addDataType("image/*");
                    dpm.addCrossProfileIntentFilter(
                            adminComponent(context), sendMulti,
                            DevicePolicyManager
                                    .FLAG_PARENT_CAN_ACCESS_MANAGED);
                    DiagLog.log("已注册跨空间分享过滤器（图片，工作→个人）");
                } catch (Exception e) {
                    DiagLog.log("注册跨空间分享过滤器失败: "
                            + e.getMessage());
                }
                prefs(context).edit().putInt("channel_setup_v", 4).commit();
            } catch (Exception e) {
                DiagLog.log("注册跨空间过滤器失败: " + e.getMessage());
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Set<String> packages = new HashSet<String>();
                try {
                    Set<String> existing =
                            dpm.getCrossProfilePackages(adminComponent(context));
                    if (existing != null) {
                        packages.addAll(existing);
                    }
                } catch (Exception ignored) {
                }
                if (packages.add(context.getPackageName())) {
                    dpm.setCrossProfilePackages(adminComponent(context), packages);
                    DiagLog.log("已加入跨资料交互名单");
                }
            } catch (Exception e) {
                DiagLog.log("setCrossProfilePackages 失败: " + e.getMessage());
            }
        }
        DiagLog.log("资料诊断 " + affiliationDiagnostics(context));
        // v2.2: 每进程只注册一次，避免每个操作前都调 DPM
        // 增加克隆等操作的延迟与阻塞面；失败时下个进程重试。
        if (prefs(context).getInt("channel_setup_v", 0) >= 4) {
            channelSetupDone = true;
        }
    }

    /**
     * BridgeActivity 组件状态同步：个人版禁用自己这份入口，
     * 隐式请求只能落到双开空间那份，不弹选择框、不落错空间；
     * 双开空间内部显式启用。组件状态按用户分别存储，互不影响。
     * CrossProfileApps 直达以双开空间用户为目标，同样不受
     * 个人版禁用影响。
     */
    static void syncBridgeComponentState(Context context) {
        try {
            int state = isInWorkProfile(context)
                    ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
            ComponentName bridge = new ComponentName(
                    context, BridgeActivity.class);
            int current = context.getPackageManager()
                    .getComponentEnabledSetting(bridge);
            boolean already = current == state
                    || (state == PackageManager
                            .COMPONENT_ENABLED_STATE_ENABLED
                            && current == PackageManager
                                    .COMPONENT_ENABLED_STATE_DEFAULT);
            if (!already) {
                context.getPackageManager().setComponentEnabledSetting(
                        bridge, state, PackageManager.DONT_KILL_APP);
            }
            // v3.1 分享接收器相反：个人版启用（保存到日常
            // 相册），内部版禁用，避免分享面板两个同名入口。
            int shareState = isInWorkProfile(context)
                    ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    : PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
            ComponentName receiver = new ComponentName(
                    context, ShareReceiverActivity.class);
            int shareCurrent = context.getPackageManager()
                    .getComponentEnabledSetting(receiver);
            boolean shareAlready = shareCurrent == shareState
                    || (shareState == PackageManager
                            .COMPONENT_ENABLED_STATE_ENABLED
                            && shareCurrent == PackageManager
                                    .COMPONENT_ENABLED_STATE_DEFAULT);
            if (!shareAlready) {
                context.getPackageManager().setComponentEnabledSetting(
                        receiver, shareState,
                        PackageManager.DONT_KILL_APP);
            }
        } catch (Exception e) {
            DiagLog.log("同步 Bridge 组件状态失败: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- 配对密钥

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(Proto.PREFS, Context.MODE_PRIVATE);
    }

    static String storedSecret(Context context) {
        return prefs(context).getString(Proto.PREF_SECRET, null);
    }

    /** 个人版：取配对密钥，没有就生成一个。 */
    static String personalSecret(Context context) {
        String secret = storedSecret(context);
        if (secret == null || secret.length() == 0) {
            secret = UUID.randomUUID().toString()
                    + UUID.randomUUID().toString();
            prefs(context).edit().putString(Proto.PREF_SECRET, secret)
                    .commit();
        }
        return secret;
    }

    static boolean storeSecret(Context context, String secret) {
        return prefs(context).edit()
                .putString(Proto.PREF_SECRET, secret).commit();
    }

    /** v2.6 内部版手动重置配对：清旧密钥与待确认轮换。 */
    static boolean clearStoredSecret(Context context) {
        return prefs(context).edit()
                .remove(Proto.PREF_SECRET)
                .remove(Proto.PREF_PENDING_PAIR_FINGERPRINT)
                .remove(Proto.PREF_PENDING_PAIR_NONCE)
                .remove(Proto.PREF_PENDING_PAIR_EXPIRES)
                .commit();
    }

    /**
     * v2.6 用户已在内部页确认重新配对：只记录新密钥指纹
     * （不存密钥本身，Intent 里也没有密钥），等个人版经
     * Messenger 送达新密钥时核对指纹再落盘。5 分钟有效。
     */
    static boolean armPendingPairReset(Context context,
                                       String fingerprint,
                                       String nonce) {
        if (fingerprint == null || fingerprint.length() == 0
                || nonce == null || nonce.length() == 0) {
            return false;
        }
        return prefs(context).edit()
                .putString(Proto.PREF_PENDING_PAIR_FINGERPRINT,
                        fingerprint)
                .putString(Proto.PREF_PENDING_PAIR_NONCE, nonce)
                .putLong(Proto.PREF_PENDING_PAIR_EXPIRES,
                        System.currentTimeMillis() + 5 * 60 * 1000L)
                .commit();
    }

    static String pendingPairFingerprint(Context context) {
        return hasPendingPairReset(context)
                ? prefs(context).getString(
                        Proto.PREF_PENDING_PAIR_FINGERPRINT, null)
                : null;
    }

    static boolean hasPendingPairReset(Context context) {
        SharedPreferences p = prefs(context);
        return p.getString(Proto.PREF_PENDING_PAIR_FINGERPRINT, null)
                != null
                && p.getLong(Proto.PREF_PENDING_PAIR_EXPIRES, 0)
                > System.currentTimeMillis();
    }

    /**
     * v2.6 消费待确认轮换：送达的密钥指纹与用户刚在内部页
     * 确认的一致且未过期，才替换旧密钥；无论成败都清掉
     * 待确认状态，防重放/防旧请求迟到生效。
     */
    static boolean consumePendingPairReset(Context context,
                                           String newSecret) {
        SharedPreferences p = prefs(context);
        String expected = p.getString(
                Proto.PREF_PENDING_PAIR_FINGERPRINT, null);
        long expires = p.getLong(Proto.PREF_PENDING_PAIR_EXPIRES, 0);
        p.edit().remove(Proto.PREF_PENDING_PAIR_FINGERPRINT)
                .remove(Proto.PREF_PENDING_PAIR_NONCE)
                .remove(Proto.PREF_PENDING_PAIR_EXPIRES).commit();
        if (expected == null || newSecret == null
                || newSecret.length() == 0
                || expires <= System.currentTimeMillis()) {
            return false;
        }
        if (!expected.equals(fingerprint(newSecret))) {
            return false;
        }
        return storeSecret(context, newSecret);
    }

    static String hmacHex(String secret, String message) {
        try {
            javax.crypto.Mac mac =
                    javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    secret.getBytes("UTF-8"), "HmacSHA256"));
            byte[] raw = mac.doFinal(message.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : raw) {
                sb.append(String.format(java.util.Locale.ROOT,
                        "%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    static String authFor(String secret, String op, String pkg,
                          String nonce, int reqId) {
        return hmacHex(secret, op + "|" + (pkg == null ? "" : pkg)
                + "|" + nonce + "|" + reqId);
    }

    /** 双开空间内部：校验每请求 HMAC。返回 null 表示通过。 */
    static Result checkAuth(Context context, String op, String pkg,
                            String nonce, int reqId, String auth) {
        String stored = storedSecret(context);
        if (stored == null || stored.length() == 0) {
            return Result.fail("尚未配对", Proto.CODE_UNPAIRED);
        }
        if (nonce == null || nonce.length() == 0 || auth == null) {
            return Result.fail("认证信息缺失", Proto.CODE_AUTH);
        }
        String expected = authFor(stored, op, pkg, nonce, reqId);
        boolean ok = java.security.MessageDigest.isEqual(
                expected.getBytes(), auth.getBytes());
        return ok ? null
                : Result.fail("配对验证失败", Proto.CODE_AUTH);
    }

    /**
     * v2.4 Bridge 前台操作认证：HMAC 覆盖 op/pkg/nonce/发送时间/
     * APK 路径摘要，长期密钥永不进入 Intent。内部校验时效
     * （10 分钟）与 nonce 防重放（记录最近用过的）。
     */
    static String pathsHash(String[] paths) {
        StringBuilder sb = new StringBuilder();
        if (paths != null) {
            for (String path : paths) {
                sb.append(path == null ? "" : path).append('\n');
            }
        }
        try {
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] raw = md.digest(sb.toString().getBytes("UTF-8"));
            StringBuilder out = new StringBuilder();
            for (byte b : raw) {
                out.append(String.format(java.util.Locale.ROOT,
                        "%02x", b & 0xff));
            }
            return out.toString();
        } catch (Exception e) {
            return "";
        }
    }

    static String authForBridge(String secret, String op, String pkg,
                                String nonce, long sentAt,
                                String[] apkPaths) {
        return hmacHex(secret, "bridge|" + op + "|"
                + (pkg == null ? "" : pkg) + "|" + nonce + "|"
                + sentAt + "|" + pathsHash(apkPaths));
    }

    /** 返回 null 表示通过；同时记录 nonce 防重放。 */
    static Result checkBridgeAuth(Context context, String op,
                                  String pkg, String nonce,
                                  long sentAt, String auth,
                                  String[] apkPaths) {
        String stored = storedSecret(context);
        if (stored == null || stored.length() == 0) {
            return Result.fail("尚未配对", Proto.CODE_UNPAIRED);
        }
        if (nonce == null || nonce.length() == 0 || auth == null
                || sentAt <= 0) {
            return Result.fail("认证信息缺失", Proto.CODE_AUTH);
        }
        long skew = Math.abs(System.currentTimeMillis() - sentAt);
        if (skew > 10 * 60 * 1000L) {
            DiagLog.log("Bridge 请求已过期 skewMs=" + skew);
            return Result.fail("请求已过期，请重试", Proto.CODE_AUTH);
        }
        String expected = authForBridge(stored, op, pkg, nonce,
                sentAt, apkPaths);
        if (!java.security.MessageDigest.isEqual(
                expected.getBytes(), auth.getBytes())) {
            return Result.fail("配对验证失败", Proto.CODE_AUTH);
        }
        synchronized (Helper.class) {
            SharedPreferences p = prefs(context);
            String seen = p.getString("bridge_nonces", "");
            if ((" " + seen + " ").contains(" " + nonce + " ")) {
                DiagLog.log("Bridge nonce 重放已拒绝 op=" + op);
                return Result.fail("请求已处理过", Proto.CODE_AUTH);
            }
            String updated = (seen + " " + nonce).trim();
            String[] parts = updated.split(" ");
            if (parts.length > 20) {
                StringBuilder sb = new StringBuilder();
                for (int i = parts.length - 20; i < parts.length; i++) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(parts[i]);
                }
                updated = sb.toString();
            }
            p.edit().putString("bridge_nonces", updated).apply();
        }
        return null;
    }

    private static volatile String cachedAffiliationDiag = "";

    /**
     * 资料诊断：profile owner / affiliation / managed 状态。
     * installExistingPackage 要求 affiliated（真机日志恒
     * SecurityException），此诊断用于确认资料类型。
     */
    static String affiliationDiagnostics(Context context) {
        try {
            DevicePolicyManager dpm = dpm(context);
            boolean owner = dpm != null && dpm.isProfileOwnerApp(
                    context.getPackageName());
            String ids = "n/a";
            if (dpm != null && Build.VERSION.SDK_INT >= 28) {
                try {
                    java.util.Set<String> set = dpm.getAffiliationIds(
                            adminComponent(context));
                    ids = set == null ? "null" : set.toString();
                } catch (Exception e) {
                    ids = "err:" + e.getClass().getSimpleName();
                }
            }
            String diag = "isProfileOwner=" + owner
                    + " affiliationIds=" + ids
                    + " managedProfile=" + isManagedProfile(context)
                    + " sdk=" + Build.VERSION.SDK_INT;
            cachedAffiliationDiag = diag;
            return diag;
        } catch (Exception e) {
            return "affiliation diag failed: " + e.getMessage();
        }
    }

    static String cachedAffiliationDiag() {
        return cachedAffiliationDiag;
    }

    // ---------------------------------------------------------------- 安装政策（v3.0）

    /**
     * v3.0 工作政策解除安装限制。
     *
     * 真机截图（v2.9）：系统「安装未知应用」页对带角标的
     * 双开空间显示「已被工作政策禁用 / 请与您的 IT 管理员
     * 联系」——受管理资料里 DISALLOW_INSTALL_UNKNOWN_SOURCES
     * 被置位，开关根本点不了。IT 管理员就是我们自己（资料
     * 所有者），应由我们主动 clearUserRestriction，而不是把
     * 用户送到一个点不了的开关前。
     *
     * 限制归属（AOSP UserManager 文档）：
     * - DISALLOW_INSTALL_UNKNOWN_SOURCES：资料所有者可设置/
     *   清除，作用于本资料；置位时用户不能改未知来源开关。
     * - DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY：设备级
     *   变体，资料所有者也可启用（影响所有资料）；若由设备
     *   所有者设置，资料所有者清除可能无效/抛异常——容错
     *   记录，UI 改走系统确认页，不假装开关能点。
     * - DISALLOW_INSTALL_APPS：对受管理资料本无效果，但会
     *   阻止资料所有者装应用；若被置位一并清除（安全：只清
     *   我们自己资料的限制）。
     * 清除限制只是让开关可点，canRequestPackageInstalls 仍需
     * 用户在系统页打开开关（或走系统确认页），两者分开记录。
     */
    static final class InstallPolicyState {
        boolean inWork;
        boolean unknownBlocked;
        boolean globallyBlocked;
        boolean installAppsBlocked;
        boolean canInstall;
        String cleared = "";
        String errors = "";
        String summary = "";

        /** 未知来源开关是否仍被工作政策锁死（点了也没用）。 */
        boolean togglePolicyBlocked() {
            return unknownBlocked || globallyBlocked;
        }
    }

    private static final Object POLICY_LOCK = new Object();
    private static volatile InstallPolicyState cachedPolicyState;
    private static volatile long lastPolicyEnsureMs;

    private static boolean hasRestriction(Context context,
                                          String key) {
        try {
            UserManager um = (UserManager) context
                    .getSystemService(Context.USER_SERVICE);
            return um != null && um.hasUserRestriction(key);
        } catch (Exception e) {
            return false;
        }
    }

    private static String restrictionKeys(Bundle bundle) {
        if (bundle == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (String key : bundle.keySet()) {
            if (bundle.getBoolean(key)) {
                if (!first) sb.append(',');
                sb.append(key);
                first = false;
            }
        }
        return sb.append('}').toString();
    }

    /**
     * 解除本资料的安装限制（幂等）。必须在后台线程调用
     * （DPM binder），force=false 时 60 秒内复用缓存结果。
     * 不抛异常：清除失败记日志+摘要，调用方据
     * togglePolicyBlocked() 决定引导文案。
     */
    /**
     * v3.1: 解除阻止跨空间分享的限制（资料所有者可清）。
     * 只解除分享/复制粘贴类限制，不动其他政策；用户主动
     * 分享才出空间，不做任何静默导出。
     */
    private static volatile long lastSharingPolicyMs;

    static void ensureSharingPolicy(Context context) {
        long now = System.currentTimeMillis();
        if (now - lastSharingPolicyMs < 60000) {
            return;
        }
        lastSharingPolicyMs = now;
        try {
            DevicePolicyManager dpm = dpm(context);
            if (dpm == null || !isInWorkProfile(context)) {
                return;
            }
            String[] keys = new String[]{
                    UserManager.DISALLOW_SHARE_INTO_MANAGED_PROFILE,
                    UserManager.DISALLOW_CROSS_PROFILE_COPY_PASTE};
            for (String key : keys) {
                try {
                    if (hasRestriction(context, key)) {
                        dpm.clearUserRestriction(
                                adminComponent(context), key);
                        DiagLog.log("已解除跨空间分享限制 " + key);
                    }
                } catch (Exception e) {
                    DiagLog.log("解除分享限制失败 " + key + ": "
                            + e.getClass().getSimpleName()
                            + " " + e.getMessage());
                }
            }
        } catch (Exception ignored) {
        }
    }

    static InstallPolicyState ensureInstallPolicy(Context context,
                                                  String reason,
                                                  boolean force) {
        synchronized (POLICY_LOCK) {
            long now = System.currentTimeMillis();
            InstallPolicyState cached = cachedPolicyState;
            if (!force && cached != null
                    && now - lastPolicyEnsureMs < 60000) {
                return cached;
            }
            InstallPolicyState state = new InstallPolicyState();
            state.inWork = isInWorkProfile(context);
            if (!state.inWork) {
                state.summary = "notWorkProfile";
                cachedPolicyState = state;
                lastPolicyEnsureMs = now;
                return state;
            }
            DevicePolicyManager dpm = dpm(context);
            ComponentName admin = adminComponent(context);
            String[] keys = {
                    UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
                    UserManager
                            .DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY,
                    UserManager.DISALLOW_INSTALL_APPS};
            boolean[] before = new boolean[keys.length];
            for (int i = 0; i < keys.length; i++) {
                before[i] = hasRestriction(context, keys[i]);
            }
            boolean canBefore = canRequestInstalls(context);
            String adminRestrictions = "n/a";
            if (dpm != null) {
                try {
                    adminRestrictions = restrictionKeys(
                            dpm.getUserRestrictions(admin));
                } catch (Exception e) {
                    adminRestrictions = "err:"
                            + e.getClass().getSimpleName();
                }
            }
            DiagLog.log("安装政策[" + reason + "] before"
                    + " unknown=" + before[0]
                    + " globally=" + before[1]
                    + " installApps=" + before[2]
                    + " canRequestInstalls=" + canBefore
                    + " adminRestrictions=" + adminRestrictions);
            StringBuilder cleared = new StringBuilder();
            StringBuilder errors = new StringBuilder();
            if (dpm != null) {
                for (int i = 0; i < keys.length; i++) {
                    if (!before[i]) {
                        continue;
                    }
                    try {
                        dpm.clearUserRestriction(admin, keys[i]);
                        if (cleared.length() > 0) cleared.append(',');
                        cleared.append(keys[i]);
                        DiagLog.log("安装政策已清除限制 " + keys[i]);
                    } catch (Exception e) {
                        if (errors.length() > 0) errors.append(',');
                        errors.append(keys[i]).append(':')
                                .append(e.getClass().getSimpleName())
                                .append(' ').append(e.getMessage());
                        DiagLog.log("安装政策清除限制失败 " + keys[i]
                                + ": " + e.getClass().getSimpleName()
                                + " " + e.getMessage());
                    }
                }
            } else {
                errors.append("dpm=null");
            }
            state.unknownBlocked = hasRestriction(context, keys[0]);
            state.globallyBlocked = hasRestriction(context, keys[1]);
            state.installAppsBlocked = hasRestriction(context, keys[2]);
            state.canInstall = canRequestInstalls(context);
            state.cleared = cleared.toString();
            state.errors = errors.toString();
            state.summary = "unknownSourcesBlocked="
                    + state.unknownBlocked
                    + " globallyBlocked=" + state.globallyBlocked
                    + " installAppsBlocked=" + state.installAppsBlocked
                    + " canRequestInstalls=" + state.canInstall
                    + " cleared=[" + state.cleared + "]"
                    + " errors=[" + state.errors + "]";
            DiagLog.log("安装政策[" + reason + "] after "
                    + state.summary);
            prefs(context).edit().putString(
                    Proto.PREF_INSTALL_POLICY_DIAG,
                    state.summary).apply();
            cachedPolicyState = state;
            lastPolicyEnsureMs = now;
            return state;
        }
    }

    /** 诊断读取：只读缓存/prefs，不发 DPM 调用（ping 安全）。 */
    static String installPolicyDiag(Context context) {
        InstallPolicyState cached = cachedPolicyState;
        if (cached != null && cached.summary.length() > 0) {
            return cached.summary;
        }
        String saved = prefs(context).getString(
                Proto.PREF_INSTALL_POLICY_DIAG, null);
        return saved != null ? saved : "尚未检查安装政策";
    }

    /** 配对指纹码：两边显示同一 6 位数字供用户核对。 */
    static String fingerprint(String secret) {
        String h = hmacHex(secret, "pair-fingerprint");
        if (h.length() < 6) {
            return "------";
        }
        long n = Long.parseLong(h.substring(0, 8), 16) % 1000000L;
        return String.format(java.util.Locale.ROOT, "%06d", n);
    }

    static boolean validPackageName(String pkg) {
        return pkg != null && pkg.matches(
                "[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");
    }

    // ---------------------------------------------------------------- 分身清单

    static Set<String> recordedClones(Context context) {
        Set<String> set = prefs(context)
                .getStringSet(Proto.PREF_RECORDED_CLONES, null);
        return set == null ? new HashSet<String>() : new HashSet<String>(set);
    }

    private static final Object RECORD_LOCK = new Object();

    private static void recordClone(Context context, String pkg, boolean add) {
        synchronized (RECORD_LOCK) {
            Set<String> set = recordedClones(context);
            boolean changed = add ? set.add(pkg) : set.remove(pkg);
            if (changed) {
                prefs(context).edit()
                        .putStringSet(Proto.PREF_RECORDED_CLONES, set)
                        .commit();
                synchronized (LIST_CACHE_LOCK) {
                    if (add) {
                        cachedCloned.add(pkg);
                    } else {
                        cachedCloned.remove(pkg);
                        cachedFrozen.remove(pkg);
                    }
                    listCacheUpdatedMs = System.currentTimeMillis();
                }
            }
        }
    }

    static boolean isInstalledHere(Context context, String pkg) {
        try {
            ApplicationInfo info = context.getPackageManager()
                    .getApplicationInfo(pkg,
                            PackageManager.MATCH_UNINSTALLED_PACKAGES);
            return (info.flags & ApplicationInfo.FLAG_INSTALLED) != 0;
        } catch (Exception e) {
            return false;
        }
    }

    // ---- v2.9 待系统确认的安装（持久化对账） ----

    static boolean canRequestInstalls(Context context) {
        try {
            return context.getPackageManager()
                    .canRequestPackageInstalls();
        } catch (Exception e) {
            DiagLog.log("查 canRequestPackageInstalls 失败: "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
            return false;
        }
    }

    static void savePendingInstall(Context context, String pkg,
                                   String label, int sessionId) {
        prefs(context).edit()
                .putString(Proto.PREF_PENDING_INSTALL_PKG, pkg)
                .putString(Proto.PREF_PENDING_INSTALL_LABEL, label)
                .putInt(Proto.PREF_PENDING_INSTALL_SESSION, sessionId)
                .putLong(Proto.PREF_PENDING_INSTALL_START,
                        System.currentTimeMillis())
                .remove(Proto.PREF_PENDING_INSTALL_CONFIRM_SINCE)
                .commit();
        DiagLog.log("已记录待确认安装 pkg=" + pkg
                + " session=" + sessionId);
    }

    static String pendingInstallPkg(Context context) {
        return prefs(context).getString(
                Proto.PREF_PENDING_INSTALL_PKG, null);
    }

    static String pendingInstallLabel(Context context) {
        return prefs(context).getString(
                Proto.PREF_PENDING_INSTALL_LABEL, null);
    }

    static int pendingInstallSession(Context context) {
        return prefs(context).getInt(
                Proto.PREF_PENDING_INSTALL_SESSION, -1);
    }

    static long pendingInstallConfirmSince(Context context) {
        return prefs(context).getLong(
                Proto.PREF_PENDING_INSTALL_CONFIRM_SINCE, 0);
    }

    static void markPendingInstallConfirm(Context context, String pkg,
                                          int sessionId) {
        if (pkg != null && pkg.equals(pendingInstallPkg(context))
                && sessionId == pendingInstallSession(context)
                && pendingInstallConfirmSince(context) == 0) {
            prefs(context).edit().putLong(
                    Proto.PREF_PENDING_INSTALL_CONFIRM_SINCE,
                    System.currentTimeMillis()).commit();
        }
    }

    static void clearPendingInstall(Context context, String pkg,
                                    int sessionId) {
        if (pkg != null && pkg.equals(pendingInstallPkg(context))
                && (sessionId < 0
                        || sessionId == pendingInstallSession(context))) {
            prefs(context).edit()
                    .remove(Proto.PREF_PENDING_INSTALL_PKG)
                    .remove(Proto.PREF_PENDING_INSTALL_LABEL)
                    .remove(Proto.PREF_PENDING_INSTALL_SESSION)
                    .remove(Proto.PREF_PENDING_INSTALL_START)
                    .remove(Proto.PREF_PENDING_INSTALL_CONFIRM_SINCE)
                    .commit();
            DiagLog.log("已清待确认安装 pkg=" + pkg
                    + " session=" + sessionId);
        }
    }

    /** 迟到 STATUS_SUCCESS 对账：记分身、落 done 状态。 */
    static void onPendingInstallSuccess(Context context, String pkg,
                                        int sessionId, boolean late) {
        if (pkg == null || !isInWorkProfile(context)) {
            return;
        }
        String label = pendingInstallLabel(context);
        if (label == null || label.length() == 0) {
            label = labelFor(context, pkg);
        }
        recordClone(context, pkg, true);
        clearPendingInstall(context, pkg, sessionId);
        saveWorkCloneState(context, pkg, "done",
                "已双开「" + label + "」", "packageInstaller", 0);
        DiagLog.log("安装成功已对账 pkg=" + pkg
                + " session=" + sessionId + " late=" + late
                + " installed=" + isInstalledHere(context, pkg));
        DiagLog.flush();
    }

    /**
     * 刷新对账：待确认安装的应用若已装入内部（确认页点得晚、
     * 状态回调丢失、进程重启），记为分身并落 done。
     * 返回是否刚对账成功。
     */
    static boolean reconcilePendingInstall(Context context) {
        if (!isInWorkProfile(context)) {
            return false;
        }
        String pkg = pendingInstallPkg(context);
        if (pkg == null || !isInstalledHere(context, pkg)) {
            return false;
        }
        DiagLog.log("刷新对账：待确认安装已装入 pkg=" + pkg
                + " session=" + pendingInstallSession(context));
        onPendingInstallSuccess(context, pkg,
                pendingInstallSession(context), true);
        return true;
    }

    static boolean isSystemApp(Context context, String pkg) {
        try {
            ApplicationInfo info = context.getPackageManager()
                    .getApplicationInfo(pkg,
                            PackageManager.MATCH_UNINSTALLED_PACKAGES);
            return (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean isHiddenHere(Context context, String pkg) {
        try {
            DevicePolicyManager dpm = dpm(context);
            return dpm != null && dpm.isApplicationHidden(
                    adminComponent(context), pkg);
        } catch (Exception e) {
            return false;
        }
    }

    static String labelFor(Context context, String pkg) {
        if (pkg == null) {
            return "应用";
        }
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg,
                    PackageManager.MATCH_UNINSTALLED_PACKAGES);
            CharSequence label = pm.getApplicationLabel(info);
            if (label != null && label.length() > 0) {
                return label.toString();
            }
        } catch (Exception ignored) {
        }
        return pkg;
    }

    /**
     * 双开空间内部：列出分身状态。
     * cloned = 已装入双开空间且（非系统应用或被记录为用户双开的），
     * 这样系统默认带进来的设置/通讯录等不会冒充分身；
     * frozen = 其中被冻结的；recorded = 用户主动双开过的集合。
     */

    // v2.3: 分身清单内存快照。list/clone_status/ping 只读快照
    // 与 prefs，永不调用 PM/DPM——克隆卡住系统包服务时，
    // 这些查询在 v2.2 会跟着一起超时（真机日志实证）。
    private static final Object LIST_CACHE_LOCK = new Object();
    private static final java.util.Set<String> cachedCloned =
            new java.util.HashSet<String>();
    private static final java.util.Set<String> cachedFrozen =
            new java.util.HashSet<String>();
    private static volatile long listCacheUpdatedMs;

    static void updateListCache(java.util.Collection<String> cloned,
                                java.util.Collection<String> frozen) {
        synchronized (LIST_CACHE_LOCK) {
            cachedCloned.clear();
            cachedCloned.addAll(cloned);
            cachedFrozen.clear();
            cachedFrozen.addAll(frozen);
            listCacheUpdatedMs = System.currentTimeMillis();
        }
    }

    static long listCacheAgeMs() {
        long t = listCacheUpdatedMs;
        return t > 0 ? System.currentTimeMillis() - t : -1;
    }

    /** 快速清单：只读内存快照 + 记录集，不碰 PM/DPM。 */
    static Result listWorkAppsFast(Context context) {
        java.util.Set<String> recorded = recordedClones(context);
        java.util.List<String> cloned;
        java.util.List<String> frozen;
        synchronized (LIST_CACHE_LOCK) {
            cloned = new ArrayList<String>(cachedCloned);
            frozen = new ArrayList<String>(cachedFrozen);
        }
        if (cloned.isEmpty() && !recorded.isEmpty()
                && listCacheUpdatedMs == 0) {
            // 进程刚起、快照未填充：先用记录集兜底，
            // 后台刷新完成后下一次查询即准确。
            cloned = new ArrayList<String>(recorded);
        }
        Result result = Result.ok("共 " + cloned.size() + " 个分身");
        Bundle data = new Bundle();
        data.putStringArray(Proto.KEY_CLONED,
                cloned.toArray(new String[cloned.size()]));
        data.putStringArray(Proto.KEY_FROZEN,
                frozen.toArray(new String[frozen.size()]));
        data.putStringArray(Proto.KEY_RECORDED,
                recorded.toArray(new String[recorded.size()]));
        data.putLong(Proto.KEY_PROFILE_CREATED_AT,
                profileCreatedAt(context));
        result.data = data;
        return result;
    }

    static Result listWorkApps(Context context) {
        if (!isInWorkProfile(context)) {
            return Result.fail("不在双开空间内部", Proto.CODE_NOT_WORK);
        }
        boolean firstList = !prefs(context)
                .contains(Proto.PREF_RECORDED_CLONES);
        reconcilePendingInstall(context);
        reconcilePendingUninstall(context);
        Set<String> recorded = recordedClones(context);
        List<String> cloned = new ArrayList<String>();
        List<String> frozen = new ArrayList<String>();
        try {
            PackageManager pm = context.getPackageManager();
            List<ApplicationInfo> all = pm.getInstalledApplications(
                    PackageManager.MATCH_UNINSTALLED_PACKAGES);
            for (ApplicationInfo info : all) {
                String pkg = info.packageName;
                if (pkg.equals(context.getPackageName())) {
                    continue;
                }
                boolean installed =
                        (info.flags & ApplicationInfo.FLAG_INSTALLED) != 0;
                if (!installed) {
                    continue;
                }
                boolean system =
                        (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                if (firstList && !system
                        && pm.getLaunchIntentForPackage(pkg) != null) {
                    // 迁移种子化：v1.x 已双开的非系统应用记入名单，
                    // 之后列表只认名单，避免内部直装应用冒充分身。
                    recorded.add(pkg);
                }
                if (!recorded.contains(pkg)) {
                    continue;
                }
                cloned.add(pkg);
                if (isHiddenHere(context, pkg)) {
                    frozen.add(pkg);
                }
            }
        } catch (Exception e) {
            return Result.fail("读取分身列表失败：" + e.getMessage());
        }
        if (firstList) {
            prefs(context).edit().putStringSet(
                    Proto.PREF_RECORDED_CLONES, recorded).apply();
        }
        // 记录里有、但已被卸载的，顺手清理（批量一次写入）。
        synchronized (RECORD_LOCK) {
            Set<String> rec2 = recordedClones(context);
            boolean changed = false;
            for (String pkg : new ArrayList<String>(rec2)) {
                if (!isInstalledHere(context, pkg)) {
                    changed |= rec2.remove(pkg);
                }
            }
            if (changed) {
                prefs(context).edit().putStringSet(
                        Proto.PREF_RECORDED_CLONES, rec2).commit();
            }
        }
        updateListCache(cloned, frozen);
        Result result = Result.ok("共 " + cloned.size() + " 个分身");
        Bundle data = new Bundle();
        data.putStringArray(Proto.KEY_CLONED,
                cloned.toArray(new String[cloned.size()]));
        data.putStringArray(Proto.KEY_FROZEN,
                frozen.toArray(new String[frozen.size()]));
        Set<String> rec = recordedClones(context);
        data.putStringArray(Proto.KEY_RECORDED,
                rec.toArray(new String[rec.size()]));
        result.data = data;
        return result;
    }

    // ---------------------------------------------------------------- 克隆与管理

    // ---------------------------------------------------------------- 异步双开状态（v2.2）

    private static final Object CLONE_STATE_LOCK = new Object();
    // v2.3: 克隆状态内存快照，clone_status 只读它 + prefs。
    private static volatile String snapClonePkg;
    private static volatile String snapCloneState;
    private static volatile String snapCloneMsg;
    private static volatile String snapCloneMethod;
    private static volatile long snapCloneStartMs;
    private static volatile String snapCloneThread;

    static String cloneThreadState() {
        String t = snapCloneThread;
        return t != null ? t : "";
    }

    /** 记录内部双开进度（running/done/failed），进程重启后仍可查。 */
    static void saveWorkCloneState(Context context, String pkg,
                                   String state, String message,
                                   String method, long startMs) {
        synchronized (CLONE_STATE_LOCK) {
            SharedPreferences.Editor e = prefs(context).edit();
            e.putString(Proto.PREF_WORK_CLONE_PKG, pkg);
            e.putString(Proto.PREF_WORK_CLONE_STATE, state);
            e.putString(Proto.PREF_WORK_CLONE_MSG, message);
            e.putString(Proto.PREF_WORK_CLONE_METHOD, method);
            if (startMs > 0) {
                e.putLong(Proto.PREF_WORK_CLONE_START, startMs);
            }
            if (!"running".equals(state)) {
                e.putLong(Proto.PREF_WORK_CLONE_FINISH,
                        System.currentTimeMillis());
            }
            // apply 而非 commit：受理路径不能等磁盘同步写。
            e.apply();
            snapClonePkg = pkg;
            snapCloneState = state;
            snapCloneMsg = message;
            snapCloneMethod = method;
            if (startMs > 0) {
                snapCloneStartMs = startMs;
            }
            snapCloneThread = Thread.currentThread().getName()
                    + "/" + state;
        }
    }

    private static Result cloneStateResult(Context context, String pkg,
                                           boolean ok, String message,
                                           String code) {
        Result r = new Result(ok, message, code);
        Bundle data = new Bundle();
        SharedPreferences p = prefs(context);
        data.putString(Proto.KEY_CLONE_STATE,
                p.getString(Proto.PREF_WORK_CLONE_STATE, ""));
        data.putString(Proto.KEY_CLONE_METHOD,
                p.getString(Proto.PREF_WORK_CLONE_METHOD, ""));
        long start = p.getLong(Proto.PREF_WORK_CLONE_START, 0);
        data.putLong(Proto.KEY_CLONE_ELAPSED_MS,
                start > 0 ? System.currentTimeMillis() - start : 0);
        data.putString(Proto.KEY_CLONE_THREAD, cloneThreadState());
        data.putString(Proto.KEY_ACTIVE_CLONE,
                WorkService.activeClonePkg());
        // 内部日志回传个人版：复制日志时能看到克隆方法/耗时/失败点，
        // 否则个人版日志只有「发起双开」，定位不了内部卡在哪。
        String dump = DiagLog.dump();
        if (dump.length() > 6000) {
            dump = dump.substring(dump.length() - 6000);
        }
        data.putString(Proto.KEY_WORK_LOG, dump);
        r.data = data;
        return r;
    }

    /**
     * v2.3 快速状态查询：只读内存快照 + prefs + 日志，
     * 永不调用 PM/DPM/labelFor。克隆线程卡在系统调用里时，
     * 本方法仍立即返回 running + 已用时 + 方法 + 内部日志。
     * 成功判定靠克隆线程完成时写入的 done 状态；若进程被杀
     * 后状态残留 running 超 5 分钟且无活动任务，判中断。
     */
    static Result cloneStatusFast(Context context, String pkg,
                                  String labelHint) {
        String label = labelHint != null && labelHint.length() > 0
                ? labelHint : pkg;
        SharedPreferences p = prefs(context);
        String statePkg = snapClonePkg != null ? snapClonePkg
                : p.getString(Proto.PREF_WORK_CLONE_PKG, null);
        String state = snapCloneState != null ? snapCloneState
                : p.getString(Proto.PREF_WORK_CLONE_STATE, "");
        String msg = snapCloneMsg != null ? snapCloneMsg
                : p.getString(Proto.PREF_WORK_CLONE_MSG, "");
        long start = snapCloneStartMs > 0 ? snapCloneStartMs
                : p.getLong(Proto.PREF_WORK_CLONE_START, 0);
        long elapsed = start > 0
                ? System.currentTimeMillis() - start : 0;
        if (pkg == null || !pkg.equals(statePkg)) {
            // 快照里是别的应用：若本应用已记录为分身则视为已双开。
            if (recordedClones(context).contains(pkg)) {
                return cloneStateResult(context, pkg, true,
                        "已双开「" + label + "」",
                        Proto.CODE_CLONE_DONE);
            }
            return cloneStateResult(context, pkg, false,
                    "「" + label + "」还没有开始双开",
                    "clone_not_started");
        }
        if ("done".equals(state)
                || recordedClones(context).contains(pkg)
                        && !"running".equals(state)) {
            return cloneStateResult(context, pkg, true,
                    msg != null && msg.length() > 0 ? msg
                            : "已双开「" + label + "」",
                    Proto.CODE_CLONE_DONE);
        }
        if ("running".equals(state)) {
            if (elapsed > 5 * 60 * 1000L
                    && !WorkService.isCloneActive(pkg)
                    && !CloneService.isActive(pkg)) {
                String failMsg = "「" + label + "」双开被系统中断。"
                        + "请先到应用抽屉「工作」标签页暂停再开启"
                        + "工作应用，或重启手机后重试。";
                saveWorkCloneState(context, pkg, "failed", failMsg,
                        snapCloneMethod, 0);
                DiagLog.log("双开状态判定中断(快速) " + pkg
                        + " elapsedMs=" + elapsed);
                DiagLog.flush();
                return cloneStateResult(context, pkg, false, failMsg,
                        Proto.CODE_FAILED);
            }
            return cloneStateResult(context, pkg, false,
                    "正在双开「" + label + "」…",
                    Proto.CODE_CLONE_RUNNING);
        }
        if ("failed".equals(state)) {
            return cloneStateResult(context, pkg, false,
                    msg != null && msg.length() > 0 ? msg
                            : "「" + label + "」双开失败",
                    Proto.CODE_FAILED);
        }
        return cloneStateResult(context, pkg, false,
                "「" + label + "」还没有开始双开",
                "clone_not_started");
    }

    /** v2.3 轻量 ping：克隆进行中也立即应答，带克隆线程状态。 */
    static Result pingFast(Context context) {
        Result r = Result.ok("通道正常");
        Bundle data = new Bundle();
        data.putString(Proto.KEY_ACTIVE_CLONE,
                WorkService.activeClonePkg());
        data.putString(Proto.KEY_CLONE_THREAD, cloneThreadState());
        data.putString(Proto.KEY_CLONE_STATE,
                snapCloneState != null ? snapCloneState : "");
        data.putLong(Proto.KEY_PROFILE_CREATED_AT,
                profileCreatedAt(context));
        data.putString(Proto.KEY_AFFILIATION, cachedAffiliationDiag);
        data.putString(Proto.KEY_INSTALL_POLICY,
                installPolicyDiag(context));
        String dump = DiagLog.dump();
        if (dump.length() > 6000) {
            dump = dump.substring(dump.length() - 6000);
        }
        data.putString(Proto.KEY_WORK_LOG, dump);
        r.data = data;
        return r;
    }

    /** 应用 APK 文件清单（base + splits），仅同资料内可见时可用。 */
    private static java.util.List<java.io.File> apkFiles(
            Context context, String pkg) {
        java.util.List<java.io.File> files =
                new ArrayList<java.io.File>();
        try {
            ApplicationInfo info = context.getPackageManager()
                    .getApplicationInfo(pkg,
                            PackageManager.MATCH_UNINSTALLED_PACKAGES);
            if (info.sourceDir != null) {
                files.add(new java.io.File(info.sourceDir));
            }
            if (info.splitSourceDirs != null) {
                for (String dir : info.splitSourceDirs) {
                    if (dir != null) {
                        files.add(new java.io.File(dir));
                    }
                }
            }
        } catch (Exception e) {
            // v2.4 真机日志：内部 PM 看不到只装在个人版的应用，
            // 这里必然失败——所以 APK 路径必须由个人版带入。
            DiagLog.log("内部读取 APK 清单失败 " + pkg + ": "
                    + e.getMessage() + "（个人版应用内部不可见，"
                    + "应由个人版带入路径）");
        }
        return files;
    }

    private static String apkSummary(java.util.List<java.io.File> files) {
        long total = 0;
        for (java.io.File f : files) {
            try {
                total += f.length();
            } catch (Exception ignored) {
            }
        }
        return "files=" + files.size() + " sizeMB="
                + String.format(java.util.Locale.ROOT, "%.1f",
                        total / 1048576.0);
    }

    static Result clonePackage(Context context, String pkg) {
        return clonePackage(context, pkg, null, 0, 0, null, null, false);
    }

    static Result clonePackage(Context context, String pkg,
                               String labelHint, double sizeMbHint,
                               int fileCountHint) {
        return clonePackage(context, pkg, labelHint, sizeMbHint,
                fileCountHint, null, null, false);
    }

    /**
     * v2.4 双开（真机日志驱动的架构变更）：
     * - installExistingPackage 在本机恒失败：SecurityException
     *   "neither the device owner or affiliated user's profile
     *   owner"——该 API 要求资料与 device owner affiliated，
     *   普通工作资料不满足。用户应用一律改走 PackageInstaller
     *   复制 APK 安装（Shelter 同路线），系统应用走
     *   enableSystemApp。
     * - APK 路径/URI 由个人版带入（apkPaths/apkUris）：内部
     *   PackageManager 看不到只装在个人版的应用，内部查路径
     *   必然 files=0（v2.3 日志实证）。
     * 本方法在 CloneService 后台线程同步执行并落状态；
     * 前台进度由 BridgeActivity 显示，进程靠 FGS 防冻结。
     */
    // v3.1 统一克隆门闩：前台 CloneService、Bridge fallback
    // 线程、Messenger 旧路径共用，防并发克隆同一包覆盖
    // 暂存文件/session。
    private static final java.util.concurrent.atomic
            .AtomicReference<String> CLONE_GATE =
            new java.util.concurrent.atomic
                    .AtomicReference<String>();

    static Result clonePackage(Context context, String pkg,
                               String labelHint, double sizeMbHint,
                               int fileCountHint,
                               String[] apkPaths, String[] apkUris,
                               boolean systemHint) {
        if (pkg != null && !CLONE_GATE.compareAndSet(null, pkg)) {
            String active = CLONE_GATE.get();
            DiagLog.log("克隆门闩拒绝 pkg=" + pkg
                    + " active=" + active);
            return Result.fail(pkg.equals(active)
                    ? "这个应用正在双开，请稍候"
                    : "另一个应用正在双开，请稍候",
                    "clone_busy");
        }
        try {
            return clonePackageLocked(context, pkg, labelHint,
                    sizeMbHint, fileCountHint, apkPaths, apkUris,
                    systemHint);
        } finally {
            if (pkg != null) {
                CLONE_GATE.compareAndSet(pkg, null);
            }
        }
    }

    private static Result clonePackageLocked(Context context,
                               String pkg,
                               String labelHint, double sizeMbHint,
                               int fileCountHint,
                               String[] apkPaths, String[] apkUris,
                               boolean systemHint) {
        final long startMs = System.currentTimeMillis();
        if (pkg == null || pkg.length() == 0) {
            return Result.fail("没有指定要双开的应用");
        }
        if (pkg.equals(context.getPackageName())) {
            return Result.fail("双开空间本身不需要双开");
        }
        if (!isInWorkProfile(context)) {
            return Result.fail("不在双开空间内部，无法双开",
                    Proto.CODE_NOT_WORK);
        }
        String label = labelHint != null && labelHint.length() > 0
                ? labelHint : labelFor(context, pkg);
        boolean system = systemHint || isSystemApp(context, pkg);
        int pathCount = apkPaths != null ? apkPaths.length : 0;
        int uriCount = apkUris != null ? apkUris.length : 0;
        DiagLog.log("双开开始 " + pkg + " label=" + label
                + " system=" + system
                + " hintSizeMB=" + sizeMbHint
                + " hintFiles=" + fileCountHint
                + " apkPaths=" + pathCount + " apkUris=" + uriCount
                + " method=" + (system ? "enableSystemApp"
                        : "packageInstaller")
                + " thread=" + Thread.currentThread().getName());
        DiagLog.log("资料诊断 " + affiliationDiagnostics(context));
        // v3.0: 安装前再解除一次安装限制（Messenger 双开路径
        // 不经 Bridge 预检；本方法在后台线程，DPM 调用安全）。
        if (!system) {
            ensureInstallPolicy(context, "clone_start", true);
        }
        DiagLog.flush();
        saveWorkCloneState(context, pkg, "running",
                "正在双开「" + label + "」…",
                system ? "enableSystemApp" : "packageInstaller",
                startMs);
        Result result;
        try {
            result = doClonePackage(context, pkg, label, system,
                    apkPaths, apkUris);
        } catch (Exception e) {
            DiagLog.log("双开异常 " + pkg + ": "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
            result = Result.fail("「" + label + "」双开失败："
                    + e.getMessage());
        }
        long duration = System.currentTimeMillis() - startMs;
        DiagLog.log("双开结束 " + pkg + " ok=" + result.ok
                + " durationMs=" + duration
                + " msg=" + result.message);
        DiagLog.flush();
        synchronized (CLONE_STATE_LOCK) {
            SharedPreferences p = prefs(context);
            if (pkg.equals(p.getString(Proto.PREF_WORK_CLONE_PKG, null))
                    && "running".equals(
                            p.getString(Proto.PREF_WORK_CLONE_STATE, ""))) {
                saveWorkCloneState(context, pkg,
                        result.ok ? "done" : "failed", result.message,
                        p.getString(Proto.PREF_WORK_CLONE_METHOD, ""), 0);
            }
        }
        return result;
    }

    private static Result doClonePackage(Context context, String pkg,
                                         String label, boolean system,
                                         String[] apkPaths,
                                         String[] apkUris) {
        if (isInstalledHere(context, pkg)) {
            recordClone(context, pkg, true);
            if (isHiddenHere(context, pkg)) {
                Result r = setFrozen(context, pkg, false);
                return r.ok
                        ? Result.ok("「" + label + "」分身已恢复显示")
                        : r;
            }
            return Result.ok("「" + label + "」已经双开过了");
        }
        DevicePolicyManager dpm = dpm(context);
        if (dpm == null) {
            return Result.fail("系统服务不可用，请稍后重试");
        }
        if (system) {
            try {
                long t0 = System.currentTimeMillis();
                dpm.enableSystemApp(adminComponent(context), pkg);
                DiagLog.log("enableSystemApp " + pkg + " durationMs="
                        + (System.currentTimeMillis() - t0)
                        + " installed=" + isInstalledHere(context, pkg));
                if (isInstalledHere(context, pkg)) {
                    recordClone(context, pkg, true);
                    return cloneOkResult(context, pkg, label);
                }
            } catch (Exception e) {
                DiagLog.log("enableSystemApp 失败 " + pkg + ": "
                        + e.getClass().getSimpleName() + " "
                        + e.getMessage());
            }
            return Result.fail("「" + label + "」是系统应用，"
                    + "系统不允许把它双开到这里。");
        }
        // 用户应用：PackageInstaller 复制 APK 为主方法（唯一方法）。
        // 来源优先个人版带入的路径/URI；都没有时退回内部查
        // （应用已部分可见等少数情况），仍无则明确报错。
        java.util.List<String> paths = new ArrayList<String>();
        if (apkPaths != null) {
            for (String p : apkPaths) {
                if (p != null && p.length() > 0) paths.add(p);
            }
        }
        java.util.List<String> uris = new ArrayList<String>();
        if (apkUris != null) {
            for (String u : apkUris) {
                if (u != null && u.length() > 0) uris.add(u);
            }
        }
        if (paths.isEmpty() && uris.isEmpty()) {
            for (java.io.File f : apkFiles(context, pkg)) {
                paths.add(f.getAbsolutePath());
            }
        }
        Result installed = installViaPackageInstaller(
                context, pkg, label, paths, uris);
        if (installed.ok || isInstalledHere(context, pkg)) {
            recordClone(context, pkg, true);
            return cloneOkResult(context, pkg, label);
        }
        return installed;
    }

    private static Result cloneOkResult(Context context, String pkg,
                                        String label) {
        if (context.getPackageManager()
                .getLaunchIntentForPackage(pkg) == null) {
            return Result.ok("已双开「" + label
                    + "」，但它没有桌面入口，可能无法直接打开");
        }
        return Result.ok("已双开「" + label + "」");
    }

    /**
     * v2.8 分包同目录证据：分包与 base 位于同一
     * /data/app/&lt;pkg&gt;-.../ 目录且文件名为 split_*.apk。
     * 配置分包 archive=null 时以此接受，签名与包名一致性
     * 由 PackageInstaller session 系统校验兜底。
     */
    private static boolean isSameAppDirSplit(String splitPath,
                                             String basePath) {
        if (splitPath == null || basePath == null) {
            return false;
        }
        try {
            java.io.File split = new java.io.File(splitPath)
                    .getCanonicalFile();
            java.io.File base = new java.io.File(basePath)
                    .getCanonicalFile();
            java.io.File splitDir = split.getParentFile();
            java.io.File baseDir = base.getParentFile();
            return splitDir != null && baseDir != null
                    && splitDir.equals(baseDir)
                    && splitDir.getAbsolutePath()
                            .startsWith("/data/app/")
                    && split.getName().startsWith("split_")
                    && split.getName().endsWith(".apk");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * PackageInstaller 整组安装 base+split。
     * 来源逐个落到内部缓存并校验包名：先试个人版带入的
     * 文件路径（/data/app 下 APK 通常可读），读不到再试
     * content URI（个人版 ApkProvider + Uri 授权转发）。
     * 每份来源的可读性都写日志，真机一次即可判定哪条通。
     */
    private static Result installViaPackageInstaller(
            Context context, String pkg, String label,
            java.util.List<String> paths,
            java.util.List<String> uris) {
        long t0 = System.currentTimeMillis();
        int count = Math.max(paths.size(), uris.size());
        if (count == 0) {
            return Result.fail("「" + label + "」双开失败：没有拿到"
                    + "它的安装文件。请回到日常版重新发起双开，"
                    + "或复制诊断日志反馈。");
        }
        PackageManager pm = context.getPackageManager();
        java.io.File cacheDir = new java.io.File(
                context.getCacheDir(), "clone-apks");
        if (!cacheDir.exists()) {
            cacheDir.mkdirs();
        }
        java.util.List<java.io.File> staged =
                new ArrayList<java.io.File>();
        long total = 0;
        try {
            for (int i = 0; i < count; i++) {
                String path = i < paths.size() ? paths.get(i) : null;
                String uri = i < uris.size() ? uris.get(i) : null;
                java.io.File dest = new java.io.File(cacheDir,
                        pkg + "-" + i + ".apk");
                boolean copied = false;
                if (path != null) {
                    java.io.File src = new java.io.File(path);
                    boolean readable = src.canRead() && src.length() > 0;
                    DiagLog.log("APK 来源[" + i + "] path=" + path
                            + " canRead=" + readable
                            + " len=" + src.length());
                    if (readable) {
                        copied = copyStream(
                                new java.io.FileInputStream(src), dest);
                    }
                }
                if (!copied && uri != null) {
                    DiagLog.log("APK 来源[" + i + "] 改试 URI " + uri);
                    try {
                        java.io.InputStream in = context
                                .getContentResolver()
                                .openInputStream(Uri.parse(uri));
                        if (in != null) {
                            copied = copyStream(in, dest);
                        }
                    } catch (Exception e) {
                        DiagLog.log("APK URI 读取失败[" + i + "]: "
                                + e.getClass().getSimpleName() + " "
                                + e.getMessage());
                    }
                }
                if (!copied || dest.length() <= 0) {
                    return Result.fail("「" + label + "」双开失败："
                            + "读不到它的安装文件（第 " + (i + 1)
                            + " 份）。请复制诊断日志反馈。");
                }
                // v2.8: getPackageArchiveInfo 对配置分包
                // (split_config.*) 返回 null（真机日志
                // 磁力搜索神器 splits=4，base 可读、分包
                // archive=null 被误杀）。base 严格校验包名；
                // 分包 archive 非空时包名必须一致，archive
                // 为 null 时要求与 base 同一 /data/app 目录
                // 且文件名为 split_* 才接受，分包签名/包名
                // 一致性交给 PackageInstaller 系统校验。
                // 路径来自个人版 ApplicationInfo 且 HMAC 覆盖，
                // URI 兜底时从 URI 的 path 参数取同一证据。
                String effectivePath = path;
                if (effectivePath == null && uri != null) {
                    try {
                        effectivePath = Uri.parse(uri)
                                .getQueryParameter("path");
                    } catch (Exception ignored) {
                    }
                }
                String basePath = !paths.isEmpty() ? paths.get(0)
                        : (!uris.isEmpty()
                                ? Uri.parse(uris.get(0))
                                        .getQueryParameter("path")
                                : null);
                android.content.pm.PackageInfo archive =
                        pm.getPackageArchiveInfo(dest.getAbsolutePath(), 0);
                if (archive != null
                        && pkg.equals(archive.packageName)) {
                    DiagLog.log("校验[" + (i == 0 ? "base" : "split")
                            + " " + i + "] archive=" + archive.packageName
                            + " 通过");
                } else if (archive != null) {
                    DiagLog.log("安装包名校验失败[" + i + "] archive="
                            + archive.packageName + " 期望=" + pkg);
                    return Result.fail("「" + label + "」双开失败："
                            + "安装文件校验不通过，已中止。");
                } else if (i > 0 && isSameAppDirSplit(
                        effectivePath, basePath)) {
                    DiagLog.log("校验[split " + i
                            + "] archive=null 按同目录分包接受 file="
                            + new java.io.File(effectivePath).getName());
                } else {
                    DiagLog.log("安装包名校验失败[" + i
                            + "] archive=null path=" + effectivePath);
                    return Result.fail("「" + label + "」双开失败："
                            + "安装文件校验不通过，已中止。");
                }
                staged.add(dest);
                total += dest.length();
            }
        } catch (Exception e) {
            DiagLog.log("准备安装文件异常 " + pkg + ": "
                    + e.getClass().getSimpleName() + " " + e.getMessage());
            cleanupStaged(staged);
            return Result.fail("「" + label + "」双开失败："
                    + e.getMessage() + "。请复制诊断日志反馈。");
        }
        boolean canInstall = canRequestInstalls(context);
        DiagLog.log("PackageInstaller 开始 " + pkg + " "
                + apkSummary(staged)
                + " canRequestInstalls=" + canInstall);
        DiagLog.flush();
        PackageInstaller installer = pm.getPackageInstaller();
        PackageInstaller.Session session = null;
        int sessionId = -1;
        boolean keepSession = false;
        try {
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(
                            PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(pkg);
            params.setSize(total);
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    params.setRequireUserAction(
                            PackageInstaller.SessionParams
                                    .USER_ACTION_NOT_REQUIRED);
                } catch (Exception ignored) {
                }
            }
            sessionId = installer.createSession(params);
            session = installer.openSession(sessionId);
            for (int i = 0; i < staged.size(); i++) {
                java.io.File f = staged.get(i);
                String name = i == 0 ? "base.apk" : "split" + i + ".apk";
                java.io.InputStream in =
                        new java.io.FileInputStream(f);
                java.io.OutputStream out = session.openWrite(
                        name, 0, f.length());
                try {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                    session.fsync(out);
                } finally {
                    try { out.close(); } catch (Exception ignored) {}
                    try { in.close(); } catch (Exception ignored) {}
                }
            }
            InstallStatusReceiver.Expectation expectation =
                    InstallStatusReceiver.expect(sessionId, pkg);
            savePendingInstall(context, pkg, label, sessionId);
            Intent statusIntent = new Intent(
                    InstallStatusReceiver.ACTION);
            statusIntent.setPackage(context.getPackageName());
            statusIntent.putExtra(
                    PackageInstaller.EXTRA_SESSION_ID, sessionId);
            int flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) {
                flags |= android.app.PendingIntent.FLAG_MUTABLE;
            }
            android.app.PendingIntent pending =
                    android.app.PendingIntent.getBroadcast(
                            context, sessionId, statusIntent, flags);
            session.commit(pending.getIntentSender());
            DiagLog.log("PackageInstaller 已提交 " + pkg
                    + " session=" + sessionId
                    + " canRequestInstalls=" + canInstall);
            DiagLog.flush();
            // v2.9: 等待 300 秒，每 5 秒轮询是否已装入
            // （确认点得晚/回调丢失时靠轮询收敛成功）。
            // 确认页由前台 BridgeActivity 拉起，见
            // InstallStatusReceiver；超时不放弃 session，
            // 迟到成功靠持久化待确认安装对账。
            boolean finished = false;
            long waitDeadline = System.currentTimeMillis()
                    + 300 * 1000L;
            int polls = 0;
            while (System.currentTimeMillis() < waitDeadline) {
                if (expectation.latch.await(5,
                        java.util.concurrent.TimeUnit.SECONDS)) {
                    finished = true;
                    break;
                }
                polls++;
                if (isInstalledHere(context, pkg)) {
                    DiagLog.log("安装轮询命中已装入 pkg=" + pkg
                            + " session=" + sessionId
                            + " polls=" + polls
                            + " confirmWaitMs="
                            + (expectation.confirmSinceMs > 0
                                    ? System.currentTimeMillis()
                                            - expectation
                                                    .confirmSinceMs
                                    : 0));
                    onPendingInstallSuccess(context, pkg,
                            sessionId, false);
                    InstallStatusReceiver.forget(sessionId);
                    return Result.ok("已双开「" + label + "」");
                }
                if (polls % 6 == 0) {
                    DiagLog.log("安装等待中 pkg=" + pkg
                            + " session=" + sessionId
                            + " waitedMs="
                            + (System.currentTimeMillis() - t0)
                            + " confirmPending="
                            + (expectation.confirmIntent != null)
                            + " confirmWaitMs="
                            + (expectation.confirmSinceMs > 0
                                    ? System.currentTimeMillis()
                                            - expectation
                                                    .confirmSinceMs
                                    : 0));
                }
            }
            DiagLog.log("PackageInstaller 结果 " + pkg
                    + " finished=" + finished
                    + " status=" + expectation.status
                    + " name=" + InstallStatusReceiver
                            .statusName(expectation.status)
                    + " message=" + expectation.message
                    + " durationMs="
                    + (System.currentTimeMillis() - t0)
                    + " confirmWaitMs="
                    + (expectation.confirmSinceMs > 0
                            ? System.currentTimeMillis()
                                    - expectation.confirmSinceMs
                            : 0));
            DiagLog.flush();
            if (isInstalledHere(context, pkg)) {
                onPendingInstallSuccess(context, pkg, sessionId,
                        !finished);
                InstallStatusReceiver.forget(sessionId);
                return Result.ok("已双开「" + label + "」");
            }
            if (!finished) {
                // 不放弃 session、不清待确认记录：用户之后在
                // 确认页点确认，迟到成功仍能对账成双开成功。
                keepSession = true;
                return Result.fail("「" + label + "」还在等系统确认："
                        + "如果看到安装确认页请点确认；没看到就回"
                        + "日常版刷新，或重新发起双开后按提示允许"
                        + "安装。确认完成后分身会自动出现。");
            }
            clearPendingInstall(context, pkg, sessionId);
            if (expectation.status
                    == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                return Result.fail("「" + label + "」双开需要系统确认："
                        + "请处理安装确认弹窗，或回来重试。");
            }
            return Result.fail("「" + label + "」双开失败（系统拒绝"
                    + "安装，状态码 " + expectation.status + " "
                    + InstallStatusReceiver
                            .statusName(expectation.status)
                    + "）。这个应用可能不允许双开；可以换个应用"
                    + "试试，或复制诊断日志反馈。"
                    + (expectation.message != null
                            && expectation.message.length() > 0
                            ? "\n系统信息：" + expectation.message : ""));
        } catch (Exception e) {
            DiagLog.log("PackageInstaller 异常 " + pkg + ": "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
            if (isInstalledHere(context, pkg)) {
                onPendingInstallSuccess(context, pkg, sessionId,
                        false);
                return Result.ok("已双开「" + label + "」");
            }
            clearPendingInstall(context, pkg, sessionId);
            return Result.fail("「" + label + "」双开失败："
                    + e.getMessage() + "。请重试或复制诊断日志反馈。");
        } finally {
            if (session != null) {
                try { session.close(); } catch (Exception ignored) {}
            }
            if (sessionId >= 0 && !keepSession
                    && !isInstalledHere(context, pkg)) {
                try {
                    installer.abandonSession(sessionId);
                } catch (Exception ignored) {
                }
            }
            cleanupStaged(staged);
        }
    }

    private static boolean copyStream(java.io.InputStream in,
                                      java.io.File dest) {
        java.io.OutputStream out = null;
        try {
            out = new java.io.FileOutputStream(dest);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            return dest.length() > 0;
        } catch (Exception e) {
            DiagLog.log("复制 APK 失败: "
                    + e.getClass().getSimpleName() + " " + e.getMessage());
            return false;
        } finally {
            try { in.close(); } catch (Exception ignored) {}
            if (out != null) {
                try { out.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static void cleanupStaged(
            java.util.List<java.io.File> staged) {
        for (java.io.File f : staged) {
            try { f.delete(); } catch (Exception ignored) {}
        }
    }

    static Result setFrozen(Context context, String pkg, boolean freeze) {
        if (!isInWorkProfile(context)) {
            return Result.fail("不在双开空间内部", Proto.CODE_NOT_WORK);
        }
        if (pkg == null || pkg.equals(context.getPackageName())) {
            return Result.fail("不能冻结双开空间本身");
        }
        if (!recordedClones(context).contains(pkg)) {
            return Result.fail("这个应用不是分身，不能这样操作");
        }
        String label = labelFor(context, pkg);
        try {
            DevicePolicyManager dpm = dpm(context);
            boolean ok = dpm != null && dpm.setApplicationHidden(
                    adminComponent(context), pkg, freeze);
            if (ok) {
                synchronized (LIST_CACHE_LOCK) {
                    if (freeze) {
                        cachedFrozen.add(pkg);
                    } else {
                        cachedFrozen.remove(pkg);
                    }
                    listCacheUpdatedMs = System.currentTimeMillis();
                }
                DiagLog.log((freeze ? "冻结 " : "解冻 ") + pkg);
                return Result.ok(freeze
                        ? "已冻结「" + label + "」分身，数据保留"
                        : "已解冻「" + label + "」分身");
            }
            return Result.fail((freeze ? "冻结" : "解冻") + "「" + label
                    + "」失败，这个应用可能不允许这样操作");
        } catch (Exception e) {
            return Result.fail((freeze ? "冻结" : "解冻") + "失败："
                    + e.getMessage());
        }
    }

    static Result setAllFrozen(Context context, boolean freeze) {
        Result list = listWorkApps(context);
        if (!list.ok || list.data == null) {
            return list;
        }
        String[] cloned = list.data.getStringArray(Proto.KEY_CLONED);
        if (cloned == null || cloned.length == 0) {
            return Result.ok("还没有分身");
        }
        int done = 0;
        int failed = 0;
        for (String pkg : cloned) {
            if (setFrozen(context, pkg, freeze).ok) {
                done++;
            } else {
                failed++;
            }
        }
        String msg = freeze
                ? "已暂停 " + done + " 个分身（冻结，数据保留）"
                : "已恢复 " + done + " 个分身";
        if (failed > 0) {
            msg += "，" + failed + " 个没成功";
            return new Result(done > 0, msg,
                    done > 0 ? Proto.CODE_OK : Proto.CODE_FAILED);
        }
        return Result.ok(msg);
    }

    // ---------------------------------------------------------------- 取消双开（v3.2）

    /**
     * v3.2 解除阻止卸载分身的工作政策限制（资料所有者可清）。
     * 与 v3.0 安装限制同源：受管理资料默认/残留策略可能置位
     * DISALLOW_UNINSTALL_APPS（禁止卸载应用）或
     * DISALLOW_APPS_CONTROL（禁止应用控制，含卸载入口），
     * 用户点取消双开只会看到没反应/被政策禁用。IT 管理员
     * 就是我们自己，主动清除并记录 before/after。
     * 返回仍被限制的 key 摘要（空串=已解除）。
     */
    private static volatile long lastUninstallPolicyMs;

    static String ensureUninstallPolicy(Context context,
                                        String reason) {
        if (!isInWorkProfile(context)) {
            return "";
        }
        long now = System.currentTimeMillis();
        boolean force = reason != null
                && reason.startsWith("uninstall");
        if (!force && now - lastUninstallPolicyMs < 60000) {
            return "";
        }
        lastUninstallPolicyMs = now;
        DevicePolicyManager dpm = dpm(context);
        String[] keys = {
                UserManager.DISALLOW_UNINSTALL_APPS,
                UserManager.DISALLOW_APPS_CONTROL};
        StringBuilder before = new StringBuilder();
        StringBuilder cleared = new StringBuilder();
        StringBuilder errors = new StringBuilder();
        for (String key : keys) {
            boolean blocked = hasRestriction(context, key);
            if (before.length() > 0) before.append(',');
            before.append(key).append('=').append(blocked);
            if (!blocked || dpm == null) {
                continue;
            }
            try {
                dpm.clearUserRestriction(adminComponent(context), key);
                if (cleared.length() > 0) cleared.append(',');
                cleared.append(key);
            } catch (Exception e) {
                if (errors.length() > 0) errors.append(',');
                errors.append(key).append(':')
                        .append(e.getClass().getSimpleName())
                        .append(' ').append(e.getMessage());
            }
        }
        StringBuilder still = new StringBuilder();
        for (String key : keys) {
            if (hasRestriction(context, key)) {
                if (still.length() > 0) still.append(',');
                still.append(key);
            }
        }
        DiagLog.log("卸载政策[" + reason + "] before=" + before
                + " cleared=[" + cleared + "] stillBlocked=["
                + still + "] errors=[" + errors + "]");
        return still.toString();
    }

    static void saveWorkUninstallState(Context context, String pkg,
                                       String label, String state,
                                       String message) {
        SharedPreferences.Editor e = prefs(context).edit();
        e.putString(Proto.PREF_WORK_UNINSTALL_PKG, pkg);
        e.putString(Proto.PREF_WORK_UNINSTALL_LABEL, label);
        e.putString(Proto.PREF_WORK_UNINSTALL_STATE, state);
        e.putString(Proto.PREF_WORK_UNINSTALL_MSG, message);
        if ("running".equals(state)) {
            e.putLong(Proto.PREF_WORK_UNINSTALL_START,
                    System.currentTimeMillis());
        }
        e.commit();
    }

    static String workUninstallState(Context context, String pkg) {
        SharedPreferences p = prefs(context);
        if (pkg == null || !pkg.equals(p.getString(
                Proto.PREF_WORK_UNINSTALL_PKG, null))) {
            return "";
        }
        return p.getString(Proto.PREF_WORK_UNINSTALL_STATE, "");
    }

    static String workUninstallMsg(Context context, String pkg) {
        SharedPreferences p = prefs(context);
        if (pkg == null || !pkg.equals(p.getString(
                Proto.PREF_WORK_UNINSTALL_PKG, null))) {
            return "";
        }
        return p.getString(Proto.PREF_WORK_UNINSTALL_MSG, "");
    }

    /**
     * 待核实卸载对账：分身已不在本资料即成功，清理记录。
     * 系统确认点得晚、状态回调丢失、进程重启后都靠它收敛，
     * 不会把已卸载分身留在列表里，也不会提前删记录。
     */
    static boolean reconcilePendingUninstall(Context context) {
        try {
            SharedPreferences p = prefs(context);
            String pkg = p.getString(
                    Proto.PREF_WORK_UNINSTALL_PKG, null);
            String state = p.getString(
                    Proto.PREF_WORK_UNINSTALL_STATE, "");
            if (pkg == null || !"running".equals(state)) {
                return false;
            }
            if (isInstalledHere(context, pkg)) {
                return false;
            }
            String label = p.getString(
                    Proto.PREF_WORK_UNINSTALL_LABEL, pkg);
            recordClone(context, pkg, false);
            saveWorkUninstallState(context, pkg, label, "done",
                    "已取消双开「" + label + "」，分身和数据已删除");
            DiagLog.log("取消双开对账成功 pkg=" + pkg
                    + "（分身已不在双开空间）");
            return true;
        } catch (Exception e) {
            DiagLog.log("取消双开对账异常: "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
            return false;
        }
    }

    static void onUninstallStatus(Context context, String pkg,
                                  int status, String message) {
        String label = prefs(context).getString(
                Proto.PREF_WORK_UNINSTALL_LABEL, pkg);
        if (status == PackageInstaller.STATUS_SUCCESS) {
            recordClone(context, pkg, false);
            saveWorkUninstallState(context, pkg, label, "done",
                    "已取消双开「" + label + "」，分身和数据已删除");
        } else if (!isInstalledHere(context, pkg)) {
            reconcilePendingUninstall(context);
        } else {
            saveWorkUninstallState(context, pkg, label, "failed",
                    "取消双开「" + label + "」没成功"
                            + "（系统状态 "
                            + InstallStatusReceiver.statusName(status)
                            + (message != null && message.length() > 0
                                    ? "：" + message : "")
                            + "）。分身还在，可重试，或到系统设置"
                            + "里卸载带角标的「" + label + "」。");
        }
    }

    /** 打开分身的应用信息页（系统卸载兜底入口）。 */
    static boolean openAppInfoSettings(Context context, String pkg) {
        try {
            Intent intent = new Intent(
                    android.provider.Settings
                            .ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + pkg));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            DiagLog.log("已打开分身应用信息页 pkg=" + pkg);
            return true;
        } catch (Exception e) {
            DiagLog.log("打开分身应用信息页失败 pkg=" + pkg + ": "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
            return false;
        }
    }

    /**
     * 取消双开（v3.2 重做）：普通应用走 PackageInstaller
     * 卸载 + 状态回调，前台 Bridge 页拉系统确认并轮询核实；
     * 系统应用无法卸载，改为隐藏并移出分身列表。
     *
     * 旧实现只 startActivity(ACTION_DELETE) 就报 ok：确认页
     * 可能被政策/后台限制拦下、用户取消也无从得知、记录
     * 靠下次列表顺手清理，用户只看到「无法取消双开」。
     * 现在先解除卸载政策限制、解除 uninstall-blocked、
     * 解冻隐藏分身，再提交卸载并落盘待核实状态；记录只在
     * 核实分身已消失后清理。
     *
     * 本方法只负责发起（可能做 DPM 调用，勿在主线程调用），
     * 返回 ok 表示已提交系统处理，不代表已卸载完成。
     */
    static Result uninstallClone(Context context, String pkg) {
        if (!isInWorkProfile(context)) {
            return Result.fail("不在双开空间内部", Proto.CODE_NOT_WORK);
        }
        if (pkg == null || !validPackageName(pkg)) {
            return Result.fail("应用信息不完整，无法取消双开");
        }
        if (!recordedClones(context).contains(pkg)) {
            // 记录丢失但分身确实装着时仍允许卸载，避免死胡同。
            if (!isInstalledHere(context, pkg)) {
                return Result.fail("这个应用不是分身，不能这样操作");
            }
            DiagLog.log("取消双开：记录缺失但分身存在，继续 pkg="
                    + pkg);
        }
        String label = labelFor(context, pkg);
        if (isSystemApp(context, pkg)) {
            Result r = setFrozen(context, pkg, true);
            if (r.ok) {
                recordClone(context, pkg, false);
                saveWorkUninstallState(context, pkg, label, "done",
                        "已移除「" + label + "」分身（系统应用已隐藏）");
            }
            return r.ok
                    ? Result.ok("已移除「" + label
                            + "」分身（系统应用已隐藏）")
                    : r;
        }
        if (!isInstalledHere(context, pkg)) {
            recordClone(context, pkg, false);
            saveWorkUninstallState(context, pkg, label, "done",
                    "「" + label + "」分身已经不在了");
            return Result.ok("「" + label + "」分身已经不在了");
        }
        // 1) 解除工作政策卸载限制（资料所有者自清）。
        String stillBlocked = ensureUninstallPolicy(context,
                "uninstall_clone");
        // 2) 解除单应用 uninstall-blocked + 解冻隐藏分身：
        //    被管理员装入/标记的应用、隐藏（冻结）状态都可能
        //    让系统卸载确认打不开或直接拒绝。
        DevicePolicyManager dpm = dpm(context);
        if (dpm != null) {
            try {
                boolean blocked = dpm.isUninstallBlocked(
                        adminComponent(context), pkg);
                DiagLog.log("取消双开预检 pkg=" + pkg
                        + " uninstallBlocked=" + blocked
                        + " hidden=" + isHiddenHere(context, pkg)
                        + " policyStillBlocked=[" + stillBlocked
                        + "]");
                if (blocked) {
                    dpm.setUninstallBlocked(
                            adminComponent(context), pkg, false);
                    DiagLog.log("已解除分身卸载锁定 pkg=" + pkg
                            + " nowBlocked="
                            + dpm.isUninstallBlocked(
                                    adminComponent(context), pkg));
                }
            } catch (Exception e) {
                DiagLog.log("解除分身卸载锁定失败 pkg=" + pkg
                        + ": " + e.getClass().getSimpleName()
                        + " " + e.getMessage());
            }
        }
        try {
            if (isHiddenHere(context, pkg)) {
                Result unfreeze = setFrozen(context, pkg, false);
                DiagLog.log("取消双开前解冻 pkg=" + pkg
                        + " ok=" + unfreeze.ok);
            }
        } catch (Exception e) {
            DiagLog.log("取消双开前解冻异常 pkg=" + pkg + ": "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
        }
        // 3) 提交 PackageInstaller 卸载，状态经接收器回送；
        //    需要用户确认时确认 Intent 由前台 Bridge 页拉起。
        saveWorkUninstallState(context, pkg, label, "running",
                "正在取消双开「" + label + "」…");
        try {
            PackageInstaller installer = context.getPackageManager()
                    .getPackageInstaller();
            android.app.PendingIntent statusIntent =
                    UninstallStatusReceiver.statusIntent(
                            context, pkg);
            installer.uninstall(pkg,
                    statusIntent.getIntentSender());
            DiagLog.log("PackageInstaller 卸载已提交 pkg=" + pkg);
            return new Result(true,
                    "请在系统弹窗里确认卸载「" + label + "」分身",
                    "uninstall_started");
        } catch (Exception e) {
            DiagLog.log("PackageInstaller 卸载提交失败 pkg=" + pkg
                    + ": " + e.getClass().getSimpleName() + " "
                    + e.getMessage() + "，改 ACTION_DELETE 兜底");
        }
        try {
            Intent intent = new Intent(Intent.ACTION_DELETE,
                    Uri.parse("package:" + pkg));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            DiagLog.log("已打开系统卸载确认（兜底）pkg=" + pkg);
            return new Result(true,
                    "请在系统弹窗里确认卸载「" + label + "」分身",
                    "uninstall_started");
        } catch (Exception e) {
            saveWorkUninstallState(context, pkg, label, "failed",
                    "打不开卸载界面：" + e.getMessage());
            return Result.fail("打不开卸载界面："
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage()
                    + "。可到系统设置里卸载带角标的「"
                    + label + "」，或复制日志反馈。");
        }
    }

    /**
     * 删除整个双开空间（v2.5 同步执行、异常上屏）。
     *
     * 旧实现经 Messenger 发给可能已被 cached-app freezer 冻结的
     * 内部进程（真机日志 transitMs 近一分钟），且 wipeData 在
     * 延迟线程里执行、异常只写内部日志后随资料一起消失，用户
     * 只看到超时/没反应。现在由 BridgeActivity 前台确认页在
     * 后台线程同步调用本方法：先记录资料诊断，解除可能挡住
     * 移除的用户限制，再依次尝试 wipeData(WIPE_SILENTLY, reason)
     * → wipeData(0, reason) → wipeData(0)，任一成功即开始移除；
     * 全部失败把确切异常返回 UI，并引导去系统设置移除工作资料。
     *
     * 安全护栏：必须是资料所有者且当前用户不是主用户（id!=0），
     * 否则绝不调用 wipeData——主用户调用等于恢复出厂设置。
     */
    static Result deleteSpace(Context context) {
        // uid = userId * 100000 + appId（PER_USER_RANGE）。
        int userId = Process.myUid() / 100000;
        if (!isInWorkProfile(context) || userId == 0) {
            DiagLog.log("删除空间被护栏拒绝 userId=" + userId
                    + " isProfileOwner=" + isInWorkProfile(context));
            return Result.fail("不在双开空间内部，已取消删除。"
                    + "也可以到系统设置里移除工作资料："
                    + "设置 → 密码、通行密钥和账号 → 顶部"
                    + "移除工作资料。", Proto.CODE_NOT_WORK);
        }
        DevicePolicyManager dpm = dpm(context);
        if (dpm == null) {
            return Result.fail("系统服务不可用，删除没执行。"
                    + "请到系统设置里移除工作资料：设置 → "
                    + "密码、通行密钥和账号 → 顶部移除工作资料。");
        }
        DiagLog.log("删除整个双开空间 userId=" + userId
                + " " + affiliationDiagnostics(context));
        // 我们从未设置过用户限制；防御性解除可能挡住移除的
        // DISALLOW_REMOVE_MANAGED_PROFILE（其他策略/旧版本残留），
        // 解除失败只记录，不挡删除本身。
        try {
            dpm.clearUserRestriction(adminComponent(context),
                    UserManager.DISALLOW_REMOVE_MANAGED_PROFILE);
            DiagLog.log("已解除移除工作资料限制（如有）");
        } catch (Exception e) {
            DiagLog.log("解除移除限制失败（继续删除）: "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
        }
        String reason = "用户在双开空间中确认删除整个空间";
        Exception last = null;
        StringBuilder attempts = new StringBuilder();
        // v2.7: 先用最普通的 wipeData(0, reason)（资料所有者
        // 移除工作资料的常规路径）；WIPE_SILENTLY 是 Android 10
        // 为工作资料加的静默标志、并非 device-owner 专属，但
        // 个别系统可能拒绝，放在第二位；最后旧签名 wipeData(0)。
        // 任一尝试抛异常都不中断后续尝试，全部失败时把每次的
        // 异常类名+信息汇总上屏。wipeData(flags, reason) 为
        // API 28+ 现行签名（minSdk 28 可直接调用）。
        int[] flagAttempts = {
                0, DevicePolicyManager.WIPE_SILENTLY};
        for (int flags : flagAttempts) {
            try {
                DiagLog.log("wipeData 尝试 flags=" + flags);
                dpm.wipeData(flags, reason);
                DiagLog.log("wipeData 已受理 flags=" + flags
                        + "，资料移除开始");
                return Result.ok("正在删除双开空间，完成后分身图标"
                        + "会消失，回到日常版即可重新创建");
            } catch (Exception e) {
                last = e;
                attempts.append("flags=").append(flags).append(": ")
                        .append(e.getClass().getSimpleName())
                        .append(" ").append(e.getMessage())
                        .append("; ");
                DiagLog.log("wipeData 失败 flags=" + flags + ": "
                        + e.getClass().getSimpleName() + " "
                        + e.getMessage());
            }
        }
        try {
            dpm.wipeData(0);
            DiagLog.log("wipeData 旧签名已受理，资料移除开始");
            return Result.ok("正在删除双开空间，完成后分身图标"
                    + "会消失，回到日常版即可重新创建");
        } catch (Exception e) {
            last = e;
            attempts.append("旧签名: ")
                    .append(e.getClass().getSimpleName())
                    .append(" ").append(e.getMessage());
            DiagLog.log("wipeData 旧签名失败: "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
        }
        String detail = attempts.length() > 0
                ? attempts.toString()
                : (last == null ? "未知错误"
                        : last.getClass().getSimpleName());
        return Result.fail("系统拒绝了删除（" + detail + "）。"
                + "请改到系统设置里移除：设置 → 密码、通行密钥和账号"
                + " → 顶部「移除工作资料」→ 删除"
                + "（小米/HyperOS 在设置里搜索「工作资料」或"
                + "「移除工作资料」）。删除只清双开空间，"
                + "原应用不受影响。");
    }

    /**
     * 打开系统账号设置页。v2.7 核对 Pixel 路径：移除入口在
     * 设置 → 密码、通行密钥和账号 页顶部「移除工作资料」
     * （不在「工作资料设置」暂停开关页）。没有公开的直达
     * 移除 Intent；ACTION_SYNC_SETTINGS 是账号页最接近的
     * 公开入口，失败退回设置首页，文案写明完整路径。
     */
    static boolean openRemoveWorkProfileSettings(Context context) {
        String[] actions = {
                android.provider.Settings.ACTION_SYNC_SETTINGS,
                android.provider.Settings.ACTION_SETTINGS};
        for (String action : actions) {
            try {
                Intent intent = new Intent(action);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
                DiagLog.log("已打开系统设置 action=" + action);
                return true;
            } catch (Exception e) {
                DiagLog.log("打开系统设置失败 action=" + action
                        + ": " + e.getMessage());
            }
        }
        return false;
    }

    /**
     * 个人版：双开空间已确认消失后清理本地状态——分身/等待/
     * 快捷方式 token/空间创建时间全清，配对密钥轮换（旧空间
     * 的密钥作废，重新创建时走首次配对）。返回被清理的桌面
     * 快捷方式 id 列表，供 UI 禁用。
     */
    static java.util.List<String> clearPersonalStateAfterDelete(
            Context context, java.util.Collection<String> knownClones) {
        java.util.List<String> shortcutIds =
                new ArrayList<String>();
        if (knownClones != null) {
            for (String pkg : knownClones) {
                shortcutIds.add("clone_" + pkg);
            }
        }
        SharedPreferences p = prefs(context);
        SharedPreferences.Editor e = p.edit();
        for (String key : new ArrayList<String>(
                p.getAll().keySet())) {
            if (key.startsWith("shortcut_")) {
                shortcutIds.add("clone_"
                        + key.substring("shortcut_".length()));
                e.remove(key);
            }
        }
        e.remove(Proto.PREF_RECORDED_CLONES);
        e.remove(Proto.PREF_PENDING_CLONE_PKG);
        e.remove(Proto.PREF_PENDING_CLONE_LABEL);
        e.remove(Proto.PREF_PENDING_CLONE_START);
        e.remove(Proto.PREF_PENDING_CLONE_ATTEMPTS);
        e.remove(Proto.PREF_PROFILE_CREATED_AT);
        e.remove(Proto.PREF_PENDING_DELETE_AT);
        e.remove(Proto.PREF_HAD_SPACE);
        e.remove("pair_conflict_dismissed_ms");
        // 轮换配对密钥：旧空间已删，旧密钥不该再被新空间接受
        // 为已配对；新空间首次连接走用户确认配对。
        e.putString(Proto.PREF_SECRET,
                UUID.randomUUID().toString()
                        + UUID.randomUUID().toString());
        e.putString(Proto.PREF_LAST_DELETE,
                "双开空间已删除，本地状态已清理");
        e.commit();
        DiagLog.log("空间删除后本地状态已清理 shortcuts="
                + shortcutIds.size());
        return shortcutIds;
    }

    /** 在双开空间内部直接打开分身。 */
    static boolean launchHere(Context context, String pkg) {
        try {
            Intent intent = context.getPackageManager()
                    .getLaunchIntentForPackage(pkg);
            if (intent == null) {
                return false;
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            DiagLog.log("内部打开分身失败 " + pkg + ": " + e.getMessage());
            return false;
        }
    }

    /** 个人版：打开双开空间里的分身。 */
    static boolean launchClone(Context context, String pkg) {
        try {
            UserHandle work = findWorkUser(context);
            LauncherApps la = launcherApps(context);
            if (work == null || la == null) {
                return false;
            }
            List<LauncherActivityInfo> activities =
                    la.getActivityList(pkg, work);
            if (activities == null || activities.isEmpty()) {
                DiagLog.log("找不到分身入口 " + pkg + "（可能被冻结）");
                return false;
            }
            la.startMainActivity(activities.get(0).getComponentName(),
                    work, null, null);
            DiagLog.log("打开分身 " + pkg);
            return true;
        } catch (Exception e) {
            DiagLog.log("打开分身失败 " + pkg + ": " + e.getMessage());
            return false;
        }
    }

    /** 个人版打开内部版 / 内部版打开个人版（兜底入口）。 */
    static boolean launchOtherCopy(Context context) {
        try {
            LauncherApps la = launcherApps(context);
            if (la == null) {
                return false;
            }
            UserHandle mine = Process.myUserHandle();
            for (UserHandle profile : la.getProfiles()) {
                if (profile.equals(mine)) {
                    continue;
                }
                List<LauncherActivityInfo> activities = la.getActivityList(
                        context.getPackageName(), profile);
                if (activities != null && !activities.isEmpty()) {
                    la.startMainActivity(
                            activities.get(0).getComponentName(),
                            profile, null, null);
                    return true;
                }
            }
        } catch (Exception e) {
            DiagLog.log("打开另一份失败: " + e.getMessage());
        }
        return false;
    }
}
