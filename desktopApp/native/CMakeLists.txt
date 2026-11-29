# The Windows media controls (SMTC), built for the desktop.

cmake_minimum_required(VERSION 3.16)

if(POLICY CMP0091)
    cmake_policy(SET CMP0091 NEW)
endif()

project(oto_media LANGUAGES CXX)

set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")

foreach(suffix "" _DEBUG _RELEASE _RELWITHDEBINFO _MINSIZEREL)
    set(CMAKE_LIBRARY_OUTPUT_DIRECTORY${suffix} ${CMAKE_BINARY_DIR})
    set(CMAKE_RUNTIME_OUTPUT_DIRECTORY${suffix} ${CMAKE_BINARY_DIR})
endforeach()

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# The Windows media controls, which are WinRT. MSVC builds them with C++/WinRT;
# MinGW has no C++/WinRT, so it builds smtc_abi.cpp — the same exports written
# against the raw ABI headers — whenever its headers carry the Media namespace.
include(CheckIncludeFileCXX)
if(MINGW)
    check_include_file_cxx(systemmediatransportcontrolsinterop.h OTO_HAVE_SMTC_INTEROP)
    # The same guard smtc_abi.cpp defines: MinGW's windows.foundation.h does not compile without it.
    set(CMAKE_REQUIRED_DEFINITIONS -D____FIReference_1_BYTE_INTERFACE_DEFINED__)
    check_include_file_cxx(windows.media.h OTO_HAVE_WINRT_MEDIA)
    unset(CMAKE_REQUIRED_DEFINITIONS)
endif()
if(MINGW AND OTO_HAVE_SMTC_INTEROP AND OTO_HAVE_WINRT_MEDIA)
    add_library(oto_smtc SHARED ${CMAKE_CURRENT_SOURCE_DIR}/smtc/smtc_abi.cpp)
    set_target_properties(oto_smtc PROPERTIES PREFIX "")
    if(DEFINED ENV{JAVA_HOME})
        target_include_directories(oto_smtc PRIVATE $ENV{JAVA_HOME}/include $ENV{JAVA_HOME}/include/win32)
    else()
        find_package(JNI REQUIRED)
        target_include_directories(oto_smtc PRIVATE ${JNI_INCLUDE_DIRS})
    endif()
    if(NOT CMAKE_HOST_WIN32)
        target_include_directories(oto_smtc PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/win32)
    endif()
    target_compile_options(oto_smtc PRIVATE -O2)
    target_link_libraries(oto_smtc PRIVATE runtimeobject ole32 user32)
    # Loaded from the app's private runtime directory, where MinGW's own DLLs are not.
    target_link_options(oto_smtc PRIVATE -static -static-libgcc -static-libstdc++)
elseif(MSVC)
    add_library(oto_smtc SHARED ${CMAKE_CURRENT_SOURCE_DIR}/smtc/smtc_jni.cpp)
    # C++20 rather than the 17 set above: under 17, C++/WinRT reaches for
    # <experimental/coroutine>, and current MSVC refuses to compile that header
    # at all. C++20 gives it the standard <coroutine> instead.
    set_target_properties(oto_smtc PROPERTIES PREFIX "" CXX_STANDARD 20 CXX_STANDARD_REQUIRED ON)
    if(DEFINED ENV{JAVA_HOME})
        target_include_directories(oto_smtc PRIVATE $ENV{JAVA_HOME}/include $ENV{JAVA_HOME}/include/win32)
    else()
        find_package(JNI REQUIRED)
        target_include_directories(oto_smtc PRIVATE ${JNI_INCLUDE_DIRS})
    endif()
    # The WinRT umbrella import library.
    target_link_libraries(oto_smtc PRIVATE windowsapp gdi32)
endif()
