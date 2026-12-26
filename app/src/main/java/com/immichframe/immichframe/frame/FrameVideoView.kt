package com.immichframe.immichframe.frame

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.util.Log
import android.view.Surface
import android.view.TextureView

/**
 * MediaPlayer on a TextureView. Unlike VideoView (a SurfaceView), it fades with the slide
 * transition and can crop to fill the screen like the web client's object-cover.
 */
@SuppressLint("ViewConstructor")
class FrameVideoView(
    context: Context,
    private val uri: Uri,
    private val headers: Map<String, String>,
    private val listener: Listener,
) : TextureView(context), TextureView.SurfaceTextureListener {

    interface Listener {
        fun onPrepared(durationMs: Long)
        fun onRenderingStarted()
        fun onEnded()
    }

    var fill: Boolean = false
        set(value) {
            field = value; applyTransform()
        }
    var audio: Boolean = false
        set(value) {
            field = value; player?.let { val v = if (value) 1f else 0f; it.setVolume(v, v) }
        }
    var paused: Boolean = false
        set(value) {
            field = value
            val p = player ?: return
            if (!prepared) return
            if (value && p.isPlaying) p.pause() else if (!value && !p.isPlaying && !ended) p.start()
        }

    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var prepared = false
    private var ended = false
    private var videoW = 0
    private var videoH = 0

    init {
        surfaceTextureListener = this
        isOpaque = false
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        surface = Surface(texture)
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setDataSource(context, uri, headers)
            mp.setSurface(surface)
            mp.setOnPreparedListener {
                prepared = true
                val v = if (audio) 1f else 0f
                it.setVolume(v, v)
                listener.onPrepared(it.duration.toLong())
                if (!paused) it.start()
            }
            mp.setOnVideoSizeChangedListener { _, w, h ->
                videoW = w; videoH = h; applyTransform()
            }
            mp.setOnInfoListener { _, what, _ ->
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) listener.onRenderingStarted()
                false
            }
            mp.setOnCompletionListener {
                ended = true
                listener.onEnded()
            }
            mp.setOnErrorListener { _, what, extra ->
                Log.w("FrameVideoView", "Playback error what=$what extra=$extra")
                ended = true
                listener.onEnded()
                true
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            Log.w("FrameVideoView", "Could not start video", e)
            ended = true
            listener.onEnded()
        }
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        applyTransform()
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        release()
        return true
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }

    fun release() {
        player?.let {
            try {
                it.reset()
                it.release()
            } catch (_: Exception) {
            }
        }
        player = null
        surface?.release()
        surface = null
    }

    /** Extra quarter turn for clips whose file lost its rotation (see FrameController). */
    var extraRotation: Int = 0
        set(value) {
            field = value; applyTransform()
        }

    /**
     * TextureView stretches the frames to its bounds; scale them back to the video's aspect,
     * cover or contain, and add the extra rotation when it applies. The player reports the size
     * with the file's own rotation already applied (NuPlayer swaps it for 90/270).
     */
    private fun applyTransform() {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (videoW <= 0 || videoH <= 0 || vw <= 0 || vh <= 0) return
        var shownW = videoW.toFloat()
        var shownH = videoH.toFloat()
        // Only turn a clip that is stored landscape; a portrait-shaped one is already upright
        val extra = if (extraRotation % 180 != 0 && shownW > shownH) extraRotation else 0
        if (extra != 0) {
            val t = shownW; shownW = shownH; shownH = t
        }
        val aspect = shownW / shownH
        val viewAspect = vw / vh
        val (fw, fh) = if (fill == (aspect > viewAspect)) {
            // Fit height: contain a tall clip, or cover with a wide one
            vh * aspect to vh
        } else {
            vw to vw / aspect
        }
        val m = Matrix()
        val cx = vw / 2f
        val cy = vh / 2f
        if (extra != 0) {
            // Size the unrotated rect so it lands at fw x fh once turned a quarter
            m.setScale(fh / vw, fw / vh, cx, cy)
            m.postRotate(extra.toFloat(), cx, cy)
        } else {
            m.setScale(fw / vw, fh / vh, cx, cy)
        }
        setTransform(m)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyTransform()
    }
}
