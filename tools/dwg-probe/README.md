# dwg-probe

Native local LibreDWG diagnostic; no DWG content is uploaded.

JSON fields: path, size_bytes, detected_version, parse_result, error_code, error_bits_decoded, entity_count, layer_count, parse_time_ms, peak_memory_mb. Peak memory is process maximum RSS from getrusage; each batch file runs in a fresh process. Warning-only parse codes below DWG_ERR_CRITICAL count as ok and retain warning flags. The C++ enum binds all 14 Dwg_Error flags directly to constants from the installed public headers.

## Desktop
Build/install LibreDWG for the same host architecture, then:

    cmake -S tools/dwg-probe -B build/dwg-probe -DLIBREDWG_ROOT=/path/to/libredwg-prefix
    cmake --build build/dwg-probe --config Release
    ./build/dwg-probe/dwg-probe /path/to/sample.dwg

## Android arm64
Build/install LibreDWG for Android arm64 using the NDK helper (from the repository root). Set LIBREDWG_ROOT to that Android prefix, never a desktop prefix:

    export ANDROID_NDK_HOME=/path/to/android-ndk
    bash tools/build-libredwg-android.sh "$PWD/build/libredwg-android-arm64"

Then build the CLI against that prefix:

    cmake -S tools/dwg-probe -B build/dwg-probe-android -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-23 -DLIBREDWG_ROOT=/path/to/android-arm64-libredwg
    cmake --build build/dwg-probe-android --config Release

Run the executable in a compatible arm64 Android shell/runtime such as Termux. Static LibreDWG avoids shared-library loader-path issues. CMake rejects other Android ABIs and fails if the correct headers/library are absent.

## Aggregate

    bash bash tools/run-probe.sh /path/to/private-dwg-folder ./build/dwg-probe/dwg-probe

Scans recursively and writes aggregate JSON with success percentage, bit frequency, average time/memory and max peak RSS per size range: <1 MiB, 1–10 MiB, 10–50 MiB, >=50 MiB. Includes per-file rows. A process crash or OOM kill is retained as a failed record with null timing/memory fields and its exit code, rather than silently dropping the file. Review/redact local paths before sharing.
