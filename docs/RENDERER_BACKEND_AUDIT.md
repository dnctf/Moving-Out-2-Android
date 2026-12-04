# Renderer Backend Audit and Decision

Status: 2026-12-04  
Repository baseline: `main` at `a2f0d6321cc68ce411206d61fbf975b1ff94303b`  
Target: Snapdragon 855 / Adreno 640, Snapdragon 865 / Adreno 650, Snapdragon 888 / Adreno 660; Android 10+.

## Executive decision

**Do not wire the existing `GameSurfaceHost` to the Wine process yet.** The Android `SurfaceView` is only a host surface and swapchain probe; it does not receive the Wine/Unity window or present game frames.

For the current **Box64 + x86_64 Wine** runtime, the preferred display direction to prototype is:

1. Keep Wine's **X11 driver** as the x86_64 guest display interface.
2. Run an **ARM64 Xwayland server** as the X11 server. Wine talks to it over the X11 Unix socket; the x86_64 Wine process does not need to load an ARM64 Wayland client library or Vulkan ICD.
3. Host that Xwayland server in an Android-owned **Wayland compositor with an EGL/GLES3 renderer** that presents to an Android `SurfaceView`.
4. Use GPU buffer import (DMA-BUF/EGLImage) when supported; retain a shared-memory copy path for the first-frame diagnostic and fallback.
5. For Direct3D 11, use DXVK only after the active Vulkan driver's required extensions/features are probed. Turnip is a candidate for Adreno 6xx, but it is not considered active merely because its files are in a ZIP.

This is an **architecture decision for a prototype**, not a claim that Xwayland or the game already renders in this app. The first acceptance test is a compositor-generated test frame, followed by an X11 test client, then Wine, then DXVK, then Moving Out 2.

## What the repository actually ships today

Source inspection of `.github/workflows/build-runtime.yml`, `scripts/package_runtime_bundle.sh`, `scripts/write_runtime_manifest.py`, `VulkanCapabilities.kt`, `TurnipIcdConfig.kt`, `VulkanNativeProbe.kt`, and `WineSessionSupervisor.kt` shows:

- Box64 is ARM64; Wine and its guest libraries are x86_64 ELF/glibc.
- The runtime workflow currently downloads **DXVK 3.1.1** and packages its x64 `d3d11.dll` and `dxgi.dll`.
- The packager accepts an optional `--turnip-so`, and the manifest can describe Turnip, but the current `build-runtime.yml` invocation does **not** pass `--turnip-so`. The normal workflow therefore does not include Turnip.
- `TurnipIcdConfig.rewrite()` only rewrites a JSON `library_path`; it does not load or install a Vulkan ICD into Android's system Vulkan loader.
- `VulkanCapabilities.probe()` explicitly records Turnip as unverified. `VulkanNativeProbe` queries the active Android Vulkan loader/device; it does not prove a bundled Turnip library is selected.
- The native probe enumerates device API version and extension names, but does not yet verify every DXVK-required feature bit.
- `WineSessionSupervisor` starts the x86_64 Wine target through Box64 in a separate process. It does not own a display server, X11 server, Wayland compositor, or frame-presenter API.
- `GameSurfaceHost.probeCurrentSwapchain()` is diagnostic. Creating a Vulkan swapchain in a probe is not equivalent to presenting Unity's frames.

Therefore, the current runtime must be described as **Box64 + x86_64 Wine + DXVK DLLs with the Android system Vulkan driver**, not as a proven Turnip-backed game renderer.

## Display transport comparison

| Candidate | Fit for current Box64/x86_64 Wine | Decision |
|---|---|---|
| Direct Wine Wayland driver + Android compositor | The Wine Wayland driver runs inside the x86_64 Wine/Box64 stack. A current WinNative engineering note documents failures where the x86_64 Wine Wayland path tries to load an ARM64 Turnip ICD and faults in its event thread. | **Do not select as the first path** for this runtime. Re-evaluate only with a matching x86_64 Wayland client stack and a reproducible device test. |
| X11 driver + ARM64 Xwayland + Android Wayland/EGL compositor | Keeps the Wine guest on its existing X11 path. Xwayland owns the Wayland client connection and can be built for ARM64, avoiding a guest-side ARM64 ICD load. | **Preferred prototype**. Still needs a real NDK build, socket handshake, test client, Surface lifecycle, and physical-device proof. |
| External Termux:X11 / XServer app | Proven conceptually in desktop-style Android Wine environments, but introduces another installed app and an external UI/session boundary. | Not the integrated single-APK target. Useful only as a temporary diagnostic reference. |
| WineD3D/OpenGL | Avoids DXVK's Vulkan feature requirements, but does not solve the missing display/window transport. D3D11-on-OpenGL compatibility and performance are not established for this Unity game. | Keep as a possible diagnostic fallback, not the main renderer decision. |
| Native Wine Android driver | A distinct Wine Android port/display model; it is not a drop-in renderer for this x86_64 Wine + Box64 + DXVK stack. | Separate architectural fork; do not mix it into the current runtime without a dedicated compatibility plan. |

### Why Piperella is not a drop-in dependency

[Piperella Wayland Compositor](https://github.com/Piperella/Piperella-Wayland-Compositor) is a useful architectural reference: a Wayland server, EGL/GLES3 composition, DMA-BUF import, and Android `SurfaceView` presentation.

However, its checked-in build configuration declares `minSdk = 36`, `compileSdk = 36`, NDK r29, and ARM64 only. Its example targets Hangover/Wine with in-process FEX and an ARM64-native `winewayland.drv`; its GPU example reports a Deck UI test on Adreno 830 / Android 16, not a Moving Out 2 test on Adreno 640/650/660. The repository is GPL-3.0, while this project is MIT. **No Piperella source or binary is copied.** Direct integration would require an explicit licensing decision and a compatibility/architecture rewrite; it is not accepted as the current implementation.

## Direct3D / Vulkan policy for Adreno 6xx

The game is a Windows x64 Unity 2021.3 title using Direct3D 11. DXVK is the relevant D3D11-to-Vulkan translation layer; Turnip is a Vulkan driver for Qualcomm Adreno, not a renderer by itself.

DXVK's published requirements distinguish these lines:

| DXVK line | Minimum Vulkan class | Use in this project |
|---|---:|---|
| 3.x | Vulkan 1.4-class driver and the required extensions/features | Do not make this the default for older Snapdragon devices without device evidence. |
| 2.7.x | Vulkan 1.3 plus `VK_KHR_maintenance5` and required features/extensions | Preferred candidate when the active Turnip/system driver exposes the complete feature set. |
| 1.10.3 | Vulkan 1.1 | Compatibility fallback when Vulkan 1.3 requirements are unavailable, subject to D3D11-required extensions. |

Do not select DXVK from the advertised Vulkan API version alone. The runtime probe must verify the required extension names and feature bits (including robustness2, transform feedback, descriptor indexing, scalar block layout, and required push-constant capacity for the selected DXVK line). If the probe cannot verify them, report the backend as unsupported instead of silently claiming a compatible renderer.

Turnip has community builds targeting Adreno 6xx, including A650/A660-specific fixes, but the reviewed WinNative driver pack is archived and GPL-3.0. It is evidence that Adreno 6xx is a target family, not an approved binary dependency for this MIT repository. Prefer a reproducible build from appropriately licensed upstream Mesa sources or another driver distribution whose exact license, provenance, ABI, and loader integration are verified.

## Device compatibility matrix — evidence still required

| Device target | GPU | Expected driver family | Required proof |
|---|---|---|---|
| Snapdragon 855 | Adreno 640 | Qualcomm system Vulkan / Mesa Turnip | Vulkan feature report, compositor test frame, Xwayland test client, Wine X11 window, DXVK D3D11 device |
| Snapdragon 865 | Adreno 650 | Qualcomm system Vulkan / Mesa Turnip | Same tests; separately record driver version and thermal behavior |
| Snapdragon 888 | Adreno 660 | Qualcomm system Vulkan / Mesa Turnip | Same tests; this is the user's available primary test class, but no new device run is claimed here |

No FPS, power, thermal, or gameplay compatibility numbers are asserted. These require physical devices and repeatable test conditions.

## Implementation gates

### P0-A — Native display-server proof

- Add a dedicated native renderer module without changing the existing Wine launch path.
- Build the minimal ARM64 Wayland compositor and ARM64 Xwayland dependencies for the project's supported Android API range.
- Attach an Android `Surface` with explicit create/resize/detach/recreate ownership.
- Present a generated test pattern and record frame/present counters.
- Verify the test pattern on a physical Adreno 6xx device before starting Wine.

### P0-B — X11 guest proof

- Start Xwayland and wait for its X11 socket and Wayland connection to become ready.
- Set `DISPLAY` and `XAUTHORITY` only in the Wine session environment.
- Verify Wine selects `winex11.drv`, creates a window, and that the compositor receives and presents it.
- Verify surface destruction, Activity pause/resume, orientation change, and process shutdown do not leave stale sockets or native windows.

### P0-C — Vulkan and DXVK proof

- Extend Vulkan diagnostics to query the selected physical device's feature chain, not just extension names.
- Implement explicit Turnip loader integration or use the Android system driver. Do not treat an ICD JSON rewrite as driver activation.
- Package a pinned DXVK compatibility set and choose the version from verified capabilities: 2.7.x for a complete Vulkan 1.3 feature set; 1.10.3 only as a Vulkan 1.1 fallback.
- Verify `vkCreateInstance`, physical-device selection, swapchain creation, DXVK D3D11 device creation, and a rendered test frame independently.

### P0-D — Game and overlay proof

- Launch Moving Out 2 only after the preceding gates pass.
- Record the first Unity frame and the exact runtime/driver hashes.
- Only then place `VirtualControllerView` above the real game surface and test touch cancellation, input release, and XInput-to-Unity response.

## Non-negotiable verification rules

- Do not instantiate `GameSurfaceOverlayContainer` in `MainActivity` as a substitute for a renderer.
- Do not report a Vulkan swapchain probe as proof that Unity frames are presented.
- Do not report a Turnip file in a ZIP as proof that Turnip is active.
- Do not report MO2X reader heartbeat as proof that Unity consumed controller input.
- Do not copy GPL-3.0 implementation code into this MIT project or change the project license without an explicit licensing decision.
- Keep the existing Box64/Wine runtime and controller architecture intact until a measured test proves that a change is necessary.

## Sources reviewed

- [Wine 9.22 release notes — Wayland driver enabled by default](https://www.winehq.org/news/49)
- [WinNative Wayland display engineering notes](https://winnative-emu.github.io/WinNative/docs/WAYLAND-DISPLAY.html)
- [Piperella Wayland Compositor](https://github.com/Piperella/Piperella-Wayland-Compositor) — GPL-3.0 proof of concept; reference only.
- [DXVK requirements](https://dxvk.dev/requirements/) and [DXVK driver support](https://github.com/doitsujin/dxvk/wiki/Driver-support)
- [WinNative Turnip Drivers](https://github.com/WinNative-Emu/Drivers) — archived GPL-3.0 build pack; reference only.
