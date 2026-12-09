cmake_minimum_required(VERSION 3.22.1)
project("cpulatency" CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(
    cpulatency
    SHARED
    cpu_latency.cpp
)

target_compile_options(
    cpulatency
    PRIVATE
    -Wall
    -Wextra
)

target_link_libraries(
    cpulatency
    log
)

# Android 15+ devices can run with 16 KB pages; align the LOAD segments so the
# "app is not 16 KB compatible" dialog does not fire on this library.
target_link_options(
    cpulatency
    PRIVATE
    "-Wl,-z,max-page-size=16384"
)
