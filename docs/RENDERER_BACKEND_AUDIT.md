# Renderer Backend Audit and Decision

# Current implementation and verification snapshot (2026-12-27)

Repository HEAD at audit: `ab78c1426bda1c1b8a1592d14282870d79d300b3`.

## Current native AHardwareBuffer probe

The older 2026-12-05 implementation snapshot below is historical and is superseded by the later native probe work. Current `app/src/main/cpp/vulkan_probe.cpp` contains an AHardwareBuffer import probe which:

- Selects a physical device with the AHB external-memory extension and validates its effective Vulkan API version and required extension/core dependencies before device creation.
- Queries external image-format properties and the `VkAndroidHardwareBufferUsageANDROID` recommendation for the exact RGBA8, optimal-tiling, sampled-image/color-attachment tuple.
- Allocates an Android HardwareBuffer with the returned usage mask, then queries AHB allocation size, memory type bits and format properties.
- Validates the Vulkan format, sampled-image/color-attachment feature bits, external handle compatibility, extent and memory-type intersection.
- Creates an external-memory image, imports the AHardwareBuffer through `VkImportAndroidHardwareBufferInfoANDROID`, uses a dedicated image allocation, and binds the imported memory.

The probe's success result means **AHardwareBuffer allocation + Vulkan external image creation + imported-memory allocation + image binding succeeded**. It does not mean the imported image has been transitioned, sampled, composited, synchronized with another process, or presented. The probe allocates its own test buffer; it is not yet importing a Wine/DRI3 guest pixmap.

## Current Android Surface proof boundary

The native Surface path creates an Android Vulkan surface and swapchain and submits a one-shot diagnostic clear/present. It is not a persistent frame loop. `GameSurfaceHost` remains a SurfaceView lifecycle/probe wrapper, and `WineSessionSupervisor` still launches x86_64 Wine via Box64 as a separate process. There is no connected Wine window/display-server path.

## Current controller source inventory

The repository already contains meaningful controller scaffolding; the following should not be described as wholly unimplemented:

- `PhysicalGamepadManager` registers an `InputManager.InputDeviceListener`, discovers game-controller devices, handles device add/change/remove, and routes KeyEvent/MotionEvent samples through per-device translators.
- `PhysicalGamepadNormalizer` provides radial stick deadzone, axis-range normalization, trigger normalization and hat-to-D-pad conversion.
- `ControllerInputCoordinator` combines touch and physical state, routes multiple physical devices to XInput player slots, and neutralizes players on reset/disconnect.
- `ControllerProfileRepository` defines profile validation, presets, JSON import/export and per-game persistence.
- `XInputRuntimeAdapter` is the supported runtime seam for the existing XInput transport.

These components are source-level scaffolding, not proof that the Wine/Box64/Unity process consumes their XInput state or that a controller overlay is composited over game frames. Phase 2 remains gated on the real display path. Remaining controller work should focus on verified lifecycle/event coverage, safe persistence/import tests, device reconnect/reset behavior, and explicit runtime capability reporting rather than duplicating existing classes.

## CI verification at this audit

Android CI run [#1080](https://github.com/dnctf/Moving-Out-2-Android/actions/runs/51950731102) completed successfully on 2026-12-26 for SHA `ab78c1426bda1c1b8a1592d14282870d79d300b3`. It produced artifact `moving-out-2-android-alpha` (ID `17913526526`, 17,639,903 bytes; archive digest `sha256:90be34edc21c6013f295af60cbb2427b21109a605eb5649cc9908b6a16ea0e36`; expires 2027-01-09). This is an Android CI APK artifact, not a physical-device renderer test.

The latest observed Actions history contains no Runtime Bundle run for SHA `ab78c142`; the latest successful Runtime Bundle run in the inspected history is #343 on SHA `8000fc89`. Do not attribute that older runtime artifact to the current HEAD.

## Next acceptance gates

1. Exercise the imported AHB image with a GPU command (layout transition and a clear/sample pass), then verify completion with a fence; keep the result distinct from mere memory binding.
2. Build a persistent Surface presenter with safe resize/detach/recreate and synchronization.
3. Prove a basic embedded X11 client before attempting DRI3.
4. Implement DRI3 1.2 + Present and ancillary-FD buffer transport; advertise modifiers only after the matching import/render probe passes.
5. Verify Wine X11, DXVK D3D11, and the game's first Unity frame separately.
6. Only after these gates, attach the real controller overlay. Continue Phases 3–5 by extending and testing the existing input stack.

---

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
- The runtime workflow currently pins **DXVK 2.7.1** (`v2.7.1/dxvk-2.7.1.tar.gz`) and verifies the archive against SHA-256 `d85ce7c79f57ecd765aaa1b9e7007cb875e6fde9f6d331df799bce73d513ce87` before packaging its x64 `d3d11.dll` and `dxgi.dll` (verified against `.github/workflows/build-runtime.yml` on `main`, 2026-12-08).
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
| Snapdragon 855 | Adreno 640 | Qualcomm system Vulkan / Mesa Turnip | Vulkan feature report, compositor test frame, embedded X11 test client, Wine X11 window, DXVK D3D11 device |
| Snapdragon 865 | Adreno 650 | Qualcomm system Vulkan / Mesa Turnip | Same tests; separately record driver version and thermal behavior |
| Snapdragon 888 | Adreno 660 | Qualcomm system Vulkan / Mesa Turnip | Same tests; this is the user's available primary test class, but no new device run is claimed here |

No FPS, power, thermal, or gameplay compatibility numbers are asserted. These require physical devices and repeatable test conditions.

## Historical implementation snapshot (2026-12-05; superseded by current snapshot above)

- The native AHardwareBuffer transport smoke test allocates a CPU-readable/writable RGBA buffer, transfers its handle over an AF_UNIX `SOCK_SEQPACKET` socket using `AHardwareBuffer_sendHandleToUnixSocket`/`AHardwareBuffer_recvHandleFromUnixSocket`, verifies dimensions/format, then performs CPU lock/write/unlock. This verifies handle transport and CPU access only.
- The current `vulkan_probe.cpp` does **not** enumerate or enable `VK_ANDROID_external_memory_android_hardware_buffer`, resolve `vkGetAndroidHardwareBufferPropertiesANDROID`, query AHB external-memory properties, create an imported Vulkan image, allocate/bind imported memory, or present an imported guest buffer.
- No DRI3 1.2 `PixmapFromBuffers` or Present implementation, embedded X11 server, or Wine X11 window bridge is present in the current application source. The generated Android swapchain clear/present remains a one-shot surface test, not a continuous renderer.
- Therefore the next executable graphics milestone is an isolated native AHB-to-Vulkan import probe with format/usage and memory-type validation, followed by a repeated host-surface presenter test. DRI3 and Wine integration remain gated on those proofs.

## Implementation gates

### P0-A — Native display-server proof

- Build a native Vulkan presenter independently of Wine. Attach an Android `Surface` with explicit create/resize/detach/recreate ownership and present a generated test pattern.
- Evaluate the MIT embedded Android XServer for the core X11 protocol and window-management layer; preserve its license notice and keep it isolated behind an adapter.
- Implement DRI3 1.2 and Present support with Unix ancillary-FD transport. Advertise Android-native-buffer modifiers only after a runtime AHardwareBuffer import probe succeeds.
- Import received AHardwareBuffers through `VK_ANDROID_external_memory_android_hardware_buffer`. Query `vkGetAndroidHardwareBufferPropertiesANDROID` and `vkGetPhysicalDeviceImageFormatProperties2` for the exact format/usage before advertising the AHB modifier; composite the guest image and present it to the Android surface. Retain a linear shared-memory path for diagnostics/fallback.
- Verify the test pattern, X11 client, AHardwareBuffer import, and present counters on a physical Adreno 6xx device before starting Wine.

### P0-B — X11 guest proof

- Start the embedded Android X11 server and wait for its private Unix-domain listener and core-protocol readiness. Do not insert Xwayland or a Wayland compositor into this Box64/x86_64 Wine path.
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


### Follow-up implementation delta — 2026-12-04, main at 69ab80e79710284b49aa2bc1aae062df8497551e

This section supersedes the earlier statement above that no AHardwareBuffer transport smoke test exists: a **diagnostic-only** test was added after audit baseline `93e0ededcff8ee2aa12fdba81abf8f616ac4ef57`.

- `VulkanSurfaceTestActivity` now exposes a manual “Run AHardwareBuffer FD smoke test” action.
- Native code allocates a 16×16 RGBA8888 AHardwareBuffer with CPU read/write usage, creates an `AF_UNIX/SOCK_SEQPACKET` socketpair, calls `AHardwareBuffer_sendHandleToUnixSocket` and `AHardwareBuffer_recvHandleFromUnixSocket`, compares width/height/layers/format, then attempts CPU lock, writes a test pattern, unlocks, and releases both references and socket descriptors.
- This is a same-process socketpair handle-transfer test. It exercises Android's native handle transfer API (which encapsulates ancillary FD passing); it is **not** a separate-process client/server test, not a Vulkan external-memory import, and not DRI3.
- The test does not yet validate usage equality, stride semantics beyond the CPU write, FD ownership across process death, synchronization fences, concurrent access, or buffer lifetime under a real server/client session. A passing result must be collected on a physical Android device; CI only compiles/packages the test.

The earlier “next milestone” paragraph should therefore be read as a staged plan: the first in-process transport smoke test now exists, while a cross-process X11 server/client transport and Vulkan import remain unimplemented.

### Explicit remaining implementation gates at 69ab80e

1. **AHardwareBuffer Vulkan import probe — not implemented:** enumerate the active physical device's `VK_ANDROID_external_memory_android_hardware_buffer` extension and entry points; query `vkGetAndroidHardwareBufferPropertiesANDROID`; query external image-format properties for the exact format/usage/tiling; validate allocation size and `memoryTypeBits`; create an external-memory image and use dedicated allocation/bind only when the queried properties require/support it. Record unsupported results without crashing or advertising modifiers.
2. **DRI3 1.2 / Present — not implemented:** no X server extension registration, DRI3 pixmap/buffer protocol, Present event scheduling, FD ownership contract, fence/synchronization bridge, or guest-to-host image lifecycle is present in the app source. A design note alone is not completion.
3. **Embedded X11 client smoke test — not implemented:** no embedded X server/client integration or private Unix socket endpoint is currently wired into the app. The MIT Android XServer candidate remains a core-X11/2D reference only.
4. **Persistent Android presenter — not implemented:** `GameSurfaceHost` plus the native swapchain probe presents one generated diagnostic frame; no persistent render loop, imported guest image, composition path, or Wine surface attachment exists.
5. **Wine/DXVK — not verified:** no Wine X11 window or DXVK D3D11 frame has been observed. Do not alter Box64/Wine bootstrap based on these graphics-only changes.

### CI and artifact evidence boundary

At the time of this addendum, the original baseline runs Android CI #1043 and Build Runtime Bundle #315 completed successfully on `0f91ddd18bb4aafa8e62a5a80b8a2cb7388c85c6`. The later implementation head `69ab80e79710284b49aa2bc1aae062df8497551e` has its own Android CI #1049 and Build Runtime Bundle #320 runs; their results must be read independently. Do not reuse the baseline APK as evidence for the later source SHA.


## Runtime workflow recheck — 2026-12-08

- Corrected the stale DXVK version statement above: the current workflow pins DXVK **2.7.1**, not 3.1.1, and verifies the archive SHA-256 before extracting the x64 DLLs.
- The packager still accepts optional `--turnip-so`; the current workflow invocation still does not pass it. No Turnip binary is thereby activated or proven.
- Latest observed `main` baseline for this recheck: `d3dd8b5bfd7cf5cd5cc3c03d8efdc0f373c3f0c3`. Android CI run #1059 and Build Runtime Bundle run #328 completed successfully for this exact SHA. Their artifacts were uploaded; the Android artifact ZIP digest is `1ea898f1413d557bddc74259e561aebf5e8c1c325846ee6ed8878a7fba8202db`, and runtime artifact ZIP digest is `9a8a69d709e59562367d23ad2371ca2c726aa63c16c686cff86e2e74eb64adc2`.
- Runtime job logs confirm the APK's embedded Box64 binary matches the runtime manifest at SHA-256 `d287dc0b4b64b92fd52b173aefe600156e89a491b6f1b6e531622dd184c05595`. This verifies APK/runtime Box64 identity, not device execution.
- This recheck does not change the renderer gate: the AHardwareBuffer transport smoke test uses a same-process `socketpair`; no Vulkan AHB import, DRI3/Present, embedded X11 server, Wine X11 window, or game presenter has been implemented.


## Execution recheck — 2026-12-09

- Branch head inspected: `main` at `924c2944e1b674c94aa1382e3bd99bbe38bfc123`.
- Android CI run #1060 for this exact SHA completed successfully (run ID `48064949344`; job `build`, conclusion `success`). Its uploaded artifact `moving-out-2-android-alpha` is 17,621,092 bytes; GitHub artifact ZIP digest: `sha256:14cb65cfc1fd9c37047a0719d7bb657078d3d7a5a2ae2725fdb72288b190e672`. This is an artifact archive digest, not a raw APK digest.
- The commit `924c2944` changes this audit document only. Build Runtime Bundle did not trigger for that docs-only path, so no runtime-bundle result is inferred for this SHA. The most recent runtime bundle evidence remains run #328 on `d3dd8b5bfd7cf5cd5cc3c03d8efdc0f373c3f0c3`.
- Re-inspected native probe at current `main`: it enumerates device extension names and reports device API/identity; it still does not query AHB external-memory properties, create/import an external Vulkan image, allocate/bind imported memory, or present an imported buffer. The Surface test still submits a generated clear frame once; no persistent game-frame loop is attached to Wine.
- Re-inspected requested controller audit commits: `eef6d77017bc0c5363fbad5af12fe93ba3b48ef9` is the GamepadTranslator Kotlin compilation fix; `935647cac9fbe2ef9801d111145b9b70dfcde764` fixes RectF width/height accessor usage. These are source-history checks, not physical controller tests.
- No new native renderer/controller implementation or physical-device verification was performed in this recheck. The exact blockers remain Vulkan AHB import, embedded X11 client/server, DRI3 1.2 + Present, persistent Android presenter, Wine X11 window, and DXVK/game frame proof.


## Execution recheck — 2026-12-21

- Branch head before this documentation update: `main` at `4049de8dceff6d9b4db5a9c70ccb18f613b24979`. The renderer audit's 2026-12-09 implementation snapshot is stale and is superseded by this section.
- Native source now contains `probeHardwareBufferVulkanImportNative` in `app/src/main/cpp/vulkan_probe.cpp`. It enumerates Vulkan devices, selects a device exposing `VK_ANDROID_external_memory_android_hardware_buffer`, resolves `vkGetAndroidHardwareBufferPropertiesANDROID`, allocates a GPU-sampled/GPU-color-output RGBA AHardwareBuffer, queries its Vulkan format properties, checks the required sampled-image and color-attachment format features, checks importable external-memory and compatible handle-type bits, checks the requested extent, creates an external-memory image, allocates imported memory, and binds it. This is a source-level implementation and CI compilation result; it is not evidence that any physical driver passed the probe.
- The AHardwareBuffer import probe does **not** yet consume a buffer received from a separate X11 process, does not validate DRI3 modifier negotiation, and does not provide GPU synchronization/fence transfer or a reusable imported-image lifetime. Its successful result must not be described as a DRI3 import or a working game display path.
- `GameSurfaceHost` remains a `SurfaceView` lifecycle wrapper. `probeCurrentSwapchain()` delegates to a one-shot diagnostic clear/present test. There is no persistent render loop or guest-image compositor connected to the SurfaceView.
- CI for exact source SHA `4049de8dceff6d9b4db5a9c70ccb18f613b24979`: Android CI #1070 (run ID `50623223282`) completed successfully; build job passed lint, unit tests, debug APK build, and APK verification. Artifact `moving-out-2-android-alpha` ID `17365540134`, size 17,630,479 bytes, archive SHA-256 `651d34c1457dc4a24f6824d93821e1663b3b58dfc0308801c19cf0d04282b45c`.
- Build Runtime Bundle #337 (run ID `50623223291`) completed successfully for the same SHA. Its standalone runtime artifact ID is `17364689822`, size 449,779,796 bytes, archive SHA-256 `771c9bc409fca4821b6986f4a14079f803e0c06587a8f0cf298e15a2ca3a00ec`. The matching APK/runtime build and binary audit steps passed.
- Publish Matched APK and Runtime Pre-release #73 (run ID `50623762064`) completed successfully after both build workflows. CI and artifact packaging are therefore green for `4049de8dceff6d9b4db5a9c70ccb18f613b24979`; this does not establish installation, physical GPU import, game rendering, FPS, or controller behavior on Snapdragon hardware.
- Requested controller history was rechecked: `eef6d77017bc0c5363fbad5af12fe93ba3b48ef9` corrected GamepadTranslator Kotlin compilation; `935647cac9fbe2ef9801d111145b9b70dfcde764` corrected RectF accessors. Current `GamepadTranslator` separates key-button and hat state, normalizes stick/trigger axes through the physical-device normalizer, and releases state on cancellation. `VirtualControllerView` is implemented as a View but remains gated from real in-game use until the renderer is connected.
- Remaining P0 gates are unchanged: (1) run the Android Vulkan Surface test on a physical device, (2) prove the Vulkan AHardwareBuffer import probe on the active Qualcomm system driver, (3) implement persistent presentation and GPU synchronization, (4) implement embedded X11 core protocol, (5) implement DRI3 1.2 + Present and ancillary-FD AHardwareBuffer transfer, (6) prove Wine X11, DXVK D3D11, and the first Unity frame. Controller Phase 2 must remain gated; Phases 3–5 must not claim Wine/Box64/Unity runtime injection without an implemented adapter.
- No Turnip activation is claimed. Preserve the MIT license, Android 10+ floor, and Box64 + x86_64 Wine architecture.


## Execution recheck — 2026-12-22

- Re-fetched branch head and confirmed `main` at `637475828d2ca9e24b35c20bd1b0ba26371188f3` before this audit update. This is a documentation-only commit whose parent is `4049de8dceff6d9b4db5a9c70ccb18f613b24979`; it does not change the APK source or renderer implementation.
- Android CI #1071 (run ID `50798603463`) completed successfully for the exact `637475828d2ca9e24b35c20bd1b0ba26371188f3` SHA. The `build` job passed runtime/script validation, MO2X protocol layout verification, Wine XInput DLL build/package, Box64 native build, Android lint, unit tests, debug APK build, and APK verification.
- Artifact `moving-out-2-android-alpha` ID `17437630824` was uploaded by that exact run; size 17,631,949 bytes; GitHub artifact archive digest `sha256:32adaf6a344e13d968fa4154a82e88a6862e4ee5157f30d0d6c37c611458e4eb`. This is an APK artifact ZIP digest, not a raw APK digest. The artifact is currently listed as unexpired with expiry 2027-01-04T12:19:33Z.
- The current native AHardwareBuffer Vulkan import implementation remains source-level plus CI compilation evidence only. No device-side result is available here for Qualcomm system Vulkan import, GPU synchronization, repeated presentation, or surface lifecycle.
- No new renderer or controller runtime integration is inferred from this docs-only commit. Embedded X11, DRI3 1.2/Present, cross-process AHardwareBuffer FD handoff, persistent presenter, Wine X11 window, DXVK D3D11 frame, and Moving Out 2 first Unity frame remain unimplemented or unverified as listed above. Controller Phase 2 remains gated on the real game display path; Phases 3–5 still require explicit runtime-adapter implementation and tests before any Wine/Box64/Unity support claim.
- No Turnip activation, physical-device compatibility, gameplay, FPS, or controller-consumption claim is made. The MIT license, Android 10+ compatibility target, and Box64 + x86_64 Wine architecture remain unchanged.


## Execution recheck — 2026-12-23

- Re-fetched the latest commit list for `main`: head was `50bea5366b23f12ff6aedf475b37c1ed4f0c0e1c` before this audit update.
- Android CI #1072 (run ID `51059891782`) completed successfully for that exact SHA. Its `build` job passed runtime/script validation, MO2X protocol layout, Wine XInput build/package, Box64 native build, Android lint, unit tests, debug APK build, APK verification, and artifact upload.
- The exact-run artifact `moving-out-2-android-alpha` is ID `17546364196`, size 17,632,203 bytes, archive digest `sha256:745c37292e5531dd9e4c634c818c0258e4eec08352590e659448c16962d60d27`, expiry 2027-01-05T12:45:13Z. This is the ZIP archive digest, not the raw APK digest.
- No Runtime Bundle run was returned for the docs-only `50bea536` push; no runtime result is inferred for that SHA. The prior runtime result remains tied to its own earlier source SHA.
- Re-inspected `app/src/main/cpp/vulkan_probe.cpp`: the source now contains a manual AHardwareBuffer import probe that creates a GPU-usage RGBA buffer, queries `vkGetAndroidHardwareBufferPropertiesANDROID` and `VkAndroidHardwareBufferFormatPropertiesANDROID`, checks external image importability/compatible handle type, creates an external Vulkan image, intersects memory-type bits, performs dedicated imported-memory allocation, and binds the image. This is source implementation plus CI compilation evidence only; no successful device execution is available in this run.
- The probe does not yet query `VkAndroidHardwareBufferUsageANDROID` through `VkImageFormatProperties2` to obtain implementation-recommended AHardwareBuffer usage flags. The Vulkan specification describes this query as the way to obtain optimal Android-native usage flags for particular image creation parameters. Add this before generalizing beyond the controlled RGBA test allocation. The probe also stops after image-memory binding: it does not transition/sample/render the imported image, synchronize with an external producer, or present it.
- Vulkan specification additionally requires dedicated allocations for AHardwareBuffer-backed external images and defines reference ownership for imported buffers. The current probe uses a dedicated allocation and frees Vulkan memory before releasing its local AHardwareBuffer reference. These rules still need runtime validation on the active driver.
- Android Vulkan one-shot Surface clear/present remains separate from the AHardwareBuffer import probe. No continuous presenter, embedded X11 server, DRI3 1.2/Present, cross-process guest-buffer transport, Wine X11 window, DXVK D3D11 frame, or Moving Out 2 Unity frame is proven.
- Controller Phase 2 remains gated on the game display path. Phases 3–5 still require their specified device discovery, hotplug, canonical-state/runtime-adapter and profile/remapping work; Wine/Box64/Unity support must remain explicitly unsupported until a real adapter is implemented and tested.
- No Turnip activation, physical-device compatibility, gameplay, FPS, or controller-consumption claim is made. Preserve MIT licensing, Android 10+, and Box64 + x86_64 Wine.

## Execution recheck — 2026-12-26

- Re-fetched `main`; implementation head before this documentation-only addendum was `8000fc89ab6ef1d886fedce11d788ded658b1a90` (commit `fix(graphics): respect effective Vulkan instance API version`). The audit file blob fetched immediately before the write was `b35f5cd9c64e52d79673262c48f5e493becc462d`.
- Android CI #1079 (run ID `51787010626`) completed successfully for exact SHA `8000fc89ab6ef1d886fedce11d788ded658b1a90`. Its single build job passed runtime/script validation, MO2X protocol layout, Wine XInput build/package, Box64 native build, Android lint, unit tests, debug APK build, APK verification, and artifact upload.
- Runtime Bundle #343 (run ID `51787010676`) completed successfully for the same exact SHA. Its job passed YAML/shell validation, Wine XInput bridge build, standalone Box64 API 28 build, Wine x86_64 staging, DXVK release verification, ABI audit, runtime manifest v2 packaging, Kotlin tests, matching APK build, and provenance upload.
- Exact-SHA artifacts: APK artifact `17849840124`, 17,637,367 bytes, archive digest `sha256:9ed7a4ad5321ef7f96a5616f096a2d39ccb56d5083f3ce65c68cca89a705801a`; runtime artifact `17848904025`, 449,791,841 bytes, archive digest `sha256:85c17a40979b8a69b16804f2ed05e36cebc416f735f59305e56fc4af78353575`. Both artifacts were unexpired at inspection (2026-12-26); these are GitHub artifact ZIP digests, not raw APK or runtime payload digests.
- Re-inspected `app/src/main/cpp/vulkan_probe.cpp`. The import probe now requests Vulkan 1.1 when the loader supports it, falls back to Vulkan 1.0 with `VK_KHR_get_physical_device_properties2`, computes effective device API as the minimum of requested instance and physical-device API, checks AHB import dependencies (including `VK_EXT_queue_family_foreign`), queries external image format properties and `VkAndroidHardwareBufferUsageANDROID`, allocates using the returned Android usage mask, queries AHB memory/format properties, validates importability, format features, extent and memory-type intersection, then creates an external image and performs dedicated imported-memory allocation and binding.
- The probe still stops after image-memory binding. It does not transition/use the imported image, submit GPU work against it, export or import a synchronization fence/semaphore, transfer an AHardwareBuffer received from a separate X11 process, or present guest pixels. The transport smoke test remains a same-process socketpair test using Android's AHardwareBuffer Unix-socket handle API; it is not a Wine/X server transport session.
- The independent Surface probe creates a swapchain, clears one acquired image, submits once, presents once, waits for queue idle, and tears everything down. It is a one-shot generated diagnostic frame, not a persistent presenter or game-frame compositor.
- The current native probe does not yet establish a DXVK feature profile via `vkGetPhysicalDeviceFeatures2` plus required extension/feature checks. Do not infer DXVK 2.7.1 compatibility from packaging success.
- Exact remaining display gates: physical-device execution of the Vulkan Surface and AHB import probes; reusable import/use/presentation with correct GPU synchronization and lifetime; embedded X11 client/server; DRI3 1.2 + Present and cross-process buffer/fence transport; Wine X11 window; DXVK D3D11 frame; Moving Out 2 first Unity frame. No physical Snapdragon 855/865/888 evidence was supplied by CI.
- Controller Phase 2 remains gated on a functioning game display path. Phase 3 device discovery/hotplug/normalization and Phase 4 supported runtime adapters must be tested independently; Wine/Box64/Unity remain unsupported until an actual adapter is integrated. Phase 5 profile/remapping/persistence/import-export is not complete.
- No Turnip activation, gameplay, FPS, physical chipset compatibility, or in-game controller overlay is claimed. Preserve MIT licensing, Android 10+, and Box64 + x86_64 Wine.

## Execution recheck — 2026-12-30

- Re-fetched `main`: current implementation HEAD is `1d988916c1e116c17e393b7c50814df99be48df2` (`fix(graphics): drain timed-out AHB probe submissions before cleanup`). The branch head and audit blob were re-read immediately before this update; audit blob SHA was `94fc6e04a83fe05a2c5063aef2d8aa72a4a24c19`.
- Android CI #1084 (run ID `52524140058`) completed successfully for that exact SHA. The build job passed runtime/script validation, MO2X protocol layout, Wine XInput DLL build/package, Box64 native build, Android lint, unit tests, debug APK build, APK verification, and artifact upload.
- Runtime Bundle #346 (run ID `52524140092`) completed successfully for the same exact SHA. Its job passed YAML/shell validation, Wine XInput bridge build, standalone Box64 API 28 build, Wine x86_64 staging, DXVK release verification, ABI audit, runtime manifest v2 packaging, Kotlin tests, matching APK build, and provenance upload.
- Exact-SHA artifacts: APK artifact `18145449567`, 17,639,780 bytes, archive digest `sha256:6c24bea191ac56cd4c205d863887f9c05f3fe156cb17a4f4e2e75de95fac5f38`; Runtime Bundle artifact `18146397631`, 449,788,320 bytes, archive digest `sha256:6224e393748bd9ce7214a39225387cec43f6012eeeab90158ffab7389e0777b7`. Both were unexpired at inspection. These are GitHub artifact ZIP digests, not raw APK or extracted runtime payload digests.
- Re-inspected `app/src/main/cpp/vulkan_probe.cpp`. The AHB test now creates an image view, render pass and framebuffer for the imported image, submits a GPU color-clear, transitions through the render pass final layout to `VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL`, and waits on a fence. The timeout path now calls `vkQueueWaitIdle` before destroying the command pool/framebuffer/view, preventing cleanup while submitted work may still reference those objects. The return code from `vkQueueWaitIdle` is intentionally not treated as a successful GPU result; the probe still returns failure after the original fence timeout.
- Important scope limit: this proves only source implementation and CI compilation. No Android device log demonstrates that the AHB import or GPU clear executes successfully on Qualcomm's active system Vulkan driver. The clear result is not sampled or read back, and no guest-produced AHB is involved. The independent Android Surface probe remains a separate one-shot test, not a persistent presenter.
- Current upstream DXVK compatibility guidance was rechecked on 2026-12-30. DXVK 2.7+ requires Vulkan 1.3 and, for 2.7, `VK_KHR_maintenance5`; the upstream 2.7 requirements also include `VK_EXT_robustness2` with `nullDescriptor` and `robustBufferAccess2`, `VK_EXT_transform_feedback` for D3D10/11, at least 256 bytes of push constants, and descriptor indexing. DXVK 1.10.3 requires Vulkan 1.1. DXVK 3.x now requires Vulkan 1.4-class support plus its newer required extensions/features; do not select it for the Snapdragon targets based on Vulkan version string alone. Android/mobile driver support is not upstream-certified by DXVK. See the upstream [Driver Support wiki](https://github.com/doitsujin/dxvk/wiki/Driver-support) and [DXVK 2.7 requirements snapshot](https://github.com/doitsujin/dxvk/wiki/Driver-support/01ca957543934813485efd5c488093e2d996b108).
- The current native probe still does not query and report the complete DXVK-required feature/extension profile via `vkGetPhysicalDeviceFeatures2` and extension enumeration. Runtime packaging of DXVK 2.7.1 is not evidence that the selected Android Vulkan driver satisfies those requirements.
- Exact remaining display gates: physical execution of Android Surface and AHB probes; readback/sampling verification of imported AHB pixels; persistent host Vulkan presenter with resize/teardown and synchronization; embedded X11 client/server; DRI3 1.2 + Present with cross-process AHardwareBuffer and synchronization-FD transport; Wine X11 window; DXVK D3D11 frame; Moving Out 2 first Unity frame. No physical Snapdragon 855/865/888 result is available from GitHub Actions.
- Controller Phase 2 remains gated on the real game display path. Phases 3–5 retain their existing source foundations but still need the specified device-level hotplug/reconnect, canonical-state/runtime-adapter and profile/remapping/persistence validation. Do not claim Wine/Box64/Unity input support until the actual runtime adapter is integrated and tested.
- No Turnip activation, gameplay, FPS, physical chipset compatibility, or in-game controller overlay is claimed. Preserve MIT licensing, Android 10+, and Box64 + x86_64 Wine.
