cmake_minimum_required(VERSION 3.18.1)
project(termlib_native C CXX)

include("${CMAKE_CURRENT_SOURCE_DIR}/termlib-native.cmake")
add_subdirectory("${TERMLIB_NATIVE}" termlib)

# The GL terminal renderer's EGL damage entry points, which android.opengl doesn't expose.
add_library(tntmux_gl SHARED gl_damage.c)
target_link_libraries(tntmux_gl EGL)
