package chromahub.rhythm.app.infrastructure.audio

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Keeps Samsung's Dolby Atmos effect on the neutral "Game1" DAX profile (id 6) while a Dolby
 * (E-AC-3 / JOC / AC-4) track is playing, so the virtualizer/binauralizer stays on but nothing else
 * (IEQ, dialog enhancer, volume leveler, graphic EQ, bass enhancer) colours the sound.
 *
 * Profile ids come from the device DAX XML: 0 Dynamic, 4 Game, 5 Off, 6 Game1, 7 Game2.
 *
 * How: Sound Alive itself drives the effect through the framework class
 * `android.media.audiofx.SemDolbyAudioEffect` (setProfileEnabled / setProfile / getProfile), created
 * on the Dolby audio-processing effect type with session -3. The `g_effect_dolby_profile`
 * AudioManager key used before is ignored by the system for ordinary apps (verified with logcat),
 * so this class opens its own instance of that effect with a higher priority than Sound Alive's (0)
 * and sets the profile directly. The class is hidden API, hence reflection + HiddenApiBypass.
 *
 * The system resets the profile whenever the Dolby decoder is (re)created, so it is re-asserted
 * while playing. Everything is logged with tag [TAG].
 */
@UnstableApi
class DolbyProfileController(@Suppress("UNUSED_PARAMETER") context: Context) {

    companion object {
        private const val TAG = "DolbyProfile"
        const val PROFILE_GAME1 = 6
        private const val FALLBACK_PROFILE = 0 // Dynamic, what Sound Alive uses by default
        private const val EFFECT_PRIORITY = 1   // Sound Alive uses 0
        private const val EFFECT_SESSION = -3   // same as Sound Alive
        private const val POLL_MS = 1500L
        private val BURST_MS = longArrayOf(150L, 500L, 1200L)
        private const val CLASS_NAME = "android.media.audiofx.SemDolbyAudioEffect"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val supported = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

    private var engaged = false
    private var playing = false
    private var effect: Any? = null
    private var effectClass: Class<*>? = null
    private var previousProfile: Int = FALLBACK_PROFILE
    private var openFailed = false
    private var lastLogged: String? = null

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
        engaged = true
        if (playing) startAsserting()
    }

    private fun disengage() {
        handler.removeCallbacksAndMessages(null)
        val wasEngaged = engaged
        engaged = false
        lastLogged = null
        openFailed = false
        val e = effect
        val c = effectClass
        effect = null
        if (e != null && c != null) {
            runCatching { c.getMethod("setProfile", Int::class.javaPrimitiveType).invoke(e, previousProfile) }
                .onFailure { Log.w(TAG, "Restore profile failed: ${it.cause ?: it}") }
            runCatching { c.getMethod("release").invoke(e) }
                .onFailure { Log.w(TAG, "Effect release failed: ${it.cause ?: it}") }
            Log.i(TAG, "Left Dolby track, restored profile=$previousProfile and released effect")
        } else if (wasEngaged) {
            Log.i(TAG, "Left Dolby track (effect was never opened)")
        }
    }

    private fun startAsserting() {
        handler.removeCallbacksAndMessages(null)
        assertProfile()
        BURST_MS.forEach { handler.postDelayed({ if (engaged) assertProfile() }, it) }
        handler.postDelayed(pollRunnable, POLL_MS)
    }

    private fun open(): Any? {
        if (openFailed) return null
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                HiddenApiBypass.addHiddenApiExemptions("Landroid/media/audiofx/")
            }
            val c = Class.forName(CLASS_NAME)
            val type = c.getField("EFFECT_TYPE_DOLBY_AUDIO_PROCESSING").get(null)
            val ctor = c.constructors.first { it.parameterTypes.size == 3 }
            val inst = ctor.newInstance(type, EFFECT_PRIORITY, EFFECT_SESSION)
            effectClass = c
            effect = inst
            previousProfile = (c.getMethod("getProfile").invoke(inst) as? Int)
                ?.takeIf { it != PROFILE_GAME1 && it >= 0 } ?: FALLBACK_PROFILE
            Log.i(TAG, "Opened $CLASS_NAME (priority=$EFFECT_PRIORITY), current profile=$previousProfile")
            inst
        } catch (t: Throwable) {
            openFailed = true
            Log.e(TAG, "Could not open $CLASS_NAME: ${t.cause ?: t}")
            null
        }
    }

    private var probed = false

    private fun step(name: String, block: () -> Any?): Any? = try {
        block()
    } catch (t: Throwable) {
        val root = t.cause ?: t
        Log.w(TAG, "$name FAILED: $root | ${root.stackTrace.take(4).joinToString(" <- ")}")
        null
    }

    private fun assertProfile() {
        val e = effect ?: open() ?: return
        val c = effectClass ?: return
        if (!probed) {
            probed = true
            step("hasControl") { c.getMethod("hasControl").invoke(e) }?.let { Log.i(TAG, "hasControl=$it") }
            step("getEnabled") { c.getMethod("getEnabled").invoke(e) }?.let { Log.i(TAG, "enabled=$it") }
            step("setEnabled(true)") { c.getMethod("setEnabled", Boolean::class.javaPrimitiveType).invoke(e, true) }
            step("setProfileEnabled(true)") { c.getMethod("setProfileEnabled", Boolean::class.javaPrimitiveType).invoke(e, true) }
            for (id in intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9)) {
                val r = step("setProfile($id)") { c.getMethod("setProfile", Int::class.javaPrimitiveType).invoke(e, id) }
                val g = step("getProfile") { c.getMethod("getProfile").invoke(e) }
                Log.i(TAG, "probe id=$id ok=${r != null || true} now=$g")
            }
        }
        val before = step("getProfile") { c.getMethod("getProfile").invoke(e) } as? Int
        if (before == PROFILE_GAME1) return
        step("setProfileEnabled(true)") { c.getMethod("setProfileEnabled", Boolean::class.javaPrimitiveType).invoke(e, true) }
        step("setProfile($PROFILE_GAME1)") { c.getMethod("setProfile", Int::class.javaPrimitiveType).invoke(e, PROFILE_GAME1) }
        val after = step("getProfile") { c.getMethod("getProfile").invoke(e) } as? Int
        val state = "before=$before after=$after wanted=$PROFILE_GAME1"
        if (state != lastLogged) {
            lastLogged = state
            Log.i(TAG, "setProfile($PROFILE_GAME1): $state")
        }
    }
}
