#pragma once

#include <cctype>
#include <cmath>
#include <cstddef>
#include <cstdint>

namespace {

// The optional query has no size argument. Reject an unfamiliar layout
// even on success. Nothing identifying a map leaves this process.
struct MapInfo {
  float value[7]; // xyz, wxyz
  int32_t other;
  char text[40];
  uint8_t spare[4096];
};
static_assert(offsetof(MapInfo, text) == 32 && offsetof(MapInfo, spare) == 72);

bool Sane(const MapInfo &m) {
  for (uint8_t b : m.spare)
    if (b) return false;
  if (m.text[36]) return false;
  bool nonzero = false;
  for (int i = 0; i < 36; ++i) {
    unsigned char c = m.text[i];
    if (i == 8 || i == 13 || i == 18 || i == 23) {
      if (c != '-') return false;
    } else {
      if (!std::isxdigit(c)) return false;
      nonzero |= c != '0';
    }
  }
  double n = 0;
  for (int i = 0; i < 7; ++i) {
    double x = m.value[i];
    if (!(std::abs(x) < 10000)) return false;
    if (i >= 3) n += x * x;
  }
  return nonzero && std::abs(n - 1) < .001;
}

}  // namespace
