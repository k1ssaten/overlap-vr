// The OpenVR driver header without the warnings for its text.
#pragma once
#ifdef _MSC_VER
#pragma warning(push, 0)
#pragma warning(disable : 4100)
#else
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wunused-parameter"
#pragma GCC diagnostic ignored "-Wunused-variable"
#endif
#include "../third_party/openvr/openvr_driver.h"
#ifdef _MSC_VER
#pragma warning(pop)
#else
#pragma GCC diagnostic pop
#endif
