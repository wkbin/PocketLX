cmake_minimum_required(VERSION 3.16)
project(PocketLXHostTests LANGUAGES C CXX)

enable_testing()

add_executable(test_m2_contracts
    test_m2_contracts.cpp
    ../third_party/zstd/zstddeclib.c
)

target_include_directories(test_m2_contracts PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/../third_party/zstd"
)

target_compile_definitions(test_m2_contracts PRIVATE
    POCKETLX_NATIVE_DIR="${CMAKE_CURRENT_SOURCE_DIR}/.."
)

set_target_properties(test_m2_contracts PROPERTIES
    CXX_STANDARD 20
    CXX_STANDARD_REQUIRED ON
    CXX_EXTENSIONS OFF
    C_STANDARD 11
    C_STANDARD_REQUIRED ON
)

target_compile_options(test_m2_contracts PRIVATE
    $<$<COMPILE_LANGUAGE:CXX>:-Wall -Wextra -Werror>
    $<$<COMPILE_LANGUAGE:C>:-O2>
)

add_test(NAME m2_contracts COMMAND test_m2_contracts)

add_executable(test_m3_gpu_proto
    test_m3_gpu_proto.cpp
)

target_include_directories(test_m3_gpu_proto PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/../display"
)

target_compile_definitions(test_m3_gpu_proto PRIVATE
    POCKETLX_REPO_ROOT="${CMAKE_CURRENT_SOURCE_DIR}/../.."
)

set_target_properties(test_m3_gpu_proto PROPERTIES
    CXX_STANDARD 20
    CXX_STANDARD_REQUIRED ON
    CXX_EXTENSIONS OFF
)

target_compile_options(test_m3_gpu_proto PRIVATE
    -Wall -Wextra -Werror
)

add_test(NAME m3_gpu_proto COMMAND test_m3_gpu_proto)

add_executable(test_m4_ipc_proto
    test_m4_ipc_proto.cpp
    ../display/seat_bridge.cpp
)

target_include_directories(test_m4_ipc_proto PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/../display"
)

target_compile_definitions(test_m4_ipc_proto PRIVATE
    POCKETLX_REPO_ROOT="${CMAKE_CURRENT_SOURCE_DIR}/../.."
)

set_target_properties(test_m4_ipc_proto PROPERTIES
    CXX_STANDARD 20
    CXX_STANDARD_REQUIRED ON
    CXX_EXTENSIONS OFF
)

target_compile_options(test_m4_ipc_proto PRIVATE
    -Wall -Wextra -Werror
)

add_test(NAME m4_ipc_proto COMMAND test_m4_ipc_proto)
