package com.dnctf.movingout2.graphics

import android.content.Context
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
 * This container deliberately does not claim to embed the current Wine child
 * process. WineSessionSupervisor currently launches a separate process and
 * does not expose a renderer/surface attachment API. A renderer must own the
 * GameSurfaceHost lifecycle before this container can be used for gameplay.
 */
class GameSurfaceOverlayContainer(
    context: Context,
    inputCoordinator: ControllerInputCoordinator,
    profile: ControllerProfile,
    settings: LauncherSettings = LauncherSettings.load(context)
) : FrameLayout(context) {

    val gameSurface = GameSurfaceHost(context)
    val controllerOverlay = VirtualControllerView(context, profile.deadzone) { state ->
        inputCoordinator.updateTouchState(state)
    }

    init {
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        clipChildren = false
        clipToPadding = false

        // Keep the surface below the controls in the View hierarchy.
        addView(
            gameSurface,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        addView(
            controllerOverlay,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        applyControllerSettings(settings)
    }

    fun applyControllerSettings(settings: LauncherSettings) {
        controllerOverlay.configure(
            scale = settings.controllerScale / 100f,
            opacity = settings.controllerOpacity / 100f,
            offsetX = (settings.controllerOffsetX - 50) / 100f,
            offsetY = (settings.controllerOffsetY - 50) / 100f
        )
        controllerOverlay.setHapticsEnabled(settings.controllerHaptics)
        controllerOverlay.setOverlayVisible(settings.controllerEnabled)
        controllerOverlay.visibility = if (settings.controllerEnabled) View.VISIBLE else View.GONE
    }

    /** Explicitly hides controls and releases all active touch state. */
    fun hideController() {
        controllerOverlay.setOverlayVisible(false)
        controllerOverlay.visibility = View.GONE
    }

    fun showController() {
        controllerOverlay.visibility = View.VISIBLE
        controllerOverlay.setOverlayVisible(true)
    }

    override fun onDetachedFromWindow() {
        // Detachment can occur during Activity recreation or renderer replacement.
        // Release touch state before the host leaves the window hierarchy.
        controllerOverlay.setOverlayVisible(false)
        super.onDetachedFromWindow()
    }
}
