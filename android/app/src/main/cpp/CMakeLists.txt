cmake_minimum_required(VERSION 3.22.1)
project(sonar_engine LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Oboe comes from the com.google.oboe:oboe AAR via Prefab (see app/build.gradle.kts)
find_package(oboe REQUIRED CONFIG)

add_library(sonar_engine SHARED
        SonarEngine.cpp
        WavWriter.cpp
        jni_bridge.cpp)

target_compile_options(sonar_engine PRIVATE -Wall -Wextra -O2)
target_link_libraries(sonar_engine oboe::oboe log android)
