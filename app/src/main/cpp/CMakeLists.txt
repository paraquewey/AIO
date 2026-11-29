cmake_minimum_required(VERSION 3.22.1)

project("aio_native" LANGUAGES CXX)

add_library(
    aio_native
    SHARED
    aio_native_engine.cpp
)

target_compile_features(aio_native PRIVATE cxx_std_17)

target_compile_options(
    aio_native
    PRIVATE
    -O3
    -ffast-math
    -fvisibility=hidden
    -Wall
    -Wextra
)

find_library(
    log-lib
    log
)

target_link_libraries(
    aio_native
    ${log-lib}
)
