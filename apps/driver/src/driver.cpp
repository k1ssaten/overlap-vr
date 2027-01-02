// The Overlap VR driver reports head and Lighthouse device poses to the desktop app.
// It applies the alignment to Lighthouse devices and adds no devices.
#include <atomic>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>

#include "memory.h"
#include "start.h"
#include "station.h"
#include "tap.h"

namespace overlap {
namespace {

constexpr char kLighthouse[] = "lighthouse";
constexpr int kLookEvery = 90;  // frames, about 1 s

Memory g_memory;
std::atomic<int> g_kind[OVERLAP_DEVICES];
std::atomic<bool> g_head_is_lighthouse{false};

bool Good(const vr::DriverPose_t &p) {
  return p.poseIsValid && p.deviceIsConnected && p.result == vr::TrackingResult_Running_OK;
}

bool Lighthouse(int kind) { return kind == OVERLAP_STATION || kind == OVERLAP_CONTROLLER || kind == OVERLAP_TRACKER; }

void Log(const std::string &text) {
  if (auto *log = vr::VRDriverLog()) log->Log(("overlap: " + text + "\n").c_str());
}

template <size_t N>
bool ReadText(vr::PropertyContainerHandle_t c, vr::ETrackedDeviceProperty p, char (&text)[N]) {
  vr::PropertyRead_t r{};
  r.prop = p;
  r.pvBuffer = text;
  r.unBufferSize = N;
  vr::VRPropertiesRaw()->ReadPropertyBatch(c, &r, 1);
  const uint32_t n = r.unRequiredBufferSize;
  return r.eError == vr::TrackedProp_Success && r.unTag == vr::k_unStringPropertyTag && n && n <= N && !text[n - 1];
}

std::string Text(vr::PropertyContainerHandle_t c, vr::ETrackedDeviceProperty p) {
  char text[vr::k_unMaxPropertyStringSize];
  return ReadText(c, p, text) ? text : "";
}

int32_t Number(vr::PropertyContainerHandle_t c, vr::ETrackedDeviceProperty p) {
  vr::ETrackedPropertyError e = vr::TrackedProp_Success;
  int32_t v = vr::VRProperties()->GetInt32Property(c, p, &e);
  return e == vr::TrackedProp_Success ? v : 0;
}

template <size_t N>
void Copy(char (&to)[N], const std::string &from) {
  std::snprintf(to, N, "%s", from.c_str());
}

// The last pose that a station's own driver gave. That driver may tell the place only once, before the station is known
// as one or before the app has its last move.
struct Place {
  std::mutex busy;
  bool known = false;
  bool fresh = false;  // not yet given again since the driver told it
  bool on = false;     // the move of the last time
  Move move;
  vr::DriverPose_t pose;
  Sender from;
};
Place g_place[OVERLAP_DEVICES];

void Remember(uint32_t device, const vr::DriverPose_t *pose, const Sender &from) {
  Place &at = g_place[device];
  std::lock_guard<std::mutex> guard(at.busy);
  at.known = at.fresh = pose != nullptr;
  if (!pose) return;
  at.pose = *pose;
  at.from = from;
}

void Forget(uint32_t device) {
  Place &at = g_place[device];
  std::lock_guard<std::mutex> guard(at.busy);
  at.known = at.on = false;
}

bool SeePose(uint32_t device, vr::DriverPose_t &pose, const Sender &from) {
  int kind = g_kind[device].load(std::memory_order_acquire);
  overlap_pose raw;
  bool good = Good(pose) && RawPose(pose, Memory::Now() + pose.poseTimeOffset, &raw);
  if (kind == OVERLAP_HEAD && good) g_memory.AddHead(raw);
  // The place of a base station stays good while no device sees it. A device that is not known yet may be a station,
  // and a station may tell its place only once.
  // Properties are read in Look only: this path runs some thousand times a second inside the host.
  if (kind == OVERLAP_STATION || kind == OVERLAP_NONE) Remember(device, good ? &pose : nullptr, from);
  if (!g_memory.SetPose(device, good ? &raw : nullptr, kind, true)) return false;
  Move m;
  if (!Lighthouse(kind) || g_head_is_lighthouse.load(std::memory_order_relaxed) || !g_memory.ReadMove(&m)) return false;
  if (!Apply(m, pose)) return false;
  g_memory.CountMoved();
  return true;
}

class Provider : public vr::IServerTrackedDeviceProvider {
 public:
  vr::EVRInitError Init(vr::IVRDriverContext *context) override {
    std::lock_guard<std::mutex> guard(lifecycle_);
    if (state_) return context == vr::VRDriverContext() ? vr::VRInitError_None : vr::VRInitError_Init_Internal;
    if (!context) return vr::VRInitError_Init_InterfaceNotFound;
    try {
      auto result = vr::InitServerDriverContext(context);
      if (result != vr::VRInitError_None || !vr::VRPropertiesRaw()) {
        vr::CleanupDriverContext();
        return result == vr::VRInitError_None ? vr::VRInitError_Init_InterfaceNotFound : result;
      }
      frame_ = 0;
      g_head_is_lighthouse.store(false);
      for (auto &kind : g_kind) kind.store(OVERLAP_NONE);
      for (uint32_t i = 0; i < OVERLAP_DEVICES; i++) Forget(i);
      for (auto &serial : serial_) serial.clear();
      if (!g_memory.Open()) Log("the shared memory cannot be made");
      else if (!g_memory.has_applied()) Log("the desktop app cannot recover an interrupted write");
      const char *why = InstallTap(vr::VRServerDriverHost(), &SeePose);
      if (why) Log(std::string("no poses: ") + why);
      state_ = (why ? OVERLAP_TAP_FAILED : OVERLAP_TAPPED) | (AllowSeveralDrivers() ? OVERLAP_RESTART : 0);
      g_memory.Beat(state_);
      if (const char *why_not = StartApp()) Log(why_not);
      Log("ready");
      return vr::VRInitError_None;
    } catch (...) {
      End();
      return vr::VRInitError_Init_Internal;
    }
  }

  void Cleanup() override {
    std::lock_guard<std::mutex> guard(lifecycle_);
    if (state_) End();
  }

  const char *const *GetInterfaceVersions() override { return vr::k_InterfaceVersions; }

  void RunFrame() override {
    std::lock_guard<std::mutex> guard(lifecycle_);
    if (!state_) return;
    try {
      if (!g_memory.is_open() && !g_memory.Open()) return;
      g_memory.Beat(state_);
      if (frame_++ % kLookEvery == 0) Look();
    } catch (...) {
      std::fputs("overlap: frame update failed\n", stderr);
    }
  }

  bool ShouldBlockStandbyMode() override { return false; }
  void EnterStandby() override {}
  void LeaveStandby() override {}

 private:
  void End() {
    RemoveTap();
    g_memory.Beat(0);
    vr::CleanupDriverContext();
    state_ = 0;
  }

  // The lighthouse driver runs beside the driver of the headset only with this setting. true: SteamVR must start again.
  static bool AllowSeveralDrivers() {
    vr::EVRSettingsError e = vr::VRSettingsError_None;
    bool on = vr::VRSettings()->GetBool(vr::k_pch_SteamVR_Section, vr::k_pch_SteamVR_ActivateMultipleDrivers_Bool, &e);
    if (on && e == vr::VRSettingsError_None) return false;
    vr::VRSettings()->SetBool(vr::k_pch_SteamVR_Section, vr::k_pch_SteamVR_ActivateMultipleDrivers_Bool, true, &e);
    return e == vr::VRSettingsError_None;
  }

  static void Retire(uint32_t i) {
    Forget(i);
    int kind = g_kind[i].exchange(OVERLAP_NONE);
    if (kind == OVERLAP_HEAD) g_head_is_lighthouse.store(false);
    if (kind != OVERLAP_NONE) g_memory.SetDevice(i, {});
  }

  void Look() {
    for (uint32_t i = 0; i < OVERLAP_DEVICES; i++) {
      auto c = vr::VRProperties()->TrackedDeviceToPropertyContainer(i);
      if (c == vr::k_ulInvalidPropertyContainer) {
        Retire(i);
        continue;
      }
      std::string system = Text(c, vr::Prop_TrackingSystemName_String);
      if (system.empty()) continue;
      int32_t cls = Number(c, vr::Prop_DeviceClass_Int32);
      bool lighthouse = system == kLighthouse;
      overlap_device d{};
      if (cls == vr::TrackedDeviceClass_HMD) {
        d.kind = OVERLAP_HEAD;
        g_head_is_lighthouse.store(lighthouse);
      } else if (!lighthouse || Text(c, vr::Prop_RegisteredDeviceType_String).rfind("ALVR/tracker/", 0) == 0) {
        // ALVR reports its emulated trackers as lighthouse, but their poses already follow the headset.
        // A virtual device can take the index of a former tracker.
        Retire(i);
        continue;
      } else if (cls == vr::TrackedDeviceClass_TrackingReference) {
        d.kind = OVERLAP_STATION;
      } else if (cls == vr::TrackedDeviceClass_Controller) {
        d.kind = OVERLAP_CONTROLLER;
        int32_t role = Number(c, vr::Prop_ControllerRoleHint_Int32);
        d.role = role == vr::TrackedControllerRole_LeftHand ? 1 : role == vr::TrackedControllerRole_RightHand ? 2 : 0;
      } else if (cls == vr::TrackedDeviceClass_GenericTracker) {
        d.kind = OVERLAP_TRACKER;
      } else {
        if (cls) Retire(i);
        continue;
      }
      Copy(d.serial, Text(c, vr::Prop_SerialNumber_String));
      std::string model = Text(c, vr::Prop_ModelNumber_String);
      Copy(d.model, model);
      if (d.kind == OVERLAP_STATION) StationInfo(model, Text(c, vr::Prop_ModeLabel_String), d);
      std::string actual = Text(c, vr::Prop_ActualTrackingSystemName_String);
      Copy(d.system, actual.empty() ? system : actual);
      // SteamVR's cached pose can still be that of the old device.
      bool ask = g_memory.SetDevice(i, d);
      g_kind[i].store(d.kind, std::memory_order_release);
      if (d.kind != OVERLAP_STATION || (!serial_[i].empty() && serial_[i] != d.serial)) Forget(i);
      serial_[i] = d.serial;
      if (ask) AskPlace(i);
    }
    for (uint32_t i = 0; i < OVERLAP_DEVICES; i++)
      if (g_kind[i].load() == OVERLAP_STATION) PlaceAgain(i);
  }

  // Without this the model of a station that told its place once stays where the last move, or none, has put it.
  static void PlaceAgain(uint32_t device) {
    Move m;
    const bool on = !g_head_is_lighthouse.load() && g_memory.ReadMove(&m);
    Place &at = g_place[device];
    vr::DriverPose_t pose;
    Sender from;
    {
      std::lock_guard<std::mutex> guard(at.busy);
      if (!at.known || (!on && !at.on)) return;
      // Give a new pose again as well: the driver's thread may have moved it with the command before this one.
      if (!at.fresh && on == at.on && Same(m, at.move)) return;
      at.fresh = false;
      at.on = on;
      at.move = m;
      pose = at.pose;
      from = at.from;
    }
    if (on && !Apply(m, pose)) return;
    pose.poseTimeOffset = 0;
    // A newer pose that comes in just now is given again at the next look.
    Post(from, device, pose);
  }

  // The station told its place before the tap was in. Nothing has moved that pose, so it is raw.
  static void AskPlace(uint32_t device) {
    vr::TrackedDevicePose_t all[OVERLAP_DEVICES] = {};
    vr::VRServerDriverHost()->GetRawTrackedDevicePoses(0, all, OVERLAP_DEVICES);
    const vr::TrackedDevicePose_t &p = all[device];
    overlap_pose raw;
    if (p.bPoseIsValid && p.bDeviceIsConnected && p.eTrackingResult == vr::TrackingResult_Running_OK &&
        RawPose(p.mDeviceToAbsoluteTracking, Memory::Now(), &raw))
      g_memory.SetPose(device, &raw, OVERLAP_STATION, false);
  }

  // Pose threads never take this lock. RemoveTap drains them before the next session.
  std::mutex lifecycle_;
  std::string serial_[OVERLAP_DEVICES];
  uint32_t frame_ = 0;
  uint32_t state_ = 0;
};

Provider g_provider;

}  // namespace
}  // namespace overlap

extern "C"
#ifdef _WIN32
__declspec(dllexport)
#endif
void *HmdDriverFactory(const char *name, int *code) {
  if (name && std::strcmp(name, vr::IServerTrackedDeviceProvider_Version) == 0) return &overlap::g_provider;
  if (code) *code = vr::VRInitError_Init_InterfaceNotFound;
  return nullptr;
}
