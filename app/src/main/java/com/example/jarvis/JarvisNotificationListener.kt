package com.example.jarvis

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

// App aur service ke beech sandesh pahunchane ka chhota pul
object JarvisEvents {
    // (ऐप का naam, bhejne wala, message)
    @Volatile var onMessage: ((String, String, String) -> Unit)? = null

    // Is samay tak jo call judegi wo speaker par jayegi ("स्पीकर पर डालो" bolne par lagta hai)
    @Volatile var speakerUntil: Long = 0L
}

// WhatsApp / SMS / Telegram ka message aane par Jarvis bolta hai.
// Chalane ke liye: Jarvis Permissions ऐप mein "Notification access" dena padta hai.
class JarvisNotificationListener : NotificationListenerService() {
    private val recent = HashMap<String, Long>()

    companion object {
        @Volatile var instance: JarvisNotificationListener? = null
    }

    override fun onListenerConnected() {
        instance = this
        super.onListenerConnected()
    }

    override fun onListenerDisconnected() {
        instance = null
        super.onListenerDisconnected()
    }

    // Call ki notification ka "Answer" ya "Decline" button dabata hai.
    // Tab kaam aata hai jab phone seedha call uthane / katne ko ignore kare (Realme, Oppo jaise)
    fun triggerCallAction(answer: Boolean): Boolean {
        try {
            val answerWords = listOf("answer", "accept", "pick", "receive", "उत्तर", "जवाब", "उठा", "स्वीकार")
            val declineWords = listOf("decline", "reject", "dismiss", "hang", "end", "अस्वीकार", "काट", "रद्द")
            val words = if (answer) answerWords else declineWords
            for (sbn in activeNotifications) {
                val n = sbn.notification ?: continue
                if (n.category != Notification.CATEGORY_CALL) continue
                val actions = n.actions ?: continue
                var pick = actions.firstOrNull { a ->
                    val t = a.title?.toString()?.lowercase() ?: ""
                    words.any { t.contains(it) }
                }
                if (pick == null && actions.size >= 2) {
                    pick = if (answer) actions.last() else actions.first()
                }
                if (pick != null) {
                    pick.actionIntent.send()
                    DebugLogger.log("CALL", "Notification ka button dabaya: " + pick.title)
                    return true
                }
            }
        } catch (e: Exception) {
            DebugLogger.log("CALL", "Notification button nahi dabaya: ${e.message}")
        }
        return false
    }

    private val msgPackages = setOf(
        "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger",
        "com.google.android.apps.messaging", "com.android.mms",
        "com.samsung.android.messaging", "com.facebook.orca"
    )

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val n = sbn.notification ?: return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if ((n.flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        val isMsg = n.category == Notification.CATEGORY_MESSAGE || pkg in msgPackages
        if (!isMsg) return

        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val app = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) { "मैसेज" }

        // "WhatsApp" naam ka khali summary notification na bole
        if (text.isBlank() || title.equals(app, ignoreCase = true)) return

        // wahi notification baar-baar update ho to ek hi baar bolo
        val key = "$pkg|$title|$text"
        val now = System.currentTimeMillis()
        val last = recent[key]
        if (last != null && now - last < 8000) return
        recent[key] = now
        if (recent.size > 50) recent.clear()

        JarvisEvents.onMessage?.invoke(app, title, text)
    }
}
