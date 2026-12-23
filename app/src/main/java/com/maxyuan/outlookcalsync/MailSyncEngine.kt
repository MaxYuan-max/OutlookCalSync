package com.maxyuan.outlookcalsync

import android.content.Context
import kotlinx.coroutines.CancellationException
import org.json.JSONException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class MailSyncSummary(
    val attempted: Boolean,
    val totalCached: Int = 0,
    val unreadCount: Int = 0,
    val newlyArrivedCount: Int = 0,
    val succeededFolders: Int = 0,
    val totalFolders: Int = 0,
    val failureText: String? = null,
    val needsUser: Boolean = false,
)

internal object MailSyncEngine {
    private const val MAX_DELTA_BODY_FETCHES = 20

    /**
     * 同步已勾选的 Outlook 邮件文件夹。
     * 独立于日历同步，异常由本函数记录到 lastMailResult，不会影响主日历同步。
     */
    fun syncSelectedFolders(
        appContext: Context,
        store: SecureStore,
        client: GraphClient,
        checkCancelled: () -> Unit,
    ): MailSyncSummary {
        val selected = store.selectedMailFolders
        if (selected.isEmpty()) {
            return MailSyncSummary(attempted = false)
        }
        val ts = now()
        store.lastMailResult = "$ts 同步邮件中…"
        return try {
            checkCancelled()
            var token = client.accessToken(GraphClient.MAIL_SCOPE)
            val prevSnapshot = MailStore.loadSnapshot(appContext)
            val prevReadState = MailStore.loadReadState(appContext)
            val prevById = prevSnapshot.messages.associateBy { it.id }
            val cachedFolderIds = prevSnapshot.messages.mapTo(HashSet()) { it.folderId }
            val maxPerFolder = store.mailMaxPerFolder

            val succeededIds = HashSet<String>()
            val fetchedByFolder = HashMap<String, List<FetchedMailMessage>>()
            val availableBodyIds = HashSet<String>()
            val failures = ArrayList<Pair<String, Boolean>>()
            var bodyFetchBudget = MAX_DELTA_BODY_FETCHES
            var retriedAuth = false

            for (folder in selected) {
                checkCancelled()
                val includeBody = folder.id !in cachedFolderIds
                try {
                    val fetched = try {
                        client.fetchFolderMessages(token, folder.id, folder.fullPath, maxPerFolder, includeBody)
                    } catch (e: GraphException) {
                        if (e.statusCode == 401 && !retriedAuth) {
                            retriedAuth = true
                            GraphClient.clearTokenCache()
                            token = client.accessToken(GraphClient.MAIL_SCOPE, forceRefresh = true)
                            client.fetchFolderMessages(token, folder.id, folder.fullPath, maxPerFolder, includeBody)
                        } else {
                            throw e
                        }
                    }
                    succeededIds += folder.id
                    fetchedByFolder[folder.id] = fetched
                    for (msg in fetched) {
                        checkCancelled()
                        if (msg.body != null) {
                            MailStore.saveBody(appContext, msg.id, msg.body)
                            availableBodyIds += msg.id
                        } else if (MailPolicy.needsBodyFetch(msg, prevById) { MailStore.hasBody(appContext, it) }) {
                            if (bodyFetchBudget > 0) {
                                bodyFetchBudget--
                                val fetchedBody = runCatching { client.fetchMessageBody(token, msg.id) }.getOrNull()
                                if (fetchedBody != null) {
                                    MailStore.saveBody(appContext, msg.id, fetchedBody)
                                    availableBodyIds += msg.id
                                }
                            }
                        } else if (MailStore.hasBody(appContext, msg.id)) {
                            availableBodyIds += msg.id
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: GraphException) {
                    if (e.statusCode == 401) throw e
                    failures += (e.message ?: "读取文件夹「${folder.fullPath}」失败") to e.needsUser
                } catch (e: Exception) {
                    val detail = if (e is JSONException) "服务返回的数据格式异常" else "${e.javaClass.simpleName}: ${e.message}"
                    failures += "读取文件夹「${folder.fullPath}」失败: $detail" to false
                }
            }

            if (succeededIds.isEmpty()) {
                val msg = failures.joinToString("; ") { it.first }.ifBlank { "未知错误" }
                val needsUser = failures.any { it.second }
                store.lastMailResult = "$ts 失败: $msg"
                return MailSyncSummary(
                    attempted = true,
                    totalFolders = selected.size,
                    failureText = msg,
                    needsUser = needsUser,
                )
            }

            val nowMillis = System.currentTimeMillis()
            val outcome = MailPolicy.mergeSyncResult(
                previousSnapshot = prevSnapshot,
                previousReadState = prevReadState,
                selectedFolders = selected,
                succeededFolderIds = succeededIds,
                fetchedByFolder = fetchedByFolder,
                availableBodyIds = availableBodyIds,
                nowMillis = nowMillis,
            )
            MailStore.saveSnapshot(appContext, outcome.snapshot)
            MailStore.saveReadState(appContext, outcome.readState)
            MailStore.pruneOrphanedBodies(
                appContext,
                outcome.snapshot.messages.mapTo(HashSet()) { it.id },
                outcome.snapshot.messages.mapNotNullTo(HashSet()) { it.conversationId.takeIf(String::isNotBlank) },
            )
            store.mailCacheUpdatedAt = nowMillis

            if (store.mailNotifyEnabled && outcome.newlyArrivedUnread.isNotEmpty()) {
                MailNotifier.notifyNewMail(appContext, outcome.newlyArrivedUnread)
            }

            val unread = MailPolicy.unreadCount(outcome.snapshot.messages, outcome.readState)
            val newText = if (outcome.newlyArrivedUnread.isNotEmpty()) ", 新到 ${outcome.newlyArrivedUnread.size}" else ""
            if (failures.isNotEmpty()) {
                val failMsg = failures.joinToString("; ") { it.first }
                store.lastMailResult = "$ts 部分成功 (${succeededIds.size}/${selected.size} 个文件夹): " +
                    "共 ${outcome.snapshot.messages.size} 封 (未读 $unread$newText); 失败: $failMsg"
                MailSyncSummary(
                    attempted = true,
                    totalCached = outcome.snapshot.messages.size,
                    unreadCount = unread,
                    newlyArrivedCount = outcome.newlyArrivedUnread.size,
                    succeededFolders = succeededIds.size,
                    totalFolders = selected.size,
                    failureText = failMsg,
                    needsUser = failures.any { it.second },
                )
            } else {
                store.lastMailResult = "$ts 成功: ${succeededIds.size} 个文件夹, " +
                    "共 ${outcome.snapshot.messages.size} 封 (未读 $unread$newText)"
                MailSyncSummary(
                    attempted = true,
                    totalCached = outcome.snapshot.messages.size,
                    unreadCount = unread,
                    newlyArrivedCount = outcome.newlyArrivedUnread.size,
                    succeededFolders = succeededIds.size,
                    totalFolders = selected.size,
                )
            }
        } catch (e: CancellationException) {
            store.lastMailResult = "$ts 邮件同步已取消"
            throw e
        } catch (e: GraphException) {
            if (e.statusCode == 401) GraphClient.clearTokenCache()
            val msg = e.message ?: "未知错误"
            store.lastMailResult = "$ts 失败: $msg"
            MailSyncSummary(
                attempted = true,
                totalFolders = selected.size,
                failureText = msg,
                needsUser = e.needsUser,
            )
        } catch (e: Exception) {
            val msg = if (e is JSONException) "服务返回的数据格式异常" else "${e.javaClass.simpleName}: ${e.message}"
            store.lastMailResult = "$ts 失败: $msg"
            MailSyncSummary(
                attempted = true,
                totalFolders = selected.size,
                failureText = msg,
                needsUser = false,
            )
        }
    }

    private fun now() = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
}
