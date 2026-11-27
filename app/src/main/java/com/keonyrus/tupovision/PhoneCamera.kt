package com.keonyrus.tupovision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.util.concurrent.Executors

/** Feeds the phone's back camera into [Frames] at about one picture per second. */
object PhoneCamera {
  private val executor = Executors.newSingleThreadExecutor()
  private val main = Handler(Looper.getMainLooper())
  private var provider: ProcessCameraProvider? = null
  private var owner: Owner? = null
  @Volatile private var lastMs = 0L

  private class Owner : LifecycleOwner {
    val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle
      get() = registry
  }

  fun start(context: Context, onError: (String) -> Unit) {
    val future = ProcessCameraProvider.getInstance(context)
    future.addListener(
        {
          try {
            val cameraProvider = future.get()
            val analysis =
                ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(1920, 1080),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                ),
                            )
                            .build(),
                    )
                    .build()
            analysis.setAnalyzer(executor) { image -> handle(image) }
            val created = Owner()
            created.registry.currentState = Lifecycle.State.RESUMED
            cameraProvider.unbindAll()
            cameraProvider.bindToLifecycle(created, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
            provider = cameraProvider
            owner = created
          } catch (e: Exception) {
            onError(e.message ?: "could not open the camera")
          }
        },
        ContextCompat.getMainExecutor(context),
    )
  }

  fun stop() {
    main.post {
      runCatching { provider?.unbindAll() }
      owner?.registry?.currentState = Lifecycle.State.DESTROYED
      owner = null
      provider = null
    }
  }

  private fun handle(image: ImageProxy) {
    try {
      val now = System.currentTimeMillis()
      if (now - lastMs < 800) return
      lastMs = now
      var bitmap = image.toBitmap()
      val rotation = image.imageInfo.rotationDegrees
      if (rotation != 0) {
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        bitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
      }
      Frames.bitmapToJpeg(bitmap)?.let { Frames.offerJpeg(it) }
    } catch (e: Exception) {
      // A bad frame is skipped; the next one replaces it.
    } finally {
      image.close()
    }
  }
}
