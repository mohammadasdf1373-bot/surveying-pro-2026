# DWG processing hardening — Surveying Pro v31

This release retains the pinned `@mlightcad/libredwg-web 0.9.10` WebAssembly runtime used by v30. The runtime package is pinned and its npm tarball SHA-1 is checked during CI.

## v31 integration safeguards

- Validate the complete input length and sequential chunk writes before native parsing.
- Check the DWG file signature before calling the native decoder.
- Read DXF output in exact bounded chunks; detect short reads instead of silently emitting incomplete data.
- Discard the WebAssembly instance after any failure or trap; a trapped instance is never reused.
- Keep DWG processing in a dedicated worker and leave the original drawing untouched on failure.

These safeguards reduce avoidable input, transfer, and worker-lifecycle faults. They do not prove that every native parser memory-safety defect in LibreDWG is fixed. A native `memory access out of bounds` occurring inside the decoder requires an upstream parser/build fix and regression testing against a diverse DWG corpus. The v31 APK must therefore be described as hardened, not as universally immune to malformed or unsupported DWG files.

## License

The bundled LibreDWG component is GPL-3.0. Preserve its notices and provide corresponding source and other materials required by the license when distributing the APK.
