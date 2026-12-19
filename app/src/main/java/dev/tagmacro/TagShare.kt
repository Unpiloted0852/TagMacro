package dev.tagmacro

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
import android.nfc.cardemulation.HostApduService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * "Share from this phone": the phone answers like an NFC Forum Type 4 tag holding one NDEF
 * message, so another phone (Android or iPhone) that taps it reads an ordinary tag.
 *
 * The service is disabled in the manifest and switched on only while the share screen is open
 * ([TagShare.start] / [TagShare.stop]), so the phone never acts as a tag in a pocket and never
 * competes with other apps' card emulation. The tag is read-only: write commands are refused.
 */
class TagEmulator : HostApduService() {
    private enum class File { NONE, CC, NDEF }

    private var selected = File.NONE
    private var appSelected = false

    override fun processCommandApdu(apdu: ByteArray, extras: Bundle?): ByteArray {
        val ndef = TagShare.fileBytes() ?: return SW_NOT_FOUND
        if (apdu.size < 4) return SW_WRONG_LENGTH
        val ins = apdu[1].toInt() and 0xFF
        val p1 = apdu[2].toInt() and 0xFF
        val p2 = apdu[3].toInt() and 0xFF
        return when (ins) {
            0xA4 -> select(apdu, p1)
            0xB0 -> {
                if (!appSelected || selected == File.NONE) return SW_NOT_FOUND
                val file = if (selected == File.CC) ccFile(ndef.size) else ndef
                val offset = (p1 shl 8) or p2
                if (offset > file.size) return SW_WRONG_P1P2
                val le = if (apdu.size > 4) (apdu[4].toInt() and 0xFF).let { if (it == 0) 256 else it } else 256
                val n = minOf(le, file.size - offset, MLE)
                if (selected == File.NDEF && offset + n >= file.size) TagShare.onReadComplete()
                file.copyOfRange(offset, offset + n) + SW_OK
            }
            0xD6 -> SW_SECURITY // UPDATE BINARY: this tag is read-only
            else -> SW_INS_NOT_SUPPORTED
        }
    }

    private fun select(apdu: ByteArray, p1: Int): ByteArray {
        if (apdu.size < 5) return SW_WRONG_LENGTH
        val lc = apdu[4].toInt() and 0xFF
        if (apdu.size < 5 + lc) return SW_WRONG_LENGTH
        val data = apdu.copyOfRange(5, 5 + lc)
        return when {
            p1 == 0x04 && data.contentEquals(AID) -> {
                appSelected = true
                selected = File.NONE
                SW_OK
            }
            p1 == 0x00 && appSelected && data.contentEquals(CC_ID) -> { selected = File.CC; SW_OK }
            p1 == 0x00 && appSelected && data.contentEquals(NDEF_ID) -> { selected = File.NDEF; SW_OK }
            else -> SW_NOT_FOUND
        }
    }

    override fun onDeactivated(reason: Int) {
        appSelected = false
        selected = File.NONE
    }

    companion object {
        /** NFC Forum Type 4 Tag NDEF application. */
        val AID = byteArrayOf(0xD2.toByte(), 0x76, 0x00, 0x00, 0x85.toByte(), 0x01, 0x01)
        private val CC_ID = byteArrayOf(0xE1.toByte(), 0x03)
        private val NDEF_ID = byteArrayOf(0xE1.toByte(), 0x04)
        /** Largest chunk a reader may ask for in one READ BINARY. */
        private const val MLE = 0xF6

        private val SW_OK = byteArrayOf(0x90.toByte(), 0x00)
        private val SW_NOT_FOUND = byteArrayOf(0x6A, 0x82.toByte())
        private val SW_WRONG_LENGTH = byteArrayOf(0x67, 0x00)
        private val SW_WRONG_P1P2 = byteArrayOf(0x6B, 0x00)
        private val SW_SECURITY = byteArrayOf(0x69, 0x82.toByte())
        private val SW_INS_NOT_SUPPORTED = byteArrayOf(0x6D, 0x00)

        /** Capability container: version 2.0, read-only NDEF file E104 sized to the message. */
        private fun ccFile(ndefFileSize: Int): ByteArray = byteArrayOf(
            0x00, 0x0F,                                   // CC length
            0x20,                                         // mapping version 2.0
            (MLE shr 8).toByte(), (MLE and 0xFF).toByte(),// MLe
            0x00, 0xFF.toByte(),                          // MLc (unused: read-only)
            0x04, 0x06,                                   // NDEF file control TLV
            0xE1.toByte(), 0x04,                          // file id
            (ndefFileSize shr 8).toByte(), (ndefFileSize and 0xFF).toByte(),
            0x00,                                         // read access: open
            0xFF.toByte()                                 // write access: none
        )
    }
}

object TagShare {
    /** NDEF file contents (2-byte length + message), or null while not sharing. */
    @Volatile private var file: ByteArray? = null
    @Volatile var onRead: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    private var lastRead = 0L

    fun fileBytes(): ByteArray? = file

    fun isSupported(ctx: Context): Boolean =
        ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION) &&
            NfcAdapter.getDefaultAdapter(ctx) != null

    private fun component(ctx: Context) = ComponentName(ctx, TagEmulator::class.java)

    /** Starts answering as a tag holding [msg]. Call from the share screen while it is in front. */
    fun start(activity: Activity, msg: NdefMessage) {
        val bytes = msg.toByteArray()
        file = byteArrayOf((bytes.size shr 8).toByte(), (bytes.size and 0xFF).toByte()) + bytes
        activity.packageManager.setComponentEnabledSetting(
            component(activity), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP
        )
        val adapter = NfcAdapter.getDefaultAdapter(activity) ?: return
        val ce = runCatching { CardEmulation.getInstance(adapter) }.getOrNull()
        // Prefer this service while sharing. Retried once: the system may not have seen the
        // newly enabled service yet.
        val prefer = Runnable { runCatching { ce?.setPreferredService(activity, component(activity)) } }
        prefer.run()
        main.postDelayed(prefer, 600)
        // Android 15+: stop this phone looking for tags while it pretends to be one, so two
        // phones don't both try to read each other.
        if (Build.VERSION.SDK_INT >= 35) {
            runCatching {
                adapter.setDiscoveryTechnology(activity, NfcAdapter.FLAG_READER_DISABLE, NfcAdapter.FLAG_LISTEN_KEEP)
            }
        }
    }

    fun stop(activity: Activity) {
        file = null
        onRead = null
        main.removeCallbacksAndMessages(null)
        val adapter = NfcAdapter.getDefaultAdapter(activity)
        if (adapter != null) {
            runCatching { CardEmulation.getInstance(adapter).unsetPreferredService(activity) }
            if (Build.VERSION.SDK_INT >= 35) runCatching { adapter.resetDiscoveryTechnology(activity) }
        }
        activity.packageManager.setComponentEnabledSetting(
            component(activity), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP
        )
    }

    /** Called on a binder thread when a reader has fetched the whole message. */
    fun onReadComplete() {
        val now = System.currentTimeMillis()
        if (now - lastRead < 1500) return // the same tap reading twice
        lastRead = now
        main.post { onRead?.invoke() }
    }
}
