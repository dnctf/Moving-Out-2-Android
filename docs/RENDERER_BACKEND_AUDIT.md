# Renderer Backend Audit and Decision

Status: 2026-12-04  
Repository baseline: `main` at `a2f0d6321cc68ce411206d61fbf975b1ff94303b`  
Target: Snapdragon 855 / Adreno 640, Snapdragon 865 / Adreno 650, Snapdragon 888 / Adreno 660; Android 10+.

## Executive decision

**Do not wire the existing `GameSurfaceHost` to the Wine process yet.** The Android `SurfaceView` is only a host surface and swapchain probe; it does not receive the Wine/Unity window or present game frames.

For the current **Box64 + x86_64 Wine** runtime, the preferred display architecture to prototype is **X11 + DRI3/Present + Android HardwareBuffer import + a native Vulkan presenter**:

1. Keep Wine's **X11 driver** as the x86_64 guest display interface. WinNative's engineering notes confirm that x86_64 Wine layers stay on X11; its direct Wayland path requires an ARM64-native Wine Wayland driver and matching ARM64 Turnip.
2. Embed an Android-native X11 server in the app. The guest connects over a private Unix-domain socket; the server owns X11 windows, input, DRI3 pixmaps, and Present events.
3. Implement the Android WSI buffer handoff: DRI3 1.2 `PixmapFromBuffers` transfers an `AHardwareBuffer` handle over the Unix socket using Android's native-buffer modifiers. The host imports it as a Vulkan image with `VK_ANDROID_external_memory_android_hardware_buffer`.
4. A native Vulkan renderer owns the Android `SurfaceView` surface via `ANativeWindow_fromSurface` and `vkCreateAndroidSurfaceKHR`, composites the imported guest image, and presents it. This avoids CPU readback in the normal path.
5. Probe the active system Vulkan driver's AHardwareBuffer import support first. Use the Qualcomm system driver when it exposes the required Android external-memory features; consider Turnip only through a verified Android Vulkan driver loader and only when the required features are present. Linear shared-memory copy is a diagnostic/fallback path, not a claimed full-speed game backend.
6. Use DXVK only after the active guest Vulkan driver's required extensions/features are probed. Turnip is a driver, not a renderer, and a file in a ZIP does not prove it is active.

This architecture is grounded in the documented WinNative X11 path and its DRI3/Present/AHardwareBuffer implementation, but **no WinNative GPL-3.0 source or binary is copied**. This is an architecture decision for a clean implementation, not a claim that the X server or game already renders in this app. The acceptance sequence is a generated Android Vulkan frame, then an X11 test client, then a DRI3 AHardwareBuffer import, then a Wine X11 window, then DXVK, then Moving Out 2.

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
| X11 driver + DRI3/Present + AHardwareBuffer + Android Vulkan presenter | Keeps Wine on its existing x86_64 X11 path. DRI3 passes the guest's GPU buffer to the Android host; the host imports it as an AHardwareBuffer-backed Vulkan image and presents it to the Android surface. | **Preferred prototype**. Requires an embedded X server with DRI3 1.2, Present, Unix ancillary-FD transport, AHB import, and a native Vulkan presenter. This is the most direct fit for the current Box64 architecture. |
| External Termux:X11 / XServer app | Proven conceptually in desktop-style Android Wine environments, but introduces another installed app and an external UI/session boundary. | Not the integrated single-APK target. Useful only as a temporary diagnostic reference. |
| WineD3D/OpenGL | Avoids DXVK's Vulkan feature requirements, but does not solve the missing display/window transport. D3D11-on-OpenGL compatibility and performance are not established for this Unity game. | Keep as a possible diagnostic fallback, not the main renderer decision. |
| Native Wine Android driver | A distinct Wine Android port/display model; it is not a drop-in renderer for this x86_64 Wine + Box64 + DXVK stack. | Separate architectural fork; do not mix it into the current runtime without a dedicated compatibility plan. |

### Why Piperella is not a drop-in dependency

[Piperella Wayland Compositor](https://github.com/Piperella/Piperella-Wayland-Compositor) remains a useful reference for the compositor side: a Wayland server, EGL/GLES3 composition, DMA-BUF import, and Android `SurfaceView` presentation.

However, its checked-in build configuration declares `minSdk = 36`, `compileSdk = 36`, NDK r29, and ARM64 only. Its example targets Hangover/Wine with in-process FEX and an ARM64-native `winewayland.drv`; its GPU example reports a Deck UI test on Adreno 830 / Android 16, not a Moving Out 2 test on Adreno 640/650/660. The repository is GPL-3.0, while this project is MIT. **No Piperella source or binary is copied.** Direct integration would require an explicit licensing decision and a compatibility/architecture rewrite; it is not accepted as the current implementation.

### Embedded X11 candidate

[nwrkbiz/android-xserver](https://github.com/nwrkbiz/android-xserver) is MIT-licensed, written in Java, and designed to run its X server inside an Android View. Its published package metadata lists Android 5.0 as the minimum, so its platform floor is compatible with this app's Android 10+ target. It is a candidate for a basic X11 protocol/window smoke test and is a better licensing/API fit than copying the GPL-3.0 WinNative X server.

The inspected source tree exposes core X11 classes and XShape/XSync/XTest extensions, but no DRI3 or Present GPU-buffer implementation was found. Therefore it is **not** a complete DXVK display backend. It can only be used as a starting point if we independently implement the required DRI3 1.2, Present, Unix ancillary-FD/AHardwareBuffer handoff, and Vulkan presentation path. No such extension is present in this repository today.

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

- Build a native Vulkan presenter independently of Wine. Attach an Android `Surface` with explicit create/resize/detach/recreate ownership and present a generated test pattern.
- Evaluate the MIT embedded Android XServer for the core X11 protocol and window-management layer; preserve its license notice and keep it isolated behind an adapter.
- Implement DRI3 1.2 and Present support with Unix ancillary-FD transport. Advertise Android-native-buffer modifiers only after a runtime AHardwareBuffer import probe succeeds.
- Import received AHardwareBuffers through `VK_ANDROID_external_memory_android_hardware_buffer`. Query `vkGetAndroidHardwareBufferPropertiesANDROID` and `vkGetPhysicalDeviceImageFormatProperties2` for the exact format/usage before advertising the AHB modifier; composite the guest image and present it to the Android surface. Retain a linear shared-memory path for diagnostics/fallback.
- Verify the test pattern, X11 client, AHardwareBuffer import, and present counters on a physical Adreno 6xx device before starting Wine.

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
- [WinNative Wayland display engineering notes](https://winnative-emu.github.io/WinNative/docs/WAYLAND-DISPLAY.html) — x86_64 Wine layers remain on X11; Wayland requires an ARM64-native Wine driver and matching Turnip.
- WinNative source audit (GPL-3.0, reference only): `DRI3Extension.java`, `PresentExtension.java`, `GPUImage.java`, `VulkanRenderer.java`, and `app/src/main/cpp/winlator/vk/vk_renderer.c`. The DRI3 implementation uses Android-native-buffer modifiers 1255/1256, transfers AHardwareBuffer handles, and the Vulkan renderer imports AHardwareBuffer and presents to an Android surface.
- [MIT Android XServer](https://github.com/nwrkbiz/android-xserver) — embedded Java X11 server candidate; protocol smoke test only, no proven DXVK path.
- [Piperella Wayland Compositor](https://github.com/Piperella/Piperella-Wayland-Compositor) — GPL-3.0 proof of concept; reference only.
- [Android NDK AHardwareBuffer API](https://developer.android.com/ndk/reference/group/a-hardware-buffer) — AF_UNIX handle transfer is available from API 26.
- [Vulkan Android Hardware Buffer external memory](https://docs.vulkan.org/spec/latest/chapters/memory.html#memory-external-android-hardware-buffer) — import requirements and format/usage validation.
- [DXVK requirements](https://dxvk.dev/requirements/) and [DXVK driver support](https://github.com/doitsujin/dxvk/wiki/Driver-support)
- [WinNative Turnip Drivers](https://github.com/WinNative-Emu/Drivers) — archived GPL-3.0 build pack; reference only.

## Execution audit — 2026-12-04 (main)

Audit baseline before this addendum: `93e0ededcff8ee2aa12fdba81abf8f616ac4ef57`.

### Vulkan Surface probe hardening

The native one-shot Surface probe now checks the return value of the surface-capabilities query and both surface-format queries, rejects surfaces that do not support `VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT`, validates a non-zero extent/image-count, chooses a composite-alpha mode only from the supported bitmask (opaque, pre-multiplied, post-multiplied, then inherit), handles the single-`VK_FORMAT_UNDEFINED` format case, and checks that swapchain image enumeration succeeds with at least one image. The diagnostic response also includes supported usage flags, selected composite alpha, and current transform.

These checks harden the **one generated clear-frame probe** only. The implementation still selects the first enumerated physical device before testing queue support rather than iterating all devices; it does not retain a persistent swapchain/presenter across frames; and it does not connect the Wine process to this Surface. Surface destroy/resize invalidation in the Activity is a Java-side guard, not proof of race-free renderer teardown under device load. CI compilation/tests are required after this change; physical Surface behavior still requires device execution.

### AHardwareBuffer / DRI3 transport status

No production AHardwareBuffer socket transport, `AHardwareBuffer_sendHandleToUnixSocket` / `AHardwareBuffer_recvHandleFromUnixSocket` smoke test, Vulkan AHB import, or DRI3 1.2 / Present implementation exists at this baseline. In particular, the current Vulkan probe does not query `VK_ANDROID_external_memory_android_hardware_buffer`, `vkGetAndroidHardwareBufferPropertiesANDROID`, external image format properties, memoryTypeBits, dedicated allocation, or imported-image presentation. A transport-only test must not be reported as a Vulkan import or DRI3 success.

The next independently testable milestone is a small API-26+ Unix-domain socket ancillary-handle round trip using an allocated AHardwareBuffer, checking the received description and CPU lock/unlock where supported. The following Vulkan milestone must separately query the active physical device's extension and import properties, then attempt an external-memory image import with correct allocation/bind semantics. The exact driver result is device-specific and cannot be established by Android CI compilation alone.

### Embedded X11 candidate and licensing boundary

The inspected `nwrkbiz/android-xserver` source is useful only as a possible MIT core-X11/2D protocol smoke-test candidate. Its Java server transport is TCP `ServerSocket`; its Android display path draws a root window using `Canvas` / `Paint` and cursor `Bitmap`. It does not provide the required private Unix-domain socket plus DRI3 1.2 / Present GPU-buffer handoff. It therefore cannot be described as the DXVK display backend without a separate implementation. Keep its MIT notices if evaluated; do not copy GPL-3.0 WinNative implementation code or binaries.

### Wine / DXVK integration status

The Wine launcher remains a separate Box64 + x86_64 Wine process and has no implemented connection to an embedded X11 server or Android Vulkan presenter. Consequently there is no verified Wine X11 window, DRI3 pixmap import, Present event flow, DXVK D3D11 device, or game frame. The current runtime workflow's DXVK package selection is still audited separately from the active Android Vulkan driver's capabilities. Do not promote DXVK 3.x to the default without verified Vulkan 1.4-class feature support; evaluate 2.7.x against Vulkan 1.3 plus its required features, and 1.10.3 as a Vulkan 1.1 fallback.

### Verification boundary

- GitHub Actions can prove compilation, unit tests, APK packaging, and binary/layout checks performed by the workflow.
- A CI-built APK is not a device test. The active Vulkan driver, AHardwareBuffer importability, surface lifecycle under rotation/pause/resume, X11 client display, Wine window, DXVK D3D11 frame, game frame, FPS, Turnip activation, and controller consumption each require their own runtime/device evidence.
- Keep the repository MIT-licensed and preserve the Box64 + x86_64 Wine bootstrap unless a reproducible failure proves a specific change is necessary.
