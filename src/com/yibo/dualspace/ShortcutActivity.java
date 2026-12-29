package com.yibo.dualspace;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

/**
 * 桌面分身快捷方式的入口（个人版）：先解冻（若被冻结），
 * 再打开双开空间里的分身。任何一步失败都给出路，不死胡同。
 */
public class ShortcutActivity extends Activity {
    private Channel channel;
    private String pkg;
    private boolean done;
    private final android.os.Handler handler =
            new android.os.Handler(android.os.Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DiagLog.init(this);
        pkg = getIntent() != null
                ? getIntent().getStringExtra(Proto.EXTRA_PACKAGE) : null;
        String token = getIntent() != null
                ? getIntent().getStringExtra(Proto.EXTRA_SHORTCUT_TOKEN)
                : null;
        if (!Helper.validPackageName(pkg)
                || !validToken(pkg, token)) {
            if (pkg != null) {
                Toast.makeText(this,
                        "这个桌面快捷方式已失效，请在双开空间里重新添加",
                        Toast.LENGTH_LONG).show();
            }
            openMain();
            return;
        }
        channel = new Channel(this);
        // 先尝试直接打开（未冻结时最快）。
        if (Helper.launchClone(this, pkg)) {
            finish();
            return;
        }
        // 打不开可能是被冻结：解冻后再打开。
        Toast.makeText(this, "正在打开分身…", Toast.LENGTH_SHORT).show();
        channel.execute(Proto.OP_UNFREEZE, pkg, new Channel.Callback() {
            @Override
            public void onResult(Helper.Result result) {
                if (done) {
                    return;
                }
                done = true;
                if (!result.ok) {
                    Toast.makeText(ShortcutActivity.this, result.message,
                            Toast.LENGTH_LONG).show();
                    finish();
                    return;
                }
                handler.postDelayed(
                        new Runnable() {
                            @Override
                            public void run() {
                                if (Helper.launchClone(
                                        ShortcutActivity.this, pkg)) {
                                    finish();
                                } else {
                                    Toast.makeText(ShortcutActivity.this,
                                            "分身打不开，已为你打开双开空间",
                                            Toast.LENGTH_LONG).show();
                                    openMain();
                                }
                            }
                        }, 600);
            }
        });
        // 超时兜底
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!done && !isFinishing()) {
                    done = true;
                    openMain();
                }
            }
        }, 12000);
    }

    private void openMain() {
        Intent main = new Intent(this, MainActivity.class);
        main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(main);
        finish();
    }

    /** 校验桌面快捷方式 token（个人版 prefs 里存哈希）。 */
    private boolean validToken(String pkg, String token) {
        if (token == null || token.length() == 0) {
            return false;
        }
        try {
            String stored = getSharedPreferences(Proto.PREFS,
                    MODE_PRIVATE).getString("shortcut_" + pkg, null);
            if (stored == null) {
                return false;
            }
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] raw = md.digest(token.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : raw) {
                sb.append(String.format(java.util.Locale.ROOT,
                        "%02x", b & 0xff));
            }
            return java.security.MessageDigest.isEqual(
                    stored.getBytes(), sb.toString().getBytes());
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (channel != null) {
            channel.destroy();
        }
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (channel != null) {
            channel.onActivityResult(requestCode, resultCode, data);
        }
    }
}
