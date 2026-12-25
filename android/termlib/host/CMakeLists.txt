cmake_minimum_required(VERSION 3.18.1)
project(tntmux_host_terminal LANGUAGES C CXX)

# Same pinned native sources/definitions as termlib's Android build. Its desktop
# FindJNI defaults also demand AWT, which a headless JDK need not ship. Only JVM
# JNI headers are used here; no upstream source or Android build is changed.
find_package(JNI REQUIRED COMPONENTS JVM)
# The same patched sources as the Android build (android/termlib/native).
include("${CMAKE_CURRENT_SOURCE_DIR}/../native/termlib-native.cmake")
set(TERMLIB "${TERMLIB_NATIVE}")
add_library(vterm STATIC
    "${TERMLIB}/libvterm/src/encoding.c"
    "${TERMLIB}/libvterm/src/keyboard.c"
    "${TERMLIB}/libvterm/src/mouse.c"
    "${TERMLIB}/libvterm/src/parser.c"
    "${TERMLIB}/libvterm/src/pen.c"
    "${TERMLIB}/libvterm/src/screen.c"
    "${TERMLIB}/libvterm/src/state.c"
    "${TERMLIB}/libvterm/src/unicode.c"
    "${TERMLIB}/libvterm/src/vterm.c"
)
target_include_directories(vterm PUBLIC "${TERMLIB}/libvterm/include")
target_compile_definitions(vterm PRIVATE VTERM_STATIC)
set_target_properties(vterm PROPERTIES POSITION_INDEPENDENT_CODE ON)

add_library(jni_cb_term SHARED "${TERMLIB}/Terminal.cpp")
target_compile_features(jni_cb_term PRIVATE cxx_std_17)
target_include_directories(jni_cb_term PRIVATE ${JNI_INCLUDE_DIRS})
target_link_libraries(jni_cb_term PRIVATE vterm)
