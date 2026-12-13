# QCAD Android ARM64 port status

## Scope

This directory is an isolated native-port experiment. It does not replace the production Surveying Pro CAD engine and is not yet linked into the Android app.

## Native build target

The dedicated workflow `.github/workflows/qcad-android-arm64.yml` installs Qt for Android and the Android NDK, then configures this project with Qt's Android CMake toolchain for `arm64-v8a`.

The intended native library is `libsurveying_qcad.so`. Its link graph includes the upstream QCAD core, entity, operations, DXF importer, and Qt libraries.

## Acceptance gates

1. The Qt Android toolchain is installed and CMake configuration completes.
2. Upstream QCAD targets compile for Android `arm64-v8a`.
3. The JNI shared library links and is verified as an AArch64 ELF shared object.
4. The JNI library is packaged into a separate test APK without changing the production app.
5. A Qt Android application bootstrap is added and the real `RDxfImporter` is invoked on a test DXF.
6. DXF regression tests confirm HATCH, blocks, polylines, entity counts, extents, and large-file behavior.
7. Only after these gates pass is integration with the Surveying Pro drawing surface considered.

## Important limitation

A successful Gradle build of the existing Surveying Pro APK is not evidence that QCAD has been compiled or executed on Android. Likewise, a successful native-library link is not evidence that Qt has been bootstrapped or that the importer has run on a device.
