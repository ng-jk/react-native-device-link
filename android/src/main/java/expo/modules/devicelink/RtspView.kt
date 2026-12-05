package expo.modules.devicelink

import android.annotation.SuppressLint
import android.content.Context
import android.view.ViewGroup
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.ui.PlayerView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView

/** Native RTSP player (H.264/H.265 over RTP). Frames are decoded and drawn natively. */
@SuppressLint("UnsafeOptInUsageError", "ViewConstructor")
class RtspView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true

  var url: String? = null
  var forceTcp: Boolean = true

  private val onPlayerError by EventDispatcher()
  private var appliedUrl: String? = null
  private var appliedForceTcp: Boolean? = null
  private var player: ExoPlayer? = null

  private val playerView = PlayerView(context).apply {
    useController = false
    layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
  }

  init {
    addView(playerView)
  }

  fun applySource() {
    if (url == appliedUrl && forceTcp == appliedForceTcp) return
    appliedUrl = url
    appliedForceTcp = forceTcp
    release()
    val source = url ?: return

    val exo = ExoPlayer.Builder(context).build()
    exo.setMediaSource(
      RtspMediaSource.Factory()
        .setForceUseRtpTcp(forceTcp)
        .createMediaSource(MediaItem.fromUri(source))
    )
    exo.addListener(object : Player.Listener {
      override fun onPlayerError(error: PlaybackException) {
        onPlayerError(mapOf("message" to (error.message ?: error.errorCodeName)))
      }
    })
    exo.playWhenReady = true
    exo.prepare()
    playerView.player = exo
    player = exo
  }

  fun release() {
    playerView.player = null
    player?.release()
    player = null
  }
}
