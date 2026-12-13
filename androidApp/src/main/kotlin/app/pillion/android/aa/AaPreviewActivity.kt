package app.pillion.android.aa

import android.app.Activity
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.pillion.aa.AaKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Dev-only: run the Android Auto head unit on the phone itself, rendered into a 640x360-shaped box,
 * with buttons standing in for the bike's joystick. Tests the whole AA stack without the bike:
 *
 *   adb shell am start -n app.pillion/app.pillion.android.aa.AaPreviewActivity
 *
 * Start Android Auto's head unit server first (AA settings → tap Version 10× → ⋮ → Start head unit server).
 */
class AaPreviewActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var surface: Surface? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AndroidAuto.init(this)

        val status = TextView(this).apply { setPadding(24, 24, 24, 12) }
        val texture = TextureView(this)
        val box = object : FrameLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val w = MeasureSpec.getSize(widthMeasureSpec)
                val h = w * DASH_H / DASH_W
                super.onMeasure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
                )
            }
        }.apply {
            setBackgroundColor(Color.BLACK)
            addView(texture, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }

        fun button(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { action() }
        }
        fun row(vararg views: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            views.forEach { addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(row(button("▲ (rotary −)") { AndroidAuto.rotate(-1) }, button("▼ (rotary +)") { AndroidAuto.rotate(+1) }))
            addView(row(button("◀") { AndroidAuto.key(AaKey.DPAD_LEFT) }, button("OK") { AndroidAuto.key(AaKey.DPAD_CENTER) }, button("▶") { AndroidAuto.key(AaKey.DPAD_RIGHT) }))
            addView(row(button("Back") { AndroidAuto.key(AaKey.BACK) }, button("Home") { AndroidAuto.key(AaKey.HOME) }))
        }
        setContentView(root)

        scope.launch { AndroidAuto.link(this@AaPreviewActivity).status.collect { status.text = "Android Auto: $it" } }

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                val s = Surface(st)
                surface = s
                val video = AndroidAuto.attach(this@AaPreviewActivity, s, DASH_W, DASH_H) ?: return
                st.setDefaultBufferSize(video.width, video.height)
                AndroidAutoDisplay.cropMargins(texture, video, width, height)
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                surface?.let { AndroidAuto.detach(it); it.release() }
                surface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    override fun onDestroy() {
        scope.cancel()
        surface?.let { AndroidAuto.detach(it) }
        super.onDestroy()
    }

    private companion object {
        const val DASH_W = 640
        const val DASH_H = 360
    }
}
