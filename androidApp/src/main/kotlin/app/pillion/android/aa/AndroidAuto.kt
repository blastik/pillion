package app.pillion.android.aa

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.view.Surface
import app.pillion.aa.AaIdentity
import app.pillion.aa.AaKey
import app.pillion.aa.AaVideoConfig
import app.pillion.core.AndroidAutoLink
import app.pillion.core.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide owner of the Android Auto head-unit session: the user's settings, the live session (at
 * most one, tied to a rendering surface), bike-button routing, and day/night tracking.
 *
 * A surface owner — the SDL [AndroidAutoDisplay] on the dash, or [AaPreviewActivity] on the phone —
 * calls [attach] when its surface is ready and [detach] when it goes away.
 */
object AndroidAuto {
    private const val PREFS = "pillion.androidauto"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_DPI = "dpi"

    private lateinit var appContext: Context
    private val _enabled = MutableStateFlow(false)
    private val _density = MutableStateFlow(AndroidAutoLink.DEFAULT_DPI)
    private val _status = MutableStateFlow("Off")

    @Volatile private var session: AaHeadUnitSession? = null
    @Volatile private var surface: Surface? = null

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _enabled.value = prefs.getBoolean(KEY_ENABLED, false)
        _density.value = AndroidAutoLink.snapDpi(prefs.getInt(KEY_DPI, AndroidAutoLink.DEFAULT_DPI))
        _status.value = if (AaCredentials.isInstalled(appContext)) "Not running" else NO_CERT
        appContext.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                session?.setNight(isNight(newConfig))
            }

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() {}
        })
    }

    /** The settings/status facade the shared Compose UI sees. */
    fun link(context: Context): AndroidAutoLink {
        init(context)
        return Link
    }

    /** Android Auto mode is selected AND usable in this build. */
    val enabled: Boolean
        get() = _enabled.value && ::appContext.isInitialized && AaCredentials.isInstalled(appContext)

    val isProjecting: Boolean get() = session?.isProjecting == true

    /**
     * Start a session rendering into [target], sized for a dash of [dashWidth]x[dashHeight] (the UI
     * area is shaped to that aspect ratio). Replaces any previous session.
     */
    @Synchronized
    fun attach(context: Context, target: Surface, dashWidth: Int, dashHeight: Int): AaVideoConfig? {
        init(context)
        detach()
        val creds = AaCredentials.load(appContext)
        if (creds == null) {
            _status.value = NO_CERT
            return null
        }
        val video = AaVideoConfig.forDash(dashWidth, dashHeight, _density.value)
        Logger.d("aa: attaching surface for ${dashWidth}x$dashHeight → AA ${video.width}x${video.height} margins ${video.marginWidth}x${video.marginHeight} @${video.density}dpi")
        val s = AaHeadUnitSession(
            ssl = creds.sslContext(),
            surface = target,
            video = video,
            identity = AaIdentity(),
            listener = object : AaHeadUnitSession.Listener {
                override fun onPhase(phase: AaHeadUnitSession.Phase, detail: String) {
                    _status.value = detail
                }
            },
            initialNight = isNight(appContext.resources.configuration),
        )
        surface = target
        session = s
        s.start()
        return video
    }

    /** Stop the session (if [target] is given, only if it's still the one rendering there). */
    @Synchronized
    fun detach(target: Surface? = null) {
        if (target != null && target !== surface) return
        session?.stop()
        session = null
        surface = null
        if (::appContext.isInitialized && AaCredentials.isInstalled(appContext)) _status.value = "Not running"
    }

    /**
     * Route an SDL bike button (Tracer joystick names) to Android Auto. Up/down turn the "rotary" so
     * focus walks through lists; left/right move between panes; OK selects; the back key is BACK on a
     * short press and HOME on a long one. Returns false when no session is projecting.
     */
    fun bikeButton(name: String?, long: Boolean): Boolean {
        val s = session
        if (s == null || !s.isProjecting) {
            if (s != null) Logger.d("aa: bike button $name ignored — Android Auto not projecting (${s.phase})")
            return false
        }
        when (name) {
            // Joystick names vary by dash firmware. Tracer 9 GT (2026, verified on the bike) sends presets:
            // PRESET_4 up, PRESET_5 down, PRESET_2 left, PRESET_3 right, PRESET_1 press, PRESET_0 the
            // other button. PRESET_6 (hold) is the dash's own "leave the cast screen" — never mapped.
            // Other dashes may use media-style (TUNE*/SEEK*/OK) or navigation (NAV_*) names.
            "PRESET_4", "TUNEUP", "NAV_PAN_UP", "NAV_ZOOM_IN" -> s.rotate(-1)
            "PRESET_5", "TUNEDOWN", "NAV_PAN_DOWN", "NAV_ZOOM_OUT" -> s.rotate(+1)
            "PRESET_2", "SEEKLEFT", "NAV_PAN_LEFT" -> s.key(AaKey.DPAD_LEFT)
            "PRESET_3", "SEEKRIGHT", "NAV_PAN_RIGHT" -> s.key(AaKey.DPAD_RIGHT)
            "PRESET_1", "OK", "NAV_CENTER_LOCATION" -> s.key(AaKey.DPAD_CENTER, longPress = long)
            "PRESET_0", "CUSTOM_BUTTON", "SEARCH" -> s.key(if (long) AaKey.HOME else AaKey.BACK)
            else -> {
                Logger.d("aa: bike button $name has no Android Auto mapping")
                return false
            }
        }
        Logger.d("aa: bike button $name${if (long) " (long)" else ""} → Android Auto")
        return true
    }

    /** Direct input for the on-phone preview's buttons. */
    fun key(code: Int) = session?.key(code)
    fun rotate(delta: Int) = session?.rotate(delta)

    private fun isNight(c: Configuration) =
        (c.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private const val NO_CERT = "Unavailable: this build has no Android Auto head-unit certificate"

    private object Link : AndroidAutoLink {
        override val available: Boolean get() = AaCredentials.isInstalled(appContext)
        override val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
        override val density: StateFlow<Int> = _density.asStateFlow()
        override val status: StateFlow<String> = _status.asStateFlow()

        override fun setEnabled(enabled: Boolean) {
            _enabled.value = enabled
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
        }

        override fun setDensity(dpi: Int) {
            val v = AndroidAutoLink.snapDpi(dpi)
            _density.value = v
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_DPI, v).apply()
        }
    }
}
