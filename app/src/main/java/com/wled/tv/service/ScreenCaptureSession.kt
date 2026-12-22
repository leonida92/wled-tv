package com.wled.tv.service

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import com.wled.tv.engine.AmbientStreamingEngine
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages the low-level Android screen capture pipeline:
 * [MediaProjection], [VirtualDisplay], [ImageReader], dedicated frame-intake and streaming-ticker threads,
 * and Surface frame-rate pacing.
 */
class ScreenCaptureSession(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val engineProvider: () -> AmbientStreamingEngine?,
    private val isScreenActive: () -> Boolean = { true },
    private val onScreenStandbyDetected: () -> Unit = {},
    private val onStopCallback: () -> Unit = {},
    var onTick: ((AmbientStreamingEngine) -> Unit)? = null,
    initialWidth: Int = 320,
    initialHeight: Int = 180,
    initialFps: Int = 60
) {
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var frameIntakeThread: HandlerThread? = null
    private var frameIntakeHandler: Handler? = null
    private var tickerThread: HandlerThread? = null
    private var tickerHandler: Handler? = null

    private val _isCapturing = AtomicBoolean(false)
    val isCapturing: Boolean
        get() = _isCapturing.get()

    var captureWidth: Int = initialWidth
        private set

    var captureHeight: Int = initialHeight
        private set

    @Volatile
    private var targetFps: Int = initialFps

    private val streamingTickerRunnable = object : Runnable {
        override fun run() {
            if (!_isCapturing.get()) return

            if (!isScreenActive()) {
                onScreenStandbyDetected()
                tickerHandler?.postDelayed(this, 1000L)
                return
            }

            val currentEngine = engineProvider()
            if (currentEngine == null) {
                tickerHandler?.postDelayed(this, 16L)
                return
            }

            val delayMs = currentEngine.tickStreaming()
            try {
                onTick?.invoke(currentEngine)
            } catch (e: Exception) {
                Log.e(TAG, "Error in onTick callback", e)
            }

            tickerHandler?.postDelayed(this, delayMs)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.w(TAG, "MediaProjection stopped by system")
            onStopCallback()
        }
    }

    /**
     * Initializes the dedicated frame-intake thread, streaming-ticker thread, image reader,
     * virtual display, and begins the streaming cadence loop.
     */
    fun start(width: Int = captureWidth, height: Int = captureHeight) {
        if (_isCapturing.get()) return

        captureWidth = width
        captureHeight = height

        try {
            mediaProjection.registerCallback(projectionCallback, null)

            val intakeThread = HandlerThread(
                "WledFrameIntakeThread",
                android.os.Process.THREAD_PRIORITY_DEFAULT
            ).apply { start() }
            frameIntakeThread = intakeThread
            val intakeHandler = Handler(intakeThread.looper)
            frameIntakeHandler = intakeHandler

            val tickThread = HandlerThread(
                "WledStreamingTicker",
                android.os.Process.THREAD_PRIORITY_DEFAULT
            ).apply { start() }
            tickerThread = tickThread
            val tickHandler = Handler(tickThread.looper)
            tickerHandler = tickHandler

            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)

            val reader = ImageReader.newInstance(
                captureWidth,
                captureHeight,
                PixelFormat.RGBA_8888,
                4
            )
            imageReader = reader
            applySurfaceFrameRate(reader.surface, targetFps)
            setupImageAvailableListener(reader, intakeHandler)

            virtualDisplay = mediaProjection.createVirtualDisplay(
                "WledAmbientDisplay",
                captureWidth,
                captureHeight,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                intakeHandler
            )

            _isCapturing.set(true)
            tickHandler.removeCallbacks(streamingTickerRunnable)
            tickHandler.post(streamingTickerRunnable)

            Log.i(TAG, "Screen capture session started (${captureWidth}x${captureHeight} @ ${targetFps}fps)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start screen capture session", e)
            release()
            onStopCallback()
        }
    }

    private fun setupImageAvailableListener(reader: ImageReader, handler: Handler) {
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (!_isCapturing.get() || !isScreenActive()) {
                    if (!isScreenActive()) {
                        onScreenStandbyDetected()
                    }
                    return@setOnImageAvailableListener
                }

                val planes = image.planes
                if (planes.isNotEmpty()) {
                    val plane = planes[0]
                    val buffer = plane.buffer
                    if (buffer != null) {
                        engineProvider()?.onFrameAvailable(
                            buffer = buffer,
                            width = image.width,
                            height = image.height,
                            rowStride = plane.rowStride,
                            pixelStride = plane.pixelStride
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error acquiring frame colors", e)
            } finally {
                image.close()
            }
        }, handler)
    }

    /**
     * Dynamically updates the capture resolution by creating a new [ImageReader]
     * and resizing the active [VirtualDisplay].
     */
    fun reinitResolution(width: Int, height: Int) {
        val handler = frameIntakeHandler ?: return
        handler.post {
            if (!_isCapturing.get()) return@post
            try {
                captureWidth = width
                captureHeight = height
                val oldReader = imageReader

                val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay.getRealMetrics(metrics)

                val newReader = ImageReader.newInstance(
                    width,
                    height,
                    PixelFormat.RGBA_8888,
                    4
                )
                applySurfaceFrameRate(newReader.surface, targetFps)
                setupImageAvailableListener(newReader, handler)
                imageReader = newReader

                virtualDisplay?.resize(width, height, metrics.densityDpi)
                virtualDisplay?.setSurface(newReader.surface)

                oldReader?.close()
                Log.i(TAG, "Capture resolution updated to ${width}x${height}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to reinit capture resolution", e)
            }
        }
    }

    /**
     * Updates the VirtualDisplay target frame rate hint on API 30+.
     */
    fun updateTargetFps(fps: Int) {
        targetFps = fps
        val handler = frameIntakeHandler ?: return
        handler.post {
            if (!_isCapturing.get()) return@post
            imageReader?.surface?.let { applySurfaceFrameRate(it, fps) }
        }
    }

    private fun applySurfaceFrameRate(surface: Surface, fps: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                surface.setFrameRate(
                    fps.coerceIn(15, 60).toFloat(),
                    Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
                )
            } catch (e: Exception) {
                Log.w(TAG, "Unable to set Surface frame rate: ${e.message}")
            }
        }
    }

    /**
     * Pauses the streaming ticker loop (e.g. when display is sleeping).
     */
    fun pauseStreaming() {
        tickerHandler?.removeCallbacks(streamingTickerRunnable)
    }

    /**
     * Resumes the streaming ticker loop (e.g. when display wakes up).
     */
    fun resumeStreaming() {
        if (_isCapturing.get()) {
            tickerHandler?.removeCallbacks(streamingTickerRunnable)
            tickerHandler?.post(streamingTickerRunnable)
        }
    }

    /**
     * Stops capture and removes queued ticker callbacks.
     */
    fun stop() {
        if (!_isCapturing.getAndSet(false)) return

        try {
            tickerHandler?.removeCallbacks(streamingTickerRunnable)
            tickerHandler?.removeCallbacksAndMessages(null)
        } catch (_: Exception) {}

        try {
            frameIntakeHandler?.removeCallbacksAndMessages(null)
        } catch (_: Exception) {}

        try {
            virtualDisplay?.release()
            virtualDisplay = null
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing virtual display", e)
        }

        try {
            imageReader?.close()
            imageReader = null
        } catch (e: Exception) {
            Log.e(TAG, "Error closing ImageReader", e)
        }
    }

    /**
     * Shuts down the capture session, stopping background threads
     * and releasing the [MediaProjection].
     */
    fun release() {
        stop()

        try {
            tickerThread?.quitSafely()
            tickerThread = null
            tickerHandler = null
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping streaming ticker thread", e)
        }

        try {
            frameIntakeThread?.quitSafely()
            frameIntakeThread = null
            frameIntakeHandler = null
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping frame intake thread", e)
        }

        try {
            mediaProjection.unregisterCallback(projectionCallback)
        } catch (_: Exception) {}

        try {
            mediaProjection.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping MediaProjection", e)
        }
    }

    companion object {
        private const val TAG = "ScreenCaptureSession"
    }
}
