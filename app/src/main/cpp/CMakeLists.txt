cmake_minimum_required(VERSION 3.22.1)
project(tinyasr_jni C)

set(CMAKE_C_STANDARD 11)

set(TINYASR_LIB "${CMAKE_CURRENT_SOURCE_DIR}/prebuilt/${ANDROID_ABI}/libtinyasr.a")
set(TINYASR_INC "${CMAKE_CURRENT_SOURCE_DIR}/include")

add_library(tinyasr_prebuilt STATIC IMPORTED)
set_target_properties(tinyasr_prebuilt PROPERTIES
    IMPORTED_LOCATION "${TINYASR_LIB}"
)

add_library(tinyasr_jni SHARED tinyasr_jni.c)
target_include_directories(tinyasr_jni PRIVATE "${TINYASR_INC}")
target_link_libraries(tinyasr_jni tinyasr_prebuilt log m dl)
target_link_options(tinyasr_jni PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--exclude-libs,ALL")
