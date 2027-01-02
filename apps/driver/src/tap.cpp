#include "tap.h"

#ifdef _WIN32
#include <windows.h>
#endif

#include <atomic>
#include <cstdio>
#include <thread>

namespace overlap {

#ifndef _WIN32
// The test host supplies writable slots in place of Windows function tables.
void **PoseEntry(void *host);
#endif

namespace {

using PoseFn = decltype(Sender::post);

std::atomic<PoseFn> g_original{nullptr};
std::atomic<OnPose> g_on_pose{nullptr};
std::atomic<int> g_inside{0};
void **g_entry = nullptr;
// A nested call for the same device must not apply a move twice. Another
// driver can also post a different device from inside the same call.
static_assert(vr::k_unMaxTrackedDeviceCount <= 64);
thread_local uint64_t t_seen = 0;

void Detour(void *self, uint32_t device, const vr::DriverPose_t &pose, uint32_t size) {
  PoseFn original = g_original.load(std::memory_order_acquire);
  const uint64_t bit = size == sizeof pose && device < vr::k_unMaxTrackedDeviceCount ? uint64_t{1} << device : 0;
  const bool first = bit && !(t_seen & bit);
  vr::DriverPose_t copy;
  bool changed = false;
  if (first) {
    t_seen |= bit;
    g_inside.fetch_add(1);
    if (OnPose f = g_on_pose.load()) {
      copy = pose;
      try {
        changed = f(device, copy, Sender{original, self});
      } catch (...) {
        std::fputs("overlap: forwarding an unchanged pose after a failed update\n", stderr);
      }
    }
    g_inside.fetch_sub(1);
  }
  // Cleanup may run inside the host. It waits only for our own accesses to the session.
  try {
    original(self, device, changed ? copy : pose, size);
  } catch (...) {
    if (first) t_seen &= ~bit;
    throw;
  }
  if (first) t_seen &= ~bit;
}

#ifdef _WIN32
void **PoseEntry(void *host) {
  // TrackedDevicePoseUpdated
  return &(*(void ***)host)[1];
}
#endif

bool Exchange(void **entry, void *from, void *to) {
#ifdef _WIN32
  DWORD old = 0;
  if (!VirtualProtect(entry, sizeof(void *), PAGE_READWRITE, &old)) return false;
  void *was = InterlockedCompareExchangePointer(entry, to, from);
  VirtualProtect(entry, sizeof(void *), old, &old);
  return was == from;
#else
  return __atomic_compare_exchange_n(entry, &from, to, false, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST);
#endif
}

const char *Install(void *host) {
  void **entry = PoseEntry(host);
  void *now = *(void *volatile *)entry;
  if (!now) return "the host has no pose callback";
  if (g_entry) {
    if (g_entry != entry) return "the previous host still owns a callback";
    // Another owner may still forward to us. Reinstall only if it restored the original.
    if (now != (void *)g_original.load()) return nullptr;
    g_entry = nullptr;
  }
  if (now == (void *)&Detour) return nullptr;
  g_original.store((PoseFn)now, std::memory_order_release);
  if (!Exchange(entry, now, (void *)&Detour)) return "the function table cannot be changed";
  g_entry = entry;
  return nullptr;
}

void Remove() {
  if (g_entry && Exchange(g_entry, (void *)&Detour, (void *)g_original.load())) g_entry = nullptr;
}

}  // namespace

void Post(const Sender &from, uint32_t device, const vr::DriverPose_t &pose) {
  if (!from.post || device >= vr::k_unMaxTrackedDeviceCount) return;
  // Another owner of the callback can lead the pose back to the tap.
  const uint64_t before = t_seen;
  t_seen |= uint64_t{1} << device;
  try {
    from.post(from.self, device, pose, sizeof pose);
  } catch (...) {
    t_seen = before;
    throw;
  }
  t_seen = before;
}

const char *InstallTap(void *host, OnPose on_pose) {
  if (!host) return "SteamVR has no IVRServerDriverHost_006";
#ifdef _WIN32
  // Threads may be inside the detour at any time: this module must never be unloaded.
  HMODULE self = nullptr;
  if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_PIN, (LPCWSTR)&Detour, &self))
    return "the driver cannot be kept in memory";
#endif
  g_on_pose.store(on_pose);
  const char *why = Install(host);
  if (why) g_on_pose.store(nullptr);
  return why;
}

void RemoveTap() {
  g_on_pose.store(nullptr);
  Remove();
  while (g_inside.load() != 0) std::this_thread::yield();
}

}  // namespace overlap
