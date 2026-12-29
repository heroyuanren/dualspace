package com.yibo.dualspace;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * v2.4 双开前台服务（双开空间内部）。
 *
 * 真机日志证明 cached-app freezer 会把发给缓存进程的
 * Messenger 消息缓冲近一分钟，所以双开改由前台 Activity
 * （BridgeActivity clone 模式）发起，本服务以 FGS 保活
 * 执行安装，用户离开进度页安装也不被冻结。通知被拒绝时
 * 仍可运行（通知不显示，但安装继续）。
 */
public class CloneService extends Service {
    private static final String CHANNEL_ID = "clone_progress";
    private static final int NOTIFICATION_ID = 4201;

    private static volatile String activePkg;
    private static volatile long activeStartMs;

    static String activePkg() {
        return activePkg;
    }

    static long activeStartMs() {
        return activeStartMs;
    }

    static boolean isActive(String pkg) {
        return pkg != null && pkg.equals(activePkg);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(final Intent intent, int flags,
                              int startId) {
        DiagLog.init(this);
        final String pkg = intent != null
                ? intent.getStringExtra(Proto.EXTRA_PACKAGE) : null;
        final String label = intent != null
                ? intent.getStringExtra(Proto.EXTRA_LABEL) : null;
        final double sizeMb = intent != null
                ? intent.getDoubleExtra(Proto.EXTRA_SIZE_MB, 0) : 0;
        final int fileCount = intent != null
                ? intent.getIntExtra(Proto.EXTRA_FILE_COUNT, 0) : 0;
        final String[] apkPaths = intent != null
                ? intent.getStringArrayExtra(Proto.EXTRA_APK_PATHS)
                : null;
        final String[] apkUris = intent != null
                ? intent.getStringArrayExtra(Proto.EXTRA_APK_URIS)
                : null;
        final boolean system = intent != null && intent.getBooleanExtra(
                Proto.EXTRA_SYSTEM_APP, false);
        String shownLabel = label != null && label.length() > 0
                ? label : pkg;
        if (pkg == null || !Helper.validPackageName(pkg)) {
            DiagLog.log("CloneService 无效包名，停止");
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        synchronized (CloneService.class) {
            if (activePkg != null) {
                DiagLog.log("CloneService 已有任务 " + activePkg
                        + "，忽略新请求 " + pkg);
                return START_NOT_STICKY;
            }
            activePkg = pkg;
            activeStartMs = System.currentTimeMillis();
        }
        try {
            startForeground(NOTIFICATION_ID,
                    buildNotification(shownLabel, "正在双开…"),
                    Build.VERSION.SDK_INT >= 29
                            ? ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                            : 0);
            DiagLog.log("CloneService FGS 已启动 pkg=" + pkg);
        } catch (Exception e) {
            // FGS 启动失败不放弃安装：进程此时在前台，
            // Activity 进度页本身也能防冻结。
            DiagLog.log("CloneService FGS 启动失败（继续安装）: "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
        }
        final Context appContext = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                Helper.Result result;
                try {
                    result = Helper.clonePackage(appContext, pkg,
                            label, sizeMb, fileCount, apkPaths,
                            apkUris, system);
                } catch (Throwable e) {
                    DiagLog.log("CloneService 双开异常 " + pkg
                            + ": " + e.getMessage());
                    result = Helper.Result.fail("双开失败："
                            + e.getMessage());
                    Helper.saveWorkCloneState(appContext, pkg,
                            "failed", result.message,
                            "packageInstaller", 0);
                }
                synchronized (CloneService.class) {
                    activePkg = null;
                    activeStartMs = 0;
                }
                try {
                    NotificationManager nm = (NotificationManager)
                            getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) {
                        nm.notify(NOTIFICATION_ID, buildNotification(
                                label != null ? label : pkg,
                                result.ok ? "双开成功，点按查看"
                                        : "双开没成功，点按查看原因"));
                    }
                } catch (Exception ignored) {
                } finally {
                    DiagLog.log("CloneService 结束 pkg=" + pkg
                            + " ok=" + result.ok);
                    DiagLog.flush();
                    stopForeground(false);
                    stopSelf();
                }
            }
        }, "dualspace-clone-fgs").start();
        return START_NOT_STICKY;
    }

    private Notification buildNotification(String label, String text) {
        NotificationManager nm = (NotificationManager)
                getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "双开进度",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("双开应用时的进度通知");
            nm.createNotificationChannel(channel);
        }
        Intent open = new Intent(this, BridgeActivity.class);
        open.putExtra(Proto.EXTRA_MODE, Proto.MODE_CLONE_UI);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pending = PendingIntent.getActivity(
                this, 0, open, flags);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return builder
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("双开「" + label + "」")
                .setContentText(text)
                .setContentIntent(pending)
                .setOngoing(activePkg != null)
                .setOnlyAlertOnce(true)
                .build();
    }
}
