cmake_minimum_required(VERSION 3.22.1)
project(surveying_dxflib_android LANGUAGES CXX)
set(CMAKE_CXX_STANDARD 11)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(DXFLIB_SRC ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/qcad/src/3rdparty/dxflib/src)
add_library(dxflib STATIC
    ${DXFLIB_SRC}/dl_dxf.cpp
    ${DXFLIB_SRC}/dl_writer_ascii.cpp
)
set_target_properties(dxflib PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_include_directories(dxflib PUBLIC ${DXFLIB_SRC})
add_library(surveying_dxflib SHARED dxflib_jni.cpp)
target_link_libraries(surveying_dxflib PRIVATE dxflib)
