cmake_minimum_required(VERSION 3.16)
project(qcad_dxflib_probe LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 11)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(DXFLIB_SRC ${CMAKE_CURRENT_SOURCE_DIR}/../third_party/qcad/src/3rdparty/dxflib/src)

add_library(dxflib STATIC
    ${DXFLIB_SRC}/dl_dxf.cpp
    ${DXFLIB_SRC}/dl_writer_ascii.cpp
)
target_include_directories(dxflib PUBLIC ${DXFLIB_SRC})

add_executable(qcad_dxf_probe main.cpp)
target_link_libraries(qcad_dxf_probe PRIVATE dxflib)
