package app.pillion.android.aa

import android.content.Context
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.Display
import android.view.Surface
import android.view.TextureView
import app.pillion.aa.AaVideoConfig
import app.pillion.core.Logger
import com.smartdevicelink.streaming.video.SdlRemoteDisplay

/**
 * The dash content for Android Auto mode: an SdlRemoteDisplay (SDL encodes whatever it shows to H.264
 * for the head unit) holding a TextureView that the Android Auto decoder renders into. No
 * MediaProjection — so it keeps running with the phone's screen off.
 */
class AndroidAutoDisplay(context: Context, display: Display) : SdlRemoteDisplay(context, display) {

    private var surface: Surface? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val texture = TextureView(context)
        setContentView(texture)
        val size = Point().also { display.getSize(it) }

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                val s = Surface(st)
                surface = s
                val video = AndroidAuto.attach(context, s, size.x, size.y)
                if (video == null) {
                    Logger.d("aa display: Android Auto unavailable — dash stays blank")
                    return
                }
                st.setDefaultBufferSize(video.width, video.height)
                cropMargins(texture, video, width, height)
                Logger.d("aa display: dash ${size.x}x${size.y}, view ${width}x$height")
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

    override fun onStop() {
        surface?.let { AndroidAuto.detach(it) }
        super.onStop()
    }

    override fun onViewResized(width: Int, height: Int) {
        Logger.d("aa display: dash video surface ${width}x$height")
    }

    companion object {
        /**
         * TextureView stretches the whole buffer onto the view; scale it up around the centre so only
         * Android Auto's UI area (the buffer minus its margins) fills the view.
         */
        fun cropMargins(view: TextureView, video: AaVideoConfig, viewW: Int, viewH: Int) {
            val sx = video.width.toFloat() / video.contentWidth
            val sy = video.height.toFloat() / video.contentHeight
            view.setTransform(Matrix().apply { setScale(sx, sy, viewW / 2f, viewH / 2f) })
        }
    }
}
