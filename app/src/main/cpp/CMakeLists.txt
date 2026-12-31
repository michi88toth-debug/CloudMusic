cmake_minimum_required(VERSION 3.22.1)
project(tothify_fingerprint LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 11)
set(BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(FFT_LIB kissfft CACHE STRING "" FORCE)
set(KISSFFT_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/chromaprint-src/src/3rdparty/kissfft" CACHE PATH "" FORCE)
include(FetchContent)
FetchContent_Declare(chromaprint
    URL https://github.com/acoustid/chromaprint/archive/refs/tags/v1.5.1.tar.gz
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE
    SOURCE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/chromaprint-src")
FetchContent_MakeAvailable(chromaprint)
add_library(tothify_fingerprint SHARED chromaprint_jni.cpp)
target_include_directories(tothify_fingerprint PRIVATE "${chromaprint_SOURCE_DIR}/src")
target_link_libraries(tothify_fingerprint PRIVATE chromaprint)
