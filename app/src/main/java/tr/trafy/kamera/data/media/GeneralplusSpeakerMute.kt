package tr.trafy.kamera.data.media

import android.content.Context
import android.util.Log
import tr.trafy.kamera.data.generalplus.GeneralplusProtocol

/**
 * Keeps the Trafy Uno's own speaker quiet while the app plays one of its
 * recordings. The camera plays the clip's sound through its speaker as well as
 * streaming it, so once the phone played the sound too (report #46) it came
 * from both, out of step. Speaker Volume (menu setting 8) at Mute silences only
 * the camera: the RTP audio keeps flowing (checked on the office Uno, 2026-12-16).
 *
 * The level the user chose is saved before muting, so it survives the app
 * being killed mid-clip. It goes back when the clip closes or, failing that, at
 * the next listing. Setting the speaker level by hand drops the saved level.
 * Mirrored in iOS `GpSpeakerMute.swift`.
 */
class GeneralplusSpeakerMute(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** In the playback session, before StartPlayback. Best-effort. */
    fun mute(sendPacket: (ByteArray) -> Unit, receive: (Byte) -> GeneralplusProtocol.Response?) {
        val saved = savedLevel()
        val level = saved ?: readLevel(sendPacket, receive) ?: return
        if (level == MUTE) return
        // Save first: if the app dies after the write, the level isn't lost.
        if (saved == null) prefs.edit().putInt(KEY_LEVEL, level).commit()
        if (write(sendPacket, receive, MUTE)) {
            Log.i(TAG, "Camera speaker muted for playback (was $level)")
        } else if (saved == null) {
            forget()
        }
    }

    /** In a session after the clip, or the next listing. Best-effort. */
    fun restore(sendPacket: (ByteArray) -> Unit, receive: (Byte) -> GeneralplusProtocol.Response?) {
        val level = savedLevel() ?: return
        if (write(sendPacket, receive, level)) {
            forget()
            Log.i(TAG, "Camera speaker restored to $level")
        }
    }

    /** The user set the speaker level by hand: theirs wins. */
    fun forget() {
        prefs.edit().remove(KEY_LEVEL).commit()
    }

    private fun savedLevel(): Int? =
        if (prefs.contains(KEY_LEVEL)) prefs.getInt(KEY_LEVEL, MUTE) else null

    private fun readLevel(
        sendPacket: (ByteArray) -> Unit,
        receive: (Byte) -> GeneralplusProtocol.Response?,
    ): Int? {
        sendPacket(GeneralplusProtocol.buildGetParameter(0, SETTING_ID))
        val resp = receive(GeneralplusProtocol.CMD_MENU_GET_PARAMETER)
        if (resp == null || !resp.isAck || resp.data.isEmpty()) {
            Log.w(TAG, "Speaker volume unreadable — leaving the camera speaker alone")
            return null
        }
        return resp.data[0].toInt() and 0xFF
    }

    private fun write(
        sendPacket: (ByteArray) -> Unit,
        receive: (Byte) -> GeneralplusProtocol.Response?,
        level: Int,
    ): Boolean {
        sendPacket(GeneralplusProtocol.buildSetParameter(0, SETTING_ID, level))
        val ok = receive(GeneralplusProtocol.CMD_MENU_SET_PARAMETER)?.isAck == true
        if (!ok) Log.w(TAG, "Speaker volume $level not applied")
        return ok
    }

    companion object {
        private const val TAG = "Trafy.GPSpeaker"
        /** Menu setting 8, Speaker Volume: 0 = Mute, 1 = Low, 2 = Medium, 3 = High. */
        const val SETTING_ID = 8
        private const val MUTE = 0
        private const val PREFS_NAME = "gp_speaker_mute"
        private const val KEY_LEVEL = "saved_level"
    }
}
