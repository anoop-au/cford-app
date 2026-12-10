cmake_minimum_required(VERSION 3.22.1)
project(jackfruit C)

set(CMAKE_C_STANDARD 17)
set(CMAKE_C_STANDARD_REQUIRED ON)

add_library(jackfruit SHARED
    jackfruit_jni.c
    hw_probe.c
    kernel_bench.c
)

find_library(log-lib log)

target_compile_options(jackfruit PRIVATE
    -O3
    -fvisibility=hidden
    -Wall
    -Wextra
    -Wno-unused-parameter
)

target_link_libraries(jackfruit
    ${log-lib}
    dl
    m
)
