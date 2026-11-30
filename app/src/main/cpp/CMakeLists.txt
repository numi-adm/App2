cmake_minimum_required(VERSION 3.18.1)
project("roblox_dash" C)

# bot_core.c ถูกแทนที่ด้วย Rust (src/main/rust/bot_core_rs) — build ผ่าน cargo-ndk ใน CI
add_library(
    roblox_dash
    SHARED
    native_core.c
)

# Rust staticlib ที่ cargo-ndk สร้างไว้ต่อ ABI (เฉพาะ bot matching/color/roi)
add_library(roblox_bot_rust STATIC IMPORTED)
set_target_properties(roblox_bot_rust PROPERTIES
    IMPORTED_LOCATION "${CMAKE_CURRENT_SOURCE_DIR}/rustlibs/${ANDROID_ABI}/libroblox_bot_rust.a"
)

find_library(
    log-lib
    log
)

find_library(
    m-lib
    m
)

find_library(
    dl-lib
    dl
)

target_link_libraries(
    roblox_dash
    roblox_bot_rust
    ${log-lib}
    ${m-lib}
    ${dl-lib}
)
