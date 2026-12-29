package com.yibo.dualspace;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

/**
 * 跨空间请求的落点（双开 / 冻结 / 解冻 / 取消双开 / 删除整个空间）。
 *
 * v2 起个人空间那份 CloneActivity 被禁用（见 Helper.syncCloneActivityState），
 * 个人空间发出的请求只会落到双开空间里这份，不再弹系统选择框。
 * 这里先弹确认框，防止其他应用偷偷触发安装/卸载。
 */
public class CloneActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        String op = intent != null ? intent.getStringExtra(Helper.EXTRA_OP) : null;
        if (op == null || op.length() == 0) {
            op = Helper.OP_CLONE;
        }
        String packageName = intent != null
                ? intent.getStringExtra(Helper.EXTRA_PACKAGE) : null;

        if (!Helper.isInWorkProfile(this)) {
            // 正常情况下个人版已被禁用、进不到这里；万一被显式 Intent 拉起，
            // 也不要死胡同：给出打开管理版的按钮。
            showWrongEntry();
            return;
        }

        // 幂等补齐：保证本空间这份入口启用、跨空间通道存在。
        Helper.syncCloneActivityState(this);
        Helper.setupCrossProfileChannel(this);

        if (Helper.OP_DELETE_SPACE.equals(op)) {
            confirmDeleteSpace();
            return;
        }
        if (packageName == null || packageName.length() == 0) {
            Toast.makeText(this, "没有指定要操作的应用。", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        final String pkg = packageName;
        String label = Helper.labelFor(this, pkg);

        if (Helper.OP_FREEZE.equals(op)) {
            confirmSimple("冻结「" + label + "」分身？",
                    "冻结后分身图标会消失、通知停止，数据保留，解冻即可恢复。\n（" + pkg + "）",
                    "确认冻结", new Runnable() {
                        @Override
                        public void run() {
                            toastResult(Helper.setFrozen(CloneActivity.this, pkg, true));
                            finish();
                        }
                    });
        } else if (Helper.OP_UNFREEZE.equals(op)) {
            confirmSimple("解冻「" + label + "」分身？",
                    "解冻后分身图标恢复显示。\n（" + pkg + "）",
                    "确认解冻", new Runnable() {
                        @Override
                        public void run() {
                            toastResult(Helper.setFrozen(CloneActivity.this, pkg, false));
                            finish();
                        }
                    });
        } else if (Helper.OP_UNINSTALL.equals(op)) {
            confirmSimple("取消双开「" + label + "」？",
                    "将卸载双开空间里的「" + label + "」分身及其数据，"
                            + "个人空间的原应用不受影响。\n（" + pkg + "）",
                    "取消双开（卸载分身）", new Runnable() {
                        @Override
                        public void run() {
                            uninstallClone(pkg);
                            finish();
                        }
                    });
        } else {
            handleClone(pkg, label);
        }
    }

    private void handleClone(final String pkg, final String label) {
        if (Helper.isInstalledHere(this, pkg)) {
            if (Helper.isHiddenHere(this, pkg)) {
                // 已双开但被冻结：个人空间列表可能显示“未双开”，点进来其实是要解冻。
                confirmSimple("「" + label + "」分身已冻结",
                        "这个应用已经双开过了，只是分身被冻结（图标隐藏）了。要解冻它吗？",
                        "解冻分身", new Runnable() {
                            @Override
                            public void run() {
                                toastResult(Helper.setFrozen(CloneActivity.this, pkg, false));
                                finish();
                            }
                        });
            } else {
                new AlertDialog.Builder(this)
                        .setTitle("「" + label + "」已经双开过了")
                        .setMessage("分身就在双开空间里，找带公文包角标的图标打开，"
                                + "或在「双开空间」管理版里管理它。")
                        .setNegativeButton("知道了", finishListener())
                        .setPositiveButton("打开分身", new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                launchHere(pkg);
                                finish();
                            }
                        })
                        .setOnCancelListener(cancelListener())
                        .show();
            }
            return;
        }
        confirmSimple("双开「" + label + "」？",
                "将在双开空间里安装一份全新的「" + label + "」（" + pkg + "）。\n"
                        + "账号和数据与原应用完全分开，不会复制原应用的数据。",
                "确认双开", new Runnable() {
                    @Override
                    public void run() {
                        toastResult(Helper.clonePackage(CloneActivity.this, pkg));
                        finish();
                    }
                });
    }

    private void showWrongEntry() {
        boolean hasWorkSpace = Helper.findWorkUser(this) != null;
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("入口不对")
                .setMessage(hasWorkSpace
                        ? "你打开的是个人空间里的「双开空间」，它没法直接克隆应用。\n\n"
                                + "点下面按钮打开双开空间里的管理版（带公文包角标的那份），"
                                + "在里面选应用双开/取消双开；也可以在桌面工作标签页里"
                                + "找带公文包角标的「双开空间」。"
                        : "还没有双开空间。先打开个人空间的「双开空间」，"
                                + "点“创建双开空间”，创建好后再双开应用。")
                .setNegativeButton("知道了", finishListener())
                .setOnCancelListener(cancelListener());
        if (hasWorkSpace) {
            builder.setPositiveButton("打开双开空间管理版",
                    new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            if (!Helper.launchWorkManager(CloneActivity.this)) {
                                Toast.makeText(CloneActivity.this,
                                        "打不开管理版，请在桌面工作标签页里找带公文包角标的「双开空间」。",
                                        Toast.LENGTH_LONG).show();
                            }
                            finish();
                        }
                    });
        }
        builder.show();
    }

    private void confirmDeleteSpace() {
        new AlertDialog.Builder(this)
                .setTitle("删除整个双开空间？")
                .setMessage("将删除双开空间（工作资料）以及里面全部的分身应用和它们的数据，"
                        + "此操作不可恢复。\n\n个人空间的原应用和数据不受影响。")
                .setNegativeButton("取消", finishListener())
                .setPositiveButton("我知道了，继续", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        new AlertDialog.Builder(CloneActivity.this)
                                .setTitle("再次确认")
                                .setMessage("真的要删除整个双开空间吗？所有分身账号都会被清掉。")
                                .setNegativeButton("不删了", finishListener())
                                .setPositiveButton("确认删除",
                                        new DialogInterface.OnClickListener() {
                                            @Override
                                            public void onClick(DialogInterface d, int w) {
                                                deleteSpace();
                                                finish();
                                            }
                                        })
                                .setOnCancelListener(cancelListener())
                                .show();
                    }
                })
                .setOnCancelListener(cancelListener())
                .show();
    }

    private void deleteSpace() {
        try {
            android.app.admin.DevicePolicyManager dpm = Helper.dpm(this);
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

    private void uninstallClone(String pkg) {
        try {
            Intent intent = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg));
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开卸载界面：" + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    private void launchHere(String pkg) {
        try {
            Intent intent = getPackageManager().getLaunchIntentForPackage(pkg);
            if (intent == null) {
                Toast.makeText(this, "这个分身没有可打开的界面。", Toast.LENGTH_LONG).show();
                return;
            }
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "打开分身失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void confirmSimple(String title, String message, String positiveLabel,
                               final Runnable onConfirm) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setNegativeButton("取消", finishListener())
                .setPositiveButton(positiveLabel, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        onConfirm.run();
                    }
                })
                .setOnCancelListener(cancelListener())
                .show();
    }

    private void toastResult(Helper.CloneResult result) {
        Toast.makeText(this, result.message, Toast.LENGTH_LONG).show();
    }

    private DialogInterface.OnClickListener finishListener() {
        return new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                finish();
            }
        };
    }

    private DialogInterface.OnCancelListener cancelListener() {
        return new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface dialog) {
                finish();
            }
        };
    }
}
