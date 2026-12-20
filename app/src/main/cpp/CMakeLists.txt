cmake_minimum_required(VERSION 3.22)
project(flowfree LANGUAGES C CXX)

set(HEV_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/hev-socks5-tunnel)
set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)

# hev-socks5-tunnel 自带 CMakeLists（产出静态库 hev-socks5-tunnel）
add_subdirectory(${HEV_DIR} hev-build)

add_library(hev-socks5-tunnel-jni SHARED native-lib.cpp)

target_include_directories(hev-socks5-tunnel-jni PRIVATE
    ${HEV_DIR}/include
    ${HEV_DIR}/src
    ${CMAKE_CURRENT_SOURCE_DIR}
)

find_library(log-lib log)
target_link_libraries(hev-socks5-tunnel-jni hev-socks5-tunnel ${log-lib})
