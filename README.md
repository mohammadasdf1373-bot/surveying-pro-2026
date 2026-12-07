# Surveying Pro A — DWG Reader

This is an isolated, DWG-first Android viewer branch. It intentionally does not include the legacy surveying workflows. The goal is to measure and improve DWG open, conversion, entity ingestion, and viewport rendering independently without changing the main Surveying Pro app.

## Pipeline
1. Android copies the selected DWG to app cache using a buffered stream.
2. A local WebView module Worker runs the pinned/patched LibreDWG WebAssembly converter.
3. DWG is converted to DXF in bounded chunks.
4. The DXF stream reader parses entities off the UI thread.
5. Geometry is inserted in batches while CAD redraw is suspended; one redraw is requested after import completes.
6. The viewport uses spatial culling and batched Canvas drawing.

## Controls
- Open DWG
- Fit drawing
- Clear drawing
- Pan with one finger; pinch to zoom

## Build
GitHub Actions → Android Build → `SurveyingPro-A-DWG-Reader`.

## Important
A successful build is not proof that every DWG works or that a particular file is fast. Validate with the same large real-world DWG, record conversion time, parse time, entity count, peak memory, and device model. LibreDWG is GPL-3.0; retain corresponding source, notices, and build scripts with distributions.
