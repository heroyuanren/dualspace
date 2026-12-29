package com.yibo.dualspace;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.widget.Toast;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * v3.1 分享接收器（个人版）：用户在分身里分享截图，
 * 在系统分享面板选「保存到日常相册」后，图片落入个人
 * MediaStore 的 Pictures/双开空间，个人相册与 Muse
 * 图片选择器即可见。只在用户点选后落盘，不自动导出；
 * 校验图片类型与大小，文件名净化防路径穿越。
 */
public class ShareReceiverActivity extends Activity {
    private static final long MAX_BYTES = 50L * 1024 * 1024;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DiagLog.init(this);
        final List<Uri> uris = collectUris(getIntent());
        if (uris.isEmpty()) {
            Toast.makeText(this, "没有收到图片",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        if (Build.VERSION.SDK_INT < 29) {
            Toast.makeText(this,
                    "当前系统版本请在分享面板直接选相册应用保存",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        Toast.makeText(this, "正在保存到日常相册…",
                Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                int saved = 0;
                for (Uri uri : uris) {
                    if (saveOne(uri)) {
                        saved++;
                    }
                }
                final int result = saved;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        DiagLog.log("截图保存到日常相册 saved="
                                + result + "/" + uris.size());
                        Toast.makeText(ShareReceiverActivity.this,
                                result > 0
                                        ? "已保存 " + result
                                                + " 张到日常相册"
                                                + " Pictures/双开空间"
                                        : "保存失败，请从分身相册"
                                                + "重新分享",
                                Toast.LENGTH_LONG).show();
                        finish();
                    }
                });
            }
        }, "dualspace-share-save").start();
    }

    private List<Uri> collectUris(Intent intent) {
        List<Uri> uris = new ArrayList<Uri>();
        if (intent == null) {
            return uris;
        }
        try {
            if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
                ArrayList<Uri> list = intent
                        .getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (list != null) {
                    uris.addAll(list);
                }
            } else {
                Uri single = intent.getParcelableExtra(
                        Intent.EXTRA_STREAM);
                if (single != null) {
                    uris.add(single);
                }
            }
            if (uris.isEmpty() && intent.getClipData() != null) {
                ClipData clip = intent.getClipData();
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri uri = clip.getItemAt(i).getUri();
                    if (uri != null) {
                        uris.add(uri);
                    }
                }
            }
        } catch (Exception e) {
            DiagLog.log("读取分享图片失败: " + e.getMessage());
        }
        return uris;
    }

    private boolean saveOne(Uri source) {
        ContentResolver resolver = getContentResolver();
        Uri target = null;
        try {
            String mime = resolver.getType(source);
            if (mime == null || !mime.startsWith("image/")) {
                DiagLog.log("分享保存拒绝非图片 mime=" + mime);
                return false;
            }
            String name = displayName(resolver, source);
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Images.Media.MIME_TYPE, mime);
            values.put(MediaStore.Images.Media.RELATIVE_PATH,
                    "Pictures/双开空间");
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
            target = resolver.insert(
                    MediaStore.Images.Media.getContentUri(
                            MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    values);
            if (target == null) {
                return false;
            }
            InputStream in = resolver.openInputStream(source);
            if (in == null) {
                throw new IllegalStateException("openInputStream null");
            }
            long total = 0;
            try {
                OutputStream out = resolver.openOutputStream(target);
                if (out == null) {
                    throw new IllegalStateException(
                            "openOutputStream null");
                }
                try {
                    byte[] buffer = new byte[65536];
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        total += read;
                        if (total > MAX_BYTES) {
                            throw new IllegalStateException(
                                    "image too large");
                        }
                        out.write(buffer, 0, read);
                    }
                } finally {
                    out.close();
                }
            } finally {
                in.close();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(target, done, null, null);
            return true;
        } catch (Exception e) {
            DiagLog.log("分享保存失败: " + e.getClass().getSimpleName()
                    + " " + e.getMessage());
            if (target != null) {
                try {
                    resolver.delete(target, null, null);
                } catch (Exception ignored) {
                }
            }
            return false;
        }
    }

    private String displayName(ContentResolver resolver, Uri source) {
        String name = null;
        Cursor cursor = null;
        try {
            cursor = resolver.query(source,
                    new String[]{OpenableColumns.DISPLAY_NAME},
                    null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                name = cursor.getString(0);
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        if (name == null || name.length() == 0) {
            name = "screenshot.png";
        }
        // 净化文件名防路径穿越，并加时间戳防重名覆盖。
        name = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        return System.currentTimeMillis() + "_" + name;
    }
}
