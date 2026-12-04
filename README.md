# Surveying Pro — CAD Engine Rewrite

A clean Android foundation focused on stable world-coordinate geometry and viewport-only navigation.

## Initial implementation
- Streaming DXF group-code reader (one DXF entity buffered at a time).
- Geometry stored in drawing/world coordinates.
- Uniform-grid spatial index; rendering queries only the current viewport.
- Camera-only pan and pinch zoom; geometry is never rescaled or rewritten during navigation.
- Median-based initial framing reduces the influence of isolated remote objects.
- New Drawing clears the active geometry store.

## Current DXF entities
LINE, POINT, LWPOLYLINE, legacy POLYLINE, CIRCLE and ARC. DXF entity true-color (420), indexed color (62), layer names and layer colors are carried into rendering. Block references, TEXT/MTEXT, HATCH, full ACI palette fidelity, GSI and instrument integration remain to be implemented.

Build and tests: GitHub Actions → Android Build → SurveyingPro-debug. The workflow runs `testDebugUnitTest` before `assembleDebug` on `dxf-engine-phase1`.


Color import validation includes normalization of layer true-color values into Android ARGB format.
