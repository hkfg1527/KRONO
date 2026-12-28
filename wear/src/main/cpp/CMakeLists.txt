cmake_minimum_required(VERSION 3.22.1)
project(krono_pty LANGUAGES C)
add_library(krono_pty SHARED krono_pty.c)
set_target_properties(krono_pty PROPERTIES C_STANDARD 11 C_STANDARD_REQUIRED YES)
target_compile_options(krono_pty PRIVATE -Wall -Wextra -Werror -fvisibility=hidden)
# Explicit for older NDK toolchains too. AGP packages the resulting uncompressed library aligned.
target_link_options(krono_pty PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
