# DXF Streaming Lab

This branch experiments with reducing Android heap pressure during ASCII DXF import.

- The BLOCKS section remains indexed for INSERT resolution.
- The potentially large ENTITIES section is spooled to a temporary file.
- ENTITIES records are parsed and emitted one at a time rather than building a second full in-memory entity tree.
- Imported geometry is still retained for the current drawing renderer, so this is a first-stage memory reduction, not a fully incremental renderer.

Validation required: Android build, representative DXF correctness tests, large-file memory profiling, and regression tests for POLYLINE, INSERT, TEXT/MTEXT and HATCH.
