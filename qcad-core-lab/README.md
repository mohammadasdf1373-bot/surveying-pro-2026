# QCAD real-core import proof

This target is deliberately separate from Surveying Pro's production CAD engine.

It compiles upstream QCAD targets from the pinned `third_party/qcad` submodule:
- `OpenNURBS`
- `dxflib` (as an upstream dependency only)
- `qcadcore`
- `qcadentity`
- `qcadoperations`
- `qcaddxf`, including QCAD's `RDxfImporter`

The probe imports a DXF into QCAD's `RDocument` backed by `RMemoryStorage` and `RSpatialIndexSimple`, then reports entity counts from that document. It is not the previous callback-counting demo and does not use the custom Android Canvas renderer.

## Current milestone boundary

This is a host-side native proof of QCAD's real importer. It is not yet the Android app integration and does not claim that QCAD's Qt renderer is running on Android. The next milestone is to build the same QCAD modules with Qt for Android, then connect QCAD's graphics scene/rendering path to the app without replacing the existing production engine.

## License

QCAD source code is GPLv3 with optional exceptions; dxflib has its own GPL-2.0-or-later terms. Review the licenses and distribution obligations before shipping linked binaries.
