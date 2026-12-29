package com.yibo.dualspace;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * v2.4 个人版 APK 文件转发 Provider。
 *
 * 双开请求把 base+split APK 以 content URI 形式随 Intent
 * ClipData 带入双开空间并授予读权限；内部先试文件路径，
 * 读不到再经本 Provider 流式读取。Provider 不导出，
 * 只服务 /data/app 下的 .apk 文件，且必须持有 Uri 授权
 * 才能打开（grantUriPermissions）。
 */
public class ApkProvider extends ContentProvider {
    static final String AUTHORITY = "com.yibo.dualspace.apkprovider";

    static Uri uriForPath(String path) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("apk")
                .appendQueryParameter("path", path)
                .build();
    }

    private File fileFor(Uri uri) {
        String path = uri.getQueryParameter("path");
        if (path == null) {
            return null;
        }
        try {
            File file = new File(path).getCanonicalFile();
            String canonical = file.getAbsolutePath();
            if (!canonical.startsWith("/data/app/")
                    || !canonical.endsWith(".apk")) {
                DiagLog.log("ApkProvider 拒绝非 APK 路径");
                return null;
            }
            return file;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        File file = fileFor(uri);
        if (file == null || !file.canRead()) {
            throw new FileNotFoundException("APK not readable");
        }
        return ParcelFileDescriptor.open(
                file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        File file = fileFor(uri);
        MatrixCursor cursor = new MatrixCursor(new String[]{
                OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        if (file != null) {
            cursor.addRow(new Object[]{file.getName(), file.length()});
        }
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read only");
    }

    @Override
    public int delete(Uri uri, String selection,
                      String[] selectionArgs) {
        throw new UnsupportedOperationException("read only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        throw new UnsupportedOperationException("read only");
    }
}
