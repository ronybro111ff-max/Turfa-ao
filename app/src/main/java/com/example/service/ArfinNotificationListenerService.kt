package com.example.service

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.example.core.ArfinRuntimeContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

import java.util.concurrent.ConcurrentHashMap

data class CapturedNotification(
    val key: String,
    val appName: String,
    val packageName: String,
    val title: String,
    val text: String,
    val timestamp: Long,
    val canReply: Boolean
)

data class AutoReplyLogEntry(
    val appName: String,
    val sender: String,
    val incomingText: String,
    val replySent: String,
    val timestamp: Long
)

class ArfinNotificationListenerService : NotificationListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val replyActions = ConcurrentHashMap<String, Pair<Notification.Action, RemoteInput>>()
    private val lastAutoReplyBySender = ConcurrentHashMap<String, Long>()
    private val lastMessageFingerprint = ConcurrentHashMap<String, String>()

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        _isConnected.value = true
        refreshNotifications()
    }

    override fun onListenerDisconnected() {
        _isConnected.value = false
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        refreshNotifications()
        if (sbn != null) {
            maybeAutoReply(sbn)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        refreshNotifications()
    }

    private fun maybeAutoReply(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        if (!isAutoReplySupportedPackage(sbn.packageName)) return
        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if ((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0) return

        val replyPair = findReplyAction(notification) ?: return
        val extras = notification.extras ?: return
        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val incomingText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (incomingText.isBlank()) return
        if (incomingText.equals("You", ignoreCase = true) || incomingText.startsWith("You:", ignoreCase = true)) return

        val senderKey = "${sbn.packageName}|$sender"
        val fingerprint = "${senderKey}|$incomingText"
        val now = System.currentTimeMillis()
        if (lastMessageFingerprint[senderKey] == fingerprint) return
        val lastAt = lastAutoReplyBySender[senderKey] ?: 0L
        if (now - lastAt < AUTO_REPLY_COOLDOWN_MS) return

        val runtime = runCatching { ArfinRuntimeContainer.getInstance(applicationContext) }.getOrNull() ?: return
        val curSettings = runtime.latestSettings.value
        if (!curSettings.autoReplyEnabled) return

        lastMessageFingerprint[senderKey] = fingerprint
        lastAutoReplyBySender[senderKey] = now
        replyActions[sbn.key] = replyPair

        val appName = runCatching {
            val ai = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(ai).toString()
        }.getOrDefault(sbn.packageName.substringAfterLast('.'))

        serviceScope.launch {
            runCatching {
                val memories = runtime.repository.getTopMemories(25)
                val replyText = runtime.aiEngine.generateAutoReplyText(
                    appName = appName,
                    sender = sender,
                    incomingMessage = incomingText,
                    settings = curSettings,
                    memories = memories
                )
                if (replyText.isNotBlank()) {
                    val sent = sendApprovedReply(sbn.key, replyText)
                    if (sent) {
                        val updated = (listOf(
                            AutoReplyLogEntry(
                                appName = appName,
                                sender = sender.ifBlank { "Someone" },
                                incomingText = incomingText,
                                replySent = replyText,
                                timestamp = System.currentTimeMillis()
                            )
                        ) + _autoReplyHistory.value).take(30)
                        _autoReplyHistory.value = updated
                    }
                }
            }
        }
    }

    fun refreshNotifications() {
        val active = runCatching { activeNotifications }.getOrNull() ?: return
        val nextReplies = HashMap<String, Pair<Notification.Action, RemoteInput>>()
        val list = active.mapNotNull { sbn ->
            val extras = sbn.notification.extras ?: return@mapNotNull null
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            if (title.isBlank() && text.isBlank()) return@mapNotNull null

            val replyPair = findReplyAction(sbn.notification)
            if (replyPair != null) {
                nextReplies[sbn.key] = replyPair
            }

            val label = runCatching {
                val ai = packageManager.getApplicationInfo(sbn.packageName, 0)
                packageManager.getApplicationLabel(ai).toString()
            }.getOrDefault(sbn.packageName.substringAfterLast('.'))

            CapturedNotification(
                key = sbn.key,
                appName = label,
                packageName = sbn.packageName,
                title = title,
                text = text,
                timestamp = sbn.postTime,
                canReply = replyPair != null
            )
        }.sortedByDescending { it.timestamp }.take(25)
        replyActions.keys.retainAll(nextReplies.keys)
        replyActions.putAll(nextReplies)
        _notifications.value = list
    }

    fun sendApprovedReply(notificationKey: String, replyMessage: String): Boolean {
        val (action, remoteInput) = replyActions[notificationKey] ?: return false
        return runCatching {
            val intent = Intent()
            val bundle = Bundle().apply {
                putCharSequence(remoteInput.resultKey, replyMessage)
            }
            RemoteInput.addResultsToIntent(arrayOf(remoteInput), intent, bundle)
            action.actionIntent.send(this, 0, intent)
            true
        }.getOrDefault(false)
    }

    private fun findReplyAction(notification: Notification): Pair<Notification.Action, RemoteInput>? {
        val actions = notification.actions ?: return null
        for (action in actions) {
            val inputs = action.remoteInputs ?: continue
            for (input in inputs) {
                if (input.allowFreeFormInput) {
                    return action to input
                }
            }
        }
        return null
    }

    companion object {
        const val AUTO_REPLY_COOLDOWN_MS = 25_000L

        @Volatile
        var instance: ArfinNotificationListenerService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _notifications = MutableStateFlow<List<CapturedNotification>>(emptyList())
        val notifications: StateFlow<List<CapturedNotification>> = _notifications.asStateFlow()

        private val _autoReplyHistory = MutableStateFlow<List<AutoReplyLogEntry>>(emptyList())
        val autoReplyHistory: StateFlow<List<AutoReplyLogEntry>> = _autoReplyHistory.asStateFlow()
    }
}

internal fun isAutoReplySupportedPackage(pkg: String): Boolean {
    val p = pkg.lowercase()
    return listOf(
        "whatsapp",
        "orca", // Facebook Messenger
        "messenger",
        "instagram",
        "telegram",
        "messaging",
        "mms",
        "sms",
        "discord",
        "imo",
        "viber",
        "snapchat",
        "twitter",
        "zhiliaoapp.musically", // TikTok
        "ss.android.ugc.trill", // TikTok Lite/Alt
        "linkedin",
        "skype",
        "slack",
        "teams",
        "gm" // Gmail
    ).any { it in p }
}
