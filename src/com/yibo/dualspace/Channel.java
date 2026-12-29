package com.yibo.dualspace;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.CrossProfileApps;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.os.UserHandle;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 个人版侧的跨空间通道（v2.0）。
 *
 * 顺序：① Messenger 服务（主通道，有结果回调）；
 * ② CrossProfileApps 直达 BridgeActivity 单次操作；
 * ③ 隐式 Intent 转发 BridgeActivity 单次操作；
 * ④ 打开内部版兜底。
 * ②③没有可靠结果回调，回调为 ok=false/code=fallback_sent，
 * UI 靠回到前台时刷新列表确认结果。
 */
final class Channel {
    static final int REQUEST_BIND = 4101;
    static final int REQUEST_PAIR_RESET = 4102;
    static final int REQUEST_DIAG = 4103;
    private static final long OP_TIMEOUT_MS = 12000;
    private static final long BIND_TIMEOUT_MS = 30000;

    interface Callback {
        void onResult(Helper.Result result);
    }

    private final Activity activity;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger nextReqId = new AtomicInteger(1);
    private final Map<Integer, Callback> pending =
            new HashMap<Integer, Callback>();
    private final Map<Integer, Runnable> timeouts =
            new HashMap<Integer, Runnable>();

    private Messenger workMessenger;
    private IBinder workBinder;
    private boolean connecting;
    private boolean paired;
    private String lastStatus = "未连接";
    private Callback connectCallback;
    private Runnable bindTimeout;
    private String bindNonce;
    private int bindGeneration;
    private String pendingNewSecret;
    // v2.6 配对恢复状态机：单飞 + 失败冷却 + 冲突缓存，
    // 杜绝刷新/回前台反复拉起 Bridge 与抽屉循环。
    private boolean pairResetInFlight;
    private Callback pairResetCallback;
    private long pairConflictCachedUntilMs;
    private String lastPairReason = "";
    private IBinder.DeathRecipient deathRecipient;
    private Callback diagCallback;
    // v2.3: 只读操作单飞去重，轮询不再叠加请求堵通道。
    private final Map<String, java.util.List<Callback>> inFlightReadOnly =
            new HashMap<String, java.util.List<Callback>>();

    private final Messenger replyMessenger = new Messenger(
            new Handler(Looper.getMainLooper()) {
                @Override
                public void handleMessage(Message msg) {
                    if (msg.what != Proto.MSG_RESPONSE) {
                        return;
                    }
                    Bundle data;
                    try {
                        data = msg.getData();
                    } catch (Exception e) {
                        return;
                    }
                    if (data == null) {
                        return;
                    }
                    int reqId = data.getInt(Proto.EXTRA_REQ_ID, 0);
                    Channel.Callback cb;
                    synchronized (pending) {
                        cb = pending.remove(reqId);
                        Runnable t = timeouts.remove(reqId);
                        if (t != null) {
                            mainHandler.removeCallbacks(t);
                        }
                    }
                    if (cb == null) {
                        return;
                    }
                    markContact();
                    long ackMs = data.getLong(
                            Proto.KEY_ACK_LATENCY_MS, -1);
                    // v3.1: 日常只读轮询的正常应答不逐条记，
                    // 避免 clone_status/list 把关键日志挤出缓冲；
                    // 高延迟仍记录，便于定位 freezer 缓冲。
                    if (ackMs >= 1000) {
                        DiagLog.log("内部应答较慢 ackMs=" + ackMs
                                + " req=" + reqId);
                    }
                    Helper.Result result = new Helper.Result(
                            data.getBoolean(Proto.KEY_OK, false),
                            data.getString(Proto.KEY_MESSAGE, ""),
                            data.getString(Proto.KEY_CODE, Proto.CODE_FAILED));
                    result.data = data;
                    try {
                        cb.onResult(result);
                    } catch (Exception e) {
                        DiagLog.log("回调异常: " + e.getMessage());
                    }
                }
            });

    Channel(Activity activity) {
        this.activity = activity;
    }

    String status() {
        return lastStatus;
    }

    boolean isConnected() {
        return workMessenger != null && paired
                && workBinder != null && workBinder.isBinderAlive();
    }

    // ---------------------------------------------------------------- 连接

    // ---- v2.6 配对状态（诊断/恢复卡读取） ----
    boolean isPairResetInFlight() {
        return pairResetInFlight;
    }

    boolean pairConflictKnown() {
        return System.currentTimeMillis() < pairConflictCachedUntilMs;
    }

    int pairFailures() {
        return activity.getSharedPreferences(Proto.PREFS,
                Activity.MODE_PRIVATE)
                .getInt(Proto.PREF_PAIR_FAILURES, 0);
    }

    long pairCooldownRemainingMs() {
        long until = activity.getSharedPreferences(Proto.PREFS,
                Activity.MODE_PRIVATE)
                .getLong(Proto.PREF_PAIR_COOLDOWN_UNTIL, 0);
        return Math.max(0, until - System.currentTimeMillis());
    }

    String pairingSummary() {
        android.content.SharedPreferences prefs =
                activity.getSharedPreferences(Proto.PREFS,
                        Activity.MODE_PRIVATE);
        return "配对状态：" + (isConnected() ? "已配对"
                : pairResetInFlight ? "重新配对进行中"
                : pairConflictKnown() ? "配对对不上（待重新配对）"
                : "未连接")
                + "，尝试 " + prefs.getInt(Proto.PREF_PAIR_ATTEMPTS, 0)
                + " 次，失败 " + pairFailures() + " 次"
                + (lastPairReason.length() > 0
                        ? "，最近原因 " + lastPairReason : "")
                + (pairCooldownRemainingMs() > 0
                        ? "，冷却中 " + (pairCooldownRemainingMs() / 1000)
                                + " 秒" : "");
    }

    /** 用户明确重试/打开内部版后，允许下一次连接真去尝试。 */
    void clearPairConflictCache() {
        pairConflictCachedUntilMs = 0;
    }

    private void recordPairFailure(String reason) {
        lastPairReason = reason;
        android.content.SharedPreferences prefs =
                activity.getSharedPreferences(Proto.PREFS,
                        Activity.MODE_PRIVATE);
        int failures = prefs.getInt(Proto.PREF_PAIR_FAILURES, 0) + 1;
        long cooldownMs = failures <= 1 ? 5000
                : failures == 2 ? 15000 : 60000;
        prefs.edit()
                .putInt(Proto.PREF_PAIR_FAILURES, failures)
                .putString(Proto.PREF_PAIR_LAST_REASON, reason)
                .putLong(Proto.PREF_PAIR_COOLDOWN_UNTIL,
                        System.currentTimeMillis() + cooldownMs)
                .apply();
        DiagLog.log("配对失败 reason=" + reason + " failures="
                + failures + " cooldownMs=" + cooldownMs);
    }

    private void recordPairSuccess() {
        lastPairReason = "";
        pairConflictCachedUntilMs = 0;
        activity.getSharedPreferences(Proto.PREFS,
                Activity.MODE_PRIVATE).edit()
                .putInt(Proto.PREF_PAIR_FAILURES, 0)
                .remove(Proto.PREF_PAIR_LAST_REASON)
                .remove(Proto.PREF_PAIR_COOLDOWN_UNTIL)
                .remove(Proto.PREF_PAIR_CONFLICT_AT)
                .apply();
    }

    /** 确保主通道连通并已配对；callback 收到 ping 结果。 */
    void ensureConnected(final Callback callback) {
        if (isConnected()) {
            callback.onResult(Helper.Result.ok("通道正常"));
            return;
        }
        if (pairResetInFlight && !isConnected()) {
            // 重新配对进行中：刷新等操作不另行拉起 Bridge，
            // 等配对结果回调统一刷新，避免页面来回跳。
            DiagLog.log("重新配对进行中，连接请求已合并等待");
            callback.onResult(new Helper.Result(false,
                    "重新配对正在进行", "pair_in_flight"));
            return;
        }
        if (pairConflictKnown() && !pairResetInFlight
                && pendingNewSecret == null) {
            // 已知配对对不上：不再反复拉起内部 Bridge 跳来跳去，
            // 等用户点重新配对/打开内部版/明确重试再真连接。
            DiagLog.log("配对冲突缓存中，跳过重复连接 "
                    + "reason=key_mismatch");
            callback.onResult(Helper.Result.fail(
                    "配对验证不一致，需要重新配对",
                    Proto.CODE_PAIR_CONFLICT));
            return;
        }
        if (connecting) {
            // 合并等待者：简单串联
            final Callback previous = connectCallback;
            connectCallback = new Callback() {
                @Override
                public void onResult(Helper.Result result) {
                    if (previous != null) {
                        previous.onResult(result);
                    }
                    callback.onResult(result);
                }
            };
            return;
        }
        if (Helper.findWorkUser(activity) == null) {
            lastStatus = "还没有双开空间";
            callback.onResult(Helper.Result.fail(
                    "还没有双开空间，先完成创建", Proto.CODE_NOT_WORK));
            return;
        }
        if (Helper.pausedWorkUser(activity) != null) {
            lastStatus = "双开空间已暂停";
            callback.onResult(Helper.Result.fail(
                    "双开空间已暂停，请先开启工作应用",
                    "profile_paused"));
            return;
        }
        connecting = true;
        connectCallback = callback;
        bindNonce = java.util.UUID.randomUUID().toString();
        final int generation = ++bindGeneration;
        Helper.syncBridgeComponentState(activity);
        Intent intent = new Intent(Proto.ACTION_CLONE_LEGACY);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        intent.putExtra(Proto.EXTRA_MODE, Proto.MODE_BIND);
        intent.putExtra(Proto.EXTRA_BIND_NONCE, bindNonce);
        // 不要 setPackage：会过滤掉系统跨空间跳板（v1.x 教训）。
        DiagLog.log("尝试连接内部服务（隐式转发）");
        try {
            activity.startActivityForResult(intent, REQUEST_BIND);
        } catch (Exception e) {
            DiagLog.log("连接请求发送失败: " + e.getMessage());
            finishConnect(Helper.Result.fail(
                    "连不上双开空间内部服务", "bind_failed"));
            return;
        }
        bindTimeout = new Runnable() {
            @Override
            public void run() {
                if (connecting && generation == bindGeneration) {
                    bindGeneration++; // 迟到结果作废，不半接管
                    lastPairReason = "bind_timeout";
                    DiagLog.log("连接内部服务超时 reason=bind_timeout");
                    finishConnect(Helper.Result.fail(
                            "连接双开空间超时", "bind_timeout"));
                }
            }
        };
        mainHandler.postDelayed(bindTimeout, BIND_TIMEOUT_MS);
    }

    /** 接受内部服务 binder 并挂死亡监听。 */
    private void acceptBinder(final IBinder binder) {
        if (workBinder != null && deathRecipient != null) {
            try {
                workBinder.unlinkToDeath(deathRecipient, 0);
            } catch (Exception ignored) {
            }
        }
        workBinder = binder;
        workMessenger = new Messenger(binder);
        deathRecipient = new IBinder.DeathRecipient() {
            @Override
            public void binderDied() {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (workBinder != binder) {
                            return; // 旧 binder 迟到死亡不误杀新连接
                        }
                        DiagLog.log("内部服务 binder 死亡");
                        workMessenger = null;
                        workBinder = null;
                        paired = false;
                        lastStatus = "已断开";
                        failAllPending("通道已断开，请重试");
                    }
                });
            }
        };
        try {
            binder.linkToDeath(deathRecipient, 0);
        } catch (RemoteException ignored) {
        }
    }

    /** MainActivity/ShortcutActivity 转发 activity result。 */
    boolean onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQUEST_BIND) {
            if (bindTimeout != null) {
                mainHandler.removeCallbacks(bindTimeout);
                bindTimeout = null;
            }
            IBinder binder = null;
            String proof = null;
            String pairFp = null;
            try {
                if (resultCode == Activity.RESULT_OK && data != null
                        && data.getExtras() != null) {
                    binder = data.getExtras()
                            .getBinder(Proto.EXTRA_MESSENGER);
                    proof = data.getExtras()
                            .getString(Proto.EXTRA_BIND_PROOF);
                    pairFp = data.getExtras().getString(
                            Proto.EXTRA_PAIR_FINGERPRINT);
                }
            } catch (Exception e) {
                DiagLog.log("binder 读取异常: " + e.getMessage());
            }
            // v2.6 待轮换恢复：内部已确认指纹且与本次发起一致，
            // 直接用这个 binder 送新密钥，不再走旧密钥证明。
            if (binder != null && pendingNewSecret != null
                    && pairFp != null && pairFp.equals(
                            Helper.fingerprint(pendingNewSecret))) {
                acceptBinder(binder);
                DiagLog.log("待轮换指纹一致，送达新密钥");
                connecting = false;
                connectCallback = null;
                deliverPendingPairSecret();
                return true;
            }
            if (binder != null && proof != null) {
                String expected = Helper.hmacHex(
                        Helper.personalSecret(activity),
                        "bind|" + bindNonce);
                if (!java.security.MessageDigest.isEqual(
                        expected.getBytes(), proof.getBytes())) {
                    DiagLog.log("bind 证明验证失败 "
                            + "reason=key_mismatch");
                    finishConnect(Helper.Result.fail(
                            "配对验证不一致，需要重新配对",
                            Proto.CODE_PAIR_CONFLICT));
                    return true;
                }
            }
            if (binder == null) {
                lastPairReason = "bind_timeout";
                DiagLog.log("内部服务 binder 为空 result=" + resultCode
                        + " reason=bind_timeout");
                finishConnect(Helper.Result.fail(
                        "连不上双开空间内部服务", "bind_failed"));
                return true;
            }
            acceptBinder(binder);
            DiagLog.log("内部服务已连接，开始配对");
            pairStep(false);
            return true;
        }
        if (requestCode == REQUEST_DIAG) {
            Callback cb = diagCallback;
            diagCallback = null;
            if (cb != null) {
                if (resultCode == Activity.RESULT_OK && data != null
                        && data.getExtras() != null) {
                    Helper.Result r = Helper.Result.ok("已获取内部日志");
                    r.data = data.getExtras();
                    cb.onResult(r);
                } else {
                    cb.onResult(Helper.Result.fail(
                            "获取内部日志失败", "diag_failed"));
                }
            }
            return true;
        }
        if (requestCode == REQUEST_PAIR_RESET) {
            IBinder binder = null;
            String pairFp = null;
            try {
                if (resultCode == Activity.RESULT_OK && data != null
                        && data.getExtras() != null) {
                    binder = data.getExtras()
                            .getBinder(Proto.EXTRA_MESSENGER);
                    pairFp = data.getExtras().getString(
                            Proto.EXTRA_PAIR_FINGERPRINT);
                }
            } catch (Exception e) {
                DiagLog.log("重新配对 binder 读取异常: "
                        + e.getMessage());
            }
            DiagLog.log("重新配对确认结果 result=" + resultCode
                    + " binder=" + (binder != null));
            if (binder != null && pendingNewSecret != null
                    && pairFp != null && pairFp.equals(
                            Helper.fingerprint(pendingNewSecret))) {
                acceptBinder(binder);
                deliverPendingPairSecret();
            } else if (resultCode == Activity.RESULT_OK) {
                finishPairReset(Helper.Result.fail(
                        "重新配对没完成：内部确认后没连上服务。"
                        + "可以打开内部版重置配对后再试。",
                        "bind_failed"), "bind_timeout");
            } else {
                finishPairReset(Helper.Result.fail(
                        "已取消重新配对，分身和数据不受影响。",
                        "confirm_cancelled"), "confirm_cancelled");
            }
            return true;
        }
        return false;
    }

    /** 配对：先只用 HMAC 验证；内部未配对时才发送密钥存入。 */
    private void pairStep(final boolean sendSecret) {
        sendViaMessenger(Proto.OP_PAIR, null, null, new Callback() {
            @Override
            public void onResult(Helper.Result result) {
                if (!result.ok && !sendSecret
                        && Proto.CODE_UNPAIRED.equals(result.code)) {
                    pairStep(true);
                    return;
                }
                if (result.ok) {
                    paired = true;
                    lastStatus = "通道正常";
                    recordPairSuccess();
                    DiagLog.log("配对/通道正常");
                } else {
                    paired = false;
                    lastStatus = "配对异常";
                    DiagLog.log("配对失败 code=" + result.code
                            + " reason=" + (Proto.CODE_PAIR_CONFLICT
                                    .equals(result.code)
                                    ? "key_mismatch" : result.code));
                }
                finishConnect(result);
            }
        }, false, sendSecret); // P0: 配对发送失败禁止重连，
        // 否则 connecting 永不复位、通道永久楔死。
    }

    private void failAllPending(String message) {
        java.util.List<Callback> cbs;
        synchronized (pending) {
            cbs = new java.util.ArrayList<Callback>(pending.values());
            pending.clear();
            for (Runnable t : timeouts.values()) {
                mainHandler.removeCallbacks(t);
            }
            timeouts.clear();
        }
        for (Callback cb : cbs) {
            try {
                cb.onResult(Helper.Result.fail(message, "disconnected"));
            } catch (Exception ignored) {
            }
        }
    }

    private void finishConnect(Helper.Result result) {
        connecting = false;
        if (Proto.CODE_PAIR_CONFLICT.equals(result.code)) {
            // 冲突缓存 5 分钟：期间刷新只回缓存结果，不再
            // 反复拉起内部页跳来跳去；用户明确操作时清除。
            pairConflictCachedUntilMs =
                    System.currentTimeMillis() + 5 * 60 * 1000L;
            lastPairReason = "key_mismatch";
            lastStatus = "需要重新配对";
            activity.getSharedPreferences(Proto.PREFS,
                    Activity.MODE_PRIVATE).edit()
                    .putLong(Proto.PREF_PAIR_CONFLICT_AT,
                            System.currentTimeMillis())
                    .putString(Proto.PREF_PAIR_LAST_REASON,
                            "key_mismatch")
                    .apply();
        }
        Callback cb = connectCallback;
        connectCallback = null;
        if (cb != null) {
            cb.onResult(result);
        }
    }

    /**
     * v2.6 一键重新配对（单飞+冷却）：生成新密钥，只把指纹
     * 发到内部确认页；确认后新密钥经 Messenger 送达核对。
     * 密钥永不进 Intent。callback 保证只回调一次。
     */
    void requestPairReset() {
        requestPairReset(null);
    }

    void requestPairReset(final Callback callback) {
        if (pairResetInFlight) {
            DiagLog.log("重新配对已在进行中，忽略重复发起");
            if (callback != null) {
                callback.onResult(new Helper.Result(false,
                        "重新配对正在进行，请在内部页面确认",
                        "pair_in_flight"));
            }
            return;
        }
        long cooldown = pairCooldownRemainingMs();
        if (cooldown > 0) {
            DiagLog.log("重新配对冷却中 remainingMs=" + cooldown
                    + " reason=" + lastPairReason);
            if (callback != null) {
                callback.onResult(Helper.Result.fail(
                        "刚失败过，请等 " + ((cooldown + 999) / 1000)
                                + " 秒再试，或打开内部版重置配对。",
                        "pair_cooldown"));
            }
            return;
        }
        pairResetInFlight = true;
        pairResetCallback = callback;
        clearPairConflictCache();
        pendingNewSecret = java.util.UUID.randomUUID().toString()
                + java.util.UUID.randomUUID().toString();
        String fingerprint = Helper.fingerprint(pendingNewSecret);
        String nonce = java.util.UUID.randomUUID().toString();
        android.content.SharedPreferences prefs =
                activity.getSharedPreferences(Proto.PREFS,
                        Activity.MODE_PRIVATE);
        int attempts = prefs.getInt(Proto.PREF_PAIR_ATTEMPTS, 0) + 1;
        prefs.edit().putInt(Proto.PREF_PAIR_ATTEMPTS, attempts)
                .apply();
        DiagLog.log("发起重新配对 attempt=" + attempts
                + " fingerprint=" + fingerprint);
        Helper.syncBridgeComponentState(activity);
        Intent intent = new Intent(Proto.ACTION_BRIDGE);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        intent.putExtra(Proto.EXTRA_MODE, Proto.MODE_PAIR_RESET);
        intent.putExtra(Proto.EXTRA_PAIR_FINGERPRINT, fingerprint);
        intent.putExtra(Proto.EXTRA_NONCE, nonce);
        try {
            activity.startActivityForResult(intent, REQUEST_PAIR_RESET);
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (pairResetInFlight) {
                        DiagLog.log("重新配对超时 reason=bind_timeout");
                        finishPairReset(Helper.Result.fail(
                                "重新配对超时，请重试或打开内部版"
                                        + "重置配对。",
                                "bind_timeout"), "bind_timeout");
                    }
                }
            }, 60000);
            android.widget.Toast.makeText(activity,
                    "配对码 " + fingerprint
                            + "，请在双开空间内部页面点确认",
                    android.widget.Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            DiagLog.log("重新配对页面打开失败: " + e.getMessage());
            finishPairReset(Helper.Result.fail(
                    "打不开双开空间内部确认页。可以打开带角标的"
                    + "内部版，点「重置配对」后再回这里连接。",
                    "pair_launch_failed"), "bind_timeout");
        }
    }

    /** 取消进行中的重新配对（用户明确取消时调用，停止重试）。 */
    void cancelPairReset() {
        if (!pairResetInFlight && pendingNewSecret == null) {
            return;
        }
        DiagLog.log("用户取消重新配对 reason=confirm_cancelled");
        finishPairReset(Helper.Result.fail(
                "已取消重新配对", "confirm_cancelled"),
                "confirm_cancelled");
    }

    private void finishPairReset(Helper.Result result, String reason) {
        pairResetInFlight = false;
        pendingNewSecret = null;
        // 用户取消且旧配对仍可用：不打断通道、不记失败。
        if (!result.ok && "confirm_cancelled".equals(reason)
                && paired) {
            Callback cb0 = pairResetCallback;
            pairResetCallback = null;
            if (cb0 != null) {
                cb0.onResult(result);
            }
            return;
        }
        if (!result.ok) {
            paired = false;
            lastStatus = "需要重新配对";
            // 冲突缓存防刷新循环；恢复卡由界面静态呈现。
            pairConflictCachedUntilMs =
                    System.currentTimeMillis() + 5 * 60 * 1000L;
            recordPairFailure(reason);
        }
        Callback cb = pairResetCallback;
        pairResetCallback = null;
        if (cb != null) {
            cb.onResult(result);
        }
    }

    /** 内部已确认指纹：经 Messenger 送新密钥，核对后落盘。 */
    private void deliverPendingPairSecret() {
        final String secret = pendingNewSecret;
        if (secret == null || workMessenger == null) {
            finishPairReset(Helper.Result.fail(
                    "重新配对没完成，请打开内部版重置配对后再试。",
                    "bind_failed"), "bind_timeout");
            return;
        }
        DiagLog.log("经 Messenger 送达新配对密钥（指纹核对）");
        sendViaMessenger(Proto.OP_PAIR, null, null, new Callback() {
            @Override
            public void onResult(Helper.Result result) {
                if (!result.ok) {
                    finishPairReset(Helper.Result.fail(
                            "重新配对失败：" + result.message,
                            result.code),
                            "timeout".equals(result.code)
                                    ? "bind_timeout" : "key_mismatch");
                    return;
                }
                Helper.storeSecret(activity, secret);
                paired = true;
                lastStatus = "通道正常";
                recordPairSuccess();
                DiagLog.log("重新配对成功，验证分身列表");
                // 验证 list 真能通，再向界面报成功。
                execute(Proto.OP_LIST, null, new Callback() {
                    @Override
                    public void onResult(Helper.Result listResult) {
                        Helper.Result done = listResult.ok
                                ? Helper.Result.ok(
                                        "重新配对成功，通道已连上")
                                : new Helper.Result(true,
                                        "重新配对成功，正在刷新分身…",
                                        Proto.CODE_OK);
                        done.data = listResult.data;
                        finishPairReset(done, null);
                    }
                });
            }
        }, false, true, secret);
    }

    // ---------------------------------------------------------------- 操作

    /**
     * 执行操作：优先主通道；主通道不通时依次兜底。
     * callback 保证在主线程调用一次。
     */
    private final java.util.Set<String> executing =
            new java.util.HashSet<String>();

    void execute(final String op, final String pkg,
                 final Callback rawCallback) {
        execute(op, pkg, null, rawCallback);
    }

    void execute(final String op, final String pkg,
                 final Bundle extras,
                 final Callback rawCallback) {
        final String key = op + ":" + pkg;
        boolean readOnly = Proto.OP_LIST.equals(op)
                || Proto.OP_CLONE_STATUS.equals(op)
                || Proto.OP_PING.equals(op)
                || Proto.OP_PAIR.equals(op);
        if (readOnly && !Proto.OP_PAIR.equals(op)) {
            synchronized (inFlightReadOnly) {
                java.util.List<Callback> waiting =
                        inFlightReadOnly.get(key);
                if (waiting != null) {
                    waiting.add(rawCallback);
                    DiagLog.log("只读操作合并等待 op=" + op);
                    return;
                }
                inFlightReadOnly.put(key,
                        new java.util.ArrayList<Callback>());
            }
        }
        if (!readOnly) {
            synchronized (executing) {
                if (!executing.add(key)) {
                    DiagLog.log("重复操作已合并拒绝 op=" + op);
                    rawCallback.onResult(new Helper.Result(false,
                            "相同操作正在进行，请稍候", "op_in_flight"));
                    return;
                }
            }
        }
        final Callback callback = new Callback() {
            @Override
            public void onResult(Helper.Result result) {
                synchronized (executing) {
                    executing.remove(key);
                }
                java.util.List<Callback> waiting = null;
                synchronized (inFlightReadOnly) {
                    waiting = inFlightReadOnly.remove(key);
                }
                rawCallback.onResult(result);
                if (waiting != null) {
                    for (Callback w : waiting) {
                        try {
                            w.onResult(result);
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        };
        if (Proto.OP_UNINSTALL.equals(op)) {
            // v3.2 取消双开发起顺序（同删除空间）：暂停预检
            // → 前台取消双开页（政策解除+系统确认前台拉起+
            // 结果核实）→ Messenger 兜底。旧版走无认证兜底
            // 确认框再后台拉 ACTION_DELETE，确认页可能被
            // 政策/后台限制拦下且无结果核实，用户只看到
            // 「无法取消双开」。
            DiagLog.log("发起取消双开 pkg=" + pkg);
            if (Helper.pausedWorkUserFresh(activity) != null) {
                DiagLog.log("取消双开被暂停状态挡住，先开启工作应用");
                callback.onResult(new Helper.Result(false,
                        "工作应用已暂停，暂停时取消不了双开。"
                                + "请先开启工作应用再试。",
                        "uninstall_paused"));
                return;
            }
            String label = extras != null
                    ? extras.getString(Proto.EXTRA_LABEL) : null;
            if (launchUninstallBridge(pkg, label)) {
                callback.onResult(new Helper.Result(false,
                        "已打开双开空间取消双开页，请按屏幕"
                                + "提示确认，完成后回到这里",
                        "uninstall_launched"));
                return;
            }
            DiagLog.log("取消双开页拉起失败，转 Messenger 兜底 pkg="
                    + pkg);
            ensureConnected(new Callback() {
                @Override
                public void onResult(Helper.Result connectResult) {
                    if (connectResult.ok && workMessenger != null) {
                        wakeWork();
                        mainHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                sendViaMessenger(
                                        Proto.OP_UNINSTALL, pkg,
                                        null, callback, false);
                            }
                        }, 700);
                    } else {
                        DiagLog.log("Messenger 兜底取消双开连不上"
                                + " code=" + connectResult.code);
                        callback.onResult(new Helper.Result(false,
                                "打不开双开空间取消双开页（"
                                        + connectResult.message
                                        + "）。可以打开带角标的"
                                        + "内部版，在里面长按分身"
                                        + "取消双开。",
                                "uninstall_launch_failed"));
                    }
                }
            });
            return;
        }
        if (Proto.OP_DELETE_SPACE.equals(op)) {
            // v2.7 删除发起顺序：暂停预检 → 前台删除页 →
            // Messenger 兜底（唤醒后发）。暂停（quiet mode）时
            // 内部 Activity 拉不起来，旧版无预检直接发起，用户
            // 只看到没反应/系统暂停提示。
            DiagLog.log("发起删除双开空间（日常版）");
            if (Helper.pausedWorkUserFresh(activity) != null) {
                DiagLog.log("删除被暂停状态挡住，先开启工作应用");
                callback.onResult(new Helper.Result(false,
                        "工作应用已暂停，暂停时删不掉双开空间。"
                                + "请先开启工作应用再删除。",
                        "delete_paused"));
                return;
            }
            if (launchDeleteBridge()) {
                callback.onResult(new Helper.Result(false,
                        "已打开双开空间删除页，请在那里确认删除，"
                                + "完成后回到这里",
                        "delete_launched"));
                return;
            }
            DiagLog.log("删除页拉起失败，转 Messenger 兜底删除");
            ensureConnected(new Callback() {
                @Override
                public void onResult(Helper.Result connectResult) {
                    if (connectResult.ok && workMessenger != null) {
                        wakeWork();
                        mainHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                sendViaMessenger(
                                        Proto.OP_DELETE_SPACE, null,
                                        null, callback, false);
                            }
                        }, 700);
                    } else {
                        DiagLog.log("Messenger 兜底删除连不上 code="
                                + connectResult.code);
                        callback.onResult(new Helper.Result(false,
                                "打不开双开空间删除页（"
                                        + connectResult.message
                                        + "）。可以改到系统设置里"
                                        + "移除：设置 → 密码、通行密钥"
                                        + "和账号 → 顶部「移除工作"
                                        + "资料」→ 删除。",
                                "delete_launch_failed"));
                    }
                }
            });
            return;
        }
        ensureConnected(new Callback() {
            @Override
            public void onResult(Helper.Result connectResult) {
                if (connectResult.ok && workMessenger != null) {
                    if (contactStale()
                            && !Proto.OP_PAIR.equals(op)) {
                        // v2.4: 距上次应答 >8s，内部进程可能已被
                        // cached-app freezer 冻结，先唤醒再发送，
                        // 避免 Messenger 被缓冲近一分钟。
                        DiagLog.log("通道闲置超8秒，先唤醒再发送 op="
                                + op);
                        wakeWork();
                        mainHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                sendViaMessenger(op, pkg, extras,
                                        callback, true);
                            }
                        }, 700);
                    } else {
                        sendViaMessenger(op, pkg, extras, callback,
                                true);
                    }
                } else if (Proto.CODE_PAIR_CONFLICT.equals(connectResult.code)
                        || Proto.OP_LIST.equals(op)
                        || Proto.OP_CLONE_STATUS.equals(op)
                        || Proto.OP_PING.equals(op)) {
                    // 列表/自检不走兜底：兜底没有结果回调，还会
                    // 弹 toast 或打开内部版，刷新时反复触发很扰人。
                    callback.onResult(connectResult);
                } else {
                    fallbackExecute(op, pkg, callback);
                }
            }
        });
    }

    private void sendViaMessenger(final String op, final String pkg,
                                  final Callback callback,
                                  final boolean allowReconnect) {
        sendViaMessenger(op, pkg, null, callback, allowReconnect, false);
    }

    private void sendViaMessenger(final String op, final String pkg,
                                  final Bundle extras,
                                  final Callback callback,
                                  final boolean allowReconnect) {
        sendViaMessenger(op, pkg, extras, callback, allowReconnect, false);
    }

    private void sendViaMessenger(final String op, final String pkg,
                                  final Bundle extras,
                                  final Callback callback,
                                  final boolean allowReconnect,
                                  final boolean includeSecret) {
        sendViaMessenger(op, pkg, extras, callback, allowReconnect,
                includeSecret, null);
    }

    private void sendViaMessenger(final String op, final String pkg,
                                  final Bundle extras,
                                  final Callback callback,
                                  final boolean allowReconnect,
                                  final boolean includeSecret,
                                  final String secretOverride) {
        final int reqId = nextReqId.getAndIncrement();
        synchronized (pending) {
            pending.put(reqId, callback);
            Runnable timeout = new Runnable() {
                @Override
                public void run() {
                    Channel.Callback cb;
                    synchronized (pending) {
                        cb = pending.remove(reqId);
                        timeouts.remove(reqId);
                    }
                    if (cb != null) {
                        DiagLog.log("操作超时 op=" + op);
                        boolean readOnly = Proto.OP_LIST.equals(op)
                                || Proto.OP_CLONE_STATUS.equals(op)
                                || Proto.OP_PING.equals(op);
                        // v2.5: 冻结/解冻（含全部）是幂等操作，
                        // 超时多半是消息被 freezer 缓冲而非已执行，
                        // 唤醒后重试一次安全；卸载/删除已走前台页，
                        // 不在此重试。
                        boolean idempotentMutating =
                                Proto.OP_FREEZE.equals(op)
                                || Proto.OP_UNFREEZE.equals(op)
                                || Proto.OP_FREEZE_ALL.equals(op)
                                || Proto.OP_UNFREEZE_ALL.equals(op);
                        if ((readOnly || idempotentMutating)
                                && allowReconnect) {
                            // v2.4: 多半是内部进程被冻结缓冲了
                            // 消息，唤醒后只重试一次。
                            DiagLog.log("操作超时，唤醒后重试 op="
                                    + op);
                            wakeWork();
                            mainHandler.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    sendViaMessenger(op, pkg, extras,
                                            cb, false);
                                }
                            }, 700);
                        } else {
                            cb.onResult(Helper.Result.fail(
                                    "等待回复超时，正在确认实际结果…",
                                    "timeout"));
                        }
                    }
                }
            };
            timeouts.put(reqId, timeout);
            // v2.3: clone 只等受理 ack（目标 <1s，8s 为上限），
            // 快速只读操作 5s；慢操作仍给足时间。
            long timeoutMs = Proto.OP_CLONE.equals(op) ? 8000
                    : (Proto.OP_CLONE_STATUS.equals(op)
                    || Proto.OP_PING.equals(op)
                    || Proto.OP_LIST.equals(op)) ? 5000
                    : (Proto.OP_FREEZE_ALL.equals(op)
                    || Proto.OP_UNFREEZE_ALL.equals(op)
                    || Proto.OP_DELETE_SPACE.equals(op))
                    ? 45000 : OP_TIMEOUT_MS;
            mainHandler.postDelayed(timeout, timeoutMs);
        }
        Bundle data = new Bundle();
        if (extras != null) {
            data.putAll(extras);
        }
        data.putLong(Proto.EXTRA_SENT_AT, System.currentTimeMillis());
        data.putString(Proto.EXTRA_OP, op);
        data.putString(Proto.EXTRA_PACKAGE, pkg);
        String secret = secretOverride != null ? secretOverride
                : Helper.personalSecret(activity);
        String nonce = java.util.UUID.randomUUID().toString();
        data.putString(Proto.EXTRA_NONCE, nonce);
        data.putString(Proto.EXTRA_AUTH,
                Helper.authFor(secret, op, pkg, nonce, reqId));
        if (includeSecret) {
            // 仅首次配对、且用户已在内部确认后，经 Messenger 发送。
            data.putString(Proto.EXTRA_SECRET, secret);
        }
        data.putInt(Proto.EXTRA_REQ_ID, reqId);
        long timeoutForDeadline = Proto.OP_CLONE.equals(op) ? 8000
                : (Proto.OP_FREEZE_ALL.equals(op)
                || Proto.OP_UNFREEZE_ALL.equals(op)
                || Proto.OP_DELETE_SPACE.equals(op)) ? 45000 : 12000;
        data.putLong(Proto.EXTRA_DEADLINE,
                System.currentTimeMillis() + timeoutForDeadline);
        Message msg = Message.obtain(null, Proto.MSG_REQUEST);
        msg.setData(data);
        msg.replyTo = replyMessenger;
        try {
            workMessenger.send(msg);
            if (!Proto.OP_LIST.equals(op)
                    && !Proto.OP_CLONE_STATUS.equals(op)
                    && !Proto.OP_PING.equals(op)) {
                DiagLog.log("发送操作 op=" + op
                        + (pkg != null ? " pkg=" + pkg : ""));
            }
        } catch (Exception e) {
            DiagLog.log("发送操作失败 op=" + op + ": " + e.getMessage());
            Callback cb;
            synchronized (pending) {
                cb = pending.remove(reqId);
                Runnable t = timeouts.remove(reqId);
                if (t != null) {
                    mainHandler.removeCallbacks(t);
                }
            }
            workMessenger = null;
            paired = false;
            lastStatus = "已断开";
            if (cb != null) {
                if (allowReconnect) {
                    // 发送失败说明操作肯定没执行，重连后安全重发一次。
                    ensureConnected(new Callback() {
                        @Override
                        public void onResult(Helper.Result r) {
                            if (r.ok && workMessenger != null) {
                                sendViaMessenger(op, pkg, extras, cb, false);
                            } else if (Proto.OP_LIST.equals(op)
                                    || Proto.OP_PING.equals(op)
                                    || Proto.OP_PAIR.equals(op)) {
                                cb.onResult(r);
                            } else {
                                fallbackExecute(op, pkg, cb);
                            }
                        }
                    });
                } else if (Proto.OP_LIST.equals(op)
                        || Proto.OP_PING.equals(op)
                        || Proto.OP_PAIR.equals(op)) {
                    cb.onResult(Helper.Result.fail(
                            "通道已断开", "disconnected"));
                } else {
                    fallbackExecute(op, pkg, cb);
                }
            }
        }
    }

    /** 兜底：直达/隐式单次操作，再不行打开内部版。 */
    private void fallbackExecute(String op, String pkg, Callback callback) {
        Helper.syncBridgeComponentState(activity);
        Intent intent = new Intent(Proto.ACTION_CLONE_LEGACY);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        intent.putExtra(Proto.EXTRA_MODE, Proto.MODE_OP);
        intent.putExtra(Proto.EXTRA_OP, op);
        intent.putExtra(Proto.EXTRA_PACKAGE, pkg);
        // 兜底 Intent 永不带密钥：内部弹确认框后才执行。
        if (tryDirectBridge(intent)) {
            DiagLog.log("兜底直达已发送 op=" + op);
            lastStatus = "直达通道";
            callback.onResult(new Helper.Result(false,
                    "已发送到双开空间，请按屏幕提示确认，完成后回到这里刷新",
                    "fallback_sent"));
            return;
        }
        try {
            activity.startActivity(intent);
            DiagLog.log("兜底隐式转发已发送 op=" + op);
            lastStatus = "转发通道";
            callback.onResult(new Helper.Result(false,
                    "已发送到双开空间，请按屏幕提示确认，完成后回到这里刷新",
                    "fallback_sent"));
            return;
        } catch (Exception e) {
            DiagLog.log("兜底发送失败 op=" + op + ": " + e.getMessage());
        }
        if (Helper.launchOtherCopy(activity)) {
            lastStatus = "已打开内部版";
            callback.onResult(new Helper.Result(false,
                    "通道暂时连不上，已打开双开空间内部版激活通道，"
                            + "回来后重试即可",
                    "fallback_opened_internal"));
        } else {
            lastStatus = "连接失败";
            callback.onResult(Helper.Result.fail(
                    "连不上双开空间。试试打开桌面工作标签页里带角标的"
                            + "「双开空间」打开一次，再回来重试。",
                    "channel_failed"));
        }
    }

    // v2.8: 跨资料交互未授权时直达必然失败（真机日志
    // cpa=true canInteract=false，隐式转发正常）。记住
    // 未授权状态，60 秒内直接走隐式转发不重复尝试/刷日志；
    // 用户在设置/帮助里授权后 requestConsent 清除缓存。
    private long directUnavailableUntilMs;
    private boolean directUnavailableLogged;

    /** CrossProfileApps 直达内部 BridgeActivity（API 30+）。 */
    private boolean tryDirectBridge(Intent baseIntent) {
        if (Build.VERSION.SDK_INT < 30) {
            return false;
        }
        if (System.currentTimeMillis() < directUnavailableUntilMs) {
            return false;
        }
        try {
            UserHandle target = Helper.findWorkUser(activity);
            if (target == null) {
                DiagLog.log("直达失败：找不到双开空间资料"
                        + "（可能已暂停或已删除）");
                return false;
            }
            CrossProfileApps cpa =
                    activity.getSystemService(CrossProfileApps.class);
            if (cpa == null
                    || !cpa.getTargetUserProfiles().contains(target)
                    || !cpa.canInteractAcrossProfiles()) {
                directUnavailableUntilMs =
                        System.currentTimeMillis() + 60000;
                if (!directUnavailableLogged) {
                    directUnavailableLogged = true;
                    DiagLog.log("直达不可用：跨资料交互未授权 cpa="
                            + (cpa != null)
                            + " canInteract=" + (cpa != null
                                    && cpa.canInteractAcrossProfiles())
                            + "，改走隐式转发（不影响双开；"
                            + "可在设置里授权跨空间操作）");
                }
                return false;
            }
            directUnavailableLogged = false;
            Intent intent = new Intent(baseIntent);
            intent.setComponent(new ComponentName(
                    activity.getPackageName(),
                    BridgeActivity.class.getName()));
            cpa.startActivity(intent, target, activity);
            return true;
        } catch (Exception e) {
            DiagLog.log("CrossProfileApps 直达失败: " + e.getMessage());
            return false;
        }
    }

    /**
     * v2.3: 经 BridgeActivity 拉取内部日志+克隆状态。
     * Messenger 通道卡住时仍可用（Bridge 只读 prefs/内存，
     * HMAC 认证，日志不含密钥）。
     */
    void fetchDiagViaBridge(Callback callback) {
        diagCallback = callback;
        Helper.syncBridgeComponentState(activity);
        String nonce = java.util.UUID.randomUUID().toString();
        Intent intent = new Intent(Proto.ACTION_CLONE_LEGACY);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        intent.putExtra(Proto.EXTRA_MODE, Proto.MODE_DIAG);
        intent.putExtra(Proto.EXTRA_OP, Proto.OP_PING);
        intent.putExtra(Proto.EXTRA_NONCE, nonce);
        intent.putExtra(Proto.EXTRA_REQ_ID, 0);
        intent.putExtra(Proto.EXTRA_AUTH, Helper.authFor(
                Helper.personalSecret(activity),
                Proto.OP_PING, null, nonce, 0));
        try {
            activity.startActivityForResult(intent, REQUEST_DIAG);
            final Callback diagCb = callback;
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (diagCallback == diagCb) {
                        diagCallback = null;
                        diagCb.onResult(Helper.Result.fail(
                                "获取内部日志超时，请稍后重试",
                                "diag_timeout"));
                    }
                }
            }, 15000);
            DiagLog.log("已发起内部日志拉取（Bridge）");
        } catch (Exception e) {
            diagCallback = null;
            callback.onResult(Helper.Result.fail(
                    "拉取内部日志失败：" + e.getMessage(),
                    "diag_failed"));
        }
    }


    // ---- v2.4 唤醒 + 前台双开发起 ----
    private volatile long lastContactMs;

    private void markContact() {
        lastContactMs = System.currentTimeMillis();
    }

    boolean contactStale() {
        return lastContactMs == 0
                || System.currentTimeMillis() - lastContactMs > 8000;
    }

    /**
     * 唤醒内部进程：cached-app freezer 会把发给缓存进程的
     * Messenger 消息缓冲近一分钟（真机日志 transitMs=59918），
     * 先用透明 Bridge Activity 把进程拉到前台再发操作。
     */
    void wakeWork() {
        Helper.syncBridgeComponentState(activity);
        String nonce = java.util.UUID.randomUUID().toString();
        long sentAt = System.currentTimeMillis();
        Intent intent = new Intent(Proto.ACTION_BRIDGE);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        intent.putExtra(Proto.EXTRA_MODE, Proto.MODE_WAKE);
        intent.putExtra(Proto.EXTRA_OP, Proto.OP_PING);
        intent.putExtra(Proto.EXTRA_NONCE, nonce);
        intent.putExtra(Proto.EXTRA_SENT_AT, sentAt);
        intent.putExtra(Proto.EXTRA_AUTH, Helper.authForBridge(
                Helper.personalSecret(activity), Proto.OP_PING,
                null, nonce, sentAt, null));
        boolean direct = tryDirectBridge(intent);
        DiagLog.log("唤醒内部进程 direct=" + direct);
        if (!direct) {
            try {
                activity.startActivity(intent);
                DiagLog.log("唤醒内部进程（隐式转发）已发送");
            } catch (Exception e) {
                DiagLog.log("唤醒内部进程失败: " + e.getMessage());
            }
        }
    }

    /**
     * v2.4 双开发起：直接拉起双开空间前台 BridgeActivity
     * clone 模式（可见进度 + FGS 保活），不走 Messenger。
     * APK 路径与 content URI 随请求带入，长期密钥不进
     * Intent，只带 HMAC（覆盖路径摘要）+ nonce 防重放。
     */
    boolean launchCloneBridge(String pkg, String label, double sizeMb,
                              int fileCount, boolean system,
                              String[] apkPaths) {
        Helper.syncBridgeComponentState(activity);
        String nonce = java.util.UUID.randomUUID().toString();
        long sentAt = System.currentTimeMillis();
        String[] apkUris = null;
        android.content.ClipData clip = null;
        if (apkPaths != null && apkPaths.length > 0) {
            apkUris = new String[apkPaths.length];
            for (int i = 0; i < apkPaths.length; i++) {
                android.net.Uri uri =
                        ApkProvider.uriForPath(apkPaths[i]);
                apkUris[i] = uri.toString();
                if (clip == null) {
                    clip = android.content.ClipData.newUri(
                            activity.getContentResolver(),
                            "apk", uri);
                } else {
                    clip.addItem(new android.content.ClipData.Item(uri));
                }
            }
        }
        Intent intent = new Intent(Proto.ACTION_BRIDGE);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        intent.putExtra(Proto.EXTRA_MODE, Proto.MODE_CLONE);
        intent.putExtra(Proto.EXTRA_OP, Proto.OP_CLONE);
        intent.putExtra(Proto.EXTRA_PACKAGE, pkg);
        intent.putExtra(Proto.EXTRA_LABEL, label);
        intent.putExtra(Proto.EXTRA_SIZE_MB, sizeMb);
        intent.putExtra(Proto.EXTRA_FILE_COUNT, fileCount);
        intent.putExtra(Proto.EXTRA_SYSTEM_APP, system);
        intent.putExtra(Proto.EXTRA_APK_PATHS, apkPaths);
        intent.putExtra(Proto.EXTRA_APK_URIS, apkUris);
        intent.putExtra(Proto.EXTRA_NONCE, nonce);
        intent.putExtra(Proto.EXTRA_SENT_AT, sentAt);
        intent.putExtra(Proto.EXTRA_AUTH, Helper.authForBridge(
                Helper.personalSecret(activity), Proto.OP_CLONE,
                pkg, nonce, sentAt, apkPaths));
        if (clip != null) {
            intent.setClipData(clip);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        boolean direct = tryDirectBridge(intent);
        DiagLog.log("发起前台双开 pkg=" + pkg + " direct=" + direct
                + " apkPaths=" + (apkPaths != null
                        ? apkPaths.length : 0));
        if (direct) {
            markContact();
            return true;
        }
        try {
            activity.startActivity(intent);
            DiagLog.log("发起前台双开（隐式转发）pkg=" + pkg);
            markContact();
            return true;
        } catch (Exception e) {
            DiagLog.log("发起前台双开失败 pkg=" + pkg + ": "
                    + e.getMessage());
            return false;
        }
    }

    /**
     * v3.2 取消双开发起：拉起双开空间前台 BridgeActivity
     * uninstall 模式（政策解除+系统确认+结果核实），不走
     * Messenger。长期密钥不进 Intent，只带 HMAC+nonce。
     */
    boolean launchUninstallBridge(String pkg, String label) {
        Helper.syncBridgeComponentState(activity);
        String nonce = java.util.UUID.randomUUID().toString();
        long sentAt = System.currentTimeMillis();
        Intent intent = new Intent(Proto.ACTION_BRIDGE);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        intent.putExtra(Proto.EXTRA_MODE, Proto.MODE_UNINSTALL);
        intent.putExtra(Proto.EXTRA_OP, Proto.OP_UNINSTALL);
        intent.putExtra(Proto.EXTRA_PACKAGE, pkg);
        intent.putExtra(Proto.EXTRA_LABEL, label);
        intent.putExtra(Proto.EXTRA_NONCE, nonce);
        intent.putExtra(Proto.EXTRA_SENT_AT, sentAt);
        intent.putExtra(Proto.EXTRA_AUTH, Helper.authForBridge(
                Helper.personalSecret(activity),
                Proto.OP_UNINSTALL, pkg, nonce, sentAt, null));
        boolean direct = tryDirectBridge(intent);
        DiagLog.log("发起前台取消双开 pkg=" + pkg
                + " direct=" + direct);
        if (direct) {
            markContact();
            return true;
        }
        try {
            activity.startActivity(intent);
            DiagLog.log("发起前台取消双开（隐式转发）pkg=" + pkg);
            markContact();
            return true;
        } catch (Exception e) {
            DiagLog.log("发起前台取消双开失败 pkg=" + pkg + ": "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
            return false;
        }
    }

    /**
     * v2.5 删除空间发起：拉起双开空间前台 BridgeActivity
     * delete 模式（可见确认+进度，wipe 异常上屏），不走
     * Messenger。长期密钥不进 Intent，只带 HMAC+nonce 防重放，
     * 与双开前台页同一认证方式。
     */
    boolean launchDeleteBridge() {
        Helper.syncBridgeComponentState(activity);
        String nonce = java.util.UUID.randomUUID().toString();
        long sentAt = System.currentTimeMillis();
        Intent intent = new Intent(Proto.ACTION_BRIDGE);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        intent.putExtra(Proto.EXTRA_MODE, Proto.MODE_DELETE_SPACE);
        intent.putExtra(Proto.EXTRA_OP, Proto.OP_DELETE_SPACE);
        intent.putExtra(Proto.EXTRA_NONCE, nonce);
        intent.putExtra(Proto.EXTRA_SENT_AT, sentAt);
        intent.putExtra(Proto.EXTRA_AUTH, Helper.authForBridge(
                Helper.personalSecret(activity),
                Proto.OP_DELETE_SPACE, null, nonce, sentAt, null));
        boolean direct = tryDirectBridge(intent);
        DiagLog.log("发起前台删除空间 direct=" + direct);
        if (direct) {
            markContact();
            return true;
        }
        try {
            activity.startActivity(intent);
            DiagLog.log("发起前台删除空间（隐式转发）");
            markContact();
            return true;
        } catch (Exception e) {
            DiagLog.log("发起前台删除空间失败: " + e.getMessage());
            return false;
        }
    }

    void destroy() {
        if (workBinder != null && deathRecipient != null) {
            try {
                workBinder.unlinkToDeath(deathRecipient, 0);
            } catch (Exception ignored) {
            }
        }
        failAllPending("页面已关闭");
        if (bindTimeout != null) {
            mainHandler.removeCallbacks(bindTimeout);
            bindTimeout = null;
        }
        connectCallback = null;
        connecting = false;
        if (pairResetInFlight) {
            DiagLog.log("页面关闭，重新配对中止 reason=confirm_cancelled");
        }
        pairResetInFlight = false;
        pairResetCallback = null;
        pendingNewSecret = null;
    }

    /** 是否可申请跨资料交互授权且尚未授权（API 30+）。 */
    boolean needsConsent() {
        if (Build.VERSION.SDK_INT < 30) {
            return false;
        }
        try {
            CrossProfileApps cpa =
                    activity.getSystemService(CrossProfileApps.class);
            return cpa != null
                    && cpa.canRequestInteractAcrossProfiles()
                    && !cpa.canInteractAcrossProfiles();
        } catch (Exception e) {
            return false;
        }
    }

    void requestConsent() {
        if (Build.VERSION.SDK_INT < 30) {
            return;
        }
        try {
            CrossProfileApps cpa =
                    activity.getSystemService(CrossProfileApps.class);
            if (cpa != null) {
                directUnavailableUntilMs = 0;
                directUnavailableLogged = false;
                activity.startActivity(
                        cpa.createRequestInteractAcrossProfilesIntent());
                DiagLog.log("已打开跨资料授权页");
            }
        } catch (Exception e) {
            DiagLog.log("打开授权页失败: " + e.getMessage());
        }
    }
}
