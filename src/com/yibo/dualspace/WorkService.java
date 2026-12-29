package com.yibo.dualspace;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Looper;
import android.os.Messenger;
import android.os.RemoteException;

/**
 * 双开空间内部的常驻操作服务（v2.0 主通道）。
 *
 * 个人版经 BridgeActivity 拿到本服务的 Messenger 后，所有操作
 * （列表/双开/冻结/取消/删除）都走这里，带每请求 HMAC 认证、
 * 请求 id 与结果回调。服务由 BridgeActivity 以 startService
 * 拉起（当时内部版在前台），空闲 30 分钟后自行停止；个人版
 * 发现 binder 死亡会自动重新连接。
 */
public class WorkService extends Service {
    // v2.3 非阻塞架构（真机日志驱动）：Messenger handler 线程
    // 只做解析+认证(prefs/HMAC)+受理应答，永不调用 PM/DPM。
    // v2.2 的问题：所有操作串行走唯一 HandlerThread，且
    // clone_status/list/pair 在 handler 上调 PM/DPM
    // (labelFor/isInstalledHere/setupCrossProfileChannel/
    // getInstalledApplications)，克隆卡住系统包服务后，
    // 受理 ack 与全部状态查询一起超时（16:01:31 发起双开，
    // 16:02:01 ack 超时，此后 clone_status 每 12 秒超时）。
    // 现在：克隆单线程执行器、控制操作独立线程池、
    // ping/clone_status/list/pair 内存快照即时应答。
    private static final java.util.concurrent.ExecutorService
            CLONE_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(
                    namedFactory("dualspace-clone"));
    private static final java.util.concurrent.ExecutorService
            CONTROL_EXECUTOR =
            java.util.concurrent.Executors.newCachedThreadPool(
                    namedFactory("dualspace-control"));

    private static java.util.concurrent.ThreadFactory namedFactory(
            final String name) {
        return new java.util.concurrent.ThreadFactory() {
            private final java.util.concurrent.atomic.AtomicInteger n =
                    new java.util.concurrent.atomic.AtomicInteger(1);
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, name + "-" + n.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        };
    }

    static String activeClonePkg() {
        synchronized (ACTIVE_CLONES) {
            for (String pkg : ACTIVE_CLONES) {
                return pkg;
            }
            return "";
        }
    }
    private static final java.util.Set<String> ACTIVE_CLONES =
            java.util.Collections.synchronizedSet(
                    new java.util.HashSet<String>());

    static boolean isCloneActive(String pkg) {
        return pkg != null && ACTIVE_CLONES.contains(pkg);
    }

    private HandlerThread thread;
    private Messenger messenger;
    private final Handler idleHandler = new Handler(Looper.getMainLooper());
    private final Runnable idleStop = new Runnable() {
        @Override
        public void run() {
            DiagLog.log("内部服务空闲停止");
            stopSelf();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        DiagLog.init(this);
        thread = new HandlerThread("dualspace-work");
        thread.start();
        Handler handler = new Handler(thread.getLooper()) {
            @Override
            public void handleMessage(Message msg) {
                if (msg.what == Proto.MSG_REQUEST) {
                    handleRequest(msg);
                }
            }
        };
        messenger = new Messenger(handler);
        DiagLog.log("内部服务已启动 thread="
                + Thread.currentThread().getName());
        scheduleIdleStop();
        // 通道注册与清单快照填充放后台：DPM/PM 调用再慢
        // 也不能堵住 bind 与首个操作的受理。
        final android.content.Context appContext =
                getApplicationContext();
        CONTROL_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                boolean work = Helper.isInWorkProfile(appContext);
                Helper.cacheWorkIdentity(work);
                if (work) {
                    Helper.setupCrossProfileChannel(appContext);
                    Helper.listWorkApps(appContext);
                    DiagLog.log("内部清单快照已填充 thread="
                            + Thread.currentThread().getName());
                }
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        scheduleIdleStop();
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        scheduleIdleStop();
        return messenger.getBinder();
    }

    @Override
    public void onDestroy() {
        idleHandler.removeCallbacks(idleStop);
        if (thread != null) {
            thread.quitSafely();
        }
        super.onDestroy();
    }

    private void scheduleIdleStop() {
        idleHandler.removeCallbacks(idleStop);
        idleHandler.postDelayed(idleStop, 30 * 60 * 1000L);
    }

    private long lastAuthFailLogMs;

    private void handleRequest(Message msg) {
        final long receivedAt = System.currentTimeMillis();
        scheduleIdleStop();
        String op = null;
        String pkg = null;
        String secret = null;
        String nonce = null;
        String auth = null;
        String label = null;
        double sizeMb = 0;
        int fileCount = 0;
        String[] apkPaths = null;
        String[] apkUris = null;
        boolean systemApp = false;
        int reqId = 0;
        long deadline = 0;
        long sentAt = 0;
        Messenger replyTo = msg.replyTo;
        try {
            Bundle data = msg.getData();
            if (data != null) {
                op = data.getString(Proto.EXTRA_OP);
                pkg = data.getString(Proto.EXTRA_PACKAGE);
                secret = data.getString(Proto.EXTRA_SECRET);
                nonce = data.getString(Proto.EXTRA_NONCE);
                auth = data.getString(Proto.EXTRA_AUTH);
                label = data.getString(Proto.EXTRA_LABEL);
                sizeMb = data.getDouble(Proto.EXTRA_SIZE_MB, 0);
                fileCount = data.getInt(Proto.EXTRA_FILE_COUNT, 0);
                apkPaths = data.getStringArray(Proto.EXTRA_APK_PATHS);
                apkUris = data.getStringArray(Proto.EXTRA_APK_URIS);
                systemApp = data.getBoolean(
                        Proto.EXTRA_SYSTEM_APP, false);
                reqId = data.getInt(Proto.EXTRA_REQ_ID, 0);
                deadline = data.getLong(Proto.EXTRA_DEADLINE, 0);
                sentAt = data.getLong(Proto.EXTRA_SENT_AT, 0);
            }
        } catch (Exception e) {
            DiagLog.log("请求数据异常: " + e.getMessage());
            return;
        }
        // v3.1: 只读轮询正常到达不逐条记；transit 高延迟
        // （freezer 缓冲证据）与变更操作仍记录。
        long transitMs = sentAt > 0 ? receivedAt - sentAt : -1;
        boolean readOnly = Proto.OP_PING.equals(op)
                || Proto.OP_CLONE_STATUS.equals(op)
                || Proto.OP_LIST.equals(op);
        if (!readOnly || transitMs >= 1000) {
            DiagLog.log("收到操作 op=" + op + " pkg=" + pkg
                    + " thread=" + Thread.currentThread().getName()
                    + (transitMs >= 0 ? " transitMs=" + transitMs : ""));
        }
        // 身份只读缓存；未知时不发 DPM 调用，交给控制线程确认。
        Boolean work = Helper.isInWorkProfileFast();
        if (work != null && !work) {
            reply(replyTo, reqId, Helper.Result.fail(
                    "不在双开空间内部", Proto.CODE_NOT_WORK),
                    receivedAt);
            return;
        }
        // 快速路径：ping/clone_status/list 只读内存/prefs，
        // 认证只读 prefs+HMAC，handler 上直接应答（目标 <1s，
        // 克隆卡住系统服务时也一样）。
        boolean fast = Proto.OP_PING.equals(op)
                || Proto.OP_CLONE_STATUS.equals(op)
                || Proto.OP_LIST.equals(op);
        if (fast) {
            Helper.Result authResult = Helper.checkAuth(
                    this, op, pkg, nonce, reqId, auth);
            if (authResult != null) {
                reply(replyTo, reqId, authResult, receivedAt);
                return;
            }
            Helper.Result result;
            if (Proto.OP_PING.equals(op)) {
                result = Helper.pingFast(this);
            } else if (Proto.OP_CLONE_STATUS.equals(op)) {
                result = Helper.cloneStatusFast(this, pkg, label);
            } else {
                result = Helper.listWorkAppsFast(this);
                // 快照过期时后台刷新，不堵本次应答。
                if (Helper.listCacheAgeMs() > 30000) {
                    final android.content.Context appContext =
                            getApplicationContext();
                    CONTROL_EXECUTOR.execute(new Runnable() {
                        @Override
                        public void run() {
                            Helper.listWorkApps(appContext);
                        }
                    });
                }
            }
            reply(replyTo, reqId, result, receivedAt);
            return;
        }
        if (Proto.OP_CLONE.equals(op)) {
            Helper.Result result = startCloneAsync(op, pkg, label,
                    sizeMb, fileCount, apkPaths, apkUris, systemApp,
                    nonce, reqId, auth);
            reply(replyTo, reqId, result, receivedAt);
            return;
        }
        boolean destructive = Proto.OP_UNINSTALL.equals(op)
                || Proto.OP_DELETE_SPACE.equals(op)
                || Proto.OP_FREEZE.equals(op)
                || Proto.OP_FREEZE_ALL.equals(op);
        if (destructive && deadline > 0
                && System.currentTimeMillis() > deadline) {
            DiagLog.log("过期操作已丢弃 op=" + op);
            reply(replyTo, reqId, Helper.Result.fail(
                    "操作已过期未执行，请刷新后重试", "expired"),
                    receivedAt);
            return;
        }
        // 其余操作（pair/freeze/unfreeze/uninstall/delete 等）
        // 分发到控制线程池，handler 立即返回处理下一条。
        final String fOp = op;
        final String fPkg = pkg;
        final String fSecret = secret;
        final String fNonce = nonce;
        final String fAuth = auth;
        final int fReqId = reqId;
        final Messenger fReplyTo = replyTo;
        CONTROL_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                DiagLog.log("开始操作 op=" + fOp
                        + " thread="
                        + Thread.currentThread().getName());
                Helper.Result result = execute(fOp, fPkg, fSecret,
                        fNonce, fReqId, fAuth);
                DiagLog.log("完成操作 op=" + fOp + " ok=" + result.ok
                        + " thread="
                        + Thread.currentThread().getName());
                reply(fReplyTo, fReqId, result, receivedAt);
            }
        });
    }

    private void reply(Messenger replyTo, int reqId,
                       Helper.Result result) {
        reply(replyTo, reqId, result, 0);
    }

    private void reply(Messenger replyTo, int reqId,
                       Helper.Result result, long receivedAt) {
        if (replyTo == null) {
            return;
        }
        Bundle out = new Bundle();
        out.putInt(Proto.EXTRA_REQ_ID, reqId);
        out.putBoolean(Proto.KEY_OK, result.ok);
        out.putString(Proto.KEY_MESSAGE, result.message);
        out.putString(Proto.KEY_CODE, result.code);
        if (result.data != null) {
            out.putAll(result.data);
        }
        if (receivedAt > 0) {
            long ackMs = System.currentTimeMillis() - receivedAt;
            out.putLong(Proto.KEY_ACK_LATENCY_MS, ackMs);
            if (ackMs >= 1000) {
                DiagLog.log("应答较慢 req=" + reqId + " ackMs=" + ackMs
                        + " thread="
                        + Thread.currentThread().getName());
            }
        }
        Message reply = Message.obtain(null, Proto.MSG_RESPONSE);
        reply.setData(out);
        try {
            replyTo.send(reply);
        } catch (RemoteException e) {
            DiagLog.log("回传结果失败 req=" + reqId + ": " + e.getMessage());
        }
    }

    /**
     * v2.2 异步双开：验证通过后立即 ack，克隆在后台线程执行，
     * 个人版轮询 OP_CLONE_STATUS 拿真实结果。同一应用重复
     * 请求直接返回 running；另一个应用克隆中返回 busy。
     */
    private Helper.Result startCloneAsync(final String op,
                                          final String pkg,
                                          final String label,
                                          final double sizeMb,
                                          final int fileCount,
                                          final String[] apkPaths,
                                          final String[] apkUris,
                                          final boolean systemApp,
                                          String nonce,
                                          int reqId, String auth) {
        // 受理路径零 PM/DPM：身份读缓存、认证读 prefs、
        // 状态写内存/prefs(apply)，目标 ack <1s。
        Boolean work = Helper.isInWorkProfileFast();
        if (work != null && !work) {
            return Helper.Result.fail("不在双开空间内部",
                    Proto.CODE_NOT_WORK);
        }
        Helper.Result authResult = Helper.checkAuth(
                this, op, pkg, nonce, reqId, auth);
        if (authResult != null) {
            return authResult;
        }
        if (!Helper.validPackageName(pkg)) {
            return Helper.Result.fail("没有指定要操作的应用");
        }
        synchronized (ACTIVE_CLONES) {
            if (ACTIVE_CLONES.contains(pkg)) {
                DiagLog.log("双开已在进行中 " + pkg);
                return new Helper.Result(true,
                        "正在双开，请稍候…", Proto.CODE_CLONE_RUNNING);
            }
            if (!ACTIVE_CLONES.isEmpty()) {
                return new Helper.Result(false,
                        "另一个应用正在双开，请等它完成后再试",
                        Proto.CODE_CLONE_BUSY);
            }
            ACTIVE_CLONES.add(pkg);
        }
        final android.content.Context appContext =
                getApplicationContext();
        // v2.4: 用户应用一律 PackageInstaller（直装 API 要求
        // affiliated，本机恒 SecurityException）；系统应用走
        // enableSystemApp。个人版正常双开已改走前台 Bridge，
        // 这里仅兼容旧请求。
        String method = systemApp
                ? "enableSystemApp" : "packageInstaller";
        Helper.saveWorkCloneState(appContext, pkg, "running",
                "正在双开…", method, System.currentTimeMillis());
        scheduleIdleStop();
        CLONE_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                DiagLog.log("克隆线程开始 " + pkg + " thread="
                        + Thread.currentThread().getName());
                try {
                    Helper.clonePackage(appContext, pkg, label,
                            sizeMb, fileCount, apkPaths, apkUris,
                            systemApp);
                } catch (Exception e) {
                    DiagLog.log("后台双开异常 " + pkg + ": "
                            + e.getMessage());
                    Helper.saveWorkCloneState(appContext, pkg,
                            "failed", "双开失败：" + e.getMessage(),
                            "", 0);
                } finally {
                    ACTIVE_CLONES.remove(pkg);
                    DiagLog.log("克隆线程结束 " + pkg + " thread="
                            + Thread.currentThread().getName());
                    scheduleIdleStop();
                }
            }
        });
        DiagLog.log("双开已受理（后台执行） " + pkg
                + " method=" + method);
        return new Helper.Result(true, "正在双开，请稍候…",
                Proto.CODE_CLONE_STARTED);
    }

    /**
     * 执行一个操作（服务与 BridgeActivity 共用）。
     * trusted=true 仅用于用户刚在双开空间内确认框点过确认的
     * 单次操作（兜底通道不带密钥）；Messenger 通道必须过 HMAC。
     */
    static Helper.Result executeOp(android.content.Context context,
                                   String op, String pkg, String secret,
                                   String nonce, int reqId, String auth,
                                   boolean trusted) {
        if (op == null) {
            return Helper.Result.fail("未知操作");
        }
        if (!Helper.isInWorkProfile(context)) {
            return Helper.Result.fail("不在双开空间内部",
                    Proto.CODE_NOT_WORK);
        }
        if (Proto.OP_PAIR.equals(op)) {
            String stored = Helper.storedSecret(context);
            // v2.6 重新配对轮换：用户刚在内部页确认过指纹，
            // 新密钥经 Messenger 送达（从不进 Intent）。先验
            // 送达者确实持有该密钥（HMAC），再核对指纹消费。
            if (secret != null && secret.length() > 0
                    && Helper.hasPendingPairReset(context)) {
                String expected = Helper.authFor(
                        secret, op, pkg, nonce, reqId);
                boolean proofOk = auth != null
                        && java.security.MessageDigest.isEqual(
                                expected.getBytes(), auth.getBytes());
                if (!proofOk) {
                    DiagLog.log("重新配对送达验证失败 reason=key_mismatch");
                    return Helper.Result.fail(
                            "重新配对验证失败，请重新发起",
                            Proto.CODE_PAIR_CONFLICT);
                }
                if (!Helper.consumePendingPairReset(context, secret)) {
                    DiagLog.log("重新配对指纹核对失败 reason=key_mismatch");
                    return Helper.Result.fail(
                            "配对码对不上，请重新发起重新配对",
                            Proto.CODE_PAIR_CONFLICT);
                }
                DiagLog.log("重新配对成功（密钥已轮换）");
                return Helper.Result.ok("重新配对成功");
            }
            if (stored == null || stored.length() == 0) {
                if (secret == null || secret.length() == 0) {
                    return Helper.Result.fail("尚未配对",
                            Proto.CODE_UNPAIRED);
                }
                if (!Helper.storeSecret(context, secret)) {
                    return Helper.Result.fail("配对保存失败，请重试");
                }
                DiagLog.log("配对成功（首次）");
                return Helper.Result.ok("配对成功");
            }
            // 已配对：只验 HMAC，不再接收/比对长期密钥本身。
            Helper.Result pairAuth = Helper.checkAuth(
                    context, op, pkg, nonce, reqId, auth);
            if (pairAuth == null) {
                return Helper.Result.ok("已配对");
            }
            DiagLog.log("配对冲突 reason=key_mismatch");
            return Helper.Result.fail("配对验证不一致，需要重新配对",
                    Proto.CODE_PAIR_CONFLICT);
        }
        if (!trusted) {
            Helper.Result authResult = Helper.checkAuth(
                    context, op, pkg, nonce, reqId, auth);
            if (authResult != null) {
                return authResult;
            }
        }
        boolean needsPkg = Proto.OP_CLONE.equals(op)
                || Proto.OP_CLONE_STATUS.equals(op)
                || Proto.OP_FREEZE.equals(op)
                || Proto.OP_UNFREEZE.equals(op)
                || Proto.OP_UNINSTALL.equals(op);
        if (needsPkg && !Helper.validPackageName(pkg)) {
            return Helper.Result.fail("没有指定要操作的应用");
        }
        // v2.3: 不在此调 setupCrossProfileChannel（DPM 调用
        // 可能堵在克隆后面）；注册在服务启动/Bridge 后台完成。
        if (Proto.OP_PING.equals(op)) {
            return Helper.pingFast(context);
        } else if (Proto.OP_LIST.equals(op)) {
            return Helper.listWorkApps(context);
        } else if (Proto.OP_CLONE.equals(op)) {
            // BridgeActivity 单次操作走这里（同步，内部确认后）；
            // Messenger 主通道在 handleRequest 里异步受理。
            return Helper.clonePackage(context, pkg);
        } else if (Proto.OP_CLONE_STATUS.equals(op)) {
            return Helper.cloneStatusFast(context, pkg, null);
        } else if (Proto.OP_FREEZE.equals(op)) {
            return Helper.setFrozen(context, pkg, true);
        } else if (Proto.OP_UNFREEZE.equals(op)) {
            return Helper.setFrozen(context, pkg, false);
        } else if (Proto.OP_FREEZE_ALL.equals(op)) {
            return Helper.setAllFrozen(context, true);
        } else if (Proto.OP_UNFREEZE_ALL.equals(op)) {
            return Helper.setAllFrozen(context, false);
        } else if (Proto.OP_UNINSTALL.equals(op)) {
            return Helper.uninstallClone(context, pkg);
        } else if (Proto.OP_DELETE_SPACE.equals(op)) {
            return Helper.deleteSpace(context);
        }
        return Helper.Result.fail("未知操作：" + op);
    }

    private Helper.Result execute(String op, String pkg, String secret,
                                  String nonce, int reqId, String auth) {
        try {
            Helper.Result r = executeOp(this, op, pkg, secret,
                    nonce, reqId, auth, false);
            if (!r.ok && Proto.CODE_AUTH.equals(r.code)) {
                long now = System.currentTimeMillis();
                if (now - lastAuthFailLogMs > 60000) {
                    lastAuthFailLogMs = now;
                    DiagLog.log("操作被拒绝 op=" + op + " code=" + r.code);
                }
            }
            return r;
        } catch (Exception e) {
            DiagLog.log("操作异常 op=" + op + ": " + e.getMessage());
            return Helper.Result.fail("操作失败：" + e.getMessage());
        }
    }
}
