cmake_minimum_required(VERSION 3.22.1)
project(surveyingpro_dwg LANGUAGES C CXX)

if(NOT ANDROID OR NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "Surveying Pro native DWG engine supports Android arm64-v8a only.")
endif()

set(PREBUILT "${CMAKE_CURRENT_LIST_DIR}/prebuilt/${ANDROID_ABI}")
set(INCLUDE_DIR "${PREBUILT}/include")
set(INTERNAL_INCLUDE "${INCLUDE_DIR}/libredwg-internal")

foreach(required
    "${PREBUILT}/lib/libredwg.a"
    "${PREBUILT}/lib/libxml2.so"
    "${INCLUDE_DIR}/dwg.h"
    "${INTERNAL_INCLUDE}/bits.h"
    "${INTERNAL_INCLUDE}/out_dxf.h"
    "${INTERNAL_INCLUDE}/config.h")
    if(NOT EXISTS "${required}")
        message(FATAL_ERROR "Required ARM64 native dependency missing: ${required}")
    endif()
endforeach()

add_library(redwg STATIC IMPORTED GLOBAL)
set_target_properties(redwg PROPERTIES IMPORTED_LOCATION "${PREBUILT}/lib/libredwg.a")

add_library(xml2 SHARED IMPORTED GLOBAL)
set_target_properties(xml2 PROPERTIES
    IMPORTED_LOCATION "${PREBUILT}/lib/libxml2.so"
    IMPORTED_SONAME "libxml2.so")

add_library(surveyingpro_dwg SHARED native_dwg_jni.cpp)
target_compile_features(surveyingpro_dwg PRIVATE cxx_std_17)
target_include_directories(surveyingpro_dwg PRIVATE
    "${INCLUDE_DIR}"
    "${INCLUDE_DIR}/libxml2"
    "${INTERNAL_INCLUDE}")
target_link_options(surveyingpro_dwg PRIVATE "-Wl,--no-undefined")
target_link_libraries(surveyingpro_dwg PRIVATE redwg xml2 log android m dl)
