package com.dnctf.movingout2.graphics

import android.app.Activity
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.Gravity
import android.view.Surface
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the one-shot Android Vulkan swapchain clear/present probe on a real SurfaceView.
 *
 * This is a graphics diagnostic only: it does not attach Wine, X11, DXVK, or the game.
 */
class VulkanSurfaceTestActivity : Activity() {
    private lateinit var surfaceHost: GameSurfaceHost
    private lateinit var status: TextView
    private val requestGeneration = AtomicInteger(0)
    private val probeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "vulkan-surface-test").apply { isDaemon = true }
    }
    @Volatile private var lastSize: Pair<Int, Int>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        surfaceHost = GameSurfaceHost(this)
        status = TextView(this).apply {
            text = "Waiting for Android Surface…"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(20, 16, 20, 16)
            setBackgroundColor(0xCC101820.toInt())
            gravity = Gravity.START
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(surfaceHost, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            addView(status, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ))
        }
        surfaceHost.lifecycleListener = object : SurfaceLifecycleListener {
            override fun onSurfaceCreated(surface: Surface, width: Int, height: Int) {
                runOnUiThread { status.text = "Android Surface created. Waiting for final dimensions…" }
            }

            override fun onSurfaceChanged(surface: Surface, width: Int, height: Int) {
                if (width <= 0 || height <= 0) return
                val dimensions = width to height
                if (lastSize == dimensions) return
                lastSize = dimensions
                runSwapchainProbe(surface, width, height)
            }

            override fun onSurfaceDestroyed() {
                requestGeneration.incrementAndGet()
                lastSize = null
                runOnUiThread { status.text = "Surface destroyed; pending probe result invalidated." }
            }
        }
        setContentView(root)
    }

    private fun runSwapchainProbe(surface: Surface, width: Int, height: Int) {
        val generation = requestGeneration.incrementAndGet()
        val retainedSurface = runCatching { Surface(surface) }.getOrElse {
            status.text = "Unable to retain Android Surface: ${it.message ?: it.javaClass.simpleName}"
            return
        }
        status.text = "Running Vulkan test frame…\nSurface: ${width}×${height}"
        probeExecutor.execute {
            val result = try {
                VulkanNativeProbe.probeSwapchain(retainedSurface)
            } catch (error: Throwable) {
                SwapchainProbeResult(
                    status = "exception",
                    isReady = false,
                    swapchainCreated = false,
                    imageCount = 0,
                    width = width,
                    height = height,
                    format = 0,
                    acquirePassed = false,
                    presentPassed = false,
                    frameRendered = false,
                    detail = "${error.javaClass.simpleName}: ${error.message ?: "no message"}"
                )
            } finally {
                retainedSurface.release()
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || generation != requestGeneration.get()) return@runOnUiThread
                status.text = buildString {
                    append(if (result.isReady) "VULKAN TEST FRAME: PASS" else "VULKAN TEST FRAME: FAIL")
                    append("\nSurface: ${result.width}×${result.height}")
                    append("\nSwapchain: ${if (result.swapchainCreated) "created" else "not created"}")
                    append("\nImages: ${result.imageCount}")
                    append("\nAcquire: ${if (result.acquirePassed) "PASS" else "FAIL"}")
                    append("\nClear/render: ${if (result.frameRendered) "PASS" else "FAIL"}")
                    append("\nPresent: ${if (result.presentPassed) "PASS" else "FAIL"}")
                    result.detail?.let { append("\nDetail: ").append(it) }
                    append("\n\nThis verifies only a generated Android Vulkan frame, not Wine or game rendering.")
                }
            }
        }
    }

    override fun onDestroy() {
        requestGeneration.incrementAndGet()
        surfaceHost.lifecycleListener = null
        probeExecutor.shutdownNow()
        super.onDestroy()
    }
}
