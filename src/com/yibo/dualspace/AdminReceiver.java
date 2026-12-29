package com.yibo.dualspace;

import android.app.admin.DeviceAdminReceiver;
import android.app.admin.DevicePolicyManager;
import android.content.Context;
import android.content.Intent;

/**
 * 双开空间的资料管理者。创建完成时在双开空间内部回调：
 * 起名、启用、注册跨空间通道。
 */
public class AdminReceiver extends DeviceAdminReceiver {

    @Override
    public void onProfileProvisioningComplete(Context context, Intent intent) {
        super.onProfileProvisioningComplete(context, intent);
        DiagLog.init(context);
        Helper.cacheWorkIdentity(true);
        Helper.markProfileCreated(context);
        DevicePolicyManager dpm = Helper.dpm(context);
        if (dpm != null) {
            try {
                dpm.setProfileName(Helper.adminComponent(context),
                        Helper.PROFILE_NAME);
            } catch (Exception e) {
                DiagLog.log("资料命名失败: " + e.getMessage());
            }
            try {
                dpm.setProfileEnabled(Helper.adminComponent(context));
            } catch (Exception e) {
                DiagLog.log("资料启用失败: " + e.getMessage());
            }
        }
        // v3.0: 创建完成即解除安装限制，避免系统「安装未知
        // 应用」开关被工作政策锁死（真机截图实证）。
        Helper.ensureInstallPolicy(context, "provisioning", true);
        Helper.syncBridgeComponentState(context);
        Helper.setupCrossProfileChannel(context);
        DiagLog.log("双开空间创建完成");
    }

    @Override
    public CharSequence onDisableRequested(Context context,
                                           Intent intent) {
        return "停用后将无法管理双开空间里的分身，分身数据保留。"
                + "日常使用不需要停用。";
    }

    @Override
    public void onEnabled(Context context, Intent intent) {
        super.onEnabled(context, intent);
        DiagLog.init(context);
        Helper.ensureInstallPolicy(context, "admin_enabled", true);
        Helper.syncBridgeComponentState(context);
        Helper.setupCrossProfileChannel(context);
    }
}
