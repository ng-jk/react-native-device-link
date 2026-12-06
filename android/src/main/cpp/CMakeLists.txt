cmake_minimum_required(VERSION 3.13)
project(devicelink_uvc C)

# UVC streaming over usbfs (see uvc_stream.c). No third-party code.
add_library(devicelink-uvc SHARED uvc_stream.c)
target_compile_options(devicelink-uvc PRIVATE -Wall -Wextra -Wno-unused-parameter -O2)
target_link_libraries(devicelink-uvc log)
# 16 KB page alignment (required for apps targeting Android 15+ on 16 KB devices).
target_link_options(devicelink-uvc PRIVATE "-Wl,-z,max-page-size=16384")
