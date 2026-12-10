if(NOT TARGET lvgl)
    add_subdirectory(${CMAKE_SOURCE_DIR}/third_party/lvgl ${CMAKE_BINARY_DIR}/third_party/lvgl)
endif()

if(EMSCRIPTEN)
    # The SDL headers are supplied by Emscripten only when the port is enabled
    # for every translation unit that includes the LVGL SDL driver.
    target_compile_options(lvgl PUBLIC "-sUSE_SDL=2")
endif()

add_library(moto_nav_ui STATIC
    assets/moto_font_nav_16.c
    src/moto_nav_ui.cpp
)

target_include_directories(moto_nav_ui PUBLIC include)

# Round-display language: en (default), nl or zh. See src/ui_text.hpp.
set(MOTO_UI_LANGUAGE "en" CACHE STRING "Round display language: en, nl or zh")
set_property(CACHE MOTO_UI_LANGUAGE PROPERTY STRINGS en nl zh)
if(MOTO_UI_LANGUAGE STREQUAL "nl")
    target_compile_definitions(moto_nav_ui PUBLIC MOTO_UI_LANGUAGE_NL=1)
elseif(MOTO_UI_LANGUAGE STREQUAL "zh")
    target_compile_definitions(moto_nav_ui PUBLIC MOTO_UI_LANGUAGE_ZH=1)
elseif(NOT MOTO_UI_LANGUAGE STREQUAL "en")
    message(FATAL_ERROR "MOTO_UI_LANGUAGE must be en, nl or zh")
endif()
target_link_libraries(moto_nav_ui PUBLIC lvgl)
target_compile_features(moto_nav_ui PUBLIC cxx_std_17)
target_compile_options(moto_nav_ui PRIVATE
    $<$<COMPILE_LANGUAGE:CXX>:-Wall>
    $<$<COMPILE_LANGUAGE:CXX>:-Wextra>
    $<$<COMPILE_LANGUAGE:CXX>:-Wpedantic>
    $<$<COMPILE_LANGUAGE:CXX>:-fno-exceptions>
    $<$<COMPILE_LANGUAGE:CXX>:-fno-rtti>
)
