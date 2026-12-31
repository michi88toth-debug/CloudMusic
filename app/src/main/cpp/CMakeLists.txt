cmake_minimum_required(VERSION 3.22.1)
project(tothify_fingerprint LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 11)
set(BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(FFT_LIB kissfft CACHE STRING "" FORCE)

include(FetchContent)
FetchContent_Declare(kissfft
    GIT_REPOSITORY https://github.com/mborgerding/kissfft.git
    GIT_TAG 131.1.0
    GIT_SHALLOW TRUE
)
FetchContent_GetProperties(kissfft)
if(NOT kissfft_POPULATED)
    FetchContent_Populate(kissfft)
endif()

# Chromaprint 1.5.1 expects the legacy KissFFT tools/kiss_fftr.c path.
# KissFFT 131.1.0 keeps this source in its repository root.
file(MAKE_DIRECTORY "${kissfft_SOURCE_DIR}/tools")
configure_file("${kissfft_SOURCE_DIR}/kiss_fftr.c" "${kissfft_SOURCE_DIR}/tools/kiss_fftr.c" COPYONLY)
configure_file("${kissfft_SOURCE_DIR}/kiss_fftr.h" "${kissfft_SOURCE_DIR}/tools/kiss_fftr.h" COPYONLY)

set(KISSFFT_ROOT "${kissfft_SOURCE_DIR}" CACHE PATH "" FORCE)
set(KISSFFT_SOURCE_DIR "${kissfft_SOURCE_DIR}" CACHE PATH "" FORCE)

FetchContent_Declare(chromaprint
    GIT_REPOSITORY https://github.com/acoustid/chromaprint.git
    GIT_TAG v1.5.1
    GIT_SHALLOW TRUE
)
FetchContent_MakeAvailable(chromaprint)

add_library(tothify_fingerprint SHARED chromaprint_jni.cpp)
target_include_directories(tothify_fingerprint PRIVATE "${chromaprint_SOURCE_DIR}/src")
target_link_libraries(tothify_fingerprint PRIVATE chromaprint)
