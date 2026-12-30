cmake_minimum_required(VERSION 3.22.1)
project(j7litecam LANGUAGES CXX)

add_library(j7litecam SHARED
    j7_stacker.cpp
)

target_compile_options(j7litecam PRIVATE
    -O3
    -fno-exceptions
    -fno-rtti
    -ffast-math
    -fvisibility=hidden
    -Wall
    -Wextra
)

# Enable ARM NEON explicitly on 32-bit armeabi-v7a (Cortex-A53 in J7 Prime supports NEONv2).
# arm64-v8a always enables NEON unconditionally.
if(${ANDROID_ABI} STREQUAL "armeabi-v7a")
    target_compile_options(j7litecam PRIVATE -mfpu=neon)
endif()

# Zero-STL build: links only bionic libc and Android log library (tiny ~15 KB .so).
target_link_libraries(j7litecam
    log
)
