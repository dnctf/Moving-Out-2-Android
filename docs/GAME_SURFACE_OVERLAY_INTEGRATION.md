# Game Surface / Controller Overlay Integration

Status: 2026-12-04

## Implemented composition primitive

`GameSurfaceOverlayContainer` composes the existing `GameSurfaceHost` first and
`VirtualControllerView` second inside a `FrameLayout`. It applies persisted
controller size, opacity, position, visibility and haptics settings. It gates
overlay visibility on window attachment and a valid `SurfaceView` lifecycle,
and releases touch state when the surface is destroyed or the container detaches.

Source:
- `app/src/main/java/com/dnctf/movingout2/graphics/GameSurfaceOverlayContainer.kt`
- `app/src/main/java/com/dnctf/movingout2/graphics/GameSurfaceHost.kt`
- `app/src/main/java/com/dnctf/movingout2/input/VirtualControllerView.kt`

## Important integration boundary

This is a reusable UI composition primitive, not an active in-game overlay.

The current application launch path in `MainActivity.startGameSession()` creates
a `WineSessionSupervisor` and calls `startSession(gameExe, options)`. The
supervisor launches Box64/Wine processes independently. The Activity does not
create or attach a renderer to `GameSurfaceHost`, and the supervisor does not
currently expose a supported API for attaching a Wine/Unity window or renderer
to an Android `Surface`.

`GameSurfaceHost.probeCurrentSwapchain()` is a diagnostic probe. It is not a
renderer, does not present frames, and does not transfer a Windows HWND into
Android's view hierarchy. A valid Android SurfaceView alone cannot display the
separate Wine child process.

Therefore:
- Do not instantiate this container in the launcher and describe it as gameplay.
- Do not mark Phase 2 complete based on this class alone.
- Do not report Unity input or game rendering as verified.
- Keep the current launch path fail-closed and report unsupported surface
  embedding until a real rendering/window integration is selected and tested.

## Required P0 work before in-game use

1. Select and document a legally redistributable Wine display backend that can
   render the Windows Unity player into an Android-owned surface, or implement a
   supported in-process renderer path.
2. Define the native lifecycle contract: attach surface, surface resize/format,
   detach before destruction, renderer-thread ownership, and process/session
   shutdown ordering.
3. Connect renderer frame presentation to the Android surface and prove a
   visible test frame on a physical device before adding the controller layer.
4. Wire `GameSurfaceOverlayContainer` into the actual game host only after
   steps 1–3. Ensure SurfaceView composition places the overlay above rendered
   frames and touch input reaches the controller view.
5. Add instrumentation/device tests for surface create/change/destroy/recreate,
   Activity pause/resume, orientation changes, pointer cancellation, and no
   stuck XInput state after teardown.
6. Verify the Wine XInput reader receives controller packets and separately
   verify Unity gameplay response. A shared-memory heartbeat alone is not proof
   of gameplay input.

## Verification limits

The Android CI unit tests can validate the pure controller state machine,
normalization and profile logic. They cannot establish Android SurfaceFlinger
composition, Wine window embedding, DXVK presentation, Unity initialization,
or physical controller behavior. Those require instrumentation and physical
device evidence.
