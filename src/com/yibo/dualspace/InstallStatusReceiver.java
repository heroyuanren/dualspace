package com.yibo.dualspace;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;

/**
 * PackageInstaller 状态接收器（双开空间内部）。
 *
 * 只接受本进程登记过的 sessionId，或与持久化待确认安装
 * 一致的 session（等待超时/进程重启后的迟到结果）；其他
 * 广播一律忽略。接收器不导出，PendingIntent 由本应用
 * 创建、系统回送。
 *
 * v2.9: STATUS_PENDING_USER_ACTION 时不再从广播接收器
 * 后台 startActivity 拉确认页——Android 15 后台启动限制
 * 可能静默拦截（真机日志只见「已拉起」却 150 秒无结果）。
 * 改为保存确认 Intent，由前台 BridgeActivity 进度页拉起，
 * 并发一条高优先级通知兜底（点通知打开确认页）。
 */
public class InstallStatusReceiver extends BroadcastReceiver {
    static final String ACTION =
            "com.yibo.dualspace.action.INSTALL_STATUS";
    private static final String CONFIRM_CHANNEL_ID = "clone_confirm";
    private static final int CONFIRM_NOTIFICATION_ID = 4202;

    static final class Expectation {
        final String pkg;
        final CountDownLatch latch = new CountDownLatch(1);
        volatile int status = -999;
        volatile String message;
        volatile Intent confirmIntent;
        volatile long confirmSinceMs;
        volatile boolean confirmLaunchedByUi;

        Expectation(String pkg) {
            this.pkg = pkg;
        }
    }

    private static final Map<Integer, Expectation> PENDING =
            new ConcurrentHashMap<Integer, Expectation>();

    static Expectation expect(int sessionId, String pkg) {
        Expectation e = new Expectation(pkg);
        PENDING.put(sessionId, e);
        return e;
    }

    static void forget(int sessionId) {
        PENDING.remove(sessionId);
    }

    /** 前台进度页取待确认 Intent（同包才给）。 */
    static Expectation expectationFor(String pkg) {
        if (pkg == null) {
            return null;
        }
        for (Expectation e : PENDING.values()) {
            if (pkg.equals(e.pkg) && e.confirmIntent != null) {
                return e;
            }
        }
        return null;
    }

    static String statusName(int status) {
        switch (status) {
            case PackageInstaller.STATUS_SUCCESS:
                return "STATUS_SUCCESS";
            case PackageInstaller.STATUS_PENDING_USER_ACTION:
                return "STATUS_PENDING_USER_ACTION";
            case PackageInstaller.STATUS_FAILURE:
                return "STATUS_FAILURE";
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                return "STATUS_FAILURE_BLOCKED";
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                return "STATUS_FAILURE_ABORTED";
            case PackageInstaller.STATUS_FAILURE_INVALID:
                return "STATUS_FAILURE_INVALID";
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
                return "STATUS_FAILURE_CONFLICT";
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                return "STATUS_FAILURE_STORAGE";
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                return "STATUS_FAILURE_INCOMPATIBLE";
            default:
                return "STATUS_UNKNOWN(" + status + ")";
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        DiagLog.init(context);
        if (intent == null || !ACTION.equals(intent.getAction())) {
            return;
        }
        int sessionId = intent.getIntExtra(
                PackageInstaller.EXTRA_SESSION_ID, -1);
        Expectation expectation = PENDING.get(sessionId);
        boolean late = false;
        if (expectation == null) {
            // 等待超时后 expectation 保留到最终状态；进程重启
            // 后靠持久化的待确认安装对账迟到结果。
            String pendingPkg = Helper.pendingInstallPkg(context);
            int pendingSession =
                    Helper.pendingInstallSession(context);
            if (pendingPkg != null && sessionId >= 0
                    && sessionId == pendingSession) {
                expectation = expect(sessionId, pendingPkg);
                late = true;
            } else {
                DiagLog.log("忽略未知安装状态 session=" + sessionId);
                return;
            }
        }
        int status = intent.getIntExtra(
                PackageInstaller.EXTRA_STATUS, -999);
        String message = intent.getStringExtra(
                PackageInstaller.EXTRA_STATUS_MESSAGE);
        String pkg = intent.getStringExtra(
                PackageInstaller.EXTRA_PACKAGE_NAME);
        long confirmSince = expectation.confirmSinceMs;
        DiagLog.log("安装状态 session=" + sessionId
                + " status=" + status
                + " name=" + statusName(status)
                + " pkg=" + pkg + " message=" + message
                + (late ? " late=true" : "")
                + (confirmSince > 0
                        ? " confirmWaitMs="
                                + (System.currentTimeMillis()
                                        - confirmSince)
                        : ""));
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = null;
            try {
                confirm = intent.getParcelableExtra(
                        Intent.EXTRA_INTENT);
            } catch (Exception e) {
                DiagLog.log("取安装确认 Intent 失败: "
                        + e.getClass().getSimpleName() + " "
                        + e.getMessage());
            }
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                expectation.confirmIntent = confirm;
                if (expectation.confirmSinceMs == 0) {
                    expectation.confirmSinceMs =
                            System.currentTimeMillis();
                }
                expectation.confirmLaunchedByUi = false;
                Helper.markPendingInstallConfirm(context,
                        expectation.pkg, sessionId);
                DiagLog.log("安装等待系统确认 session=" + sessionId
                        + " pkg=" + expectation.pkg
                        + "（由前台进度页拉起确认页）");
                postConfirmNotification(context, expectation.pkg,
                        confirm);
                DiagLog.flush();
                return;
            }
            DiagLog.log("安装需要确认但系统未给确认 Intent session="
                    + sessionId);
            expectation.status = status;
            expectation.message = message;
            expectation.latch.countDown();
            return;
        }
        expectation.status = status;
        expectation.message = message;
        expectation.latch.countDown();
        forget(sessionId);
        if (status == PackageInstaller.STATUS_SUCCESS) {
            Helper.onPendingInstallSuccess(context, expectation.pkg,
                    sessionId, late);
        } else if (late) {
            Helper.clearPendingInstall(context, expectation.pkg,
                    sessionId);
            DiagLog.log("迟到安装结果失败 session=" + sessionId
                    + " status=" + status
                    + " name=" + statusName(status));
        }
        DiagLog.flush();
    }

    /** 通知兜底：进度页不在前台时，用户点通知打开确认页。 */
    private void postConfirmNotification(Context context, String pkg,
                                         Intent confirm) {
        try {
            NotificationManager nm = (NotificationManager)
                    context.getSystemService(
                            Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel channel = new NotificationChannel(
                        CONFIRM_CHANNEL_ID, "双开确认",
                        NotificationManager.IMPORTANCE_HIGH);
                channel.setDescription(
                        "双开需要系统确认时提醒");
                nm.createNotificationChannel(channel);
            }
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pending = PendingIntent.getActivity(
                    context, CONFIRM_NOTIFICATION_ID,
                    new Intent(confirm), flags);
            String label = Helper.pendingInstallLabel(context);
            if (label == null || label.length() == 0) {
                label = pkg;
            }
            Notification.Builder builder =
                    Build.VERSION.SDK_INT >= 26
                            ? new Notification.Builder(context,
                                    CONFIRM_CHANNEL_ID)
                            : new Notification.Builder(context);
            Notification notification = builder
                    .setSmallIcon(
                            android.R.drawable.stat_sys_download_done)
                    .setContentTitle("双开「" + label + "」需要确认")
                    .setContentText("点按打开系统安装确认页")
                    .setContentIntent(pending)
                    .setAutoCancel(true)
                    .setPriority(Notification.PRIORITY_HIGH)
                    .build();
            nm.notify(CONFIRM_NOTIFICATION_ID, notification);
            DiagLog.log("已发安装确认通知 pkg=" + pkg);
        } catch (Exception e) {
            DiagLog.log("发安装确认通知失败: "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
        }
    }
}
