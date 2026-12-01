cmake_minimum_required(VERSION 3.22.1)
project(showjava_observation LANGUAGES C)

add_library(showjava_observation SHARED observation.c zdtun/zdtun.c zdtun/utils.c)
target_compile_definitions(showjava_observation PRIVATE NO_DEBUG _LITTLE_ENDIAN)
target_compile_options(showjava_observation PRIVATE -fvisibility=hidden)
