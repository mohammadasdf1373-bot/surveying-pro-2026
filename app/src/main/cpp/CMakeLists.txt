cmake_minimum_required(VERSION 3.22.1)
project(surveyingpro_dwg LANGUAGES C CXX)

if(NOT ANDROID)
    message(FATAL_ERROR "This native DWG bridge is Android-only.")
endif()
if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "Only arm64-v8a is supported; got ${ANDROID_ABI}")
endif()

set(PREBUILT "${CMAKE_CURRENT_LIST_DIR}/prebuilt/${ANDROID_ABI}")
set(THIRD_PARTY_INCLUDE "${PREBUILT}/include")

foreach(required
    "${PREBUILT}/lib/libredwg.a"
    "${PREBUILT}/lib/libxml2.a"
    "${THIRD_PARTY_INCLUDE}/dwg.h"
    "${THIRD_PARTY_INCLUDE}/libxml2/libxml/parser.h")
    if(NOT EXISTS "${required}")
        message(FATAL_ERROR "Required Android ARM64 static dependency missing: ${required}")
    endif()
endforeach()

add_library(redwg STATIC IMPORTED GLOBAL)
set_target_properties(redwg PROPERTIES IMPORTED_LOCATION "${PREBUILT}/lib/libredwg.a")

add_library(xml2 STATIC IMPORTED GLOBAL)
set_target_properties(xml2 PROPERTIES IMPORTED_LOCATION "${PREBUILT}/lib/libxml2.a")

add_library(surveyingpro_dwg SHARED native_dwg_jni.cpp)
target_compile_features(surveyingpro_dwg PRIVATE cxx_std_17)
target_include_directories(surveyingpro_dwg PRIVATE
    "${THIRD_PARTY_INCLUDE}"
    "${THIRD_PARTY_INCLUDE}/libredwg"
    "${THIRD_PARTY_INCLUDE}/libxml2")

target_link_options(surveyingpro_dwg PRIVATE "-Wl,--no-undefined")
target_link_libraries(surveyingpro_dwg PRIVATE
    "-Wl,--start-group"
    redwg
    xml2
    "-Wl,--end-group"
    log
    android
    m
    dl)
