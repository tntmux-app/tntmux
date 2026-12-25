# Android and host JNI build from the same series in separate build directories.
get_filename_component(TNTMUX_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../.." ABSOLUTE)
set(TERMLIB_UPSTREAM "${TNTMUX_ROOT}/third_party/termlib/lib/src/main/cpp")
set(TERMLIB_PATCHES "${CMAKE_CURRENT_LIST_DIR}/../patches")
set(TERMLIB_NATIVE "${CMAKE_CURRENT_BINARY_DIR}/termlib-cpp")
file(GLOB_RECURSE TERMLIB_INPUTS CONFIGURE_DEPENDS "${TERMLIB_UPSTREAM}/*" "${TERMLIB_PATCHES}/*")
set(TERMLIB_PREPARER "${TNTMUX_ROOT}/scripts/ci/termlib_sources.py")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
    ${TERMLIB_INPUTS} "${TERMLIB_PREPARER}" "${TNTMUX_ROOT}/scripts/ci/patch_series.py")
find_program(TERMLIB_PYTHON python3 REQUIRED NO_CMAKE_FIND_ROOT_PATH)
execute_process(COMMAND "${TERMLIB_PYTHON}" "${TERMLIB_PREPARER}" native
    "${TERMLIB_UPSTREAM}" "${TERMLIB_PATCHES}" "${TERMLIB_NATIVE}"
    COMMAND_ERROR_IS_FATAL ANY)
