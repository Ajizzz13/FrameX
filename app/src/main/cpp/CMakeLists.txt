cmake_minimum_required(VERSION 3.22.1)
project(framex_audio CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(oboe REQUIRED CONFIG)

add_library(framex_audio SHARED
    audio_capture.cpp
    yuv_fallback.cpp)

target_link_libraries(framex_audio
    oboe::oboe
    log)

target_compile_options(framex_audio PRIVATE -Wall -Wextra -Werror)
