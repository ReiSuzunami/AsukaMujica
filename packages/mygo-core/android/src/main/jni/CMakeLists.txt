# libmygojni.so: the thin JNI shim between mygo_core.runtime.NativeBridge and
# the Go c-shared engine libmygoplugin.so (loaded at runtime with dlopen on
# every ABI: arm64-v8a, armeabi-v7a, x86_64; a missing engine answers an error
# envelope instead of crashing).
cmake_minimum_required(VERSION 3.22.1)
project(mygojni C)

add_library(mygojni SHARED mygo_jni.c)

target_include_directories(mygojni PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_features(mygojni PRIVATE c_std_11)
target_compile_options(mygojni PRIVATE -Wall -Wextra -Werror=implicit-function-declaration -Wno-unused-function -fvisibility=hidden)

find_library(log-lib log)
target_link_libraries(mygojni PRIVATE ${log-lib} dl)

# Android 15+ 16 KB page-size devices.
target_link_options(mygojni PRIVATE "-Wl,-z,max-page-size=16384")
