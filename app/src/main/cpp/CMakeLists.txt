cmake_minimum_required(VERSION 3.22.1)
project(enmresampler LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Resampler sources: a local copy in app/src/main/cpp/oboe_resampler (offline build)
# or the Oboe 1.9.3 sources downloaded at configure time.
set(LOCAL_RES ${CMAKE_CURRENT_SOURCE_DIR}/oboe_resampler)
set(EXTRA_INCLUDES "")

if(EXISTS ${LOCAL_RES}/MultiChannelResampler.cpp)
    set(RES_DIR ${LOCAL_RES})
else()
    include(FetchContent)
    FetchContent_Declare(oboe_src
        URL https://github.com/google/oboe/archive/refs/tags/1.9.3.zip)
    FetchContent_GetProperties(oboe_src)
    if(NOT oboe_src_POPULATED)
        FetchContent_Populate(oboe_src)
    endif()
    set(RES_DIR ${oboe_src_SOURCE_DIR}/src/flowgraph/resampler)
    set(EXTRA_INCLUDES ${oboe_src_SOURCE_DIR}/include ${oboe_src_SOURCE_DIR}/src)
endif()

file(GLOB RES_SRC CONFIGURE_DEPENDS ${RES_DIR}/*.cpp)

add_library(enmresampler SHARED resampler_jni.cpp ${RES_SRC})

target_include_directories(enmresampler PRIVATE ${RES_DIR} ${EXTRA_INCLUDES})
target_compile_definitions(enmresampler PRIVATE RESAMPLER_OUTER_NAMESPACE=enmrs)
# No -ffast-math: NaN checks in the JNI code must keep working.
target_compile_options(enmresampler PRIVATE -O3 -fvisibility=hidden)
# 16 KB page alignment (Android 15+ devices).
target_link_options(enmresampler PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(enmresampler PRIVATE log)

# Native AAudio output driver (NativeAAudioSink JNI class).
# Only API 26 symbols are linked directly; newer ones are resolved with dlsym at runtime.
add_library(enmaaudio SHARED aaudio_sink_jni.cpp)

target_compile_options(enmaaudio PRIVATE -O3 -fvisibility=hidden)
# 16 KB page alignment (Android 15+ devices).
target_link_options(enmaaudio PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(enmaaudio PRIVATE aaudio log dl)
