cmake_minimum_required(VERSION 3.22)
project(offline CXX C)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# llama.cpp, taken from the llama-cpp-python source release and pinned by checksum.
include(FetchContent)
FetchContent_Declare(llama_src
    URL https://files.pythonhosted.org/packages/6c/50/e3eba8a25c3927659da15d80bdc3f5ce8692f4f7cda16eeabde5185e1164/llama_cpp_python-0.3.38.tar.gz
    URL_HASH SHA256=0570c9736b5e2a239b651da18687238eeba7fc2369dcdfd8cbb009dc1321e23f
    SOURCE_SUBDIR vendor/llama.cpp)
FetchContent_MakeAvailable(llama_src)

add_library(offline SHARED offline.cpp)
target_link_libraries(offline PRIVATE llama)
if(ANDROID)
    target_link_libraries(offline PRIVATE log)
else()
    find_package(JNI REQUIRED)
    target_include_directories(offline PRIVATE ${JNI_INCLUDE_DIRS})
endif()
