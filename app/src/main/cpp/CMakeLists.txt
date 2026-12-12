cmake_minimum_required(VERSION 3.18.1)
project("pane_native" C)

add_library(playfair_jni SHARED
    playfair_jni.c
    playfair/playfair.c
    playfair/omg_hax.c
    playfair/hand_garble.c
    playfair/modified_md5.c
    playfair/sap_hash.c)

target_include_directories(playfair_jni PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(playfair_jni PRIVATE -O2 -w)
find_library(log-lib log)
target_link_libraries(playfair_jni ${log-lib} m)
