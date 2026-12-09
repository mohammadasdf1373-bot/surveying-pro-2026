cmake_minimum_required(VERSION 3.22)
project(qcad_core_import_probe LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Use the exact QCAD source pinned by the parent repository's git submodule.
get_filename_component(QCAD_SOURCE_DIR
    "${CMAKE_CURRENT_LIST_DIR}/../third_party/qcad" ABSOLUTE)
if(NOT EXISTS "${QCAD_SOURCE_DIR}/src/io/dxf/RDxfImporter.cpp")
    message(FATAL_ERROR "Pinned QCAD source is missing: ${QCAD_SOURCE_DIR}")
endif()

set(BUILD_QT6 ON CACHE BOOL "Build QCAD against Qt 6" FORCE)
include("${QCAD_SOURCE_DIR}/CMakeInclude.txt")

# Make Qt imported targets visible to the top-level probe target as well as
# to the upstream QCAD subdirectories.
find_package(Qt6 REQUIRED COMPONENTS Core Widgets Concurrent Gui Network OpenGL Sql Svg Xml PrintSupport Qml)

# These are QCAD's own upstream CMake targets. No local DXF parser or
# replacement entity model is compiled in this proof.
add_subdirectory("${QCAD_SOURCE_DIR}/src/3rdparty/opennurbs"
                 "${CMAKE_BINARY_DIR}/qcad-opennurbs")
add_subdirectory("${QCAD_SOURCE_DIR}/src/3rdparty/dxflib"
                 "${CMAKE_BINARY_DIR}/qcad-dxflib")
add_subdirectory("${QCAD_SOURCE_DIR}/src/core"
                 "${CMAKE_BINARY_DIR}/qcad-core")
add_subdirectory("${QCAD_SOURCE_DIR}/src/entity"
                 "${CMAKE_BINARY_DIR}/qcad-entity")
add_subdirectory("${QCAD_SOURCE_DIR}/src/operations"
                 "${CMAKE_BINARY_DIR}/qcad-operations")
add_subdirectory("${QCAD_SOURCE_DIR}/src/io/dxf"
                 "${CMAKE_BINARY_DIR}/qcad-dxf-importer")

add_executable(qcad_core_import_probe main.cpp)
target_include_directories(qcad_core_import_probe PRIVATE
    "${QCAD_SOURCE_DIR}/src/core"
    "${QCAD_SOURCE_DIR}/src/core/math"
    "${QCAD_SOURCE_DIR}/src/entity"
    "${QCAD_SOURCE_DIR}/src/operations"
    "${QCAD_SOURCE_DIR}/src/io/dxf"
)
target_link_libraries(qcad_core_import_probe PRIVATE
    qcaddxf
    qcadoperations
    qcadentity
    qcadcore
    Qt6::Core
    Qt6::Gui
    Qt6::Widgets
)
