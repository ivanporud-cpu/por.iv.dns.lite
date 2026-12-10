cmake_minimum_required(VERSION 3.22.1)
project("byedpi" C)

set(BYEDPI_DIR "${CMAKE_CURRENT_SOURCE_DIR}/byedpi")
if(NOT EXISTS "${BYEDPI_DIR}/main.c")
    message(FATAL_ERROR "Missing ${BYEDPI_DIR}/main.c — clone https://github.com/hufrea/byedpi.git into app/src/main/cpp/byedpi")
endif()

file(READ "${BYEDPI_DIR}/main.c" BYEDPI_MAIN_SRC)
string(REGEX REPLACE "int[ \t\r\n]+main[ \t\r\n]*\\(" "int byedpi_entry_main(" BYEDPI_MAIN_PATCHED "${BYEDPI_MAIN_SRC}")
set(BYEDPI_MAIN_GEN "${CMAKE_CURRENT_BINARY_DIR}/byedpi_main_entry.c")
file(WRITE "${BYEDPI_MAIN_GEN}" "${BYEDPI_MAIN_PATCHED}")

file(GLOB BYEDPI_SOURCES "${BYEDPI_DIR}/*.c")
list(FILTER BYEDPI_SOURCES EXCLUDE REGEX ".*(/|\\\\)(win_service|main)\\.c$")

add_library(byedpi SHARED
    ${BYEDPI_SOURCES}
    "${BYEDPI_MAIN_GEN}"
    byedpi-jni.c
    hev-jni.c
)

target_include_directories(byedpi PRIVATE "${BYEDPI_DIR}")
target_compile_definitions(byedpi PRIVATE ANDROID_APP)
target_compile_options(byedpi PRIVATE
    -std=gnu99
    -O2
    -U_FORTIFY_SOURCE
    -D_FORTIFY_SOURCE=0
    -Wall
    -Wno-unused
    -Wextra
    -Wno-unused-parameter
)
target_link_options(byedpi PRIVATE
    -Wl,-z,max-page-size=16384
    -Wl,--wrap=connect
    -Wl,--wrap=sendto
)
target_link_libraries(byedpi android log dl)
