cmake_minimum_required(VERSION 3.18.1)
project("tiny_jni")

find_library(aaudio-lib aaudio)

# ── TinyAudio (speaker / playback) ────────────────────────────────
add_library(tiny_audio_jni SHARED tiny_audio_jni.c)
target_link_libraries(tiny_audio_jni ${aaudio-lib} log)
target_compile_options(tiny_audio_jni PRIVATE -Wall -Wextra -O2 -std=c11)

# ── TinyMicrophone (capture) ──────────────────────────────────────
add_library(tiny_microphone_jni SHARED tiny_microphone_jni.c)
target_link_libraries(tiny_microphone_jni ${aaudio-lib} log)
target_compile_options(tiny_microphone_jni PRIVATE -Wall -Wextra -O2 -std=c11)

# ── TinyIpp (IPP print server) ────────────────────────────────────
add_library(tiny_ipp_jni SHARED tiny_ipp_jni.c)
target_link_libraries(tiny_ipp_jni log)
target_compile_options(tiny_ipp_jni PRIVATE -Wall -Wextra -O2 -std=c11)

# ── TinyStorage (external storage monitor) ────────────────────────
add_library(tiny_storage_jni SHARED tiny_storage_jni.c)
target_link_libraries(tiny_storage_jni log)
target_compile_options(tiny_storage_jni PRIVATE -Wall -Wextra -O2 -std=c11)

# ── TinyAnglePreload (LD_PRELOAD for virgl_test_server → ANGLE/Vulkan) ──
add_library(tiny_angle_preload SHARED tiny_angle_preload.c)
target_link_libraries(tiny_angle_preload dl log)
target_compile_options(tiny_angle_preload PRIVATE -Wall -Wextra -O2 -std=c11)





