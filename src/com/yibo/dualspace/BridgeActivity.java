package com.yibo.dualspace;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Messenger;
import android.widget.Toast;

/**
 * 跨空间桥（双开空间内部的入口，个人版这份被组件禁用）。
 *
 * 三种模式：
 * - bind：拉起 WorkService，把它的 Messenger binder 通过
 *   activity result 交回个人版（主通道建立）；
 * - op：单次执行一个操作（兜底通道）。带正确配对密钥时直接
 *   执行；密钥不对时弹确认框，用户在双开空间里点确认才执行，
 *   防止其他应用冒充入口；
 * - pair_reset：重新配对确认（Intent 只带指纹+nonce，密钥
 *   不进 Intent）；用户确认后记录待轮换指纹并把服务 binder
 *   交回个人版，新密钥经 Messenger 送达核对后才落盘。
 */
public class BridgeActivity extends Activity {
    private ServiceConnection connection;
    private boolean finished;
    private boolean handled;
    private android.os.Handler timeoutHandler;
    private static long lastConfirmMs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DiagLog.init(this);
        Intent intent = getIntent();
        String earlyMode = intent != null
                ? intent.getStringExtra(Proto.EXTRA_MODE) : null;
        if (savedInstanceState != null
                && savedInstanceState.getBoolean("handled")
                && !Proto.MODE_CLONE.equals(earlyMode)
                && !Proto.MODE_CLONE_UI.equals(earlyMode)
                && !Proto.MODE_DELETE_SPACE.equals(earlyMode)
                && !Proto.MODE_UNINSTALL.equals(earlyMode)) {
            // 配置变化重建：不重复执行操作/弹窗（双开进度页除外，
            // 它只重建 UI，CloneService 去重不重复安装）。
            finish();
            return;
        }
        handled = true;
        String mode = intent != null
                ? intent.getStringExtra(Proto.EXTRA_MODE) : null;
        String op = intent != null
                ? intent.getStringExtra(Proto.EXTRA_OP) : null;
        String pkg = intent != null
                ? intent.getStringExtra(Proto.EXTRA_PACKAGE) : null;
        String secret = intent != null
                ? intent.getStringExtra(Proto.EXTRA_SECRET) : null;
        if (mode == null) {
            mode = Proto.MODE_OP;
        }
        if (op == null) {
            op = Proto.OP_CLONE;
        }

        try {
            DiagLog.log("Bridge 入口 mode=" + mode + " op=" + op
                    + " calling=" + getCallingActivity());
        } catch (Exception ignored) {
        }
        if (Proto.MODE_DIAG.equals(mode)) {
            // v2.3 只读诊断：只读 prefs/内存+HMAC，不碰 PM/DPM，
            // Messenger 卡住时也能把内部日志带回个人版。
            String nonce = intent.getStringExtra(Proto.EXTRA_NONCE);
            String auth = intent.getStringExtra(Proto.EXTRA_AUTH);
            Helper.Result authResult = Helper.checkAuth(
                    this, Proto.OP_PING, null, nonce, 0, auth);
            if (authResult != null) {
                DiagLog.log("Bridge 诊断认证失败");
                setResult(RESULT_CANCELED);
                finish();
                return;
            }
            Helper.Result ping = Helper.pingFast(this);
            Intent result = new Intent();
            if (ping.data != null) {
                result.putExtras(ping.data);
            }
            result.putExtra(Proto.KEY_MESSAGE, ping.message);
            setResult(RESULT_OK, result);
            DiagLog.log("Bridge 诊断日志已回传");
            finish();
            return;
        }
        Helper.syncBridgeComponentState(this);
        if (!Helper.isInWorkProfile(this)) {
            // 落到了个人版（理论上已被组件禁用）：不死胡同，
            // 打开内部版并说明。
            DiagLog.log("Bridge 落到个人版 mode=" + mode);
            Ui ui = new Ui(this);
            final String fMode = mode;
            ui.confirm("入口不对",
                    "你打开的是日常版「双开空间」。日常使用直接打开它，"
                            + "在「分身」页点 + 添加即可，不用找带角标的那份。",
                    "打开日常版", false, new Ui.MenuAction() {
                        @Override
                        public void run() {
                            Intent main = new Intent(BridgeActivity.this,
                                    MainActivity.class);
                            main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(main);
                            finish();
                        }
                    }, new Ui.MenuAction() {
                        @Override
                        public void run() {
                            finish();
                        }
                    });
            return;
        }

        Helper.syncBridgeComponentState(this);
        // 通道注册是 DPM 调用，放后台，bind 不等它。
        new Thread(new Runnable() {
            @Override
            public void run() {
                Helper.setupCrossProfileChannel(BridgeActivity.this);
            }
        }, "dualspace-bridge-setup").start();

        if (Proto.MODE_WAKE.equals(mode)) {
            handleWake(intent);
        } else if (Proto.MODE_DELETE_SPACE.equals(mode)) {
            handleDeleteRequest(intent, false);
        } else if (Proto.MODE_UNINSTALL.equals(mode)) {
            handleUninstallRequest(intent);
        } else if (Proto.MODE_CLONE.equals(mode)) {
            handleCloneRequest(intent, false);
        } else if (Proto.MODE_CLONE_UI.equals(mode)) {
            handleCloneRequest(intent, true);
        } else if (Proto.MODE_BIND.equals(mode)) {
            final String bindNonce = intent != null
                    ? intent.getStringExtra(Proto.EXTRA_BIND_NONCE) : null;
            String stored = Helper.storedSecret(this);
            if (stored == null || stored.length() == 0) {
                Ui ui = new Ui(this);
                ui.confirm("允许日常版管理分身？",
                        "日常版「双开空间」请求与这里配对，配对后它才能"
                                + "添加、冻结和取消这里的分身。只在你刚打开"
                                + "日常版时点确认。",
                        "允许配对", false, new Ui.MenuAction() {
                            @Override
                            public void run() {
                                bindAndReturn(bindNonce);
                            }
                        }, new Ui.MenuAction() {
                            @Override
                            public void run() {
                                setResult(RESULT_CANCELED);
                                finish();
                            }
                        });
            } else {
                bindAndReturn(bindNonce);
            }
        } else if (Proto.MODE_PAIR_RESET.equals(mode)) {
            confirmPairReset(
                    intent.getStringExtra(Proto.EXTRA_PAIR_FINGERPRINT),
                    intent.getStringExtra(Proto.EXTRA_NONCE));
        } else {
            executeSingleOp(op, pkg, secret);
        }
    }

    private void bindAndReturn(final String bindNonce) {
        bindAndReturn(bindNonce, null);
    }

    private void bindAndReturn(final String bindNonce,
                               final String pairFingerprint) {
        // 超时兜底：服务连不上不无限期透明悬挂。
        timeoutHandler = new android.os.Handler(
                android.os.Looper.getMainLooper());
        timeoutHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (!finished && !isFinishing()) {
                            finished = true;
                            DiagLog.log("Bridge bind 超时");
                            setResult(RESULT_CANCELED);
                            cleanupAndFinish();
                        }
                    }
                }, 6000);
        try {
            Intent serviceIntent = new Intent(this, WorkService.class);
            try {
                startService(serviceIntent);
            } catch (Exception e) {
                DiagLog.log("startService 失败（继续 bind）: "
                        + e.getMessage());
            }
            connection = new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name,
                                               IBinder service) {
                    if (finished) {
                        return;
                    }
                    finished = true;
                    Bundle extras = new Bundle();
                    extras.putBinder(Proto.EXTRA_MESSENGER, service);
                    // 已配对时回 HMAC 证明，个人版验过才发送操作；
                    // 假 Bridge 没有密钥，伪造不出证明。
                    String stored = Helper.storedSecret(
                            BridgeActivity.this);
                    if (stored != null && stored.length() > 0
                            && bindNonce != null) {
                        extras.putString(Proto.EXTRA_BIND_PROOF,
                                Helper.hmacHex(stored,
                                        "bind|" + bindNonce));
                    }
                    // v2.6 待轮换时把指纹一并交回，个人版核对
                    // 与自己发起的一致才用这个 binder 送新密钥。
                    String pendingFp = pairFingerprint != null
                            ? pairFingerprint
                            : Helper.pendingPairFingerprint(
                                    BridgeActivity.this);
                    if (pendingFp != null) {
                        extras.putString(
                                Proto.EXTRA_PAIR_FINGERPRINT, pendingFp);
                    }
                    Intent result = new Intent();
                    result.putExtras(extras);
                    setResult(RESULT_OK, result);
                    DiagLog.log("已把内部服务 binder 交回个人版");
                    cleanupAndFinish();
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    if (!finished) {
                        finished = true;
                        setResult(RESULT_CANCELED);
                        cleanupAndFinish();
                    }
                }
            };
            boolean bound = bindService(serviceIntent, connection,
                    Context.BIND_AUTO_CREATE);
            if (!bound) {
                DiagLog.log("绑定内部服务失败");
                setResult(RESULT_CANCELED);
                finish();
            }
        } catch (Exception e) {
            DiagLog.log("bind 模式异常: " + e.getMessage());
            setResult(RESULT_CANCELED);
            finish();
        }
    }

    private void cleanupAndFinish() {
        if (connection != null) {
            try {
                unbindService(connection);
            } catch (Exception ignored) {
            }
            connection = null;
        }
        finish();
    }

    private void confirmPairReset(final String fingerprint,
                                  final String nonce) {
        if (fingerprint == null || fingerprint.length() == 0
                || nonce == null || nonce.length() == 0) {
            Toast.makeText(this, "配对信息不完整，请回日常版重试",
                    Toast.LENGTH_LONG).show();
            DiagLog.log("重新配对信息不完整 reason=confirm_cancelled");
            setResult(RESULT_CANCELED);
            finish();
            return;
        }
        Ui ui = new Ui(this);
        ui.confirm("重新配对双开空间？",
                "日常版「双开空间」请求与这里重新配对。配对码："
                        + fingerprint
                        + "\n请确认这是你刚在日常版里发起的，"
                        + "不是你发起的请点取消。确认后旧配对"
                        + "立即失效，分身和数据不受影响。",
                "确认配对", false, new Ui.MenuAction() {
                    @Override
                    public void run() {
                        if (!Helper.armPendingPairReset(
                                BridgeActivity.this, fingerprint,
                                nonce)) {
                            DiagLog.log("重新配对待确认记录失败");
                            setResult(RESULT_CANCELED);
                            finish();
                            return;
                        }
                        DiagLog.log("重新配对已在内部确认，等待密钥送达");
                        // 把服务 binder 交回个人版，它随即经
                        // Messenger 送新密钥核对指纹后落盘。
                        bindAndReturn(null, fingerprint);
                    }
                }, new Ui.MenuAction() {
                    @Override
                    public void run() {
                        DiagLog.log("重新配对已取消 "
                                + "reason=confirm_cancelled");
                        setResult(RESULT_CANCELED);
                        finish();
                    }
                });
    }

    private void executeSingleOp(final String op, final String pkg,
                                 final String secret) {
        boolean known = Proto.OP_CLONE.equals(op)
                || Proto.OP_FREEZE.equals(op)
                || Proto.OP_UNFREEZE.equals(op)
                || Proto.OP_FREEZE_ALL.equals(op)
                || Proto.OP_UNFREEZE_ALL.equals(op)
                || Proto.OP_UNINSTALL.equals(op)
                || Proto.OP_DELETE_SPACE.equals(op);
        if (!known) {
            Toast.makeText(this, "未知操作", Toast.LENGTH_LONG).show();
            setResult(RESULT_CANCELED);
            finish();
            return;
        }
        // v2.1 兜底通道不带密钥：所有单次操作都在这里弹确认框，
        // 用户点确认才执行，不自动配对、不借用已存密钥。
        long now = System.currentTimeMillis();
        if (now - lastConfirmMs < 1500) {
            setResult(RESULT_CANCELED);
            finish();
            return;
        }
        lastConfirmMs = now;
        String label = pkg != null ? pkg : ""; // 不查 PM，避免堵在克隆后面
        String title;
        String message;
        if (Proto.OP_DELETE_SPACE.equals(op)) {
            title = "删除整个双开空间？";
            message = "将删除双开空间和里面全部的分身及数据，不可恢复。"
                    + "日常版的原应用不受影响。";
        } else if (Proto.OP_UNINSTALL.equals(op)) {
            title = "取消双开「" + label + "」？";
            message = "将卸载分身及其数据，原应用不受影响。";
        } else if (Proto.OP_FREEZE.equals(op)
                || Proto.OP_FREEZE_ALL.equals(op)) {
            title = "冻结分身？";
            message = "冻结后分身图标隐藏、通知停止，数据保留。";
        } else if (Proto.OP_UNFREEZE.equals(op)
                || Proto.OP_UNFREEZE_ALL.equals(op)) {
            title = "解冻分身？";
            message = "解冻后分身图标和通知恢复。";
        } else {
            title = "双开「" + label + "」？";
            message = "将在双开空间里安装一份全新的「" + label
                    + "」，账号和数据与原应用完全分开。";
        }
        if (Proto.OP_CLONE.equals(op)) {
            // v2.4: 双开必须由日常版带 APK 路径前台发起，
            // 旧兜底请求没有安装文件，明确引导而非假执行。
            Ui guide = new Ui(this);
            guide.confirm("请回日常版双开",
                    "双开需要在日常版「双开空间」里发起，"
                            + "它会把安装文件带过来并显示进度。"
                            + "请打开不带角标的那份，在「添加」页"
                            + "重新选择这个应用。",
                    "打开日常版", false, new Ui.MenuAction() {
                        @Override
                        public void run() {
                            Helper.launchOtherCopy(
                                    BridgeActivity.this);
                            finish();
                        }
                    }, new Ui.MenuAction() {
                        @Override
                        public void run() {
                            finish();
                        }
                    });
            return;
        }
        if (Proto.OP_UNINSTALL.equals(op)) {
            // v3.2: 旧兜底取消双开也走前台页（政策解除+
            // 系统确认前台拉起+结果核实），不再后台拉
            // ACTION_DELETE 后 toast 一闪而过。旧兜底不带
            // 认证，handleUninstallRequest 内双重确认。
            Intent request = new Intent(getIntent());
            request.putExtra(Proto.EXTRA_PACKAGE, pkg);
            handleUninstallRequest(request);
            return;
        }
        if (Proto.OP_DELETE_SPACE.equals(op)) {
            // v2.5: 旧兜底删除也走前台确认+进度页，wipe 异常
            // 上屏并给系统设置兜底，不再 toast 一闪而过。
            handleDeleteRequest(getIntent(), true);
            return;
        }
        Ui ui = new Ui(this);
        ui.confirm(title,
                "⚠ 此请求未通过配对验证。如果不是你刚在日常版里发起的，"
                        + "请点取消。\n\n" + message,
                "确认", Proto.OP_DELETE_SPACE.equals(op),
                new Ui.MenuAction() {
                    @Override
                    public void run() {
                        runOp(op, pkg);
                    }
                }, new Ui.MenuAction() {
                    @Override
                    public void run() {
                        setResult(RESULT_CANCELED);
                        finish();
                    }
                });
    }

    private void runOp(final String op, final String pkg) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                // 用户刚在内部确认框点过确认：trusted 本地执行，
                // 不保存任何请求者带来的密钥。
                final Helper.Result result = WorkService.executeOp(
                        BridgeActivity.this, op, pkg, null, null, 0,
                        null, true);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        Toast.makeText(BridgeActivity.this, result.message,
                                Toast.LENGTH_LONG).show();
                        Intent data = new Intent();
                        data.putExtra(Proto.KEY_OK, result.ok);
                        data.putExtra(Proto.KEY_MESSAGE, result.message);
                        setResult(result.ok ? RESULT_OK : RESULT_CANCELED,
                                data);
                        finish();
                    }
                });
            }
        }).start();
    }


    // ---- v2.4 前台双开：进度 UI + CloneService 保活 ----
    private android.os.Handler cloneUiHandler;
    private android.widget.TextView cloneUiStatus;
    private String clonePkg;
    private String cloneLabel;
    private long cloneUiStartMs;
    private Intent cloneRequestIntent;
    // v2.9 安装权限引导 + 系统确认页前台拉起
    private boolean installGuidanceShown;
    private android.widget.TextView installGuidanceStatus;
    private android.widget.Button cloneConfirmButton;
    private int cloneUiPollCount;

    private void handleWake(Intent intent) {
        String nonce = intent.getStringExtra(Proto.EXTRA_NONCE);
        String auth = intent.getStringExtra(Proto.EXTRA_AUTH);
        long sentAt = intent.getLongExtra(Proto.EXTRA_SENT_AT, 0);
        Helper.Result r = Helper.checkBridgeAuth(this, Proto.OP_PING,
                null, nonce, sentAt, auth, null);
        if (r != null) {
            DiagLog.log("Bridge wake 认证失败 code=" + r.code);
            finish();
            return;
        }
        try {
            startService(new Intent(this, WorkService.class));
            DiagLog.log("Bridge wake 已拉起内部服务");
        } catch (Exception e) {
            DiagLog.log("Bridge wake 拉起服务失败: " + e.getMessage());
        }
        finish();
    }

    private void handleCloneRequest(Intent intent, boolean uiOnly) {
        cloneRequestIntent = intent;
        clonePkg = intent.getStringExtra(Proto.EXTRA_PACKAGE);
        cloneLabel = intent.getStringExtra(Proto.EXTRA_LABEL);
        if (clonePkg == null) {
            clonePkg = getSharedPreferences(Proto.PREFS, MODE_PRIVATE)
                    .getString(Proto.PREF_WORK_CLONE_PKG, null);
        }
        if (cloneLabel == null || cloneLabel.length() == 0) {
            cloneLabel = clonePkg;
        }
        if (clonePkg == null || !Helper.validPackageName(clonePkg)) {
            Toast.makeText(this, "没有要双开的应用",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        if (!uiOnly) {
            String nonce = intent.getStringExtra(Proto.EXTRA_NONCE);
            String auth = intent.getStringExtra(Proto.EXTRA_AUTH);
            long sentAt = intent.getLongExtra(Proto.EXTRA_SENT_AT, 0);
            String[] paths = intent.getStringArrayExtra(
                    Proto.EXTRA_APK_PATHS);
            Helper.Result authResult = Helper.checkBridgeAuth(
                    this, Proto.OP_CLONE, clonePkg, nonce, sentAt,
                    auth, paths);
            if (authResult != null) {
                DiagLog.log("Bridge 双开认证失败 code="
                        + authResult.code);
                showCloneAuthFailure(authResult);
                return;
            }
            DiagLog.log("Bridge 双开已认证 pkg=" + clonePkg
                    + " transitMs="
                    + (System.currentTimeMillis() - sentAt));
            String activeOther = CloneService.activePkg();
            if (activeOther != null
                    && !activeOther.equals(clonePkg)) {
                showCloneResultUi(false,
                        "另一个应用正在双开，请等它完成后再试。");
                return;
            }
            requestNotificationPermissionIfNeeded();
            // v2.9: 内部未获「安装未知应用」许可时先引导授权，
            // 否则 PackageInstaller 只能等系统确认页，后台拉起
            // 还可能被 Android 15 静默拦截（真机日志实证）。
            // v3.0: 引导前先由资料所有者解除工作政策限制——
            // 真机截图显示开关被「工作政策」锁死，IT 管理员
            // 就是我们自己。DPM 调用放后台，进度页先显示。
            boolean systemApp = intent.getBooleanExtra(
                    Proto.EXTRA_SYSTEM_APP, false);
            if (!systemApp && !CloneService.isActive(clonePkg)) {
                final Intent request = intent;
                cloneUiStartMs = System.currentTimeMillis();
                showCloneProgressUi();
                if (cloneUiStatus != null) {
                    cloneUiStatus.setText("正在检查安装政策…");
                }
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final Helper.InstallPolicyState policy =
                                Helper.ensureInstallPolicy(
                                        BridgeActivity.this,
                                        "clone_precheck", true);
                        final boolean canInstall =
                                Helper.canRequestInstalls(
                                        BridgeActivity.this);
                        DiagLog.log("双开预检 canRequestInstalls="
                                + canInstall + " policyBlocked="
                                + policy.togglePolicyBlocked()
                                + " pkg=" + clonePkg);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (isFinishing()
                                        || isDestroyed()) {
                                    return;
                                }
                                if (canInstall) {
                                    startCloneService(request);
                                    cloneUiStartMs =
                                            CloneService.isActive(
                                                    clonePkg)
                                            ? CloneService
                                                    .activeStartMs()
                                            : System
                                                    .currentTimeMillis();
                                    showCloneProgressUi();
                                    pollCloneUi();
                                } else {
                                    showInstallPermissionUi(
                                            request, policy);
                                }
                            }
                        });
                    }
                }, "dualspace-policy-check").start();
                return;
            }
            startCloneService(intent);
        }
        cloneUiStartMs = CloneService.isActive(clonePkg)
                ? CloneService.activeStartMs()
                : System.currentTimeMillis();
        showCloneProgressUi();
        pollCloneUi();
    }

    private void requestNotificationPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            try {
                if (checkSelfPermission(
                        android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager
                                .PERMISSION_GRANTED) {
                    requestPermissions(new String[]{
                            android.Manifest.permission
                                    .POST_NOTIFICATIONS}, 4202);
                    DiagLog.log("已请求通知权限（拒绝不影响双开）");
                }
            } catch (Exception ignored) {
            }
        }
    }

    private void startCloneService(Intent request) {
        if (CloneService.isActive(clonePkg)) {
            DiagLog.log("双开已在进行中，复用进度页 " + clonePkg);
            return;
        }
        Intent service = new Intent(this, CloneService.class);
        service.putExtras(request);
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                startForegroundService(service);
            } else {
                startService(service);
            }
            DiagLog.log("已启动 CloneService pkg=" + clonePkg);
        } catch (Exception e) {
            DiagLog.log("启动 CloneService 失败，改后台线程: "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
            // FGS 被拒时退回普通线程：进度页在前台仍防冻结。
            final Intent req = request;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    Helper.clonePackage(BridgeActivity.this, clonePkg,
                            req.getStringExtra(Proto.EXTRA_LABEL),
                            req.getDoubleExtra(Proto.EXTRA_SIZE_MB, 0),
                            req.getIntExtra(Proto.EXTRA_FILE_COUNT, 0),
                            req.getStringArrayExtra(
                                    Proto.EXTRA_APK_PATHS),
                            req.getStringArrayExtra(
                                    Proto.EXTRA_APK_URIS),
                            req.getBooleanExtra(
                                    Proto.EXTRA_SYSTEM_APP, false));
                }
            }, "dualspace-clone-fallback").start();
        }
    }

    /**
     * v2.9 安装权限引导页（双开空间内部前台），v3.0 政策感知：
     * 调用前已由资料所有者尝试解除工作政策限制。限制已解除
     * 时引导去系统页打开开关（只需一次）；限制仍锁死时
     * （如设备所有者设置的全局限制）不把用户送到点不了的
     * 开关，主按钮改走系统确认页（前台拉起，v2.9 已验证
     * 代码路径），去允许降为次要入口。
     */
    private void showInstallPermissionUi(
            final Intent request,
            Helper.InstallPolicyState policy) {
        installGuidanceShown = true;
        final boolean policyBlocked = policy != null
                && policy.togglePolicyBlocked();
        DiagLog.log("安装权限引导页 policyBlocked=" + policyBlocked
                + " pkg=" + clonePkg);
        Ui ui = new Ui(this);
        android.widget.LinearLayout content =
                cloneUiRoot("需要允许安装应用");
        android.widget.TextView body = ui.text(
                policyBlocked
                        ? "双开「" + cloneLabel + "」需要把它的安装包"
                                + "装进双开空间。系统的工作政策仍"
                                + "限制着「安装未知应用」开关，"
                                + "双开空间已尝试解除但没成功，"
                                + "那个开关暂时点不了。"
                                + "\n\n不用去改开关：点下面按钮，"
                                + "在系统安装确认页点确认即可完成"
                                + "这次双开。"
                        : "双开「" + cloneLabel + "」需要把它的安装包装进"
                                + "双开空间。系统要求先允许「双开空间」"
                                + "安装应用，只需允许一次，之后双开其它"
                                + "应用不用再设置。"
                                + "\n\n点「去允许」后，在系统页面打开"
                                + "「允许安装应用」开关，再回来点"
                                + "「继续双开」。",
                15, ui.subText, false);
        body.setGravity(android.view.Gravity.CENTER);
        body.setPadding(0, ui.dp(14), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        content.addView(body);
        installGuidanceStatus = ui.text(
                policyBlocked
                        ? "当前状态：开关被工作政策限制，走系统确认页"
                        : "当前状态：还没允许",
                14, ui.warning, true);
        installGuidanceStatus.setGravity(
                android.view.Gravity.CENTER);
        installGuidanceStatus.setPadding(0, ui.dp(16), 0, 0);
        content.addView(installGuidanceStatus);
        android.widget.Button anyway = policyBlocked
                ? ui.primaryButton("走系统确认页继续双开")
                : ui.secondaryButton("不授权，走系统确认页继续");
        anyway.setOnClickListener(new android.view.View
                .OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                DiagLog.log("用户选择走系统确认 pkg=" + clonePkg
                        + " policyBlocked=" + policyBlocked
                        + " canRequestInstalls="
                        + Helper.canRequestInstalls(
                                BridgeActivity.this));
                installGuidanceShown = false;
                startCloneService(request);
                cloneUiStartMs = CloneService.isActive(clonePkg)
                        ? CloneService.activeStartMs()
                        : System.currentTimeMillis();
                showCloneProgressUi();
                pollCloneUi();
            }
        });
        android.widget.Button allow = policyBlocked
                ? ui.secondaryButton("仍去系统页看看开关")
                : ui.primaryButton("去允许");
        allow.setOnClickListener(new android.view.View
                .OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                openInstallPermissionSettings();
            }
        });
        android.widget.Button proceed =
                ui.secondaryButton("我已允许，继续双开");
        proceed.setOnClickListener(new android.view.View
                .OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                boolean granted = Helper.canRequestInstalls(
                        BridgeActivity.this);
                DiagLog.log("安装权限继续双开检查 "
                        + "canRequestInstalls=" + granted
                        + " pkg=" + clonePkg);
                if (!granted) {
                    Toast.makeText(BridgeActivity.this,
                            policyBlocked
                                    ? "开关仍被限制，请走系统确认页继续"
                                    : "还没允许：请先点「去允许」打开开关",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                installGuidanceShown = false;
                startCloneService(request);
                cloneUiStartMs = CloneService.isActive(clonePkg)
                        ? CloneService.activeStartMs()
                        : System.currentTimeMillis();
                showCloneProgressUi();
                pollCloneUi();
            }
        });
        if (policyBlocked) {
            addCloneUiButton(content, anyway, 24);
            addCloneUiButton(content, allow, 10);
            addCloneUiButton(content, proceed, 10);
        } else {
            addCloneUiButton(content, allow, 24);
            addCloneUiButton(content, proceed, 10);
            addCloneUiButton(content, anyway, 10);
        }
        android.widget.Button cancel = ui.secondaryButton("取消");
        cancel.setOnClickListener(finishListener());
        addCloneUiButton(content, cancel, 10);
    }

    private void openInstallPermissionSettings() {
        // 本 Activity 在工作资料里运行，设置页打开的也是
        // 工作资料里这份应用的「安装未知应用」开关。
        try {
            Intent intent = new Intent(
                    android.provider.Settings
                            .ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    android.net.Uri.parse(
                            "package:" + getPackageName()));
            startActivity(intent);
            DiagLog.log("已打开安装未知应用设置页 pkg="
                    + clonePkg);
            return;
        } catch (Exception e) {
            DiagLog.log("打开安装未知应用设置页失败: "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage() + "，改应用信息页");
        }
        try {
            Intent intent = new Intent(
                    android.provider.Settings
                            .ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse(
                            "package:" + getPackageName()));
            startActivity(intent);
            DiagLog.log("已打开应用信息设置页（兜底）pkg="
                    + clonePkg);
        } catch (Exception e) {
            DiagLog.log("打开应用信息设置页失败: "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
            Toast.makeText(this,
                    "打不开系统设置，请到工作标签页的设置里"
                            + "给「双开空间」允许安装应用",
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (installGuidanceShown) {
            boolean granted = Helper.canRequestInstalls(this);
            DiagLog.log("安装权限引导页恢复 "
                    + "canRequestInstalls=" + granted
                    + " pkg=" + clonePkg);
            if (installGuidanceStatus != null) {
                installGuidanceStatus.setText(granted
                        ? "当前状态：已允许，点「继续双开」"
                        : "当前状态：还没允许");
            }
        }
    }

    /** v2.9 前台拉起系统安装确认页（广播后台拉起会被拦截）。 */
    private boolean launchInstallConfirm(boolean manual) {
        InstallStatusReceiver.Expectation expectation =
                InstallStatusReceiver.expectationFor(clonePkg);
        if (expectation == null || expectation.confirmIntent == null) {
            if (manual) {
                Toast.makeText(this,
                        "系统确认页还没准备好，请稍等几秒",
                        Toast.LENGTH_SHORT).show();
            }
            return false;
        }
        try {
            startActivity(new Intent(expectation.confirmIntent));
            expectation.confirmLaunchedByUi = true;
            DiagLog.log("前台已拉起系统安装确认页 pkg=" + clonePkg
                    + " manual=" + manual
                    + " confirmWaitMs="
                    + (expectation.confirmSinceMs > 0
                            ? System.currentTimeMillis()
                                    - expectation.confirmSinceMs
                            : 0));
            return true;
        } catch (Exception e) {
            DiagLog.log("前台拉起安装确认页失败 pkg=" + clonePkg
                    + " manual=" + manual + ": "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
            if (manual) {
                Toast.makeText(this,
                        "确认页打不开，请看通知栏的确认提醒，"
                                + "或复制日志反馈",
                        Toast.LENGTH_LONG).show();
            }
            return false;
        }
    }

    private void showCloneAuthFailure(Helper.Result authResult) {
        Ui ui = new Ui(this);
        boolean unpaired = Proto.CODE_UNPAIRED.equals(authResult.code);
        ui.confirm(unpaired ? "需要先配对" : "配对验证没通过",
                (unpaired
                        ? "日常版和双开空间还没配对。回到日常版打开一次，"
                                + "按提示完成配对后再试。"
                        : "日常版和双开空间的配对对不上了。回到日常版，"
                                + "在设置里重新配对后再试。")
                        + "\n分身和数据不受影响。",
                "打开日常版", false, new Ui.MenuAction() {
                    @Override
                    public void run() {
                        if (!Helper.launchOtherCopy(
                                BridgeActivity.this)) {
                            Toast.makeText(BridgeActivity.this,
                                    "请手动打开不带角标的「双开空间」",
                                    Toast.LENGTH_LONG).show();
                        }
                        finish();
                    }
                }, new Ui.MenuAction() {
                    @Override
                    public void run() {
                        finish();
                    }
                });
    }

    private android.widget.LinearLayout cloneUiRoot(String title) {
        Ui ui = new Ui(this);
        android.widget.ScrollView scroll =
                new android.widget.ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(ui.bg);
        android.widget.LinearLayout content = ui.column(24);
        content.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        android.widget.TextView titleView = ui.text(title, 20,
                ui.text, true);
        titleView.setGravity(android.view.Gravity.CENTER);
        content.addView(titleView);
        scroll.addView(content);
        setContentView(scroll);
        return content;
    }

    private void showCloneProgressUi() {
        Ui ui = new Ui(this);
        android.widget.LinearLayout content =
                cloneUiRoot("正在双开「" + cloneLabel + "」…");
        android.widget.ProgressBar progress =
                new android.widget.ProgressBar(this);
        android.widget.LinearLayout.LayoutParams plp =
                new android.widget.LinearLayout.LayoutParams(
                        ui.dp(52), ui.dp(52));
        plp.topMargin = ui.dp(28);
        content.addView(progress, plp);
        cloneUiStatus = ui.text("", 16, ui.subText, false);
        cloneUiStatus.setGravity(android.view.Gravity.CENTER);
        cloneUiStatus.setPadding(0, ui.dp(18), 0, 0);
        cloneUiStatus.setLineSpacing(ui.dp(3), 1f);
        content.addView(cloneUiStatus);
        cloneConfirmButton =
                ui.primaryButton("重新打开确认页");
        cloneConfirmButton.setVisibility(
                android.view.View.GONE);
        cloneConfirmButton.setOnClickListener(
                new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                launchInstallConfirm(true);
            }
        });
        android.widget.LinearLayout.LayoutParams clp =
                new android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams
                                .MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams
                                .WRAP_CONTENT);
        clp.topMargin = ui.dp(24);
        content.addView(cloneConfirmButton, clp);
        android.widget.Button background =
                ui.secondaryButton("取消等待（后台继续）");
        background.setOnClickListener(new android.view.View
                .OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                DiagLog.log("用户取消等待双开（后台继续）pkg="
                        + clonePkg);
                Toast.makeText(BridgeActivity.this,
                        "双开在后台继续，完成后看通知或回日常版查看",
                        Toast.LENGTH_LONG).show();
                finish();
            }
        });
        android.widget.LinearLayout.LayoutParams lp =
                new android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(28);
        content.addView(background, lp);
        updateCloneUiStatus();
    }

    private void updateCloneUiStatus() {
        if (cloneUiStatus == null) {
            return;
        }
        long sec = Math.max(0,
                (System.currentTimeMillis() - cloneUiStartMs) / 1000);
        InstallStatusReceiver.Expectation expectation =
                InstallStatusReceiver.expectationFor(clonePkg);
        if (expectation != null
                && expectation.confirmIntent != null) {
            long confirmSec = expectation.confirmSinceMs > 0
                    ? Math.max(0, (System.currentTimeMillis()
                            - expectation.confirmSinceMs) / 1000)
                    : 0;
            cloneUiStatus.setText("等待系统确认"
                    + "（已等 " + confirmSec + " 秒）"
                    + "\n请在系统安装确认页点确认；"
                    + "没看到确认页就点下面按钮重新打开");
            if (cloneConfirmButton != null) {
                cloneConfirmButton.setVisibility(
                        android.view.View.VISIBLE);
            }
            return;
        }
        if (cloneConfirmButton != null) {
            cloneConfirmButton.setVisibility(
                    android.view.View.GONE);
        }
        cloneUiStatus.setText("已等待 " + sec + " 秒"
                + "\n大型应用可能需要一分钟，请勿关闭");
    }

    private void pollCloneUi() {
        if (cloneUiHandler == null) {
            cloneUiHandler = new android.os.Handler(
                    android.os.Looper.getMainLooper());
        }
        cloneUiHandler.removeCallbacksAndMessages(null);
        cloneUiHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                android.content.SharedPreferences p =
                        getSharedPreferences(Proto.PREFS, MODE_PRIVATE);
                String statePkg = p.getString(
                        Proto.PREF_WORK_CLONE_PKG, null);
                String state = p.getString(
                        Proto.PREF_WORK_CLONE_STATE, "");
                String msg = p.getString(
                        Proto.PREF_WORK_CLONE_MSG, "");
                boolean active = CloneService.isActive(clonePkg);
                cloneUiPollCount++;
                // v2.9: 确认 Intent 到达后由前台进度页拉起
                // 一次；之后靠「重新打开确认页」手动再拉。
                InstallStatusReceiver.Expectation expectation =
                        InstallStatusReceiver
                                .expectationFor(clonePkg);
                if (expectation != null
                        && expectation.confirmIntent != null
                        && !expectation.confirmLaunchedByUi) {
                    launchInstallConfirm(false);
                }
                // 每约 5 秒对账一次：已装入即成功（确认点得
                // 晚/回调丢失时收敛），不依赖状态广播。
                if (cloneUiPollCount % 8 == 0) {
                    Helper.reconcilePendingInstall(
                            BridgeActivity.this);
                }
                if (cloneUiPollCount % 8 == 0
                        && Helper.isInstalledHere(
                                BridgeActivity.this, clonePkg)
                        && Helper.recordedClones(
                                BridgeActivity.this)
                                .contains(clonePkg)) {
                    showCloneResultUi(true,
                            "已双开「" + cloneLabel + "」");
                    return;
                }
                if (!active && clonePkg.equals(statePkg)
                        && "running".equals(state)
                        && System.currentTimeMillis()
                                - cloneUiStartMs > 8000) {
                    showCloneResultUi(false,
                            "双开被系统中断。请回日常版重新发起，"
                                    + "或复制日志反馈。");
                    return;
                }
                if (!active && !clonePkg.equals(statePkg)
                        && System.currentTimeMillis()
                                - cloneUiStartMs > 8000) {
                    showCloneResultUi(false,
                            "没有正在进行的双开任务。"
                                    + "请回日常版重新发起。");
                    return;
                }
                if (clonePkg.equals(statePkg) && !active
                        && "done".equals(state)) {
                    showCloneResultUi(true, msg);
                    return;
                }
                if (clonePkg.equals(statePkg) && !active
                        && "failed".equals(state)) {
                    showCloneResultUi(false, msg);
                    return;
                }
                updateCloneUiStatus();
                pollCloneUi();
            }
        }, 600);
    }

    private void showCloneResultUi(final boolean ok, String message) {
        if (cloneUiHandler != null) {
            cloneUiHandler.removeCallbacksAndMessages(null);
        }
        if (uninstallUiHandler != null) {
            uninstallUiHandler.removeCallbacksAndMessages(null);
        }
        Ui ui = new Ui(this);
        android.widget.LinearLayout content = cloneUiRoot(
                ok ? "「" + cloneLabel + "」双开成功" : "双开没成功");
        android.widget.TextView body = ui.text(
                message != null && message.length() > 0 ? message
                        : (ok ? "打开分身登录第二个账号即可。"
                                : "请复制日志反馈，或重试。"),
                15, ui.subText, false);
        body.setGravity(android.view.Gravity.CENTER);
        body.setPadding(0, ui.dp(14), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        content.addView(body);
        if (ok) {
            android.widget.Button open = ui.primaryButton("打开分身");
            open.setOnClickListener(new android.view.View
                    .OnClickListener() {
                @Override
                public void onClick(android.view.View v) {
                    if (!Helper.launchHere(
                            BridgeActivity.this, clonePkg)) {
                        Toast.makeText(BridgeActivity.this,
                                "分身打不开，请到工作标签页找带角标图标",
                                Toast.LENGTH_LONG).show();
                    }
                    finish();
                }
            });
            addCloneUiButton(content, open, 28);
            android.widget.Button done = ui.secondaryButton("完成");
            done.setOnClickListener(finishListener());
            addCloneUiButton(content, done, 10);
        } else {
            android.widget.Button retry = ui.primaryButton("重试");
            retry.setOnClickListener(new android.view.View
                    .OnClickListener() {
                @Override
                public void onClick(android.view.View v) {
                    if (cloneRequestIntent != null) {
                        cloneUiStartMs = System.currentTimeMillis();
                        startCloneService(cloneRequestIntent);
                        showCloneProgressUi();
                        pollCloneUi();
                    } else {
                        finish();
                    }
                }
            });
            addCloneUiButton(content, retry, 28);
            android.widget.Button copy = ui.secondaryButton("复制日志");
            copy.setOnClickListener(new android.view.View
                    .OnClickListener() {
                @Override
                public void onClick(android.view.View v) {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager)
                                    getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData
                                .newPlainText("双开空间内部日志",
                                        DiagLog.dump()));
                        Toast.makeText(BridgeActivity.this,
                                "日志已复制", Toast.LENGTH_SHORT).show();
                    }
                }
            });
            addCloneUiButton(content, copy, 10);
            android.widget.Button close = ui.secondaryButton("关闭");
            close.setOnClickListener(finishListener());
            addCloneUiButton(content, close, 10);
        }
    }

    private android.view.View.OnClickListener finishListener() {
        return new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                finish();
            }
        };
    }

    private void addCloneUiButton(
            android.widget.LinearLayout content,
            android.widget.Button button, int topMarginDp) {
        Ui ui = new Ui(this);
        android.widget.LinearLayout.LayoutParams lp =
                new android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(topMarginDp);
        content.addView(button, lp);
    }



    // ---- v3.2 前台取消双开：确认 + 系统卸载 + 结果核实 ----
    private android.os.Handler uninstallUiHandler;
    private android.widget.TextView uninstallUiStatus;
    private android.widget.Button uninstallConfirmButton;
    private String uninstallPkg;
    private String uninstallLabel;
    private long uninstallUiStartMs;
    private boolean uninstallStarted;

    private void handleUninstallRequest(Intent intent) {
        uninstallPkg = intent != null
                ? intent.getStringExtra(Proto.EXTRA_PACKAGE) : null;
        uninstallLabel = intent != null
                ? intent.getStringExtra(Proto.EXTRA_LABEL) : null;
        if (uninstallPkg == null
                || !Helper.validPackageName(uninstallPkg)) {
            Toast.makeText(this, "没有要取消双开的应用",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        if (uninstallLabel == null || uninstallLabel.length() == 0) {
            // 分身装在本资料，内部 PM 能查到真实名称；
            // 查不到退回包名，不堵流程。
            uninstallLabel = Helper.labelFor(this, uninstallPkg);
        }
        String nonce = intent.getStringExtra(Proto.EXTRA_NONCE);
        String auth = intent.getStringExtra(Proto.EXTRA_AUTH);
        long sentAt = intent.getLongExtra(Proto.EXTRA_SENT_AT, 0);
        Helper.Result authResult = Helper.checkBridgeAuth(
                this, Proto.OP_UNINSTALL, uninstallPkg, nonce,
                sentAt, auth, null);
        if (authResult == null) {
            DiagLog.log("Bridge 取消双开已认证 pkg=" + uninstallPkg
                    + " transitMs="
                    + (System.currentTimeMillis() - sentAt));
            // 日常版/内部版已确认过一次，认证通过直接进
            // 系统卸载确认，不再叠一层确认框。
            startUninstallClone();
            return;
        }
        // 配对不一致不堵死取消双开（同 v2.7 删除）：用户
        // 本人在双开空间里确认两次才执行，隐式 Intent
        // 本身永远不能静默触发卸载。
        DiagLog.log("Bridge 取消双开认证未通过 code="
                + authResult.code + "，改走内部双重确认 pkg="
                + uninstallPkg);
        Ui ui = new Ui(this);
        ui.confirm("取消双开「" + uninstallLabel + "」？",
                "将卸载分身及其数据，原应用和第一个账号"
                        + "不受影响。"
                        + "\n\n注意：日常版与双开空间的配对"
                        + "对不上（原因码 " + authResult.code
                        + "）。取消双开不需要先配对，但需要"
                        + "你在这里确认两次。",
                "我知道了，继续", true, new Ui.MenuAction() {
                    @Override
                    public void run() {
                        Ui ui2 = new Ui(BridgeActivity.this);
                        ui2.confirm("再次确认取消双开",
                                "真的要卸载「" + uninstallLabel
                                        + "」分身吗？分身账号"
                                        + "和数据会被清掉，"
                                        + "不可恢复。",
                                "确认取消双开", true,
                                new Ui.MenuAction() {
                                    @Override
                                    public void run() {
                                        DiagLog.log("内部双重确认"
                                                + "取消双开 pkg="
                                                + uninstallPkg);
                                        startUninstallClone();
                                    }
                                }, new Ui.MenuAction() {
                                    @Override
                                    public void run() {
                                        DiagLog.log("用户取消取消"
                                                + "双开（第二次确认）"
                                                + " pkg="
                                                + uninstallPkg);
                                        finish();
                                    }
                                });
                    }
                }, new Ui.MenuAction() {
                    @Override
                    public void run() {
                        DiagLog.log("用户取消取消双开 pkg="
                                + uninstallPkg);
                        finish();
                    }
                });
    }

    private void startUninstallClone() {
        if (uninstallStarted) {
            showUninstallProgressUi();
            pollUninstallUi();
            return;
        }
        uninstallStarted = true;
        uninstallUiStartMs = System.currentTimeMillis();
        showUninstallProgressUi();
        // 政策解除/解冻/提交卸载含 DPM 与 PM 调用，放后台；
        // 进度页在前台防冻结，系统确认页由进度页拉起。
        new Thread(new Runnable() {
            @Override
            public void run() {
                final Helper.Result result = Helper.uninstallClone(
                        BridgeActivity.this, uninstallPkg);
                DiagLog.log("取消双开已发起 pkg=" + uninstallPkg
                        + " ok=" + result.ok
                        + " code=" + result.code
                        + " msg=" + result.message);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        if (!result.ok) {
                            showUninstallResultUi(false,
                                    result.message);
                            return;
                        }
                        pollUninstallUi();
                    }
                });
            }
        }, "dualspace-uninstall").start();
    }

    private void showUninstallProgressUi() {
        Ui ui = new Ui(this);
        android.widget.LinearLayout content = cloneUiRoot(
                "正在取消双开「" + uninstallLabel + "」…");
        android.widget.ProgressBar progress =
                new android.widget.ProgressBar(this);
        android.widget.LinearLayout.LayoutParams plp =
                new android.widget.LinearLayout.LayoutParams(
                        ui.dp(52), ui.dp(52));
        plp.topMargin = ui.dp(28);
        content.addView(progress, plp);
        uninstallUiStatus = ui.text("", 16, ui.subText, false);
        uninstallUiStatus.setGravity(android.view.Gravity.CENTER);
        uninstallUiStatus.setPadding(0, ui.dp(18), 0, 0);
        uninstallUiStatus.setLineSpacing(ui.dp(3), 1f);
        content.addView(uninstallUiStatus);
        uninstallConfirmButton =
                ui.primaryButton("重新打开确认页");
        uninstallConfirmButton.setVisibility(
                android.view.View.GONE);
        uninstallConfirmButton.setOnClickListener(
                new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                launchUninstallConfirm(true);
            }
        });
        addCloneUiButton(content, uninstallConfirmButton, 24);
        android.widget.Button background =
                ui.secondaryButton("取消等待（后台继续）");
        background.setOnClickListener(
                new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                DiagLog.log("用户取消等待取消双开（后台继续）pkg="
                        + uninstallPkg);
                Toast.makeText(BridgeActivity.this,
                        "取消双开在后台继续，完成后回日常版查看",
                        Toast.LENGTH_LONG).show();
                finish();
            }
        });
        addCloneUiButton(content, background, 12);
        updateUninstallUiStatus();
    }

    private void updateUninstallUiStatus() {
        if (uninstallUiStatus == null) {
            return;
        }
        long sec = Math.max(0, (System.currentTimeMillis()
                - uninstallUiStartMs) / 1000);
        UninstallStatusReceiver.Expectation expectation =
                UninstallStatusReceiver.expectationFor(uninstallPkg);
        if (expectation != null) {
            long confirmSec = expectation.confirmSinceMs > 0
                    ? Math.max(0, (System.currentTimeMillis()
                            - expectation.confirmSinceMs) / 1000)
                    : 0;
            uninstallUiStatus.setText("等待系统确认"
                    + "（已等 " + confirmSec + " 秒）"
                    + "\n请在系统卸载确认页点确认；"
                    + "没看到确认页就点下面按钮重新打开");
            if (uninstallConfirmButton != null) {
                uninstallConfirmButton.setVisibility(
                        android.view.View.VISIBLE);
            }
            return;
        }
        if (uninstallConfirmButton != null) {
            uninstallConfirmButton.setVisibility(
                    android.view.View.GONE);
        }
        uninstallUiStatus.setText("已等待 " + sec + " 秒"
                + "\n系统正在卸载分身，请勿关闭");
    }

    private boolean launchUninstallConfirm(boolean manual) {
        UninstallStatusReceiver.Expectation expectation =
                UninstallStatusReceiver.expectationFor(uninstallPkg);
        if (expectation == null
                || expectation.confirmIntent == null) {
            if (manual) {
                Toast.makeText(this,
                        "系统确认页还没准备好，请稍等几秒",
                        Toast.LENGTH_SHORT).show();
            }
            return false;
        }
        try {
            startActivity(new Intent(expectation.confirmIntent));
            expectation.confirmLaunchedByUi = true;
            DiagLog.log("前台已拉起系统卸载确认页 pkg="
                    + uninstallPkg + " manual=" + manual);
            return true;
        } catch (Exception e) {
            DiagLog.log("前台拉起卸载确认页失败 pkg="
                    + uninstallPkg + " manual=" + manual + ": "
                    + e.getClass().getSimpleName() + " "
                    + e.getMessage());
            if (manual) {
                Toast.makeText(this,
                        "确认页打不开，请复制日志反馈",
                        Toast.LENGTH_LONG).show();
            }
            return false;
        }
    }

    private void pollUninstallUi() {
        if (uninstallUiHandler == null) {
            uninstallUiHandler = new android.os.Handler(
                    android.os.Looper.getMainLooper());
        }
        uninstallUiHandler.removeCallbacksAndMessages(null);
        uninstallUiHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                // 确认 Intent 到达后由前台进度页拉起一次。
                UninstallStatusReceiver.Expectation expectation =
                        UninstallStatusReceiver
                                .expectationFor(uninstallPkg);
                if (expectation != null
                        && !expectation.confirmLaunchedByUi) {
                    launchUninstallConfirm(false);
                }
                // 每轮对账：分身已消失即成功，不依赖回调；
                // 记录只在核实后清理（Helper 内完成）。
                Helper.reconcilePendingUninstall(
                        BridgeActivity.this);
                String state = Helper.workUninstallState(
                        BridgeActivity.this, uninstallPkg);
                String msg = Helper.workUninstallMsg(
                        BridgeActivity.this, uninstallPkg);
                if ("done".equals(state)) {
                    showUninstallResultUi(true, msg);
                    return;
                }
                if ("failed".equals(state)) {
                    showUninstallResultUi(false, msg);
                    return;
                }
                long waitedMs = System.currentTimeMillis()
                        - uninstallUiStartMs;
                if (waitedMs > 300000) {
                    // 5 分钟未核实：不假报成功也不清记录，
                    // 待核实状态保留，迟到成功下次刷新对账。
                    showUninstallResultUi(false,
                            "取消双开还没核实完成，分身可能"
                                    + "仍在系统处理中。回日常版"
                                    + "刷新查看；若分身还在，"
                                    + "可重试或复制日志反馈。");
                    return;
                }
                updateUninstallUiStatus();
                pollUninstallUi();
            }
        }, 600);
    }

    private void showUninstallResultUi(final boolean ok,
                                       String message) {
        if (uninstallUiHandler != null) {
            uninstallUiHandler.removeCallbacksAndMessages(null);
        }
        Ui ui = new Ui(this);
        android.widget.LinearLayout content = cloneUiRoot(
                ok ? "已取消双开「" + uninstallLabel + "」"
                        : "取消双开没成功");
        android.widget.TextView body = ui.text(
                message != null && message.length() > 0 ? message
                        : (ok ? "分身和数据已删除，原应用不受影响。"
                                : "分身还在，可重试或复制日志反馈。"),
                15, ui.subText, false);
        body.setGravity(android.view.Gravity.CENTER);
        body.setPadding(0, ui.dp(14), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        content.addView(body);
        if (ok) {
            android.widget.Button done =
                    ui.primaryButton("回到日常版");
            done.setOnClickListener(
                    new android.view.View.OnClickListener() {
                @Override
                public void onClick(android.view.View v) {
                    if (!Helper.launchOtherCopy(
                            BridgeActivity.this)) {
                        Toast.makeText(BridgeActivity.this,
                                "请手动打开不带角标的「双开空间」",
                                Toast.LENGTH_LONG).show();
                    }
                    finish();
                }
            });
            addCloneUiButton(content, done, 28);
            android.widget.Button close =
                    ui.secondaryButton("关闭");
            close.setOnClickListener(finishListener());
            addCloneUiButton(content, close, 10);
        } else {
            android.widget.Button retry =
                    ui.primaryButton("重试取消双开");
            retry.setOnClickListener(
                    new android.view.View.OnClickListener() {
                @Override
                public void onClick(android.view.View v) {
                    uninstallStarted = false;
                    startUninstallClone();
                }
            });
            addCloneUiButton(content, retry, 28);
            android.widget.Button settings = ui.secondaryButton(
                    "打开系统设置（应用信息）");
            settings.setOnClickListener(
                    new android.view.View.OnClickListener() {
                @Override
                public void onClick(android.view.View v) {
                    if (!Helper.openAppInfoSettings(
                            BridgeActivity.this, uninstallPkg)) {
                        Toast.makeText(BridgeActivity.this,
                                "打不开系统设置，请到工作标签页"
                                        + "长按带角标的「"
                                        + uninstallLabel
                                        + "」卸载",
                                Toast.LENGTH_LONG).show();
                    }
                }
            });
            addCloneUiButton(content, settings, 10);
            android.widget.Button copy =
                    ui.secondaryButton("复制日志");
            copy.setOnClickListener(
                    new android.view.View.OnClickListener() {
                @Override
                public void onClick(android.view.View v) {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager)
                                    getSystemService(
                                            CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(
                                android.content.ClipData
                                        .newPlainText(
                                                "双开空间内部日志",
                                                DiagLog.dump()));
                        Toast.makeText(BridgeActivity.this,
                                "日志已复制",
                                Toast.LENGTH_SHORT).show();
                    }
                }
            });
            addCloneUiButton(content, copy, 10);
            android.widget.Button close =
                    ui.secondaryButton("关闭");
            close.setOnClickListener(finishListener());
            addCloneUiButton(content, close, 10);
        }
    }

    // ---- v2.5 前台删除空间：确认 + 进度 + 异常上屏 ----
    private static volatile boolean deleteInProgress;
    private long deleteStartedAtMs;
    private android.os.Handler deleteUiHandler;

    private void handleDeleteRequest(Intent intent,
                                     boolean trustedLocal) {
        boolean authOk = trustedLocal;
        String authFailCode = null;
        if (!trustedLocal) {
            String nonce = intent.getStringExtra(Proto.EXTRA_NONCE);
            String auth = intent.getStringExtra(Proto.EXTRA_AUTH);
            long sentAt = intent.getLongExtra(
                    Proto.EXTRA_SENT_AT, 0);
            Helper.Result authResult = Helper.checkBridgeAuth(
                    this, Proto.OP_DELETE_SPACE, null, nonce,
                    sentAt, auth, null);
            if (authResult == null) {
                authOk = true;
                DiagLog.log("Bridge 删除空间已认证 transitMs="
                        + (System.currentTimeMillis() - sentAt));
            } else {
                // v2.7: 删除不因配对不一致被堵死。卸载重装日常版
                // 后配对对不上时，旧版在这里只弹配对引导、删不掉
                // 空间。现在改为：认证失败也进入删除确认，但必须
                // 由用户本人在双开空间里两次点确认才执行——隐式
                // Intent 本身永远不能静默触发 wipe。
                authFailCode = authResult.code;
                DiagLog.log("Bridge 删除空间认证未通过 code="
                        + authResult.code
                        + "，改走内部双重确认");
            }
        } else {
            DiagLog.log("Bridge 删除空间（旧兜底，内部确认）");
        }
        if (deleteInProgress) {
            showDeleteProgressUi();
            return;
        }
        showDeleteConfirmUi(authOk, authFailCode);
    }

    private void showDeleteConfirmUi(final boolean authOk,
                                     String authFailCode) {
        Ui ui = new Ui(this);
        String extra = authOk ? ""
                : "\n\n注意：日常版与双开空间的配对对不上"
                        + "（卸载重装后常见，原因码 "
                        + authFailCode + "）。删除不需要先配对，"
                        + "但需要你在这里确认两次。";
        ui.confirm("删除整个双开空间？",
                "将删除双开空间和里面全部的分身及数据，不可恢复。"
                        + "日常版的原应用和第一个账号不受影响。"
                        + "\n\n删之前请确认分身账号已退出或数据"
                        + "已备份。删除完成后「个人 / 工作」标签"
                        + "会消失，回到日常版即可卸载本应用。"
                        + extra,
                authOk ? "确认删除" : "我知道了，继续",
                true, new Ui.MenuAction() {
                    @Override
                    public void run() {
                        if (authOk) {
                            startDeleteSpace();
                        } else {
                            Ui ui2 = new Ui(BridgeActivity.this);
                            ui2.confirm("再次确认删除",
                                    "真的要删除整个双开空间吗？"
                                            + "全部分身和数据都会"
                                            + "被清掉，不可恢复。",
                                    "确认删除", true,
                                    new Ui.MenuAction() {
                                        @Override
                                        public void run() {
                                            DiagLog.log("内部双重"
                                                    + "确认删除"
                                                    + "（配对不一致）");
                                            startDeleteSpace();
                                        }
                                    }, new Ui.MenuAction() {
                                        @Override
                                        public void run() {
                                            DiagLog.log("用户取消"
                                                    + "删除空间"
                                                    + "（第二次确认）");
                                            finish();
                                        }
                                    });
                        }
                    }
                }, new Ui.MenuAction() {
                    @Override
                    public void run() {
                        DiagLog.log("用户取消删除空间");
                        finish();
                    }
                });
    }

    private void startDeleteSpace() {
        if (deleteInProgress) {
            showDeleteProgressUi();
            return;
        }
        deleteInProgress = true;
        deleteStartedAtMs = System.currentTimeMillis();
        DiagLog.log("开始删除双开空间（内部执行）");
        showDeleteProgressUi();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final Helper.Result result =
                        Helper.deleteSpace(BridgeActivity.this);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        deleteInProgress = false;
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        if (result.ok) {
                            showDeleteResultUi(true,
                                    result.message);
                        } else {
                            showDeleteResultUi(false,
                                    result.message);
                        }
                    }
                });
            }
        }, "dualspace-delete").start();
    }

    private void showDeleteProgressUi() {
        Ui ui = new Ui(this);
        android.widget.LinearLayout content =
                cloneUiRoot("正在删除双开空间…");
        android.widget.ProgressBar progress =
                new android.widget.ProgressBar(this);
        android.widget.LinearLayout.LayoutParams plp =
                new android.widget.LinearLayout.LayoutParams(
                        ui.dp(52), ui.dp(52));
        plp.topMargin = ui.dp(28);
        content.addView(progress, plp);
        final android.widget.TextView body = ui.text(
                "系统正在移除双开空间和全部分身，"
                        + "完成后带角标的图标会消失。"
                        + "\n请勿关机，稍后回到日常版即可。",
                15, ui.subText, false);
        if (deleteUiHandler != null) {
            deleteUiHandler.removeCallbacksAndMessages(null);
        }
        deleteUiHandler = new android.os.Handler(
                android.os.Looper.getMainLooper());
        deleteUiHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                long secs = deleteStartedAtMs > 0
                        ? (System.currentTimeMillis()
                                - deleteStartedAtMs) / 1000 : 0;
                body.setText("系统正在移除双开空间和全部分身，"
                        + "完成后带角标的图标会消失。"
                        + "\n已等待 " + secs + " 秒，请勿关机，"
                        + "稍后回到日常版即可。");
                if (deleteInProgress) {
                    deleteUiHandler.postDelayed(this, 1000);
                }
            }
        }, 1000);
        body.setGravity(android.view.Gravity.CENTER);
        body.setPadding(0, ui.dp(18), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        content.addView(body);
    }

    private void showDeleteResultUi(final boolean ok,
                                    String message) {
        if (deleteUiHandler != null) {
            deleteUiHandler.removeCallbacksAndMessages(null);
        }
        Ui ui = new Ui(this);
        android.widget.LinearLayout content = cloneUiRoot(
                ok ? "正在删除双开空间" : "删除没成功");
        android.widget.TextView body = ui.text(
                message != null && message.length() > 0 ? message
                        : (ok ? "完成后回到日常版即可重新创建。"
                                : "请复制日志反馈，或到系统设置里"
                                        + "移除工作资料。"),
                15, ui.subText, false);
        body.setGravity(android.view.Gravity.CENTER);
        body.setPadding(0, ui.dp(14), 0, 0);
        body.setLineSpacing(ui.dp(3), 1f);
        content.addView(body);
        if (ok) {
            android.widget.Button done =
                    ui.primaryButton("回到日常版");
            done.setOnClickListener(new android.view.View
                    .OnClickListener() {
                @Override
                public void onClick(android.view.View v) {
                    if (!Helper.launchOtherCopy(
                            BridgeActivity.this)) {
                        Toast.makeText(BridgeActivity.this,
                                "请手动打开不带角标的「双开空间」",
                                Toast.LENGTH_LONG).show();
                    }
                    finish();
                }
            });
            addCloneUiButton(content, done, 28);
        } else {
            android.widget.Button retry =
                    ui.primaryButton("重试删除");
            retry.setOnClickListener(new android.view.View
                    .OnClickListener() {
                @Override
                public void onClick(android.view.View v) {
                    startDeleteSpace();
                }
            });
            addCloneUiButton(content, retry, 28);
            android.widget.Button settings =
                    ui.secondaryButton("打开系统设置");
            settings.setOnClickListener(new android.view.View
                    .OnClickListener() {
                @Override
                public void onClick(android.view.View v) {
                    // 移除工作资料的系统入口在日常版的设置里；
                    // 这里先打开账号设置页，若没有移除选项，
                    // 回日常版按页面上的路径操作。
                    if (!Helper.openRemoveWorkProfileSettings(
                            BridgeActivity.this)) {
                        Toast.makeText(BridgeActivity.this,
                                "打不开系统设置，请手动打开设置，"
                                        + "到设置 → 密码、通行密钥和账号，点顶部「移除工作资料」",
                                Toast.LENGTH_LONG).show();
                    }
                }
            });
            addCloneUiButton(content, settings, 10);
            android.widget.Button copy =
                    ui.secondaryButton("复制日志");
            copy.setOnClickListener(new android.view.View
                    .OnClickListener() {
                @Override
                public void onClick(android.view.View v) {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager)
                                    getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData
                                .newPlainText("双开空间内部日志",
                                        DiagLog.dump()));
                        Toast.makeText(BridgeActivity.this,
                                "日志已复制", Toast.LENGTH_SHORT).show();
                    }
                }
            });
            addCloneUiButton(content, copy, 10);
            android.widget.Button close =
                    ui.secondaryButton("关闭");
            close.setOnClickListener(finishListener());
            addCloneUiButton(content, close, 10);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String mode = intent != null
                ? intent.getStringExtra(Proto.EXTRA_MODE) : null;
        if (Proto.MODE_CLONE_UI.equals(mode)
                || Proto.MODE_CLONE.equals(mode)) {
            handleCloneRequest(intent,
                    Proto.MODE_CLONE_UI.equals(mode));
        } else if (Proto.MODE_DELETE_SPACE.equals(mode)) {
            handleDeleteRequest(intent, false);
        } else if (Proto.MODE_UNINSTALL.equals(mode)) {
            handleUninstallRequest(intent);
        } else if (Proto.MODE_WAKE.equals(mode)) {
            handleWake(intent);
        } else if (Proto.MODE_BIND.equals(mode)
                || Proto.MODE_DIAG.equals(mode)
                || Proto.MODE_PAIR_RESET.equals(mode)
                || Proto.MODE_OP.equals(mode)) {
            // 进度/确认页开着时 singleTop 吞掉新请求会让
            // 个人版等满超时甚至永久楔死；明确回 CANCELED
            // 让个人版走失败/重试路径，不静默丢弃。
            DiagLog.log("Bridge 忙碌，拒绝新请求 mode=" + mode);
            // 不 setResult/finish：当前页的 result 属于先前
            // 请求，个人版靠超时+重试恢复（pairReset/diag
            // 已有超时兜底）。
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("handled", handled);
    }

    @Override
    protected void onDestroy() {
        if (cloneUiHandler != null) {
            cloneUiHandler.removeCallbacksAndMessages(null);
        }
        if (uninstallUiHandler != null) {
            uninstallUiHandler.removeCallbacksAndMessages(null);
        }
        if (timeoutHandler != null) {
            timeoutHandler.removeCallbacksAndMessages(null);
        }
        if (connection != null) {
            try {
                unbindService(connection);
            } catch (Exception ignored) {
            }
            connection = null;
        }
        super.onDestroy();
    }
}
