package com.xumeng.jian.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 开机 / 应用更新后重新拉起保活服务。
 *
 * 作用：用户重启手机后不需要手动开应用，本地推理后端就重新就绪。
 * 只在用户上次主动开启过保活的情况下才拉起，避免用户关不掉。
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
        private const val PREFS = "app_prefs"
        private const val KEY_KEEPALIVE_WANTED = "keepalive_wanted"

        fun setWanted(context: Context, wanted: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_KEEPALIVE_WANTED, wanted)
                .apply()
        }

        fun isWanted(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_KEEPALIVE_WANTED, true)
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        Log.i(TAG, "received $action")
        if (!isWanted(context)) {
            Log.i(TAG, "keepalive disabled by user, skip")
            return
        }
        KeepAliveService.start(context)
    }
}
