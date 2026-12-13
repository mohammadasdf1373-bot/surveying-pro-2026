# QCAD Engine Test APK

A separate Android application used only to diagnose the embedded QCAD ARM64 runtime.
It is not the Surveying Pro production UI.

## Test sequence

1. Check that Android's linker loads the QCAD native library.
2. Initialize the headless Qt/QCAD core on Android's main thread.
3. Select a DXF file. The test app copies it to its cache and calls the real
   `RDxfImporter` through `importToFile`.
4. The native bridge writes line-delimited JSON geometry records to
   `qcad_geometry.jsonl`; the app reports the importer result and output size.

This verifies the importer-to-geometry-export path, not visual rendering or
large-file performance. Those remain separate acceptance tests and must not be
claimed from a successful APK build alone.
