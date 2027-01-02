// Test inputs for a real vrserver. Only the test launcher creates the control byte.
#include <windows.h>
#include <atomic>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include "openvr.h"
#include "pose.h"

namespace {
using namespace vr;
enum Part { Head, A, B, Left, Right, Waist };
enum Phase { Normal, Asleep, Awake, OneStation, WrongStation, Plain };

const volatile unsigned char *phase;
double zero;

// Only truth.py makes this memory. The head then goes from one goal to the next, and the waist tracker is tied to it.
struct Goal {
  double yaw, pitch, x, y, z;  // rad; the place of the neck in m
};
struct Person {
  volatile LONG seq, unused;  // odd while the launcher writes
  double begin, seconds;
  Goal from, to;
};
const Person *person;

double Seconds() {
  FILETIME t;
  GetSystemTimePreciseAsFileTime(&t);
  ULARGE_INTEGER n;
  n.HighPart = t.dwHighDateTime;
  n.LowPart = t.dwLowDateTime;
  return double(n.QuadPart - 116444736000000000ULL) * 1e-7 - zero;
}

HmdQuaternion_t Turn(double yaw, double pitch = 0) {
  double y = yaw / 2, x = pitch / 2;
  return {cos(y) * cos(x), cos(y) * sin(x), sin(y) * cos(x), -sin(y) * sin(x)};
}

// The same formulas are in truth.py.
overlap::Move HeadOf(double t) {
  Person p;
  LONG seq;
  do {
    seq = person->seq;
    MemoryBarrier();
    memcpy(&p, person, sizeof p);
    MemoryBarrier();
  } while (seq & 1 || seq != person->seq);
  double s = (t - p.begin) / p.seconds;
  s = s < 0 ? 0 : s > 1 ? 1 : s * s * s * (10 - 15 * s + 6 * s * s);
  auto mix = [s](double a, double b) { return a + (b - a) * s; };
  const Goal &a = p.from, &b = p.to;
  overlap::Move head;
  head.q = Turn(mix(a.yaw, b.yaw) + .006 * sin(1.3 * t), mix(a.pitch, b.pitch) + .006 * sin(1.7 * t + 1));
  overlap::Vec eyes = overlap::Turn(head.q, {0, .10, -.09});
  head.p = {mix(a.x, b.x) + .003 * sin(1.1 * t) + eyes.x, mix(a.y, b.y) + .001 * sin(1.5 * t) + eyes.y,
            mix(a.z, b.z) + .003 * sin(1.4 * t + 2) + eyes.z};
  return head;
}

DriverPose_t Pose(Part part) {
  const int state = *phase;
  double t = Seconds();
  DriverPose_t p{};
  p.deviceIsConnected = true;
  p.poseIsValid = !(part == Head && state == Asleep) && !(part == B && state == OneStation);
  p.result = p.poseIsValid ? TrackingResult_Running_OK : TrackingResult_Running_OutOfRange;
  p.qDriverFromHeadRotation.w = p.qWorldFromDriverRotation.w = p.qRotation.w = 1;
  auto &v = p.vecPosition;
  if (part == Head) {
    t -= .038;  // The PC must find this streaming delay from motion.
    if (person) {
      overlap::Move head = HeadOf(t);
      p.qRotation = head.q;
      v[0] = head.p.x;
      v[1] = head.p.y;
      v[2] = head.p.z;
      return p;
    }
    v[0] = .16 * sin(1.6 * t) + (state == Awake ? .24 : 0);
    v[1] = 1.6 + .08 * sin(1.9 * t);
    v[2] = .11 * sin(2.7 * t);
    p.qRotation = Turn(.57 * sin(1.8 * t) + .16 * sin(3.1 * t), .31 * sin(2.3 * t));
    return p;
  }

  p.qWorldFromDriverRotation = Turn(116 * acos(-1.) / 180);
  p.vecWorldFromDriverTranslation[0] = .46;
  p.vecWorldFromDriverTranslation[1] = -2.57;
  p.vecWorldFromDriverTranslation[2] = -.37;
  constexpr overlap::Vec second{1.4, 1.92, 1.6};
  if (part == A || part == B) {
    v[0] = part == A ? -1.6 : second.x;
    v[1] = part == A ? 2.34 : second.y;
    v[2] = part == A ? -1.2 : second.z;
    p.qRotation = Turn(atan2(v[0], v[2]), atan2(1.6 - v[1], hypot(v[0], v[2])));
    if (part == B && state == WrongStation) {
      p.vecWorldFromDriverTranslation[0] += .6;
      p.vecWorldFromDriverTranslation[1] += .45;
    }
  } else if (part == Waist && person) {
    // Tied at an angle, with a slow noise of 1 mm and 0.2 degrees rms on each axis.
    overlap::Move head = HeadOf(t);
    overlap::Vec at = overlap::Turn(head.q, {.03, .12, .06});
    v[0] = head.p.x + at.x + .0014 * sin(.9 * t);
    v[1] = head.p.y + at.y + .0014 * sin(.7 * t + 1);
    v[2] = head.p.z + at.z + .0014 * sin(.8 * t + 2);
    p.qRotation = overlap::Mul(overlap::Mul(head.q, Turn(.9, .4)), Turn(.005 * sin(.6 * t), .005 * sin(.75 * t + 2)));
  } else if (part == Waist) {
    v[1] = 1;
    v[2] = .15;
  } else {
    double side = part == Left ? -1. : 1.;
    v[0] = side * .32 + .09 * sin(t * 1.3);
    v[1] = 1.2 + side * .11 * cos(t * 1.5);
    v[2] = -.4 + .08 * sin(t * 2.1 + side);
  }
  if (state == Plain && part != A) {
    // B is wrong about its own centre and yaw. A and the headset pictures stay exact.
    const auto yaw = Turn(.5 * acos(-1.) / 180);
    constexpr double shift = .020;
    if (part == B) {
      v[0] += shift;
      p.qRotation = overlap::Mul(yaw, p.qRotation);
    } else {
      // Approximate equal light from both stations by averaging their position estimates.
      auto b = overlap::Turn(yaw, {v[0] - second.x, v[1] - second.y, v[2] - second.z});
      v[0] = (v[0] + second.x + shift + b.x) / 2;
      v[2] = (v[2] + second.z + b.z) / 2;
    }
  }
  return p;
}

// vrserver needs a display description to activate a streaming HMD. No graphics device is needed.
class Display : public IVRDisplayComponent {
 public:
  void GetWindowBounds(int32_t *x, int32_t *y, uint32_t *w, uint32_t *h) override {
    *x = *y = 0;
    *w = 1024;
    *h = 512;
  }
  bool IsDisplayOnDesktop() override { return true; }
  bool IsDisplayRealDisplay() override { return false; }
  void GetRecommendedRenderTargetSize(uint32_t *w, uint32_t *h) override { *w = *h = 512; }
  void GetEyeOutputViewport(EVREye eye, uint32_t *x, uint32_t *y, uint32_t *w, uint32_t *h) override {
    *x = eye == Eye_Left ? 0 : 512;
    *y = 0;
    *w = *h = 512;
  }
  void GetProjectionRaw(EVREye, float *l, float *r, float *t, float *b) override {
    *l = *t = -1;
    *r = *b = 1;
  }
  DistortionCoordinates_t ComputeDistortion(EVREye, float u, float v) override {
    return {{u, v}, {u, v}, {u, v}};
  }
  bool ComputeInverseDistortion(HmdVector2_t *out, EVREye, uint32_t, float u, float v) override {
    *out = {{u, v}};
    return true;
  }
} display;

class Device : public ITrackedDeviceServerDriver {
 public:
  Device(Part part, const char *name, ETrackedDeviceClass kind) : part(part), name(name), kind(kind) {}

  EVRInitError Activate(uint32_t n) override {
    auto *props = VRProperties();
    auto c = props->TrackedDeviceToPropertyContainer(n);
    props->SetStringProperty(c, Prop_ModelNumber_String, name);
    props->SetStringProperty(c, Prop_TrackingSystemName_String, part == Head ? "chain" : "lighthouse");
    if (part == Head) {
      props->SetFloatProperty(c, Prop_DisplayFrequency_Float, 90);
      props->SetFloatProperty(c, Prop_UserIpdMeters_Float, .064f);
      props->SetFloatProperty(c, Prop_SecondsFromVsyncToPhotons_Float, .01f);
      props->SetUint64Property(c, Prop_CurrentUniverseId_Uint64, 42);
      props->SetBoolProperty(c, Prop_IsOnDesktop_Bool, true);
    } else if (part == Left || part == Right) {
      props->SetInt32Property(c, Prop_ControllerRoleHint_Int32,
                              part == Left ? TrackedControllerRole_LeftHand : TrackedControllerRole_RightHand);
    } else if (part == A || part == B) {
      props->SetStringProperty(c, Prop_ModeLabel_String, part == A ? "1" : "2");
    }
    index.store(n);
    return VRInitError_None;
  }

  void Deactivate() override { index.store(k_unTrackedDeviceIndexInvalid); }
  void EnterStandby() override {}
  void *GetComponent(const char *s) override {
    return part == Head && !strcmp(s, IVRDisplayComponent_Version) ? &display : nullptr;
  }
  void DebugRequest(const char *, char *out, uint32_t n) override { if (n) out[0] = 0; }
  DriverPose_t GetPose() override { return Pose(part); }

  Part part;
  const char *name;
  ETrackedDeviceClass kind;
  std::atomic<uint32_t> index{k_unTrackedDeviceIndexInvalid};
  DriverPose_t told{};
};

bool SamePlace(const DriverPose_t &a, const DriverPose_t &b) {
  return a.result == b.result && a.poseIsValid == b.poseIsValid && !memcmp(a.vecPosition, b.vecPosition, sizeof a.vecPosition) &&
         !memcmp(a.vecWorldFromDriverTranslation, b.vecWorldFromDriverTranslation, sizeof a.vecWorldFromDriverTranslation);
}

Device devices[] = {{Head, "chain-head", TrackedDeviceClass_HMD},
                    {A, "chain-a", TrackedDeviceClass_TrackingReference},
                    {B, "chain-b", TrackedDeviceClass_TrackingReference},
                    {Left, "chain-left", TrackedDeviceClass_Controller},
                    {Right, "chain-right", TrackedDeviceClass_Controller},
                    {Waist, "chain-waist", TrackedDeviceClass_GenericTracker}};

class Player : public IServerTrackedDeviceProvider {
 public:
  EVRInitError Init(IVRDriverContext *context) override {
    VR_INIT_SERVER_DRIVER_CONTEXT(context);
    char start[64]{};
    if (!GetEnvironmentVariableA("CHAIN_ZERO", start, sizeof start)) return VRInitError_Driver_Failed;
    zero = atof(start);
    HANDLE h = OpenFileMappingW(FILE_MAP_READ, FALSE, L"Local\\OverlapChainPhase");
    if (!h) return VRInitError_Driver_Failed;
    phase = static_cast<const unsigned char *>(MapViewOfFile(h, FILE_MAP_READ, 0, 0, 1));
    CloseHandle(h);
    if (!phase) return VRInitError_Driver_Failed;
    if (HANDLE own = OpenFileMappingW(FILE_MAP_READ, FALSE, L"Local\\OverlapChainPerson")) {
      person = static_cast<const Person *>(MapViewOfFile(own, FILE_MAP_READ, 0, 0, sizeof(Person)));
      CloseHandle(own);
      if (!person) return VRInitError_Driver_Failed;
    }
    for (auto &d : devices) {
      if (!VRServerDriverHost()->TrackedDeviceAdded(d.name, d.kind, &d)) return VRInitError_Driver_Failed;
    }
    VRDriverLog()->Log("chain: six devices added");
    return VRInitError_None;
  }
  void Cleanup() override {
    if (phase) UnmapViewOfFile(const_cast<const unsigned char *>(phase));
    VR_CLEANUP_SERVER_DRIVER_CONTEXT();
  }
  const char *const *GetInterfaceVersions() override { return k_InterfaceVersions; }
  void RunFrame() override {
    for (auto &d : devices) {
      auto n = d.index.load();
      if (n == k_unTrackedDeviceIndexInvalid) continue;
      // OpenHouse tells the place of a station only when it changes, so perhaps once.
      const DriverPose_t pose = d.GetPose();
      if ((d.part == A || d.part == B) && SamePlace(pose, d.told)) continue;
      d.told = pose;
      VRServerDriverHost()->TrackedDevicePoseUpdated(n, pose, sizeof pose);
    }
  }
  bool ShouldBlockStandbyMode() override { return false; }
  void EnterStandby() override {}
  void LeaveStandby() override {}
} player;
}  // namespace

extern "C" __declspec(dllexport) void *HmdDriverFactory(const char *name, int *code) {
  if (!strcmp(name, vr::IServerTrackedDeviceProvider_Version)) return &player;
  if (code) *code = vr::VRInitError_Init_InterfaceNotFound;
  return nullptr;
}
