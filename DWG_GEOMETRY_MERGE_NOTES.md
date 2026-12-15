# DWG geometry merge

The uCAD workspace opens DWG files with the native engine. The user can then choose **انتقال هندسه** to export vector geometry as GeoJSON through the native GIS exporter. Surveying Pro streams the GeoJSON feature collection into `GeoJsonCadReader`, appends the resulting `CadEntity` objects to the active `PlotView` geometry store, and keeps existing survey points and CAD entities intact.

The transfer is isolated on `feature/ucad-dwg-geometry-merge-0.19` until CI and on-device DWG export/import are verified.