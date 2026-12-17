# Native-only canvas architecture

## Current state (0.20)

- `NativeCanvasActivity` is the launcher and application shell.
- `NativeCadCanvasView` is the only map canvas in the active application flow.
- The legacy `PlotView` renderer and its separate `CadView` implementation are removed from the active source tree.
- The unused legacy geometry pipeline (`CadEntity`, `GeometryStore`, `WorldRect`, `GeoJsonCadReader`) and its hatch-only helper types are removed.
- `NativeBridge` and the pinned `libucadmobile.so` are retained unchanged. Do not patch or replace the native library.
- `UsbSerialService` and the independent `KmlKmzImporter` utility are retained.

## Important scope

This is an architectural cleanup, not feature parity. The current native-only screen does not yet recreate all previous survey, CAD editing, snapping, measurement, parcel-splitting, GNSS, or total-station workflows. Those must be implemented directly against verified `NativeCadCanvasView` / `NativeBridge` APIs, without reintroducing a second renderer.

Do not call JNI methods merely because a declaration exists. Confirm native symbol/runtime support before wiring any operation. Keep all work on `feature/native-only-canvas-migration` until the user accepts it.

## Validation

CI APK build validates compilation and the pinned native engine payload. It does not replace installation and interaction tests on a physical Android device.
