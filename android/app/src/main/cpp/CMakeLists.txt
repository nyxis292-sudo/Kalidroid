cmake_minimum_required(VERSION 3.22.1)
project("kalipty" C)

add_library(kalipty SHARED kali_pty.c)

find_library(log-lib log)
target_link_libraries(kalipty ${log-lib})
