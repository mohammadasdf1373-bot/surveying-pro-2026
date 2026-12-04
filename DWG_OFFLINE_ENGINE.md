# Offline DWG engine investigation

## Decision

Keep the native Kotlin DXF reader as the common import path. DWG should be converted locally to DXF, then passed into the same entity pipeline. Do not replace the native CAD editor with a viewer-only application.

## Free offline route examined

The public izCAD project demonstrates an Android offline workflow based on `@mlightcad/libredwg-web` (LibreDWG compiled to WebAssembly) in a dedicated Web Worker. The worker converts DWG to DXF locally. This is a useful architecture reference, not code to copy wholesale.

Important limitations:
- izCAD is a viewer, not an editable CAD engine.
- Its project declares GPL-3.0-only. LibreDWG is also GPL-3.0. Shipping this parser may create source-distribution and license obligations; review before release.
- The demonstrated conversion path reads the DWG into an ArrayBuffer and returns a converted DXF ArrayBuffer. This can temporarily hold both files in memory, so it is not automatically safe for very large drawings.
- LibreDWG documents conversion coverage as incomplete; some DWG entities or vendor-specific objects may not survive conversion.

## Proposed integration boundary

1. Detect DWG by its binary signature before treating the file as text DXF.
2. Run the LibreDWG WASM parser in an isolated worker, never on the Android UI thread.
3. Convert to a temporary local DXF file (prefer a file-backed output path or chunked transfer; avoid creating another full-size String).
4. Feed the converted DXF stream into `DxfStreamReader`.
5. Keep the original DWG untouched; show a clear error if the converter reports unsupported/corrupt content or memory exhaustion.
6. Preserve layer names, blocks, units and model-space coordinates where the converter exposes them.
7. Ship the corresponding worker/WASM source and notices if this GPL route is selected.

## Why not copy izCAD directly?

It would bring a separate React/Capacitor viewer and its own rendering model. That would not provide Surveying Pro's native editing, survey tools, total-station workflow or existing CAD interactions. Reuse the converter concept and test files, not the viewer UI.

## Alternative

ODA Drawings SDK is the professional route to evaluate if broad DWG fidelity, large-file handling and a cleaner commercial integration are required. It is not assumed to be free; obtain current licensing terms and Android SDK access before committing to it.

## Current DXF phase

The current branch adds section-aware streaming, legacy POLYLINE, CIRCLE and ARC support, parser regression tests, live import progress, cached entity bounds and a bounded fit-to-view sample. The full drawing geometry and spatial index are still retained in memory. Large-file profiling and disk-backed geometry remain required before claiming support for 100 MB+ drawings.
