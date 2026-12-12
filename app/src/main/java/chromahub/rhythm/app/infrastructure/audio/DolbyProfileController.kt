package chromahub.rhythm.app.infrastructure.audio

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi

/**
 * Keeps the Samsung Dolby Atmos effect on the neutral "Game1" DAX profile while a Dolby
 * (E-AC-3 / JOC / AC-4) track is playing, so the virtualizer/binauralizer stays on but
 * nothing else (IEQ, dialog enhancer, volume leveler, graphic EQ, bass enhancer) colours the sound.
 *
 * Profile ids come from the device DAX XML: 0 Dynamic, 4 Game, 5 Off, 6 Game1, 7 Game2.
 * Game2 has the virtualizer disabled, so Game1 is the one to use.
 *
 * Samsung's Sound Alive app rewrites `g_effect_dolby_profile` every time the system Dolby codec
 * callback is (re)registered, so the value is re-asserted while playing, not only once.
 *
 * Whether a third-party app is allowed to change these keys is device/firmware dependent.
 * Every attempt and its read-back is logged with tag [TAG] so it can be checked with logcat.
 */
@UnstableApi
class DolbyProfileController(context: Context) {

    companion object {
        private const val TAG = "DolbyProfile"
        const val PROFILE_GAME1 = 6
        private const val KEY_ENABLE = "g_effect_dolby_enable"
        private const val KEY_PROFILE = "g_effect_dolby_profile"
        private const val FALLBACK_ENABLE = 1
        private const val FALLBACK_PROFILE = 0 // Dynamic / Auto, what Sound Alive uses by default
        private const val POLL_MS = 2000L
        private val BURST_MS = longArrayOf(250L, 1000L)

        // DIAGNOSTIC: when true, instead of asserting Game1, step through candidate profile ids
        // (one every PROBE_STEP_MS) and log each, so logcat shows which ids the audio effect
        // actually accepts ("DlbEffectContext: setProfile(profile=N)"). Set to false afterwards.
        private const val PROBE = false
        private const val PROBE_STEP_MS = 3000L
        private val PROBE_IDS = intArrayOf(4, 3, 2, 1, 5, 6, 7, 8, 9, 0)
    }

    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val supported = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

    private var engaged = false
    private var playing = false
    private var previousEnable = FALLBACK_ENABLE
    private var previousProfile = FALLBACK_PROFILE
    private var lastLoggedState: String? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (engaged && playing) {
                assertProfile()
                handler.postDelayed(this, POLL_MS)
            }
        }
    }

    /** Call whenever the selected audio track changes. Pass null when nothing is selected. */
    fun onAudioFormat(format: Format?) {
        if (!supported) return
        if (format != null && isDolby(format)) engage() else disengage()
    }

    /** Call when playWhenReady changes. Re-asserts the profile on resume. */
    fun onPlayingChanged(isPlaying: Boolean) {
        playing = isPlaying
        handler.removeCallbacks(pollRunnable)
        if (engaged && isPlaying) startAsserting()
    }

    fun release() {
        disengage()
    }

    private fun isDolby(format: Format): Boolean {
        val mime = format.sampleMimeType.orEmpty().lowercase()
        val codecs = format.codecs.orEmpty().lowercase()
        return mime.contains("eac3") || mime.contains("ac4") || mime.contains("joc") ||
            codecs.contains("ec-3") || codecs.contains("ec+3") || codecs.contains("ac-4") ||
            codecs.contains("joc")
    }

    private fun engage() {
        if (!engaged) {
            val cur = readState()
            previousEnable = cur.first ?: FALLBACK_ENABLE
            // Never save our own profile as the one to restore (e.g. after a crash mid-track).
            previousProfile = cur.second?.takeIf { it != PROFILE_GAME1 } ?: FALLBACK_PROFILE
            engaged = true
            Log.i(TAG, "Dolby track detected, saved previous enable=$previousEnable profile=$previousProfile")
        }
        if (playing) startAsserting()
    }

    private fun disengage() {
        handler.removeCallbacks(pollRunnable)
        handler.removeCallbacksAndMessages(null)
        if (!engaged) return
        engaged = false
        probed = false
        lastLoggedState = null
        val kv = "$KEY_ENABLE=$previousEnable;$KEY_PROFILE=$previousProfile"
        runCatching { audioManager.setParameters(kv) }
            .onFailure { Log.w(TAG, "Restore failed: $it") }
        Log.i(TAG, "Left Dolby track, restored $kv")
    }

    private var probed = false

    private fun runProbe() {
        if (probed) return
        probed = true
        PROBE_IDS.forEachIndexed { i, id ->
            handler.postDelayed({
                if (!engaged) return@postDelayed
                val kv = "$KEY_ENABLE=1;$KEY_PROFILE=$id"
                runCatching { audioManager.setParameters(kv) }
                    .onFailure { Log.w(TAG, "PROBE setParameters threw: $it") }
                Log.i(TAG, "PROBE step ${i + 1}/${PROBE_IDS.size}: sent $kv")
            }, 2000L + i * PROBE_STEP_MS)
        }
    }

    private fun startAsserting() {
        handler.removeCallbacksAndMessages(null)
        if (PROBE) { runProbe(); return }
        assertProfile()
        BURST_MS.forEach { handler.postDelayed({ if (engaged) assertProfile() }, it) }
        handler.postDelayed(pollRunnable, POLL_MS)
    }

    private fun assertProfile() {
        val (enable, profile) = readState()
        if (enable == 1 && profile == PROFILE_GAME1) return
        val kv = "$KEY_ENABLE=1;$KEY_PROFILE=$PROFILE_GAME1"
        runCatching { audioManager.setParameters(kv) }
            .onFailure { Log.w(TAG, "setParameters threw: $it") }
        val after = readState()
        val state = "before=$enable/$profile after=${after.first}/${after.second}"
        if (state != lastLoggedState) {
            lastLoggedState = state
            Log.i(TAG, "Applied $kv ($state, wanted 1/$PROFILE_GAME1)")
        }
    }

    /** Returns (enable, profile); either is null when the system does not expose it. */
    private fun readState(): Pair<Int?, Int?> {
        val raw = runCatching { audioManager.getParameters("$KEY_ENABLE;$KEY_PROFILE") }
            .getOrNull().orEmpty()
        val map = raw.split(';').mapNotNull {
            val p = it.split('=', limit = 2)
            if (p.size == 2) p[0].trim() to p[1].trim() else null
        }.toMap()
        return map[KEY_ENABLE]?.toIntOrNull() to map[KEY_PROFILE]?.toIntOrNull()
    }
}
