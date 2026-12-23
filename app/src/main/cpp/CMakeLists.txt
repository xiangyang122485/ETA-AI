cmake_minimum_required(VERSION 3.22.1)

project(eta_adb_pairing CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)

add_compile_options(-fno-exceptions -fno-rtti -fdata-sections -ffunction-sections)
add_link_options(-Wl,--gc-sections,--exclude-libs,ALL)

# boringssl::crypto_static 由 prefab 从 io.github.vvb2060.ndk:boringssl 生成；
# SPAKE2 的声明在这个包的 openssl/curve25519.h 里，不需要额外的 spake2.h。
find_package(boringssl REQUIRED CONFIG)

add_library(eta_adb_pairing SHARED adb_pairing.cpp)
target_link_libraries(eta_adb_pairing log boringssl::crypto_static)
