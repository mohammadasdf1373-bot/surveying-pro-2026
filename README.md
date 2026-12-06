# Surveying Pro — Version 30 CAD Engine Rebuild

This branch is the independent Version 30 rebuild. The previous app line is not overwritten.

## Implemented in this branch
- Sequential DXF reader for LINE, POINT, LWPOLYLINE, legacy POLYLINE/VERTEX, ARC, CIRCLE, ELLIPSE, planar 3DFACE/SOLID/TRACE, TEXT, MTEXT and basic DIMENSION entities.
- BLOCK definition collection and INSERT expansion with block base points, scaling, rotation and MINSERT row/column arrays.
- Layer-name preservation, ACI/true-color resolution, layer visibility controls, text annotation rendering and basic dimension-line rendering.
- HATCH import for polyline boundary paths, solid fills and simple pattern definitions.
- Batch entity ingestion, world-coordinate geometry and a uniform-grid viewport spatial index.
- Camera pan, pinch zoom and fit drawing.
- Boundary loop assembly with drawing-unit endpoint tolerance; ambiguous branch junctions are reported rather than guessed.
- Reusable boundary geometry and an initial solid/pattern hatch renderer.
- Offline DWG conversion integration using pinned `@mlightcad/libredwg-web 0.7.9` WebAssembly in a dedicated Web Worker. The Android bridge streams source and output data in bounded chunks; the generated DXF is passed into the same DXF reader.
- GPL-3.0 license text is included in `COPYING` and is available from the app's "مجوزها" control.

## Build
GitHub Actions → Android Build → `SurveyingPro-debug`.

The workflow downloads the pinned LibreDWG package, verifies its tarball checksum, copies its JavaScript/WASM runtime and GPL notice into Android assets, runs unit tests, then builds the APK.

## Important current scope
This is an incremental engine rebuild, not yet the complete legacy Surveying Pro feature set. The current renderer is still a 2D subset. It does not yet cover all DXF edge-based/curved HATCH boundaries, advanced text formatting and font/style fidelity, full dimension styles and arrowheads, nested/annotative blocks, Xrefs, raster images, proxy entities, 3D solids/surfaces, every linetype/lineweight, or all paper-space layouts. It also does not yet restore the previous total-station/GNSS/surface-design workflows. The new DWG conversion path must be tested against real drawings from multiple AutoCAD generations before being considered production-ready. Very large files remain subject to available device memory and LibreDWG limitations.

## Licensing
LibreDWG is GPL-3.0. See `COPYING` and `docs/THIRD_PARTY_LIBREDWG.md`. Distributions containing the GPL runtime must meet GPL source, notice and installation-information requirements. Keep the corresponding source and build scripts available with every APK release.
