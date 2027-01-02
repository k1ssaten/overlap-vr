// Loads the driver as SteamVR does, with stand-ins for SteamVR's interfaces, and plays the desktop app on the other
// side of the shared memory.
#ifdef _WIN32
#include <windows.h>
#else
#include <chrono>
#include "memory.h"
#include "tap.h"
#endif

#include <cmath>
#include <cstring>
#include <map>
#include <string>
#include <thread>
#include <vector>

#include "check.h"
#include "openvr.h"
#include "shared.h"

#ifndef _WIN32
extern "C" void *HmdDriverFactory(const char *, int *);

namespace overlap {
overlap_shared mapping;
overlap_applied applied;
bool fail_open;
bool Memory::Open() {
  if (fail_open) return false;
  static uint64_t session;
  applied_ = &applied;
  Begin(&mapping, ++session, 1);
  return true;
}

double Memory::Now() {
  using namespace std::chrono;
  return duration<double>(steady_clock::now().time_since_epoch()).count();
}

const char *StartApp() { return nullptr; }
void **PoseEntry(void *host);
}  // namespace overlap
#endif

namespace {

void Post(uint32_t i, const vr::DriverPose_t &p);

struct FakeHost : vr::IVRServerDriverHost {
  bool post_during_query = false;
  bool throw_on_post = false;
  std::vector<vr::DriverPose_t> got = std::vector<vr::DriverPose_t>(64);
  bool TrackedDeviceAdded(const char *, vr::ETrackedDeviceClass, vr::ITrackedDeviceServerDriver *) override { return true; }
  void TrackedDevicePoseUpdated(uint32_t i, const vr::DriverPose_t &p, uint32_t) override {
    if (throw_on_post) throw 1;
    got[i] = p;
    posts[i]++;
  }
  std::vector<int> posts = std::vector<int>(64);
  void VsyncEvent(double) override {}
  void VendorSpecificEvent(uint32_t, vr::EVREventType, const vr::VREvent_Data_t &, double) override {}
  bool IsExiting() override { return false; }
  bool PollNextEvent(vr::VREvent_t *, uint32_t) override { return false; }
  void GetRawTrackedDevicePoses(float, vr::TrackedDevicePose_t *out, uint32_t n) override {
    for (uint32_t i = 0; i < n; i++) {
      out[i] = {};
      out[i].bPoseIsValid = got[i].poseIsValid, out[i].bDeviceIsConnected = got[i].deviceIsConnected;
      out[i].eTrackingResult = got[i].result;
      for (int k = 0; k < 3; k++) {
        out[i].mDeviceToAbsoluteTracking.m[k][k] = 1;
        out[i].mDeviceToAbsoluteTracking.m[k][3] = (float)got[i].vecPosition[k];
      }
    }
    if (post_during_query) {
      post_during_query = false;
      auto newer = got[6];
      newer.vecPosition[0] = 7;
      Post(6, newer);
    }
  }
  void RequestRestart(const char *, const char *, const char *, const char *) override {}
  uint32_t GetFrameTimings(vr::Compositor_FrameTiming *, uint32_t) override { return 0; }
  void SetDisplayEyeToHead(uint32_t, const vr::HmdMatrix34_t &, const vr::HmdMatrix34_t &) override {}
  void SetDisplayProjectionRaw(uint32_t, const vr::HmdRect2_t &, const vr::HmdRect2_t &) override {}
  void SetRecommendedRenderTargetSize(uint32_t, uint32_t, uint32_t) override {}
};

// The older interface, which hands the pose over to the new one.
struct OldHost {
  virtual bool TrackedDeviceAdded(const char *, vr::ETrackedDeviceClass, vr::ITrackedDeviceServerDriver *) { return true; }
  virtual void TrackedDevicePoseUpdated(uint32_t i, const vr::DriverPose_t &p, uint32_t size) {
    if (also_post_tracker) Post(4, tracker);
    CHECK(size == sizeof p);
    Post(i, p);
  }
  bool also_post_tracker = false;
  vr::DriverPose_t tracker{};
};

struct FakeProperties : vr::IVRProperties {
  bool throw_on_read = false;
  bool unterminated = false;
  std::map<uint32_t, std::map<int, std::string>> text;
  std::map<uint32_t, std::map<int, int32_t>> number;

  vr::ETrackedPropertyError ReadPropertyBatch(vr::PropertyContainerHandle_t c, vr::PropertyRead_t *b, uint32_t n) override {
    if (throw_on_read) throw 2;
    for (uint32_t i = 0; i < n; i++) {
      vr::PropertyRead_t &r = b[i];
      uint32_t d = (uint32_t)c - 1;
      r.eError = vr::TrackedProp_UnknownProperty;
      auto t = text[d].find(r.prop);
      auto v = number[d].find(r.prop);
      if (t != text[d].end()) {
        r.unTag = vr::k_unStringPropertyTag;
        r.unRequiredBufferSize = (uint32_t)t->second.size() + 1;
        r.eError = r.unBufferSize < r.unRequiredBufferSize ? vr::TrackedProp_BufferTooSmall : vr::TrackedProp_Success;
        if (r.eError == vr::TrackedProp_Success) std::memcpy(r.pvBuffer, t->second.c_str(), r.unRequiredBufferSize);
        if (unterminated && r.prop == vr::Prop_ModelNumber_String && r.eError == vr::TrackedProp_Success)
          static_cast<char *>(r.pvBuffer)[r.unRequiredBufferSize - 1] = 'x';
      } else if (v != number[d].end()) {
        r.unTag = vr::k_unInt32PropertyTag;
        r.unRequiredBufferSize = 4;
        r.eError = vr::TrackedProp_Success;
        std::memcpy(r.pvBuffer, &v->second, 4);
      }
    }
    return vr::TrackedProp_Success;
  }
  vr::ETrackedPropertyError WritePropertyBatch(vr::PropertyContainerHandle_t, vr::PropertyWrite_t *, uint32_t) override {
    return vr::TrackedProp_Success;
  }
  const char *GetPropErrorNameFromEnum(vr::ETrackedPropertyError) override { return ""; }
  vr::PropertyContainerHandle_t TrackedDeviceToPropertyContainer(vr::TrackedDeviceIndex_t i) override {
    return text.count(i) ? i + 1 : vr::k_ulInvalidPropertyContainer;
  }
};

struct FakeSettings : vr::IVRSettings {
  bool several = false;
  bool throw_on_read = false;
  const char *GetSettingsErrorNameFromEnum(vr::EVRSettingsError) override { return ""; }
  void SetBool(const char *, const char *k, bool v, vr::EVRSettingsError *e) override {
    if (!std::strcmp(k, vr::k_pch_SteamVR_ActivateMultipleDrivers_Bool)) several = v;
    if (e) *e = vr::VRSettingsError_None;
  }
  void SetInt32(const char *, const char *, int32_t, vr::EVRSettingsError *) override {}
  void SetFloat(const char *, const char *, float, vr::EVRSettingsError *) override {}
  void SetString(const char *, const char *, const char *, vr::EVRSettingsError *) override {}
  bool GetBool(const char *, const char *, vr::EVRSettingsError *e) override {
    if (throw_on_read) throw 3;
#ifndef _WIN32
    CHECK(overlap::mapping.beat == 0);  // not live before tap and settings are known
#endif
    if (e) *e = vr::VRSettingsError_None;
    return several;
  }
  int32_t GetInt32(const char *, const char *, vr::EVRSettingsError *) override { return 0; }
  float GetFloat(const char *, const char *, vr::EVRSettingsError *) override { return 0; }
  void GetString(const char *, const char *, char *, uint32_t, vr::EVRSettingsError *) override {}
  void RemoveSection(const char *, vr::EVRSettingsError *) override {}
  void RemoveKeyInSection(const char *, const char *, vr::EVRSettingsError *) override {}
};

struct FakeLog : vr::IVRDriverLog {
  void Log(const char *s) override { std::printf("  log: %s", s); }
};

FakeHost host;
OldHost old_host;
FakeProperties properties;
FakeSettings settings;
FakeLog driver_log;

struct FakeContext : vr::IVRDriverContext {
  void *GetGenericInterface(const char *v, vr::EVRInitError *e) override {
    if (e) *e = vr::VRInitError_None;
    if (!std::strcmp(v, vr::IVRServerDriverHost_Version)) return &host;
    // Asking for the older host makes other drivers patch a function that SteamVR shares with buttons: see tap.h.
    CHECK(std::strncmp(v, "IVRServerDriverHost_", 20));
    if (!std::strcmp(v, vr::IVRProperties_Version)) return &properties;
    if (!std::strcmp(v, vr::IVRSettings_Version)) return &settings;
    if (!std::strcmp(v, vr::IVRDriverLog_Version)) return &driver_log;
    static void *unused[1] = {nullptr};  // only its address is asked for
    return unused;
  }
  vr::DriverHandle_t GetDriverHandle() override { return 1; }
};

void Device(uint32_t i, const char *system, int32_t cls, const char *serial, const char *model, const char *label = nullptr) {
  properties.text[i][vr::Prop_TrackingSystemName_String] = system;
  properties.text[i][vr::Prop_SerialNumber_String] = serial;
  properties.text[i][vr::Prop_ModelNumber_String] = model;
  if (label) properties.text[i][vr::Prop_ModeLabel_String] = label;
  properties.number[i][vr::Prop_DeviceClass_Int32] = cls;
}

vr::DriverPose_t At(double x, double y, double z) {
  vr::DriverPose_t p{};
  p.qWorldFromDriverRotation.w = p.qDriverFromHeadRotation.w = p.qRotation.w = 1;
  p.vecPosition[0] = x, p.vecPosition[1] = y, p.vecPosition[2] = z;
  p.poseIsValid = p.deviceIsConnected = true;
  p.result = vr::TrackingResult_Running_OK;
  return p;
}

#ifndef _WIN32
}  // namespace

template <class Host>
void Forward(void *self, uint32_t i, const vr::DriverPose_t &p, uint32_t size) {
  static_cast<Host *>(self)->TrackedDevicePoseUpdated(i, p, size);
}

void **overlap::PoseEntry(void *self) {
  static void *current = (void *)&Forward<FakeHost>, *old = (void *)&Forward<OldHost>;
  CHECK(self == &host || self == &old_host);
  return self == &host ? &current : &old;
}

namespace {
#endif

// Windows calls through the actual virtual function table. Elsewhere only the slots are simulated.
template <class Host>
void Send(Host *self, uint32_t i, const vr::DriverPose_t &p) {
#ifdef _WIN32
  Host *volatile h = self;
  h->TrackedDevicePoseUpdated(i, p, sizeof p);
#else
  auto call = (decltype(&Forward<Host>))__atomic_load_n(overlap::PoseEntry(self), __ATOMIC_SEQ_CST);
  call(self, i, p, sizeof p);
#endif
}

void Post(uint32_t i, const vr::DriverPose_t &p) {
  Send<vr::IVRServerDriverHost>(&host, i, p);
}

double X(uint32_t i) {
  const auto &p = host.got[i];
  // a pure turn about up in these tests
  double a = 2 * std::atan2(p.qWorldFromDriverRotation.y, p.qWorldFromDriverRotation.w);
  return std::cos(a) * p.vecPosition[0] + std::sin(a) * p.vecPosition[2] + p.vecWorldFromDriverTranslation[0];
}

#ifdef _WIN32
// This program plays the short-lived request, never the resident desktop app.
std::string Installed(const char *driver) {
  char temp[MAX_PATH], self[MAX_PATH];
  GetTempPathA(MAX_PATH, temp);
  GetModuleFileNameA(nullptr, self, MAX_PATH);
  std::string home = std::string(temp) + "overlap-test", dir = home;
  CreateDirectoryA(home.c_str(), nullptr);
  for (const char *part : {"\\driver-1", "\\bin", "\\win64"}) CreateDirectoryA((dir += part).c_str(), nullptr);
  DeleteFileA((home + "\\started.txt").c_str());
  HANDLE f = CreateFileA((home + "\\app.txt").c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, 0, nullptr);
  DWORD n = 0;
  WriteFile(f, self, (DWORD)std::strlen(self), &n, nullptr);
  CloseHandle(f);
  CHECK(CopyFileA(driver, (dir + "\\driver_overlap.dll").c_str(), FALSE));
  return home;
}

int PlayApp() {
  char temp[MAX_PATH];
  GetTempPathA(MAX_PATH, temp);
  CloseHandle(CreateFileA((std::string(temp) + "overlap-test\\started.txt").c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, 0, nullptr));
  return 0;
}

vr::IServerTrackedDeviceProvider *Load(const std::string &path) {
  HMODULE dll = LoadLibraryA(path.c_str());
  CHECK(dll);
  auto factory = (void *(*)(const char *, int *))GetProcAddress(dll, "HmdDriverFactory");
  CHECK(factory);
  int code = 0;
  CHECK(!factory("IVRNothing_001", &code) && code == vr::VRInitError_Init_InterfaceNotFound);
  auto *provider = (vr::IServerTrackedDeviceProvider *)factory(vr::IServerTrackedDeviceProvider_Version, nullptr);
  CHECK(provider);
  return provider;
}

template <class T>
T *Mapping(const wchar_t *name, DWORD access) {
  HANDLE map = OpenFileMappingW(access, FALSE, name);
  CHECK(map);
  auto *m = (T *)MapViewOfFile(map, access, 0, 0, sizeof(T));
  CloseHandle(map);
  CHECK(m);
  return m;
}

overlap_shared *Shared() {
  auto *m = Mapping<overlap_shared>(OVERLAP_NAME, FILE_MAP_READ | FILE_MAP_WRITE);
  CHECK(m && m->magic == OVERLAP_MAGIC && m->version == OVERLAP_VERSION && m->size == sizeof(overlap_shared));
  return m;
}

// The desktop test runs the real app. Give it a controller but no headset and wait for it to see the controller.
int WithDesktop(const char *path) {
  auto *provider = Load(path);
  Device(3, "lighthouse", vr::TrackedDeviceClass_Controller, "test", "Controller");
  FakeContext context;
  CHECK(provider->Init(&context) == vr::VRInitError_None);
  const volatile auto *m = Shared();
  provider->RunFrame();
  // Time the complete installed callback, including forwarding to the host.
  constexpr int samples = 100000;
  LARGE_INTEGER hz, begin, end;
  QueryPerformanceFrequency(&hz);
  QueryPerformanceCounter(&begin);
  for (int i = 0; i < samples; ++i) Post(3, At(i, 0, 0));
  QueryPerformanceCounter(&end);
  CHECK(X(3) == samples - 1);
  double us = (end.QuadPart - begin.QuadPart) * 1e6 / hz.QuadPart / samples;
  std::printf("Controller without alignment: %.3f us/pose\n", us);
  CHECK(us < 15);
  const auto deadline = GetTickCount64() + 60000;  // includes the 20 s background CPU sample
  for (;;) {
    provider->RunFrame();
    Post(3, At(1, 0, 0));
    CHECK(m->move_seq == 0 && m->move_on == 0 && m->moved == 0);
    if (GetFileAttributesW(L"end-steamvr") != INVALID_FILE_ATTRIBUTES) break;
    CHECK(GetTickCount64() < deadline);
    Sleep(15);
  }
  provider->Cleanup();
  CHECK(m->beat == 0);
  return 0;
}
#else
overlap_shared *Shared() { return &overlap::mapping; }

void SlotTests() {
  using namespace overlap;
  auto entry = PoseEntry(&host);
  auto original = *entry;
  auto shift = [](uint32_t, vr::DriverPose_t &p, const Sender &) {
    p.vecPosition[0]++;
    return true;
  };
  CHECK(!InstallTap(&host, shift));
  CHECK(!InstallTap(&host, shift));
  Post(3, At(3, 1, 0));
  CHECK(X(3) == 4);
  auto retained = (decltype(&Forward<FakeHost>))*entry;
  // A different owner replaces our slot and later restores the pristine table.
  *entry = (void *)&Forward<OldHost>;
  RemoveTap();
  CHECK(*entry == (void *)&Forward<OldHost>);
  auto p = At(5, 1, 0);
  retained(&host, 3, p, sizeof p);
  CHECK(X(3) == 5);
  *entry = original;
  CHECK(!InstallTap(&host, shift));
  Post(3, p);
  CHECK(X(3) == 6);
  RemoveTap();

  static std::atomic<bool> entered{false}, release{false}, done{false};
  CHECK(!InstallTap(&host, [](uint32_t, vr::DriverPose_t &, const Sender &) {
    entered = true;
    while (!release.load()) std::this_thread::yield();
    return false;
  }));
  std::thread posting([&] { Post(3, p); });
  while (!entered.load()) std::this_thread::yield();
  std::thread removing([] {
    RemoveTap();
    done = true;
  });
  while (__atomic_load_n(entry, __ATOMIC_SEQ_CST) != original) std::this_thread::yield();
  CHECK(!done.load());
  release = true;
  posting.join();
  removing.join();
  CHECK(done.load());
}
#endif

void Next(uint32_t &seq) {
#ifdef _WIN32
  InterlockedIncrement((LONG *)&seq);
#else
  __atomic_add_fetch(&seq, 1, __ATOMIC_SEQ_CST);
#endif
}

template <class T>
void Store(T &to, T value) {
#ifdef _WIN32
  to = value;
#else
  __atomic_store(&to, &value, __ATOMIC_RELAXED);
#endif
}

}  // namespace

int main(int argc, char **argv) {
#ifdef _WIN32
  if (argc == 3 && !std::strcmp(argv[1], "--desktop")) return WithDesktop(argv[2]);
  if (argc == 3 && !std::strcmp(argv[1], "-quiet") && !std::strcmp(argv[2], "-card")) return PlayApp();
  CHECK(argc == 2);
  CHECK(std::strcmp(argv[1], "-quiet") != 0);
  if (!std::strcmp(argv[1], "--idle")) {
    Sleep(90000);  // a windowless process for the desktop test
    return 0;
  }
  std::string home = Installed(argv[1]);
  auto *provider = Load(home + "\\driver-1\\bin\\win64\\driver_overlap.dll");
#else
  (void)argc;
  (void)argv;
  auto *provider = static_cast<vr::IServerTrackedDeviceProvider *>(
      HmdDriverFactory(vr::IServerTrackedDeviceProvider_Version, nullptr));
  CHECK(provider);
#endif

  Device(0, "pico", vr::TrackedDeviceClass_HMD, "HMD-1", "PICO Space Pro");
  Device(1, "lighthouse", vr::TrackedDeviceClass_TrackingReference, "LHB-1", "Valve SR", "7");
  Device(2, "lighthouse", vr::TrackedDeviceClass_TrackingReference, "LHB-2", "HTC V2-XD/XE", "b");
  Device(3, "lighthouse", vr::TrackedDeviceClass_Controller, "LHR-3", "Knuckles Left");
  properties.number[3][vr::Prop_ControllerRoleHint_Int32] = vr::TrackedControllerRole_LeftHand;
  Device(4, "lighthouse", vr::TrackedDeviceClass_GenericTracker, "LHR-4", "Tundra");
  Device(5, "pico", vr::TrackedDeviceClass_Controller, "PICO-5", "PICO Controller");

#ifndef _WIN32
  FakeContext startup;
  overlap::fail_open = true;
  CHECK(provider->Init(&startup) == vr::VRInitError_None);
  overlap::fail_open = false;
  provider->RunFrame();
  CHECK(Shared()->beat > 0 && Shared()->state == (OVERLAP_TAPPED | OVERLAP_RESTART));
  provider->Cleanup();

  settings.several = false;
#endif

  // Station 1 tells its place only once, before this driver is there. Station 2 does so before its kind is known.
  Post(1, At(1, 1, 0));
  FakeContext context;
  CHECK(provider->Init(&context) == vr::VRInitError_None);
#ifdef _WIN32
  // An elevated SteamVR must not start the user-selected executable.
  HANDLE token = nullptr;
  TOKEN_ELEVATION elevation{};
  DWORD size = 0;
  CHECK(OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &token));
  CHECK(GetTokenInformation(token, TokenElevation, &elevation, sizeof elevation, &size));
  CloseHandle(token);
  bool started = false;
  for (int i = 0; i < (elevation.TokenIsElevated ? 10 : 100) && !started; i++) {
    Sleep(50);
    started = GetFileAttributesA((home + "\\started.txt").c_str()) != INVALID_FILE_ATTRIBUTES;
  }
  CHECK(started == !elevation.TokenIsElevated);
  DeleteFileA((home + "\\started.txt").c_str());
  HANDLE resident = CreateMutexW(nullptr, FALSE, L"Local\\overlap-app");
  CHECK(resident);
#endif
  CHECK(settings.several);
  Post(2, At(2, 1, 0));
  provider->RunFrame();

  auto *m = Shared();
  CHECK(m->beat > 0 && m->session != 0 && m->state == (OVERLAP_TAPPED | OVERLAP_RESTART));
  const uint64_t live = m->session;
  CHECK(provider->Init(&context) == vr::VRInitError_None);
  CHECK(m->session == live && m->state == (OVERLAP_TAPPED | OVERLAP_RESTART));

  for (int i : {1, 2}) CHECK(m->device[i].kind == OVERLAP_STATION && m->device[i].valid && m->device[i].pose.p[0] == i);
  CHECK(m->device[1].pose.p[1] == 1 && m->device[1].pose.q[0] == 1 && m->device[1].pose.t > 0);

  // The devices are shown with their raw poses.
  for (uint32_t i = 0; i < 6; i++) Post(i, At(i, 1, 0));
  CHECK(m->heads == 1 && m->head[0].p[0] == 0 && m->head[0].t > 0);
  CHECK(m->device[0].kind == OVERLAP_HEAD && !std::strcmp(m->device[0].system, "pico"));
  CHECK(m->device[1].kind == OVERLAP_STATION && m->device[1].generation == 2 && m->device[1].channel == 7 && m->device[1].valid);
  CHECK(m->device[2].generation == 1 && m->device[2].channel == 0 && !std::strcmp(m->device[2].serial, "LHB-2"));
  CHECK(m->device[3].kind == OVERLAP_CONTROLLER && m->device[3].role == 1 && m->device[3].pose.p[0] == 3);
  CHECK(m->device[4].kind == OVERLAP_TRACKER);
  CHECK(m->device[5].kind == OVERLAP_NONE);
  CHECK(X(3) == 3 && m->moved == 0);

  // The app moves the lighthouse devices, and only those.
  auto move = [&](double yaw, double x, bool on) {
    Next(m->move_seq);
    Store(m->move_q[0], std::cos(yaw / 2));
    Store(m->move_q[1], 0.);
    Store(m->move_q[2], std::sin(yaw / 2));
    Store(m->move_q[3], 0.);
    Store(m->move_p[0], x);
    Store(m->move_on, uint32_t(on));
    Next(m->move_seq);
  };
  move(3.14159265358979, 10, true);
  for (uint32_t i = 0; i < 6; i++) Post(i, At(i, 1, 0));
  CHECK(std::fabs(X(1) - 9) < 1e-9 && std::fabs(X(3) - 7) < 1e-9 && std::fabs(X(4) - 6) < 1e-9);
  CHECK(X(0) == 0 && X(5) == 5);
  CHECK(m->device[3].pose.p[0] == 3 && m->moved == 4);  // the raw pose is shown as before

  // A driver that uses the older interface is seen, and each pose only once.
  uint64_t heads = m->heads;
  uint32_t count = m->moved;
  Send(&old_host, 0, At(0, 1, 0));
  Send(&old_host, 3, At(3, 1, 0));
  CHECK(m->heads == heads + 1 && m->moved == count + 1 && std::fabs(X(3) - 7) < 1e-9);

  // Another pose on the same stack needs its own move, exactly once.
  old_host.tracker = At(2, 1, 0);
  old_host.also_post_tracker = true;
  Send(&old_host, 3, At(3, 1, 0));
  old_host.also_post_tracker = false;
  CHECK(m->moved == count + 3 && std::fabs(X(4) - 8) < 1e-9 && std::fabs(X(3) - 7) < 1e-9);

  // The app is preempted part way through a write, then stays hung.
#ifdef _WIN32
  auto *accepted = Mapping<overlap_applied>(OVERLAP_APPLIED_NAME, FILE_MAP_READ);
#else
  auto *accepted = &overlap::applied;
#endif
  Next(m->move_seq);
  m->move_p[0] = 20;
  Post(3, At(3, 1, 0));
  CHECK(std::fabs(X(3) - 7) < 1e-9);
  CHECK(accepted->seq == m->move_seq - 1 && accepted->on && accepted->session == m->session);
  CHECK(accepted->p[0] == 10 && accepted->q[2] == m->move_q[2]);
  for (int delay : {110, 1000}) {
#ifdef _WIN32
    Sleep(delay);
#else
    (void)delay;
#endif
    auto hand = At(4, 1, 0);
    hand.vecVelocity[0] = 1.2;
    hand.vecAngularVelocity[1] = -0.4;
    hand.poseTimeOffset = -0.01;
    Post(3, hand);
    CHECK(std::fabs(X(3) - 6) < 1e-9);
    const auto &seen = host.got[3];
    CHECK(seen.vecVelocity[0] == 1.2 && seen.vecAngularVelocity[1] == -0.4 && seen.poseTimeOffset == -0.01);
  }
  Next(m->move_seq);
  Post(3, At(4, 1, 0));
  CHECK(std::fabs(X(3) - 16) < 1e-9);

  // A broken move is not used.
  move(0, NAN, true);
  Post(3, At(3, 1, 0));
  CHECK(X(3) == 3);
  move(0, 1, false);
  Post(3, At(3, 1, 0));
  CHECK(X(3) == 3);

  // A device that is lost, and a station that nobody sees now.
  vr::DriverPose_t lost = At(9, 9, 9);
  lost.result = vr::TrackingResult_Running_OutOfRange;
  Post(3, lost), Post(1, lost);
  CHECK(!m->device[3].valid && m->device[1].valid && m->device[1].pose.p[0] == 1);

  // Many threads at once.
  move(0, 1, true);
  Post(3, At(3, 1, 0));
  std::vector<std::thread> threads;
  for (uint32_t start : {0u, 1u})
    threads.emplace_back([start] {
      for (int k = 0; k < 20000; k++)
        for (uint32_t i = start; i < 5; i += 2) {
          Post(i, At(i, k, 0));
          if (i == 3) CHECK(std::fabs(X(3) - 4) < 1e-9);
        }
    });
  // Both complete commands map 3 to 4. A mixed rotation and translation do not.
  for (int k = 0; k < 20000; k++) {
    if (k & 1) move(0, 1, true);
    else move(3.14159265358979, 7, true);
  }
  for (auto &t : threads) t.join();
  CHECK(m->heads == 20003 && std::fabs(X(3) - 4) < 1e-9 && (m->device[3].seq & 1) == 0);

  Device(4, "lighthouse", vr::TrackedDeviceClass_GenericTracker, "replacement", "tracker");
  Device(1, "lighthouse", vr::TrackedDeviceClass_TrackingReference, "replacement base", "Base");
  for (int i = 0; i < 180; ++i) provider->RunFrame();
  CHECK(!m->device[4].valid && !m->device[1].valid && m->device[1].pose.t == 0);
  Post(1, At(6, 1, 0));
  CHECK(m->device[1].valid && m->device[1].pose.p[0] == 6);

  Device(4, "virtual", vr::TrackedDeviceClass_GenericTracker, "virtual", "tracker");
  for (int i = 0; i < 90; ++i) provider->RunFrame();
  Post(4, At(4, 1, 0));
  CHECK(X(4) == 4 && m->device[4].kind == OVERLAP_NONE);

  // An emulated tracker is in the headset world even when its public tracking system says lighthouse.
  Device(4, "lighthouse", vr::TrackedDeviceClass_GenericTracker, "emulated", "tracker");
  properties.text[4][vr::Prop_RegisteredDeviceType_String] = "ALVR/tracker/left_foot";
  for (int i = 0; i < 90; ++i) provider->RunFrame();
  Post(4, At(4, 1, 0));
  CHECK(X(4) == 4 && m->device[4].kind == OVERLAP_NONE);
  properties.text[4][vr::Prop_RegisteredDeviceType_String] = "htc/vive_tracker";
  for (int i = 0; i < 90; ++i) provider->RunFrame();
  Post(4, At(4, 1, 0));
  CHECK(X(4) == 5 && m->device[4].kind == OVERLAP_TRACKER);

  properties.text.erase(4);
  for (int i = 0; i < 90; ++i) provider->RunFrame();
  CHECK(m->device[4].kind == OVERLAP_NONE && !m->device[4].valid);
  Post(4, At(4, 1, 0));
  CHECK(X(4) == 4);

  Device(6, "lighthouse", vr::TrackedDeviceClass_TrackingReference, "late", "Base");
  host.got[6] = At(6, 1, 0);
  host.post_during_query = true;
  for (int i = 0; i < 90; ++i) provider->RunFrame();
  CHECK(!host.post_during_query && m->device[6].valid && m->device[6].pose.p[0] == 7);

  properties.unterminated = true;
  for (int i = 0; i < 90; ++i) provider->RunFrame();
  CHECK(m->device[3].model[0] == 0);
  properties.unterminated = false;

  // Poses do not wait for a property, and a scan that fails does not end the driver.
  properties.throw_on_read = true;
  Post(3, At(9, 1, 0));
  CHECK(X(3) == 10);
  for (int i = 0; i < 90; ++i) provider->RunFrame();
  properties.throw_on_read = false;
  host.throw_on_post = true;
  bool thrown = false;
  try {
    Post(3, At(3, 1, 0));
  } catch (int) {
    thrown = true;
  }
  CHECK(thrown);
  host.throw_on_post = false;
  Post(3, At(3, 1, 0));
  CHECK(X(3) == 4);

  // OpenHouse tells the place of its first station once, half a second before the driver knows what it is.
  auto look = [&] {
    for (int i = 0; i < 90; ++i) provider->RunFrame();
  };
  Device(7, "lighthouse", vr::TrackedDeviceClass_TrackingReference, "LHB-7", "Valve SR", "1");
  Post(7, At(2, 1, 0));
  CHECK(X(7) == 2);
  look();
  CHECK(X(7) == 3 && m->device[7].pose.p[0] == 2);
  // It follows each later move, and nothing is given again without a reason.
  move(3.14159265358979, 7, true);
  look();
  CHECK(std::fabs(X(7) - 5) < 1e-9 && m->device[7].pose.p[0] == 2);
  int posts = host.posts[7];
  look(), look();
  CHECK(host.posts[7] == posts);
  move(0, 0, false);
  look();
  CHECK(X(7) == 2);
  posts = host.posts[7];
  look();
  CHECK(host.posts[7] == posts);
  // The older interface forwards to the new one. The move must still count once.
  move(0, 1, true);
  Send(&old_host, 7, At(4, 1, 0));
  CHECK(X(7) == 5);
  look();
  CHECK(X(7) == 5);
  // A station that its driver has lost does not come back.
  Post(7, lost);
  move(0, 3, true);
  look();
  CHECK(host.got[7].result == vr::TrackingResult_Running_OutOfRange);
  // The place of another station under the same number is not used.
  Post(7, At(2, 1, 0));
  look();
  Device(7, "lighthouse", vr::TrackedDeviceClass_TrackingReference, "LHB-8", "Valve SR", "2");
  posts = host.posts[7];
  move(0, 1, true);
  look();
  CHECK(host.posts[7] == posts);

  // SteamVR ends: the tap is out, and the app is told.
  std::thread frames([&] {
    for (int i = 0; i < 180; ++i) provider->RunFrame();
  });
  provider->Cleanup();
  frames.join();
  provider->RunFrame();
  provider->Cleanup();
  CHECK(m->beat == 0);
  uint32_t moved = m->moved;
  Post(3, At(3, 1, 0));
  CHECK(X(3) == 3 && m->moved == moved);

  // It starts again while the app still holds the memory.
  uint64_t session = m->session;
  settings.throw_on_read = true;
  CHECK(provider->Init(&context) == vr::VRInitError_Init_Internal && !m->beat);
  settings.throw_on_read = false;
  Post(3, At(5, 1, 0));
  CHECK(X(3) == 5 && !m->device[3].valid);
  CHECK(provider->Init(&context) == vr::VRInitError_None);
  provider->RunFrame();
  CHECK(m->beat > 0 && m->session != session && m->heads == 0 && !m->move_on);
#ifdef _WIN32
  Sleep(500);
  CHECK(GetFileAttributesA((home + "\\started.txt").c_str()) == INVALID_FILE_ATTRIBUTES);
  CloseHandle(resident);
#endif
  CHECK(!accepted->seq);
  // An old writer resumes after Begin cleared its odd sequence and rotation.
  m->move_p[0] = 20;
  m->move_on = 1;
  Post(3, At(3, 1, 0));
  CHECK(X(3) == 3);
  move(0, 1, true);
  Post(3, At(3, 1, 0));
  CHECK(X(3) == 4);
  move(0, 0, false);
  Post(3, At(3, 1, 0));
  CHECK(X(3) == 3);
  provider->Cleanup();
  provider->RunFrame();
  CHECK(m->beat == 0);
#ifndef _WIN32
  auto entry = overlap::PoseEntry(&host);
  void *saved = *entry;
  *entry = nullptr;
  CHECK(provider->Init(&context) == vr::VRInitError_None);
  provider->RunFrame();
  CHECK(m->beat > 0 && m->state == OVERLAP_TAP_FAILED);
  provider->Cleanup();
  *entry = saved;
  SlotTests();
#endif
  std::puts("driver: ok");
}
