package expo.modules.devicelink

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.ImageView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.views.ExpoView
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class CameraPreviewView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  private val image = ImageView(context).apply {
    setBackgroundColor(android.graphics.Color.BLACK)
    scaleType = ImageView.ScaleType.FIT_CENTER
  }
  private val pending = AtomicReference<Bitmap?>(null)
  private val renderScheduled = AtomicBoolean(false)

  init { addView(image) }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    CameraFrameHub.register(this)
  }

  override fun onDetachedFromWindow() {
    CameraFrameHub.unregister(this)
    pending.set(null)
    super.onDetachedFromWindow()
  }

  override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
    image.layout(0, 0, right - left, bottom - top)
  }

  internal fun render(bitmap: Bitmap) {
    pending.set(bitmap)
    if (!renderScheduled.compareAndSet(false, true)) return
    post {
      if (isAttachedToWindow) pending.getAndSet(null)?.let(image::setImageBitmap) else pending.set(null)
      renderScheduled.set(false)
      pending.get()?.let(::render)
    }
  }
}

internal object CameraFrameHub {
  private val views = CopyOnWriteArrayList<WeakReference<CameraPreviewView>>()
  private val latest = AtomicReference<ByteArray?>(null)
  private val decoding = AtomicBoolean(false)
  private val decoder = Executors.newSingleThreadExecutor { task ->
    Thread(task, "DeviceLinkCam-PreviewDecoder").apply { isDaemon = true }
  }

  fun register(view: CameraPreviewView) {
    views.forEach { if (it.get() == null || it.get() === view) views.remove(it) }
    views.add(WeakReference(view))
  }

  fun unregister(view: CameraPreviewView) {
    views.forEach { if (it.get() == null || it.get() === view) views.remove(it) }
  }

  fun publish(jpeg: ByteArray) {
    latest.set(jpeg)
    scheduleDecoder()
  }

  private fun scheduleDecoder() {
    if (!decoding.compareAndSet(false, true)) return
    decoder.execute {
      do {
        val jpeg = latest.getAndSet(null) ?: break
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: continue
        views.forEach { if (it.get() == null) views.remove(it) }
        views.forEach { it.get()?.render(bitmap) }
      } while (latest.get() != null)
      decoding.set(false)
      if (latest.get() != null) scheduleDecoder()
    }
  }
}

