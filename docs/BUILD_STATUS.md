# Build Status

Status last verified: 2026-12-03 (UTC)

## Current main / CI evidence

- Branch: `main`
- Latest verified commit: `e68e33626379b7e6f6dbd5094e426bfba7bfd4c4`
- Commit: `fix(runtime): normalize duplicate paths in repository ZIP extraction`
- Commit URL: https://github.com/dnctf/Moving-Out-2-Android/commit/e68e33626379b7e6f6dbd5094e426bfba7bfd4c4
- Android CI: **PASS** — run #1032 (2026-12-03); run URL: https://github.com/dnctf/Moving-Out-2-Android/actions/runs/47019643103
- Runtime Bundle: **PASS** — run #310 (2026-12-03); run URL: https://github.com/dnctf/Moving-Out-2-Android/actions/runs/47019643093
- Both runs checked out the same `e68e336` main SHA.
- Android CI verified SDK/NDK setup, MinGW-w64, script validation, MO2X protocol layout, XInput DLL build/package, Box64 build/package, Gradle setup, lint, unit tests, debug APK build, APK verification, and artifact upload.
- Runtime Bundle verified SDK/NDK and dependencies, YAML/shell/Python validation, Wine XInput bridge, Box64 standalone API 28 build, signed Ubuntu Wine x86_64 staging, DXVK checksum, binary ABI audit, runtime manifest packaging/audit, Gradle unit tests, matching APK build, Box64 provenance, and artifact upload.

## Current verified artifacts

- Android artifact: `moving-out-2-android-alpha`, artifact ID `15678488298`, uploaded ZIP size 17,605,621 bytes, SHA-256 `c8fcd7d88afc40bb30991f5851a40d60c4c654e317714880418cbfc02556d579`; expires 2026-12-17.
- Android artifact URL: https://github.com/dnctf/Moving-Out-2-Android/actions/runs/47019643103/artifacts/15678488298
- Runtime artifact: `moving-out-2-runtime-310`, artifact ID `15678860994`, uploaded ZIP size 452,102,048 bytes, SHA-256 `1a5ddc4ecc59d4ac73cb853e022f4243f99f0b9a5ff74aff907d83d332da761a`; expires 2027-01-02.
- Runtime artifact URL: https://github.com/dnctf/Moving-Out-2-Android/actions/runs/47019643093/artifacts/15678860994
- These are Actions artifacts for commit `e68e336`. They are not proof of physical-device gameplay.

## Recent CI failure and correction

- Runtime Bundle #306 (commit `ba572e9`) built Box64, staged Wine, downloaded DXVK, and passed ABI audit, but failed at runtime packaging with exit code 126: `scripts/package_runtime_bundle.sh: Permission denied`.
- Root cause: the workflow invoked a repository shell script directly although its executable bit was not set.
- Commit `81982eef7c874e9faec66594ca333108f9f11eba` changed the workflow to invoke the packager explicitly with `bash scripts/package_runtime_bundle.sh`.
- Runtime Bundle #310 then passed the packaging, manifest audit, Kotlin unit tests, matched APK build, and artifact upload steps.
- Android CI #1028 for `ba572e9` passed all steps, including lint, unit tests, debug APK build and upload.
- Earlier #1017/#295 trigger-axis regression failures were fixed in commit `e670c041`; Android #1018 and Runtime #296 passed.
- Historical run `44693974536` was **cancelled** during Android SDK setup. Gradle setup, build, tests, and APK upload were skipped. It was not a Kotlin/source compilation failure and produced no APK.

## Foundation status and limitations

- Architecture packages exist for core model/state/config/logging, installation, runtime, compatibility, graphics, input, audio, and extracted UI views/state.
- Installation validation has staged SAF/filesystem checks for access, required files, metadata structure, PE architecture, compatibility, and launch readiness. Continue semantic parity testing. SAF permission revocation requires Android instrumentation/device coverage; JVM filesystem fixtures cannot fully test Android persisted URI permission revocation.
- PE inspection is a bounded structural analyzer, not a loader. PE/Unity metadata version detection has explicit limits and does not prove a particular game build is supported.
- Runtime bundle validation checks required components and binary formats. A valid manifest/layout does not prove dynamic linker closure, Android execution, Wine prefix initialization, Unity initialization, or successful rendering.
- Runtime session/process state, watchdog cleanup, and diagnostics foundations exist. Launch must remain blocked when native components or required runtime integration are absent; report `RUNTIME_NOT_INSTALLED` / `MISSING_NATIVE_COMPONENTS` honestly.
- `MainActivity.kt` is currently 882 lines. It still owns significant picker, settings, input, and runtime orchestration responsibilities; thin-Activity decomposition remains open.
- `RuntimeManager` and `WineSessionSupervisor` coexist; their responsibilities and the actual UI launch path still need consolidation and lifecycle tests.
- Vulkan probing is read-only enumeration. It does not test Android surface/swapchain presentation, DXVK rendering, Turnip correctness, or a game first frame.
- Runtime bundle workflow currently packages Box64, x86_64 Wine, DXVK and XInput. Turnip is not included by default; the workflow does not pass a verified `--turnip-so` input.
- Native Wine ARM64 is not established by the current x86_64 Wine + ARM64 Box64 bundle. This is a distinct feasibility/integration question, not something to infer from the APK build.
- No physical Huawei DBY2-W09 runtime/gameplay test is recorded. No proprietary game files or game binaries are committed.

## Next P0/P1 work

1. Continue extracting settings, SAF import, input and runtime lifecycle coordinators from the 882-line `MainActivity`.
2. Consolidate `RuntimeManager` and `WineSessionSupervisor` so one validated coordinator owns launch, stop, watchdog, logs and crash diagnostics.
3. Align SAF and filesystem validator semantics; add Android instrumentation for revoked persisted URI permissions.
4. Expand fixture coverage for valid installations, missing/zero-byte files, malformed metadata structures, PE boundary cases, and runtime state transitions.
5. Report device capability assessments separately from actual DXVK/Turnip rendering capability.
6. Decide on a legally redistributable, Adreno 660-compatible Turnip build before adding it to the bundle; verify its ELF ABI, ICD JSON and loader compatibility.
7. Run controlled native/runtime experiments on Huawei DBY2-W09 and preserve diagnostic ZIPs and exact binary hashes.

A successful CI/APK build does **not** imply Moving Out 2 is playable. Runtime readiness and gameplay remain unverified until native execution, Wine bootstrap, Unity initialization, graphics presentation and input/audio are demonstrated on a physical device.
