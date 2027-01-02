// Sees each pose that a driver gives to SteamVR, and may change it.
//
// OpenVR has no interface for this. The tap exchanges one entry in the function table of IVRServerDriverHost_006, as
// LHSync does. This file and tap.cpp are based on hosts/steamvr/pose_tap.* and vtable_slot.* of LHSync
// (https://github.com/LHSync/LHSync), Copyright (c) 2026 CreoleVR, MIT License.
#pragma once
#include <cstdint>

#include "openvr.h"

namespace overlap {

// The host's own function behind the tap, for the driver that gave a pose.
struct Sender {
  void (*post)(void *self, uint32_t device, const vr::DriverPose_t &pose, uint32_t size) = nullptr;
  void *self = nullptr;
};

// Called on SteamVR's pose threads. true: the pose was changed.
using OnPose = bool (*)(uint32_t device, vr::DriverPose_t &pose, const Sender &from);

// Gives SteamVR a pose in the name of that driver. The tap does not see it.
void Post(const Sender &from, uint32_t device, const vr::DriverPose_t &pose);

// Puts the tap in. host is the IVRServerDriverHost_006 object. The result is nullptr when the tap is in, or why it is not.
//
// Never ask SteamVR for IVRServerDriverHost_005. SteamVR 2.19 answers it with a small function that passes each pose to
// version 006, where the tap sees it, and IVRDriverInput_004 uses the same function for buttons. Other drivers (Space
// Calibrator 1.5.1 is one) wait for that request and then patch the function itself. The next button would then reach
// their pose code, with no pose, and end SteamVR.
const char *InstallTap(void *host, OnPose on_pose);
// Takes it out. When another program has changed the entry since then, the tap stays and lets all poses through.
void RemoveTap();

}  // namespace overlap
