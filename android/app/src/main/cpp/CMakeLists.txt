cmake_minimum_required(VERSION 3.22.1)
project(llmnotes_native C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O3 -flto -fPIC")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O3 -flto -fPIC")

add_library(native-android SHARED
    tinyasr_jni.cpp
)

# tinyasr: on-device ASR (GPL-3.0-or-later). Built by scripts/build_tinyasr.sh
# into third_party/tinyasr/lib/${ANDROID_ABI}/libtinyasr.a.
# Локальные LLM (llama.cpp/GGUF) в проект больше не входят.
set(TINYASR_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/tinyasr")
set(TINYASR_LIB "${TINYASR_DIR}/lib/${ANDROID_ABI}/libtinyasr.a")
if (EXISTS "${TINYASR_LIB}")
    target_include_directories(native-android PRIVATE "${TINYASR_DIR}/include")
    target_link_libraries(native-android ${TINYASR_LIB})
    target_compile_definitions(native-android PRIVATE TINYASR_ENABLED=1)
    message(STATUS "tinyasr: linking ${TINYASR_LIB}")
else()
    message(WARNING "tinyasr: ${TINYASR_LIB} not found, voice input will be unavailable")
endif()

find_library(log-lib log)

target_link_libraries(native-android
    ${log-lib}
)
