cmake_minimum_required(VERSION 3.21)
project(dwg_probe LANGUAGES C CXX)
include(ExternalProject)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Verified LibreDWG 0.13.3 release commit (annotated tag dereferenced).
set(LIBREDWG_GIT_REPOSITORY "https://github.com/LibreDWG/libredwg.git" CACHE STRING "LibreDWG source")
set(LIBREDWG_GIT_COMMIT "97c7225596c17430b82fd0161e7eff6beb5b1034" CACHE STRING "Pinned LibreDWG commit")
set(LIBREDWG_PREFIX "${CMAKE_BINARY_DIR}/libredwg-install")
set(LIBREDWG_SOURCE "${CMAKE_BINARY_DIR}/libredwg-src")

find_program(MAKE_EXECUTABLE NAMES gmake make REQUIRED)
find_program(SHELL_EXECUTABLE NAMES bash sh REQUIRED)
find_package(Threads REQUIRED)
find_package(ZLIB)

ExternalProject_Add(libredwg_external
 GIT_REPOSITORY "${LIBREDWG_GIT_REPOSITORY}"
 GIT_TAG "${LIBREDWG_GIT_COMMIT}"
 GIT_SHALLOW FALSE
 GIT_PROGRESS TRUE
 SOURCE_DIR "${LIBREDWG_SOURCE}"
 CONFIGURE_COMMAND "${SHELL_EXECUTABLE}" "${LIBREDWG_SOURCE}/autogen.sh"
  COMMAND "${LIBREDWG_SOURCE}/configure"
   "--prefix=${LIBREDWG_PREFIX}" --disable-shared --enable-static
   --disable-bindings --disable-write --disable-dxf --disable-json
   --disable-python --disable-werror
 BUILD_COMMAND "${MAKE_EXECUTABLE}" -j2
 INSTALL_COMMAND "${MAKE_EXECUTABLE}" install
 BUILD_IN_SOURCE TRUE
 UPDATE_DISCONNECTED TRUE
)

add_executable(dwg-probe main.cpp)
add_dependencies(dwg-probe libredwg_external)
target_include_directories(dwg-probe PRIVATE
 "${LIBREDWG_PREFIX}/include"
 "${LIBREDWG_PREFIX}/include/libredwg")
find_library(LIBREDWG_LIBRARY NAMES redwg libredwg
 PATHS "${LIBREDWG_PREFIX}/lib" "${LIBREDWG_PREFIX}/lib64" NO_DEFAULT_PATH)
if(NOT LIBREDWG_LIBRARY)
 set(LIBREDWG_LIBRARY "${LIBREDWG_PREFIX}/lib/libredwg.a")
endif()
target_link_libraries(dwg-probe PRIVATE "${LIBREDWG_LIBRARY}" Threads::Threads)
if(ZLIB_FOUND)
 target_link_libraries(dwg-probe PRIVATE ZLIB::ZLIB)
endif()
find_library(LIBREDWG_PCRE2_8 NAMES pcre2-8)
if(LIBREDWG_PCRE2_8)
 target_link_libraries(dwg-probe PRIVATE "${LIBREDWG_PCRE2_8}")
endif()
find_library(LIBREDWG_PCRE2_16 NAMES pcre2-16)
if(LIBREDWG_PCRE2_16)
 target_link_libraries(dwg-probe PRIVATE "${LIBREDWG_PCRE2_16}")
endif()
find_library(LIBREDWG_XML2 NAMES xml2)
if(LIBREDWG_XML2)
 target_link_libraries(dwg-probe PRIVATE "${LIBREDWG_XML2}")
endif()
if(UNIX)
 target_link_libraries(dwg-probe PRIVATE m)
endif()
set_target_properties(dwg-probe PROPERTIES BUILD_RPATH "${LIBREDWG_PREFIX}/lib;${LIBREDWG_PREFIX}/lib64")
install(TARGETS dwg-probe RUNTIME DESTINATION bin)
