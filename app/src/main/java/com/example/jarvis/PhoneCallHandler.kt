package com.example.jarvis

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import java.io.File

// Phone aane par:
//  1) Ringtone chup (vibrate), phir Jarvis bolta hai "सर, <naam> का फ़ोन आ रहा है। उठाऊँ या काट दूँ?"
//  2) Tum bolte ho "उठाओ" ya "काट दो"
//  3) Jarvis call uthata / kaat deta hai (bina phone chhue)
//  4) Call na uthe to "फ़ोन छूट गया" bhi batata hai
// Zaroori permissions: READ_PHONE_STATE, READ_CALL_LOG, READ_CONTACTS, ANSWER_PHONE_CALLS, RECORD_AUDIO
class PhoneCallHandler(
    private val context: Context,
    private val audioRecorder: AudioRecorderHelper,
    private val apiClient: JarvisApiClient,
    private val localRecognizer: LocalRecognizer,
    private val speaker: LocalSpeaker,
    private val onCallStarted: () -> Unit,   // call chalu/ring: baaki sunna rok do
    private val onCallEnded: () -> Unit      // call khatam: dobara sunna shuru
) {
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var ringing = false
    private var inCall = false
    private var announced = false
    private var handledByUs = false
    private var lastNumber: String? = null
    private var lastName: String? = null
    private var announceTask: Runnable? = null
    private var registered = false
    private var savedRinger: Int? = null
    private var decisionStarted = false
    private var speakerClicked = false

    // true karne par har call (jo Jarvis uthaye ya lagaye) speaker par jayegi, bolne ki zaroorat nahi
    private val alwaysSpeaker = false
    private var acceptedByUs = false
    private var speakerTouched = false
    private var savedRingVol: Int? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            val state = intent?.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
            @Suppress("DEPRECATION")
            val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            DebugLogger.log("CALL", "Phone state: $state")
            when (state) {
                TelephonyManager.EXTRA_STATE_RINGING -> onRinging(number)
                TelephonyManager.EXTRA_STATE_OFFHOOK -> onOffhook()
                TelephonyManager.EXTRA_STATE_IDLE -> onIdle()
            }
        }
    }

    fun register() {
        if (registered) return
        val filter = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        registered = true
        val perm = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED
        DebugLogger.log("CALL", "Call sunne wala chalu. READ_PHONE_STATE=" + if (perm) "OK" else "NAHI (call ka elaan nahi hoga)")
    }

    fun unregister() {
        if (!registered) return
        try { context.unregisterReceiver(receiver) } catch (_: Exception) {}
        registered = false
        cancelAnnounce()
        restoreRinger()
    }

    private fun cancelAnnounce() {
        announceTask?.let { handler.removeCallbacks(it) }
        announceTask = null
    }

    // Ringtone ki jagah sirf vibrate. Na ho paye to ringtone ki awaaz bilkul kam kar deta hai
    private fun silenceRinger() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (savedRinger == null) savedRinger = am.ringerMode
        try {
            am.ringerMode = AudioManager.RINGER_MODE_VIBRATE
            DebugLogger.log("CALL", "Ringtone chup kar di (vibrate)")
            return
        } catch (e: Exception) {
            DebugLogger.log("CALL", "Vibrate mode nahi laga: ${e.message}")
        }
        try {
            if (savedRingVol == null) savedRingVol = am.getStreamVolume(AudioManager.STREAM_RING)
            am.setStreamVolume(AudioManager.STREAM_RING, 1, 0)
            DebugLogger.log("CALL", "Ringtone ki awaaz minimum kar di")
        } catch (e: Exception) {
            DebugLogger.log("CALL", "Ringtone chup nahi hui (Do Not Disturb access dijiye): ${e.message}")
        }
    }

    private fun restoreRinger() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        savedRinger?.let { try { am.ringerMode = it } catch (_: Exception) {} }
        savedRingVol?.let { try { am.setStreamVolume(AudioManager.STREAM_RING, it, 0) } catch (_: Exception) {} }
        savedRinger = null
        savedRingVol = null
    }

    private fun onRinging(number: String?) {
        if (!number.isNullOrBlank()) lastNumber = number
        if (inCall) return
        if (!ringing) {
            ringing = true
            announced = false
            handledByUs = false
            decisionStarted = false
            val logPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) ==
                PackageManager.PERMISSION_GRANTED
            DebugLogger.log("CALL", "Phone aa raha hai. number=" + (number ?: "NAHI MILA") +
                (if (logPerm) "" else " (READ_CALL_LOG permission nahi, isliye naam nahi milega)"))
            silenceRinger()
            onCallStarted()
        }
        // Number wala doosra broadcast aane ke liye thoda ruko
        if (!announced && announceTask == null) {
            val task = Runnable {
                announceTask = null
                announce()
            }
            announceTask = task
            handler.postDelayed(task, 600)
        }
    }

    private fun onOffhook() {
        cancelAnnounce()
        ringing = false
        inCall = true
        DebugLogger.log("CALL", "Call jud gayi (OFFHOOK)")
        localRecognizer.stopLive()
        restoreRinger()
        try { audioRecorder.stopRecording() } catch (_: Exception) {}
        speaker.stop()
        onCallStarted()
        // Jarvis ne call uthayi ho to speaker par daalo (jud jane ke baad, kai baar koshish)
        if (alwaysSpeaker || System.currentTimeMillis() < JarvisEvents.speakerUntil) {
            handler.postDelayed({ enableSpeaker(0) }, 1200)
        }
    }

    private fun onIdle() {
        if (!ringing && !inCall && !announced) return
        val missed = ringing && !inCall && !handledByUs
        val who = lastName ?: lastNumber
        cancelAnnounce()
        ringing = false
        inCall = false
        announced = false
        handledByUs = false
        decisionStarted = false
        lastNumber = null
        lastName = null
        try { audioRecorder.stopRecording() } catch (_: Exception) {}
        speaker.stop()
        restoreRinger()
        if (speakerTouched) {
            restoreSpeaker()
            speakerTouched = false
        }
        acceptedByUs = false
        JarvisEvents.speakerUntil = 0L
        speakerClicked = false
        localRecognizer.stopLive()
        DebugLogger.log("CALL", "Call khatam")
        if (missed && !who.isNullOrBlank()) {
            handler.postDelayed({
                speaker.speak("सर, $who का फ़ोन छूट गया।") { onCallEnded() }
            }, 700)
        } else {
            handler.postDelayed({ onCallEnded() }, 1500)
        }
    }

    private fun announce() {
        if (!ringing) return
        announced = true
        val num = lastNumber
        val name = if (!num.isNullOrBlank()) lookupName(num) else null
        lastName = name
        val say = when {
            name != null -> "सर, $name का फ़ोन आ रहा है। उठाऊँ या काट दूँ?"
            !num.isNullOrBlank() -> "सर, एक अनजान नंबर से फ़ोन आ रहा है। उठाऊँ या काट दूँ?"
            else -> "सर, फ़ोन आ रहा है। उठाऊँ या काट दूँ?"
        }
        DebugLogger.log("CALL", say)
        speaker.speak(say, loud = true) { startDecision() }
        // Awaaz khatam hone ka signal na aaye to bhi 7 second baad sunna shuru kar do
        handler.postDelayed({ startDecision() }, 7000)
    }

    private fun lookupName(number: String): String? {
        return try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)
            )
            context.contentResolver.query(
                uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (e: Exception) { null }
    }

    private fun startDecision() {
        if (!ringing || decisionStarted) return
        decisionStarted = true
        DebugLogger.log("CALL", "Ab bolo: उठाओ ya काट दो")
        if (localRecognizer.isReady()) liveDecision() else listenForDecision(0)
    }

    // Thode sakht shabd: galti se kuch aur sun kar call na kat jaye / na uth jaye
    private val liveAccept = listOf("उठा", "ले लो", "रिसीव", "receive", "answer")
    private val liveReject = listOf("काट", "रिजेक्ट", "reject", "decline", "मत उठा", "नहीं उठा", "कट कर")

    // Phone ke andar live sunta hai: "उठाओ" bolte hi call uthti hai (bolna khatam hone ka intezaar nahi)
    private fun liveDecision() {
        DebugLogger.log("CALL", "Live sun raha hoon")
        var matchedAt = 0L
        localRecognizer.listenLive(25000L, 600L, { text, isFinal ->
            if (!ringing) {
                true
            } else {
                val t = text.lowercase()
                val reject = liveReject.any { t.contains(it) }
                val accept = liveAccept.any { t.contains(it) }
                val now = System.currentTimeMillis()
                if ((reject || accept) && matchedAt == 0L) matchedAt = now
                // "उठाओ" ke baad 1 second tak "स्पीकर" ka intezaar, phir bhi na aaye to bas uthao
                val ready = reject || (accept && (wantsSpeaker(t) || isFinal || now - matchedAt > 1000L))
                if (ready) {
                    handler.post {
                        if (ringing) {
                            DebugLogger.log("CALL", "Suna: $t")
                            if (reject) {
                                rejectCall()
                            } else {
                                if (wantsSpeaker(t)) JarvisEvents.speakerUntil = System.currentTimeMillis() + 20_000L
                                acceptCall()
                            }
                        }
                    }
                    true
                } else {
                    false
                }
            }
        }, { last ->
            DebugLogger.log("CALL", "Live sunna khatam. Aakhri suna: $last")
        })
    }

    // Wav file ki sabse tez awaaz naapta hai. 0 ke aaspaas matlab mic ko kuch mila hi nahi
    private fun peakOf(f: File): Int {
        return try {
            val bytes = f.readBytes()
            var peak = 0
            var i = 44
            while (i + 1 < bytes.size) {
                val v = ((bytes[i + 1].toInt() shl 8) or (bytes[i].toInt() and 0xFF)).toShort().toInt()
                val abs = if (v < 0) -v else v
                if (abs > peak) peak = abs
                i += 2
            }
            peak
        } catch (e: Exception) { -1 }
    }

    private fun listenForDecision(attempt: Int) {
        if (!ringing || attempt > 3) return
        val f = File(context.cacheDir, "call_decision.wav")
        var gotAudio = false
        DebugLogger.log("CALL", "Mic chalu (koshish $attempt), bolo: उठाओ ya काट दो")
        handler.postDelayed({
            if (ringing && !gotAudio) {
                DebugLogger.log("CALL", "8 second ho gaye, abhi tak awaaz poori nahi aayi (jaldi bolo, call kat sakti hai)")
            }
        }, 8000)
        audioRecorder.startRecording(f) {
            gotAudio = true
            if (ringing) {
                DebugLogger.log("CALL", "Awaaz mili: ${f.length()} bytes, tez=${peakOf(f)}")
                if (f.length() < 2000) {
                    listenForDecision(attempt + 1)
                } else {
                    val viaServer = {
                        apiClient.transcribe(f) { text ->
                            if (ringing) handleDecision(text ?: "", attempt)
                        }
                    }
                    if (localRecognizer.isReady()) {
                        // Phone ke andar hi suno (turant, server ke bina)
                        localRecognizer.recognize(trimSilence(f)) { local ->
                            if (ringing) {
                                DebugLogger.log("CALL", "Phone ne suna: $local")
                                if (local.isBlank()) viaServer() else handleDecision(local, attempt)
                            }
                        }
                    } else {
                        DebugLogger.log("CALL", "Offline engine taiyar nahi, server se sun raha hoon")
                        viaServer()
                    }
                }
            }
        }
    }

    private fun handleDecision(text: String, attempt: Int) {
        val t = text.lowercase()
        DebugLogger.log("CALL", "Suna: $t")
        val reject = listOf("मत", "काट", "कट", "cut", "reject", "नहीं", "नही", "मना", "decline", "disconnect", "हटा")
        val accept = listOf("उठा", "हाँ", "हां", "रिसीव", "receive", "answer", "ले लो", "बात", "yes", "जी", "ओके", "okay")
        when {
            reject.any { t.contains(it) } -> rejectCall()
            accept.any { t.contains(it) } -> {
                if (wantsSpeaker(t)) JarvisEvents.speakerUntil = System.currentTimeMillis() + 20_000L
                acceptCall()
            }
            else -> listenForDecision(attempt + 1)
        }
    }

    @SuppressLint("MissingPermission")
    private fun acceptCall() {
        handledByUs = true
        try {
            val tm = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                acceptedByUs = true
                tm.acceptRingingCall()
                DebugLogger.log("CALL", "acceptRingingCall chala diya (jud gayi ya nahi, ye aage dikhega)")
                ensureAnswered()
            }
        } catch (e: Exception) {
            DebugLogger.log("CALL", "Call uthane ki permission nahi: ${e.message}")
            speaker.speak("सर, फ़ोन उठाने की अनुमति नहीं है।")
        }
    }

    @SuppressLint("MissingPermission")
    private fun rejectCall() {
        handledByUs = true
        try {
            val tm = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                tm.endCall()
                DebugLogger.log("CALL", "endCall chala diya")
                ensureRejected()
            } else {
                speaker.speak("सर, इस फ़ोन पर मैं कॉल नहीं काट सकता।")
            }
        } catch (e: Exception) {
            DebugLogger.log("CALL", "Call katne ki permission nahi: ${e.message}")
            speaker.speak("सर, कॉल काटने की अनुमति नहीं है।")
        }
    }

    // Naye Android (12+) mein setCommunicationDevice, purane mein isSpeakerphoneOn. Teen baar koshish
    private fun enableSpeaker(attempt: Int) {
        if (!inCall || attempt > 14 || speakerClicked) return
        speakerTouched = true
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val dev = am.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (dev != null) {
                    val r = am.setCommunicationDevice(dev)
                    DebugLogger.log("CALL", "setCommunicationDevice=$r")
                } else {
                    DebugLogger.log("CALL", "Speaker device list mein nahi mila")
                }
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            }
            @Suppress("DEPRECATION")
            val on = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || am.isSpeakerphoneOn
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn
            }
            DebugLogger.log("CALL", "Speaker koshish $attempt: " + if (on) "ON" else "abhi nahi")
            if (!on) {
                // Android seedha speaker na lagane de to call screen ka Speaker button Accessibility se dabate hain.
                // Screen der se aaye to agli koshish mein dobara (kamyab hone par ruk jata hai)
                if (attempt >= 1 && !speakerClicked) {
                    val svc = JarvisAccessibilityService.instance
                    if (svc == null) {
                        DebugLogger.log("CALL", "Accessibility chalu nahi hai, speaker haath se dabana padega")
                        speakerClicked = true
                    } else if (svc.clickSpeaker()) {
                        speakerClicked = true
                    }
                }
                handler.postDelayed({ enableSpeaker(attempt + 1) }, 1500)
            }
        } catch (e: Exception) {
            DebugLogger.log("CALL", "Speaker nahi laga: ${e.message}")
            handler.postDelayed({ enableSpeaker(attempt + 1) }, 1500)
        }
    }

    private fun restoreSpeaker() {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            }
        } catch (_: Exception) {}
    }

    // Kuch phone (Realme, Oppo) seedha call uthane ko ignore karte hain.
    // Tab: 1) call ki notification ka Answer button, 2) headset ka button
    private fun ensureAnswered() {
        handler.postDelayed({
            if (ringing && !inCall) {
                DebugLogger.log("CALL", "Call abhi tak nahi uthi. Notification ka Answer button try kar raha hoon")
                val ok = JarvisNotificationListener.instance?.triggerCallAction(true) ?: false
                if (!ok) DebugLogger.log("CALL", "Notification access nahi hai ya Answer button nahi mila")
            }
        }, 1500)
        handler.postDelayed({
            if (ringing && !inCall) {
                DebugLogger.log("CALL", "Ab headset ka button daba raha hoon")
                pressHeadsetHook()
            }
        }, 3200)
    }

    private fun ensureRejected() {
        handler.postDelayed({
            if (ringing && !inCall) {
                val ok = JarvisNotificationListener.instance?.triggerCallAction(false) ?: false
                DebugLogger.log("CALL", if (ok) "Notification ka Decline button dabaya" else "Call kaatne ka doosra tareeka nahi chala")
            }
        }, 1500)
    }

    private fun pressHeadsetHook() {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HEADSETHOOK))
        } catch (_: Exception) {}
    }

    // "स्पीकर" bola gaya ya nahi (galat suna ho tab bhi pakadta hai)
    private fun wantsSpeaker(text: String): Boolean {
        val t = text.lowercase()
        if (t.contains("speaker") || t.contains("स्पीकर") || t.contains("स्पिकर") || t.contains("लाउड")) return true
        // Offline engine "स्पीकर" ko kabhi "एसपी" suna deta hai; "...पर डालो" bhi speaker ka matlab hai
        if (t.contains("एसपी") || t.contains("डालो") || t.contains("डाल दो")) return true
        return t.split(" ").any { it.length >= 4 && fuzzyRatio(it, "स्पीकर") >= 0.7 }
    }

    // Shuru ki khamoshi hata deta hai, taaki phone jaldi samajh sake
    private fun trimSilence(f: File): File {
        return try {
            val b = f.readBytes()
            var first = -1
            var i = 44
            while (i + 1 < b.size) {
                val v = ((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xFF)).toShort().toInt()
                if (v > 1500 || v < -1500) {
                    first = i
                    break
                }
                i += 2
            }
            if (first < 0) return f
            var start = first - 9600          // bolne se 0.3 second pehle se rakhte hain
            if (start < 44) start = 44
            if ((start - 44) % 2 != 0) start--
            val out = File(context.cacheDir, "call_decision_trim.wav")
            out.outputStream().use { o ->
                o.write(b, 0, 44)
                o.write(b, start, b.size - start)
            }
            out
        } catch (e: Exception) {
            f
        }
    }
}
