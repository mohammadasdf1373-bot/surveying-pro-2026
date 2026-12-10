cmake_minimum_required(VERSION 3.22)
project(surveying_qcad_android LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# This target is built only with Qt's Android toolchain. Keep the ABI and
# Android API level explicit so the resulting JNI library is compatible with
# Surveying Pro's minSdk and the Android NDK used by the app.
if(ANDROID)
    if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
        message(FATAL_ERROR "QCAD Android port currently supports arm64-v8a only; got: ${ANDROID_ABI}")
    endif()
    set(ANDROID_PLATFORM android-23 CACHE STRING "Minimum Android API" FORCE)
    set(CMAKE_ANDROID_STL_TYPE c++_shared CACHE STRING "Android C++ runtime" FORCE)
endif()

get_filename_component(QCAD_SOURCE_DIR "${CMAKE_CURRENT_LIST_DIR}/../third_party/qcad" ABSOLUTE)
if(NOT EXISTS "${QCAD_SOURCE_DIR}/src/io/dxf/RDxfImporter.cpp")
    message(FATAL_ERROR "Pinned QCAD RDxfImporter source is missing")
endif()

set(BUILD_QT6 ON CACHE BOOL "Build QCAD against Qt 6" FORCE)
include("${QCAD_SOURCE_DIR}/CMakeInclude.txt")

find_package(Qt6 REQUIRED COMPONENTS Core Gui Widgets Concurrent Network OpenGL Sql Svg Xml PrintSupport Qml)

add_subdirectory("${QCAD_SOURCE_DIR}/src/3rdparty/opennurbs" "${CMAKE_BINARY_DIR}/qcad-opennurbs")
add_subdirectory("${QCAD_SOURCE_DIR}/src/3rdparty/dxflib" "${CMAKE_BINARY_DIR}/qcad-dxflib")
add_subdirectory("${QCAD_SOURCE_DIR}/src/core" "${CMAKE_BINARY_DIR}/qcad-core")
add_subdirectory("${QCAD_SOURCE_DIR}/src/entity" "${CMAKE_BINARY_DIR}/qcad-entity")
add_subdirectory("${QCAD_SOURCE_DIR}/src/operations" "${CMAKE_BINARY_DIR}/qcad-operations")
add_subdirectory("${QCAD_SOURCE_DIR}/src/io/dxf" "${CMAKE_BINARY_DIR}/qcad-dxf-importer")

add_library(surveying_qcad SHARED qcad_android_jni.cpp)
target_include_directories(surveying_qcad PRIVATE
    "${QCAD_SOURCE_DIR}/src/core"
    "${QCAD_SOURCE_DIR}/src/core/math"
    "${QCAD_SOURCE_DIR}/src/entity"
    "${QCAD_SOURCE_DIR}/src/operations"
    "${QCAD_SOURCE_DIR}/src/io/dxf"
)
target_link_libraries(surveying_qcad PRIVATE
    qcaddxf qcadoperations qcadentity qcadcore
    Qt6::Core Qt6::Gui Qt6::Widgets
)

# Trigger the dedicated Android arm64 QCAD cross-compilation workflow.
