package com.dnctf.movingout2.graphics

import android.content.Context
import android.graphics.Color
import android.view.Surface
import android.view.View
import android.widget.FrameLayout
import com.dnctf.movingout2.input.ControllerInputCoordinator
import com.dnctf.movingout2.input.ControllerProfile
import com.dnctf.movingout2.input.VirtualControllerView
import com.dnctf.movingout2.settings.LauncherSettings

/**
 * Reusable composition root for a future in-process game renderer:
 * the native game surface is inserted first and the transparent controller
 * layer second, so controls are composed above the surface.
 *
 * This container does not embed the current Wine child process. WineSessionSupervisor
 * launches a separate process and does not expose a renderer/surface attachment API.
 */
class GameSurfaceOverlayContainer(
    context: Context,
    private val inputCoordinator: ControllerInputCoordinator,
    profile: ControllerProfile,
    settings: LauncherSettings = LauncherSettings.load(context)
) : FrameLayout(context) {

    val gameSurface = GameSurfaceHost(context)
    val controllerOverlay = VirtualControllerView(context, profile.deadzone) { state ->
        inputCoordinator.updateTouchState(state)
    }
    private var controllerEnabled = settings.controllerEnabled

    init {
        setBackgroundColor(Color.TRANSPARENT)
        clipChildren = false
        clipToPadding = false

        addView(
            gameSurface,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        addView(
            controllerOverlay,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        gameSurface.lifecycleListener = object : SurfaceLifecycleListener {
            override fun onSurfaceCreated(surface: Surface, width: Int, height: Int) {
                syncOverlayVisibility()
            }

            override fun onSurfaceChanged(surface: Surface, width: Int, height: Int) {
                // VirtualControllerView recalculates its geometry from the new bounds.
                // The view's onSizeChanged releases stale pointer ownership before relayout.
                syncOverlayVisibility()
            }

            override fun onSurfaceDestroyed() {
                // A renderer surface loss invalidates the active gameplay session's touch state.
                controllerOverlay.setOverlayVisible(false)
            }
        }
        applyControllerSettings(settings)
    }

    fun applyControllerSettings(settings: LauncherSettings) {
        controllerEnabled = settings.controllerEnabled
        controllerOverlay.configure(
            scale = settings.controllerScale / 100f,
            opacity = settings.controllerOpacity / 100f,
            offsetX = (settings.controllerOffsetX - 50) / 100f,
            offsetY = (settings.controllerOffsetY - 50) / 100f
        )
        controllerOverlay.setHapticsEnabled(settings.controllerHaptics)
        syncOverlayVisibility()
    }

    private fun syncOverlayVisibility() {
        val visible = controllerEnabled && gameSurface.isSurfaceAvailable && isAttachedToWindow
        controllerOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        controllerOverlay.setOverlayVisible(visible)
    }

    /** Explicitly hides controls and releases all active touch state. */
    fun hideController() {
        controllerEnabled = false
        controllerOverlay.setOverlayVisible(false)
        controllerOverlay.visibility = View.GONE
    }

    fun showController() {
        controllerEnabled = true
        syncOverlayVisibility()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncOverlayVisibility()
    }

    override fun onDetachedFromWindow() {
        // Detachment can occur during Activity recreation or renderer replacement.
        controllerOverlay.setOverlayVisible(false)
        super.onDetachedFromWindow()
    }
}
