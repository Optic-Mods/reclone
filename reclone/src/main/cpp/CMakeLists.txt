cmake_minimum_required(VERSION 3.22.1)

project(reclone C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 11)

# Dobby is vendored as a prebuilt static library per ABI (Apache-2.0, same backend BCore uses).
# Only the ABIs that ship a prebuilt are listed; the Gradle abiFilters must match exactly, which
# tools/verify_static.sh enforces.
set(DOBBY_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/third_party/dobby")
set(DOBBY_LIB "${DOBBY_ROOT}/${ANDROID_ABI}/libdobby.a")

if(NOT EXISTS "${DOBBY_LIB}")
    message(FATAL_ERROR
        "No vendored Dobby prebuilt for ABI '${ANDROID_ABI}'. "
        "Supported ABIs: arm64-v8a, armeabi-v7a. Add a Dobby build for this ABI or drop it "
        "from abiFilters in reclone/build.gradle.")
endif()

add_library(dobby STATIC IMPORTED)
set_target_properties(dobby PROPERTIES
    IMPORTED_LOCATION "${DOBBY_LIB}"
    INTERFACE_INCLUDE_DIRECTORIES "${DOBBY_ROOT}")

# SandHook ElfImg and xdl are vendored from NewBlackbox/Bcore. ElfImg resolves libart.so symbols;
# xdl resolves symbols in already-loaded libraries. Dobby stays hooks-only (see AGENTS.md).
set(SANDHOOK_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/third_party/sandhook")
set(XDL_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/third_party/xdl")

add_library(reclone SHARED
    JniBridge.cpp
    HiddenApi.cpp
    HookEngine.cpp
    IOUniformer.cpp
    NativeLoadHook.cpp
    ActivityThreadFallback.cpp
    NativeLog.cpp
    third_party/sandhook/elf_util.cpp
    third_party/xdl/xdl.c
    third_party/xdl/xdl_iterate.c
    third_party/xdl/xdl_linker.c
    third_party/xdl/xdl_lzma.c
    third_party/xdl/xdl_util.c
)

target_include_directories(reclone PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${DOBBY_ROOT}"
    "${SANDHOOK_ROOT}"
    "${XDL_ROOT}")

# Hidden visibility: only the JNI entry points are exported. No exceptions across the JNI
# boundary, no RTTI (keeps the .so small and avoids unwinding across Dobby trampolines).
# The last two are C++-only: xdl is plain C, where Clang would only warn about unused flags.
target_compile_options(reclone PRIVATE
    -fvisibility=hidden
    -O2
    -Wall
    -Wextra
    -Wno-unused-parameter
    $<$<COMPILE_LANGUAGE:CXX>:-fno-exceptions>
    $<$<COMPILE_LANGUAGE:CXX>:-fno-rtti>)

target_link_libraries(reclone
    dobby
    log
    android
    dl
    z)
