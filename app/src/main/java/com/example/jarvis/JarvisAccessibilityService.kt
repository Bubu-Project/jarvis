package com.example.jarvis

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

// Do kaam: call screen ka "Speaker" button dabana (jab Android seedha speaker na lagane de) aur WhatsApp ka "Send" button dabana.
// Tabhi chalta hai jab Settings > Accessibility mein Jarvis on ho. Kabhi bhi off kar sakte ho.
class JarvisAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: JarvisAccessibilityService? = null
        private val WHATSAPP = setOf("com.whatsapp", "com.whatsapp.w4b")
    }

    private val handler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        instance = this
        DebugLogger.log("ACCESS", "Accessibility chalu")
        super.onServiceConnected()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    private fun find(root: AccessibilityNodeInfo?, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (root == null) return null
        if (match(root)) return root
        for (i in 0 until root.childCount) {
            val r = find(root.getChild(i), match)
            if (r != null) return r
        }
        return null
    }

    // Button ke andar ka text mile to uske clickable maalik ko dabata hai
    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth < 6) {
            if (n.isClickable && n.isEnabled) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            n = n.parent
            depth++
        }
        return false
    }

    // true = speaker on hai (pehle se tha ya abhi daba diya). Pehle se on ho to dobara nahi dabata
    fun clickSpeaker(): Boolean {
        val root = rootInActiveWindow
        if (root == null) {
            DebugLogger.log("ACCESS", "Call screen abhi dikh nahi rahi")
            return false
        }
        val words = listOf("speaker", "स्पीकर", "loud")
        val node = find(root) { n ->
            val t = ((n.text?.toString() ?: "") + " " + (n.contentDescription?.toString() ?: "")).lowercase()
            words.any { t.contains(it) }
        }
        if (node == null) {
            DebugLogger.log("ACCESS", "Speaker button nahi mila (screen: " + (root.packageName ?: "?") + ")")
            return false
        }
        if (node.isChecked || node.isSelected) {
            DebugLogger.log("ACCESS", "Speaker pehle se on hai")
            return true
        }
        val ok = clickNode(node)
        DebugLogger.log("ACCESS", if (ok) "Speaker button daba diya" else "Speaker button dabane mein dikkat")
        return ok
    }

    // WhatsApp chat khulne ke baad uska Send button dabata hai (10 second tak dhundhta hai)
    fun sendWhatsAppMessage(onResult: (Boolean) -> Unit) {
        var tries = 0
        val task = object : Runnable {
            override fun run() {
                tries++
                val root = rootInActiveWindow
                val pkg = root?.packageName?.toString() ?: ""
                if (root != null && pkg in WHATSAPP) {
                    val btn = find(root) { n ->
                        val id = n.viewIdResourceName ?: ""
                        val d = (n.contentDescription?.toString() ?: "").lowercase()
                        id.endsWith(":id/send") || d == "send" || d == "भेजें"
                    }
                    if (btn != null && clickNode(btn)) {
                        DebugLogger.log("ACCESS", "WhatsApp ka Send daba diya")
                        onResult(true)
                        return
                    }
                }
                if (tries < 20) {
                    handler.postDelayed(this, 500)
                } else {
                    DebugLogger.log("ACCESS", "WhatsApp mein Send button nahi mila")
                    onResult(false)
                }
            }
        }
        handler.postDelayed(task, 1200)
    }
}
