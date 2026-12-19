package dev.tagmacro

import android.app.PendingIntent
import android.content.Intent
import android.nfc.NdefRecord
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Something saved to share from the phone or write to a tag again: a name and the records to send,
 * each with the label shown in the app. Stored in shares.json and included in backups.
 */
class SavedShare(
    val id: String = UUID.randomUUID().toString(),
    var name: String,
    var records: List<PendingRecord>,
) {
    val summary: String get() = records.joinToString { it.label }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("records", JSONArray().apply {
            records.forEach { r ->
                put(JSONObject().apply {
                    put("label", r.label)
                    put("tnf", r.record.tnf.toInt())
                    put("type", b64(r.record.type))
                    put("rid", b64(r.record.id))
                    put("payload", b64(r.record.payload))
                })
            }
        })
    }

    companion object {
        private fun b64(b: ByteArray?): String = Base64.encodeToString(b ?: ByteArray(0), Base64.NO_WRAP)
        private fun unb64(s: String): ByteArray = Base64.decode(s, Base64.NO_WRAP)

        fun fromJson(o: JSONObject): SavedShare {
            val arr = o.optJSONArray("records") ?: JSONArray()
            val list = mutableListOf<PendingRecord>()
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                runCatching {
                    val type = unb64(r.optString("type"))
                    val rid = unb64(r.optString("rid"))
                    val payload = unb64(r.optString("payload"))
                    val rec = NdefRecord(
                        r.optInt("tnf").toShort(),
                        type.takeIf { it.isNotEmpty() }, rid.takeIf { it.isNotEmpty() }, payload.takeIf { it.isNotEmpty() }
                    )
                    list.add(PendingRecord(r.optString("label", "Record"), rec))
                }
            }
            return SavedShare(o.optString("id", UUID.randomUUID().toString()), o.optString("name", "Saved"), list)
        }
    }
}

/** Intents that open MainActivity on a saved item: home screen shortcuts and the tile. */
object ShareIntents {
    const val ACTION_SHARE_SAVED = "dev.tagmacro.SHARE_SAVED"
    const val ACTION_PICK_SHARE = "dev.tagmacro.PICK_SHARE"
    const val EXTRA_SHARE = "share"
}

/**
 * Quick Settings tile "Share from phone": opens TagMacro's saved list ready to pick one. It never
 * starts sharing by itself. Switched off on phones that can't act as a tag (see App).
 */
class ShareTileService : TileService() {
    override fun onStartListening() {
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        val intent = Intent(this, MainActivity::class.java)
            .setAction(ShareIntents.ACTION_PICK_SHARE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val go = {
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(
                    PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                )
            } else {
                @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
                startActivityAndCollapse(intent)
            }
        }
        if (isLocked) unlockAndRun { go() } else go()
    }
}
