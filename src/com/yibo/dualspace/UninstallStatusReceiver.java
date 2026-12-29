package com.yibo.dualspace;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PackageInstaller 卸载状态接收器（双开空间内部，v3.2）。
 *
 * 只接受本进程登记过、或与持久化待核实卸载一致的包名；
 * 其他广播一律忽略。接收器不导出，PendingIntent 由本应用
 * 创建、系统回送。
 *
 * 与安装确认同理：STATUS_PENDING_USER_ACTION 时不在广播
 * 接收器里后台拉确认页（Android 15 后台启动限制可能静默
 * 拦截），保存确认 Intent，由前台 BridgeActivity 取消双开
 * 进度页拉起；最终状态落盘并对账分身记录。
 */
public class UninstallStatusReceiver extends BroadcastReceiver {
    static final String ACTION =
            "com.yibo.dualspace.action.UNINSTALL_STATUS";

    static final class Expectation {
        final String pkg;
        volatile int status = -999;
        volatile String message;
        volatile Intent confirmIntent;
        volatile long confirmSinceMs;
        volatile boolean confirmLaunchedByUi;

        Expectation(String pkg) {
            this.pkg = pkg;
        }
    }

    private static final Map<String, Expectation> PENDING =
            new ConcurrentHashMap<String, Expectation>();

    static PendingIntent statusIntent(Context context, String pkg) {
        PENDING.put(pkg, new Expectation(pkg));
        Intent intent = new Intent(ACTION);
        intent.setPackage(context.getPackageName());
        intent.putExtra(Proto.EXTRA_PACKAGE, pkg);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        // 请求码按包名区分，避免多分身卸载状态串话。
        return PendingIntent.getBroadcast(context,
                4300 + Math.abs(pkg.hashCode() % 1000),
                intent, flags);
    }

    /** 前台进度页取待确认 Intent（同包才给）。 */
    static Expectation expectationFor(String pkg) {
        if (pkg == null) {
            return null;
        }
        Expectation e = PENDING.get(pkg);
        return e != null && e.confirmIntent != null ? e : null;
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        DiagLog.init(context);
        if (intent == null || !ACTION.equals(intent.getAction())) {
            return;
        }
        String pkg = intent.getStringExtra(Proto.EXTRA_PACKAGE);
        if (pkg == null) {
            pkg = intent.getStringExtra(
                    PackageInstaller.EXTRA_PACKAGE_NAME);
        }
        Expectation expectation = pkg != null
                ? PENDING.get(pkg) : null;
        boolean late = false;
        if (expectation == null) {
            // 进程重启后的迟到结果：与持久化待核实卸载一致
            // 才接受，否则忽略未知广播。
            String state = pkg != null
                    ? Helper.workUninstallState(context, pkg) : "";
            if (pkg != null && "running".equals(state)) {
                expectation = new Expectation(pkg);
                PENDING.put(pkg, expectation);
                late = true;
            } else {
                DiagLog.log("忽略未知卸载状态 pkg=" + pkg);
                return;
            }
        }
        int status = intent.getIntExtra(
                PackageInstaller.EXTRA_STATUS, -999);
        String message = intent.getStringExtra(
                PackageInstaller.EXTRA_STATUS_MESSAGE);
        DiagLog.log("卸载状态 pkg=" + pkg + " status=" + status
                + " name=" + InstallStatusReceiver.statusName(status)
                + " message=" + message
                + (late ? " late=true" : "")
                + (expectation.confirmSinceMs > 0
                        ? " confirmWaitMs="
                                + (System.currentTimeMillis()
                                        - expectation.confirmSinceMs)
                        : ""));
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = null;
            try {
                confirm = intent.getParcelableExtra(
                        Intent.EXTRA_INTENT);
            } catch (Exception e) {
                DiagLog.log("取卸载确认 Intent 失败: "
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
                DiagLog.log("卸载等待系统确认 pkg=" + pkg
                        + "（由前台进度页拉起确认页）");
                DiagLog.flush();
                return;
            }
            DiagLog.log("卸载需要确认但系统未给确认 Intent pkg="
                    + pkg);
            // 落到最终状态处理：分身还在则报失败并给兜底。
        }
        expectation.status = status;
        expectation.message = message;
        PENDING.remove(pkg);
        Helper.onUninstallStatus(context, pkg, status, message);
        DiagLog.flush();
    }
}
