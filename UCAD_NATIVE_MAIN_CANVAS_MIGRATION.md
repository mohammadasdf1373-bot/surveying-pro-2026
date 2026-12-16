# uCAD native main-canvas migration — Surveying Pro 0.19

## Product target

The native uCAD surface becomes the one and only primary map canvas in Surveying Pro. All existing Surveying Pro tool groups and buttons remain visible in the same map screen and must execute against the same drawing model. No standalone uCAD screen or import-only preview remains in the final architecture.

## Audited starting point

- Starting commit: `673a5441e67b4d482eff0c5b9e9e10752c2aa104` (uCAD primary DWG/DXF import branch).
- Current map UI and tool wiring live in `MainActivity.kt`; `PlotView` is currently an approximately 90 KB inner Kotlin view with rendering, hit-testing, coordinate transforms, selection, CAD spatial queries, snap, and callbacks used by survey and parcel workflows.
- `UcadCadImportDialog` currently owns a separate native `SurfaceView` and provides preview, fit, zoom, generic touch forwarding, DWG/DXF open, and GeoJSON export.
- `NativeBridge` currently exposes: create/destroy, GL lifecycle, surface lifecycle, draw frame, open drawing by file descriptor, fit, zoom, generic touch, GIS export, has-drawing, open progress/cancel, and lifecycle.
- The original WaiWai build contains a decompiled 265-method `NativeBridge` declaration surface, including native draw/edit/measure, object choice, point queries, world/screen transforms, precise snap preferences, layer actions, vector import/export, save/undo, and selection properties. The initial Surveying Pro bridge had exposed only a small subset. The full declaration surface has now been restored in this migration branch; the next gate is symbol-by-symbol verification against the pinned `.so` and runtime validation of the needed calls. Surveying Pro's parcel algorithms still need an explicit adapter into the native model.

## Non-regression rule

Do not delete, hide, or bypass PlotView's production tool logic until equivalent native operations exist and pass parity tests. GSI/USB/GNSS acquisition, survey points, line workflows, CAD layer handling, snapping, selection, measurements, and parcel split workflows must remain operational throughout migration.

## Migration phases

### Phase 1 — Native canvas host in the main screen
- Extract the uCAD SurfaceView/session lifecycle from the dialog into a reusable native canvas host.
- Mount that host in the existing main map container, not in a dialog or separate Activity.
- Keep all existing toolbars and status/coordinate panels on the same screen.
- Establish a single camera/coordinate transform contract and surface lifecycle handling.
- Keep the current PlotView available as a compatibility/reference renderer during this phase.

### Phase 2 — Native drawing model bridge
Implement and verify native APIs (JNI plus native implementation) for:
- importing/appending vector entities and survey observations;
- retrieving world/screen transforms and coordinate readout;
- hit-testing and spatial queries;
- vertex/endpoint/intersection snapping;
- selection sets and entity metadata/layers;
- create/update/delete operations for points, lines, polylines, text, and supported CAD entities;
- layer visibility and style updates.

A Java/Kotlin declaration alone is not sufficient: every new JNI method must have a matching native implementation and be exercised on-device.

### Phase 3 — Tool migration
Connect each existing MainActivity action to the native model and canvas. Migrate in small groups: navigation and coordinates; point/GSI tools; line/polyline; selection and group operations; CAD editing/layers; dimensions; parcel workflows. Keep tool names, button placement, and Persian UI behavior consistent.

### Phase 4 — Renderer cutover
Only after geometry, camera, hit-testing, snapping, and editing parity tests pass, switch the main map canvas fully to uCAD and remove PlotView rendering from the production screen. Retain rollback until real-device validation is complete.

## Acceptance checklist

- [ ] Main screen has one map canvas; no import preview dialog.
- [ ] Every existing tool button remains visible in its existing tool group and has a working native action.
- [ ] DWG and DXF open directly in the main canvas.
- [ ] Survey points and GSI observations are displayed in the same native drawing model.
- [ ] USB total-station and GNSS workflows continue to update the native canvas.
- [ ] Pan, pinch zoom, fit, coordinate readout, selection, editing, and snap are verified.
- [ ] Parcel/split workflows pass the existing 0.19 regression cases.
- [ ] Large drawings are tested for memory use, frame responsiveness, and crash-free operation.
- [ ] CI build passes and APK is installed/tested on the target ARM64 phone.

## Immediate engineering gate

Before wiring UI actions, verify all 265 restored JNI declarations against the exported symbols in the pinned `.so`. The Android workflow now performs this symbol check during CI. Then validate the draw/edit/snap/query/save calls on-device and map Surveying Pro's existing data model and parcel algorithms onto the native model. Native source or a supported SDK is still preferable for any missing operations.
