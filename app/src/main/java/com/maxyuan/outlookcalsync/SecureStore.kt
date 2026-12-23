package com.maxyuan.outlookcalsync

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.time.LocalDate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Stores settings in SharedPreferences; secrets are AES-GCM encrypted with an Android Keystore key. */
class SecureStore(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var tenantId: String
        get() = prefs.getString("tenant", "") ?: ""
        set(v) = prefs.edit().putString("tenant", v.trim()).apply()

    var clientId: String
        get() = prefs.getString("client", "") ?: ""
        set(v) = prefs.edit().putString("client", v.trim()).apply()

    var refreshToken: String
        get() = prefs.getString("rt", null)?.let { decrypt(it) } ?: ""
        set(v) = prefs.edit().putString("rt", encrypt(v.trim())).apply()

    var lastResult: String
        get() = prefs.getString("last", "") ?: ""
        set(v) = prefs.edit().putString("last", v).apply()

    var lastSyncAttemptMillis: Long
        get() = prefs.getLong("lastSyncAttemptMillis", 0L)
        set(v) = prefs.edit().putLong("lastSyncAttemptMillis", v).apply()

    var nextSyncAlarmMillis: Long
        get() = prefs.getLong("nextSyncAlarmMillis", 0L)
        set(v) = prefs.edit().putLong("nextSyncAlarmMillis", v).apply()

    var secondaryCacheUpdatedAt: Long
        get() = prefs.getLong("secondaryCacheUpdatedAt", 0L)
        set(v) = prefs.edit().putLong("secondaryCacheUpdatedAt", v).apply()

    var mailCacheUpdatedAt: Long
        get() = prefs.getLong("mailCacheUpdatedAt", 0L)
        set(v) = prefs.edit().putLong("mailCacheUpdatedAt", v).apply()

    var mailReadStateUpdatedAt: Long
        get() = prefs.getLong("mailReadStateUpdatedAt", 0L)
        set(v) = prefs.edit().putLong("mailReadStateUpdatedAt", v).apply()

    var lastMailResult: String
        get() = prefs.getString("lastMailResult", "") ?: ""
        set(v) = prefs.edit().putString("lastMailResult", v).apply()

    internal var selectedMailFolders: List<CachedMailFolder>
        get() = MailStoreCodec.decodeSelectedFolders(prefs.getString("mailSelectedFolders", "") ?: "")
        set(v) = prefs.edit().putString("mailSelectedFolders", MailStoreCodec.encodeSelectedFolders(v)).apply()

    val selectedMailFolderIds: Set<String>
        get() = selectedMailFolders.mapTo(HashSet()) { it.id }

    var mailNotifyEnabled: Boolean
        get() = prefs.getBoolean("mailNotifyEnabled", true)
        set(v) = prefs.edit().putBoolean("mailNotifyEnabled", v).apply()

    var mailMaxPerFolder: Int
        get() = prefs.getInt("mailMaxPerFolder", MailPolicy.DEFAULT_MAX_PER_FOLDER).coerceIn(10, 200)
        set(v) = prefs.edit().putInt("mailMaxPerFolder", v.coerceIn(10, 200)).apply()

    var mailGroupByConversation: Boolean
        get() = prefs.getBoolean("mailGroupByConversation", true)
        set(v) = prefs.edit().putBoolean("mailGroupByConversation", v).apply()

    var mailSentFolderId: String
        get() = prefs.getString("mailSentFolderId", "") ?: ""
        set(v) = prefs.edit().putString("mailSentFolderId", v).apply()

    var mailDeletedFolderId: String
        get() = prefs.getString("mailDeletedFolderId", "") ?: ""
        set(v) = prefs.edit().putString("mailDeletedFolderId", v).apply()

    var mailDarkHtmlBody: Boolean
        get() = prefs.getBoolean("mailDarkHtmlBody", true)
        set(v) = prefs.edit().putBoolean("mailDarkHtmlBody", v).apply()

    var peopleWatchHideUnknown: Boolean
        get() = prefs.getBoolean("peopleWatchHideUnknown", false)
        set(v) = prefs.edit().putBoolean("peopleWatchHideUnknown", v).apply()

    var peopleWatchTimelineMode: Boolean
        get() = prefs.getBoolean("peopleWatchTimelineMode", false)
        set(v) = prefs.edit().putBoolean("peopleWatchTimelineMode", v).apply()

    var intervalMinutes: Int
        get() = prefs.getInt("interval", 15)
        set(v) = prefs.edit().putInt("interval", v).apply()

    var autoSync: Boolean
        get() = prefs.getBoolean("auto", false)
        set(v) = prefs.edit().putBoolean("auto", v).apply()

    /** 间隔和启用状态一起保存，避免出现 interval=0 但 auto=true 的中间状态。 */
    fun setSyncInterval(minutes: Int) {
        val normalized = AutoSyncPolicy.normalizeInterval(minutes)
        prefs.edit()
            .putInt("interval", normalized)
            .putBoolean("auto", normalized != AutoSyncPolicy.NONE)
            .apply()
    }

    var skipDeclined: Boolean
        get() = prefs.getBoolean("skipDeclined", true)
        set(v) = prefs.edit().putBoolean("skipDeclined", v).apply()

    var skipOof: Boolean
        get() = prefs.getBoolean("skipOof", true)
        set(v) = prefs.edit().putBoolean("skipOof", v).apply()

    var skipFree: Boolean
        get() = prefs.getBoolean("skipFree", true)
        set(v) = prefs.edit().putBoolean("skipFree", v).apply()

    /** 每行一个窗口, 如 "12:00-13:00"。 */
    var skipWindowsText: String
        get() = prefs.getString("skipWindows", "") ?: ""
        set(v) = prefs.edit().putString("skipWindows", v).apply()

    fun filterRules() = FilterRules(
        skipDeclined, skipOof,
        skipWindowsText.lines().mapNotNull { DailyWindow.parse(it) },
        skipFree,
    )

    var reminderMode: ReminderMode
        get() = if (prefs.contains("reminderMode")) {
            ReminderMode.fromId(prefs.getInt("reminderMode", ReminderMode.COLOROS_RING.id))
        } else if (prefs.getBoolean("ring", true)) {
            ReminderMode.COLOROS_RING
        } else {
            ReminderMode.SYSTEM_DEFAULT
        }
        set(v) {
            prefs.edit()
                .putInt("reminderMode", v.id)
                .putBoolean("ring", v == ReminderMode.COLOROS_RING)
                .apply()
        }

    var upcomingRemindersJson: String
        get() = prefs.getString("upcomingReminders", "") ?: ""
        set(v) = prefs.edit().putString("upcomingReminders", v).apply()

    var dismissedReminderKeys: Set<String>
        get() = prefs.getStringSet("dismissedReminders", null)?.let(::HashSet) ?: emptySet()
        set(v) = prefs.edit().putStringSet("dismissedReminders", HashSet(v)).apply()

    var pendingSnoozeJson: String
        get() = prefs.getString("pendingSnooze", "") ?: ""
        set(v) = prefs.edit().putString("pendingSnooze", v).apply()

    var armedClockReminderIds: Set<String>
        get() = prefs.getStringSet("armedClockReminders", null)?.let(::HashSet) ?: emptySet()
        set(v) = prefs.edit().putStringSet("armedClockReminders", HashSet(v)).apply()

    var eveningReminderEnabled: Boolean
        get() = prefs.getBoolean("eveningReminder", true)
        set(v) = prefs.edit().putBoolean("eveningReminder", v).apply()

    var eveningReminderMinute: Int
        get() = prefs.getInt("eveningReminderMinute", DEFAULT_EVENING_REMINDER_MINUTE)
            .takeIf { it in 0 until 24 * 60 } ?: DEFAULT_EVENING_REMINDER_MINUTE
        set(v) = prefs.edit().putInt("eveningReminderMinute", v.coerceIn(0, 24 * 60 - 1)).apply()

    var eveningReminderHandledDate: LocalDate?
        get() = prefs.getString("eveningReminderHandledDate", null)?.let {
            runCatching { LocalDate.parse(it) }.getOrNull()
        }
        set(v) = prefs.edit().putString("eveningReminderHandledDate", v?.toString()).apply()

    /** 默认只按来源分日历；打开后可在每个来源内部按 Outlook 分类细分。 */
    var splitByCategory: Boolean
        get() = prefs.getBoolean("splitByCategory", false)
        set(v) = prefs.edit().putBoolean("splitByCategory", v).apply()

    /** 要同步的 Outlook 日历 id 集合。首次同步时初始化为“属于自己的全部日历”。 */
    var selectedCalendarIds: Set<String>
        get() = prefs.getStringSet("calSelected", null)?.let(::HashSet) ?: emptySet()
        set(v) = prefs.edit().putStringSet("calSelected", HashSet(v)).apply()

    /** 上次见过的日历 id, 用来发现新建的日历并按规则自动勾选。 */
    var knownCalendarIds: Set<String>
        get() = prefs.getStringSet("calKnown", null)?.let(::HashSet) ?: emptySet()
        set(v) = prefs.edit().putStringSet("calKnown", HashSet(v)).apply()

    var failureState: FailureState
        get() = FailureState(prefs.getInt("failCount", 0), prefs.getString("failKey", "") ?: "")
        set(v) = prefs.edit().putInt("failCount", v.consecutive).putString("failKey", v.notifiedKey).apply()

    fun listen(l: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(l)

    fun unlisten(l: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(l)

    var windowBackDays: Int
        get() = prefs.getInt("back", 7)
        set(v) = prefs.edit().putInt("back", v).apply()

    var windowAheadDays: Int
        get() = prefs.getInt("ahead", DEFAULT_AHEAD_DAYS)
        set(v) = prefs.edit().putInt("ahead", v).apply()

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(c.iv + ct, Base64.NO_WRAP)
    }

    private fun decrypt(blob: String): String = try {
        val raw = Base64.decode(blob, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
        String(c.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8)
    } catch (e: Exception) {
        ""
    }

    private companion object {
        const val DEFAULT_AHEAD_DAYS = 30
        const val ALIAS = "refresh_token_key"
    }
}
