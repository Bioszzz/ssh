package com.biozzz.sshserver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** 开机自启。华为默认会拦，去「应用启动管理」改成手动管理才行；拦了也不影响手动启动。 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        try {
            if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
            SharedPreferences sp = ctx.getSharedPreferences(SshService.PREFS, Context.MODE_PRIVATE);
            if (!sp.getBoolean(SshService.K_AUTOSTART, true)) return;
            AppLog.init(SshService.workDir(ctx));
            AppLog.i("boot", "开机广播，自动启动 SSH 服务");
            SshService.start(ctx);
        } catch (Throwable t) {
            AppLog.e("boot", "开机自启失败", t);
        }
    }
}