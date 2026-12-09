cmake_minimum_required(VERSION 3.22.1)

project(pulsectl C)

add_library(pulsectl SHARED src/pulsectl.c)

target_link_libraries(pulsectl log dl)
