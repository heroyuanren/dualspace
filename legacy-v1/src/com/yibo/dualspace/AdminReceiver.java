package com.yibo.dualspace;

import android.app.admin.DeviceAdminReceiver;
import android.app.admin.DevicePolicyManager;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 双开空间的设备管理员接收器。
 * 创建工作资料完成后，系统会在双开空间里回调 onProfileProvisioningComplete，
 * 在这里给空间起名、启用，并打开跨空间双开通道。
 */
public class AdminReceiver extends DeviceAdminReceiver {
    private static final String TAG = "DualSpace";

    @Override
    public void onProfileProvisioningComplete(Context context, Intent intent) {
        super.onProfileProvisioningComplete(context, intent);
        try {
            DevicePolicyManager dpm = Helper.dpm(context);
            if (dpm != null) {
                dpm.setProfileName(Helper.adminComponent(context), Helper.PROFILE_NAME);
                dpm.setProfileEnabled(Helper.adminComponent(context));
            }
        } catch (Exception e) {
            Log.w(TAG, "profile setup failed", e);
        }
        // 本空间这份跨空间入口必须启用（个人空间那份是禁用的，见 Helper）。
        // 即使新建资料时组件状态被复制过来，这里也会纠正。
        Helper.syncCloneActivityState(context);
        Helper.setupCrossProfileChannel(context);
    }

    @Override
    public void onEnabled(Context context, Intent intent) {
        super.onEnabled(context, intent);
        // 若以资料所有者身份被启用，顺手补上跨空间通道（幂等）。
        Helper.syncCloneActivityState(context);
        Helper.setupCrossProfileChannel(context);
    }
}
