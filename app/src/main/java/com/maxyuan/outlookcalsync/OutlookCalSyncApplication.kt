package com.maxyuan.outlookcalsync

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.work.WorkManager

class OutlookCalSyncApplication : Application() {
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_USER_PRESENT) return
            val store = SecureStore(context)
            MeetingReminderScheduler.preArmIfUnlocked(context, store)
            if (store.autoSync) {
                SyncWorker.ensureScheduled(context)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val deleted = LegacyDebugCleanup.deleteLog(filesDir)
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("debugCleanupV1", false)) {
            // WorkManager 自动给任务加上类名标签，仅取消旧诊断，不影响普通同步和用户设置。
            WorkManager.getInstance(this)
                .cancelAllWorkByTag("com.maxyuan.outlookcalsync.DiagnoseWorker")
            val last = prefs.getString("last", "") ?: ""
            prefs.edit()
                .putString("last", LegacyDebugCleanup.compactLastResult(last))
                .remove("failKey")
                .putBoolean("debugCleanupV1", deleted)
                .apply()
        }
        ContextCompat.registerReceiver(
            this,
            unlockReceiver,
            IntentFilter(Intent.ACTION_USER_PRESENT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }
}
