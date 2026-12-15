# uCAD primary CAD import path (0.19)

- Both DWG and DXF are opened by the same native `libucadmobile.so` engine through `NativeBridge.nativeOpenDrawingFd`.
- The previous Kotlin `DxfStreamReader` and legacy DXF parser have been removed from the MainActivity import flow.
- After native parsing, `nativeExportGis` writes vector geometry; `GeoJsonCadReader` streams it into the active `GeometryStore` and `PlotView`.
- The import is additive: survey points and already-loaded geometry remain in the map.
- `PlotView` remains the shared interactive renderer for survey editing, snapping and parcel tools. Native GL renderer migration is a distinct next phase.

The native library was checked for the exported JNI symbols `nativeOpenDrawingFd` and `nativeExportGis`. CI and real-device DWG/DXF tests are required before release.