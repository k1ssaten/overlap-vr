cmake_minimum_required(VERSION 3.20)
project(chain CXX)

# Never install this provider with the desktop app.
add_library(driver_chain SHARED player.cpp)
target_compile_features(driver_chain PRIVATE cxx_std_17)
target_include_directories(driver_chain PRIVATE ../../apps/driver/src)
set_target_properties(driver_chain PROPERTIES PREFIX "" MSVC_RUNTIME_LIBRARY MultiThreaded)
install(TARGETS driver_chain RUNTIME DESTINATION bin/win64)
install(FILES driver.vrdrivermanifest DESTINATION .)
