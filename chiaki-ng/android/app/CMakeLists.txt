
cmake_minimum_required(VERSION 3.2)

set(CMAKE_CXX_STANDARD 14)

add_library(chiaki-jni SHARED
        src/main/cpp/chiaki-jni.c
        src/main/cpp/log.h
        src/main/cpp/log.c
        src/main/cpp/video-decoder.h
        src/main/cpp/video-decoder.c
        src/main/cpp/audio-decoder.h
        src/main/cpp/audio-decoder.c
        src/main/cpp/audio-output.h
        src/main/cpp/audio-output.cpp
        src/main/cpp/circular-fifo.hpp
        src/main/cpp/cinema-xr.c
        src/main/cpp/cinema-room.c
        src/main/cpp/cinema-scene.c
        src/main/cpp/psn-remote.c)
target_link_libraries(chiaki-jni chiaki-lib)

find_library(ANDROID_LIB_LOG log)
find_library(ANDROID_LIB_MEDIANDK mediandk)
find_library(ANDROID_LIB_ANDROID android)
target_link_libraries(chiaki-jni "${ANDROID_LIB_LOG}" "${ANDROID_LIB_MEDIANDK}" "${ANDROID_LIB_ANDROID}")

find_package (oboe REQUIRED CONFIG)
target_link_libraries(chiaki-jni oboe::oboe)
# Quest Play: modo cine inmersivo (OpenXR, loader oficial de Khronos)
find_package(OpenXR REQUIRED CONFIG)
find_library(ANDROID_LIB_EGL EGL)
find_library(ANDROID_LIB_GLES3 GLESv3)
target_link_libraries(chiaki-jni OpenXR::openxr_loader "${ANDROID_LIB_EGL}" "${ANDROID_LIB_GLES3}")

# Quest Play: Xbox por WebRTC nativo (libdatachannel, MPL-2.0) en lugar del navegador interno
set(NO_WEBSOCKET ON CACHE BOOL "" FORCE)
set(NO_EXAMPLES ON CACHE BOOL "" FORCE)
set(NO_TESTS ON CACHE BOOL "" FORCE)
set(NO_MEDIA OFF CACHE BOOL "" FORCE)
set(USE_GNUTLS OFF CACHE BOOL "" FORCE)
set(USE_MBEDTLS OFF CACHE BOOL "" FORCE)
set(USE_NICE OFF CACHE BOOL "" FORCE)
add_subdirectory("${PROJECT_SOURCE_DIR}/third-party/libdatachannel" "${CMAKE_CURRENT_BINARY_DIR}/libdatachannel" EXCLUDE_FROM_ALL)
target_sources(chiaki-jni PRIVATE src/main/cpp/xbox-rtc.cpp)
set_source_files_properties(src/main/cpp/xbox-rtc.cpp PROPERTIES COMPILE_OPTIONS "-std=c++17")
target_link_libraries(chiaki-jni datachannel-static)
