# Retired legacy geometry merge path

This document describes a former workflow that exported native geometry to GeoJSON, parsed it into `CadEntity` objects, and appended it to the old `PlotView` geometry store.

That workflow has been retired. The legacy `GeometryStore`, `GeoJsonCadReader`, and `PlotView` pipeline have been removed from the active source tree.

Do not use this document as implementation guidance for the current application. DWG/DXF display and editing must remain inside the single uCAD-backed `NativeCadCanvasView` path.
