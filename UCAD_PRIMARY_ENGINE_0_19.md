# uCAD native engine — architecture reference

The active application architecture is now the native-only canvas introduced in Surveying Pro 0.20.

- `NativeCanvasActivity` hosts the application shell and file-open flow.
- `NativeCadCanvasView` is the single map surface.
- `NativeBridge` is the Java/JNI boundary to the existing native engine.
- The existing `libucadmobile.so` is a pinned engine binary and must remain unmodified.

The former Kotlin `PlotView` renderer, `CadView`, and their separate geometry store/import pipeline are retired and must not be restored as a fallback renderer.

Future tools must be integrated into the single native canvas. Before using a JNI entry point, verify that the exact native symbol exists and that its contract is understood; a Java native declaration alone is not proof of implementation.

The current APK is an architectural baseline only. It does not claim that all former Surveying Pro tools have been rebuilt or validated on a physical device.
