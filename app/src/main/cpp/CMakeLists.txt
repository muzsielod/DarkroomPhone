cmake_minimum_required(VERSION 3.22)
project(darkroom_heif LANGUAGES C CXX)

if(NOT DEFINED NATIVE_PREFIX)
    message(FATAL_ERROR "NATIVE_PREFIX must point to the installed x265 and libheif libraries")
endif()

find_package(Threads REQUIRED)
find_library(HEIF_LIBRARY heif PATHS "${NATIVE_PREFIX}/lib" NO_DEFAULT_PATH NO_CMAKE_FIND_ROOT_PATH REQUIRED)
find_library(X265_LIBRARY x265 PATHS "${NATIVE_PREFIX}/lib" NO_DEFAULT_PATH NO_CMAKE_FIND_ROOT_PATH REQUIRED)
find_library(Z_LIBRARY z REQUIRED)

add_library(darkroom_heif SHARED native_heif10.cpp)
target_compile_features(darkroom_heif PRIVATE cxx_std_17)
target_include_directories(darkroom_heif PRIVATE "${NATIVE_PREFIX}/include")
target_compile_options(darkroom_heif PRIVATE -O3 -fexceptions -frtti)
target_link_libraries(darkroom_heif PRIVATE
    "${HEIF_LIBRARY}"
    "${X265_LIBRARY}"
    Threads::Threads
    ${CMAKE_DL_LIBS}
    "${Z_LIBRARY}"
    m
    log
)
