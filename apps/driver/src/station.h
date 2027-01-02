#pragma once

#include <string_view>

#include "shared.h"

namespace overlap {

// Missing properties do not imply 2.0. With generation zero the headset can try both sizes.
inline void StationInfo(std::string_view model, std::string_view label, overlap_device &d) {
  bool first = model.find("V2-X") != std::string_view::npos || label == "A" || label == "b" || label == "c";
  int channel = 0;
  if (label.size() <= 2) {
    for (char c : label) {
      if (c < '0' || c > '9') {
        channel = 0;
        break;
      }
      channel = channel * 10 + c - '0';
    }
  }
  if (channel > 16) channel = 0;
  bool second = model == "Valve SR" || channel != 0;
  d.generation = first == second ? 0 : first ? 1 : 2;
  d.channel = d.generation == 2 ? channel : 0;
}

}  // namespace overlap
