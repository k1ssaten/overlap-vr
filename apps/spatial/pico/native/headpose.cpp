// Head poses in the headset's world, with exact times, for the app's own ":pose" process.
//
// The system library libtrackingclient.pxr.so has no published contract. The names, the sizes and the offsets below were
// found on PICO OS 6 (PICO Space Pro); each answer is checked before it is used.
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <jni.h>
#include <time.h>
#include <unistd.h>

#include "map.h"

namespace {

// Time in ns on CLOCK_BOOTTIME; place in m: right, up, back; rotation w x y z.
struct Pose {
  int64_t time;
  double place[3];
  double turn[4];
  uint32_t flags;
  uint32_t state;
};
static_assert(sizeof(Pose) == 72);

// The head at the asked time, and the measurement of the body that it was made from.
struct Head {
  Pose head;
  uint8_t other[40];
  Pose body;
  uint8_t rest[184];
  uint8_t spare[4096];  // another version may write more
};
static_assert(offsetof(Head, body) == 112 && offsetof(Head, spare) == 368);

constexpr uint32_t kFlags = 0x101, kState = 0x200; // of a pose with a known place

// Between two questions for the map, ns: after a change, and when nothing changes.
constexpr int64_t kAsk = 1000000000, kAskLeast = 4000000000;

struct Transform {
  double p[3];
  double q[4]; // w x y z
};

struct Delta {
  double metres, radians;
};

struct Sample {
  Delta delta;
  int64_t start, end;
  float stationary[7];
};
static_assert(sizeof(Sample) == 64 && offsetof(Sample, stationary) == 32);

// A change travels in the same pipe write as the first pose in that frame.
struct Row {
  int64_t time;
  Transform world;
  int64_t change; // 0: same, -1: unavailable, 1: localFromWorld, +/-2: map comparison, 3: first map, 4: asked again
  union {
    Transform localFromWorld;
    Sample sample;
  };
};
static_assert(offsetof(Row, localFromWorld) == 72 && sizeof(Transform) == 56);

// The (-y,x,z) basis change preserves lengths and quaternion dot products.
Delta Difference(const MapInfo &a, const MapInfo &b) {
  double d = 0, dot = 0, aa = 0, bb = 0;
  for (int i = 0; i < 3; ++i) {
    double x = double(a.value[i]) - b.value[i];
    d += x * x;
  }
  for (int i = 3; i < 7; ++i) {
    double x = a.value[i], y = b.value[i];
    dot += x * y;
    aa += x * x;
    bb += y * y;
  }
  double c = std::abs(dot) / std::sqrt(aa * bb);
  return {std::sqrt(d), 2 * std::acos(c < 1 ? c : 1)};
}

bool Known(const Pose &p) {
  if (p.time <= 0 || p.flags != kFlags || p.state != kState) return false;
  for (double x : p.place)
    if (!(std::abs(x) < 10000)) return false;
  double n = 0;
  for (double x : p.turn)
    n += x * x;
  return std::abs(n - 1) < .001;
}

// Hamilton product. The tracking service supplies unit quaternions.
void Product(const double *a, const double *b, double *q) {
  q[0] = a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3];
  for (int i = 1; i <= 3; ++i) {
    int j = i % 3 + 1, k = j % 3 + 1;
    q[i] = a[0] * b[i] + a[i] * b[0] + a[j] * b[k] - a[k] * b[j];
  }
}

Transform Relative(const Pose &l, const Pose &w) {
  Transform r{};
  double inv[] = {w.turn[0], -w.turn[1], -w.turn[2], -w.turn[3]};
  Product(l.turn, inv, r.q);
  double n = 0;
  for (double x : r.q)
    n += x * x;
  n = std::sqrt(n);
  for (double &x : r.q)
    x /= n;
  double p[] = {0, w.place[0], w.place[1], w.place[2]}, tmp[4], rotated[4];
  double back[] = {r.q[0], -r.q[1], -r.q[2], -r.q[3]};
  Product(r.q, p, tmp);
  Product(tmp, back, rotated);
  for (int i = 0; i < 3; ++i)
    r.p[i] = l.place[i] - rotated[i + 1];
  return r;
}

bool Changed(const Transform &a, const Transform &b) {
  double dot = 0;
  for (int i = 0; i < 4; ++i)
    dot += a.q[i] * b.q[i];
  if (std::abs(dot) < 1 - 1.25e-9) return true; // 0.0001 rad, either sign
  for (int i = 0; i < 3; ++i)
    if (std::abs(a.p[i] - b.p[i]) > .0005) return true;
  return false;
}

std::atomic<bool> g_stop{false};

int64_t Now(clockid_t c) {
  timespec t{};
  clock_gettime(c, &t);
  return (int64_t)t.tv_sec * 1000000000 + t.tv_nsec;
}

bool Overrun(const Head &h) {
  for (uint8_t b : h.spare)
    if (b) return true;
  return false;
}

// 0: ended on purpose. 1: no library. 2: no functions. 3: no client. 4: the reader has gone. 5: an unknown layout.
int Run(int out) {
  void *lib = dlopen("/system_ext/lib64/libtrackingclient.pxr.so", RTLD_NOW | RTLD_LOCAL);
  if (!lib) lib = dlopen("libtrackingclient.pxr.so", RTLD_NOW | RTLD_LOCAL);
  if (!lib) return 1;
  auto create = (void *(*)())dlsym(lib, "CreateClient");
  auto get = (int (*)(void *, int64_t, Head *, Head *))dlsym(lib, "GetHeadData");
  auto map = (int (*)(void *, MapInfo *))dlsym(lib, "GetRelocMapInfo");
  if (!create || !get) return 2;
  void *client = create();
  if (!client) return 3;
  static Head local, latest, asked;
  int64_t last = 0;
  bool paired = false;
  Transform previous{};
  MapInfo before{};
  int64_t valid = 0, compareAt = 0, askAt = 0, pause = 0;
  while (!g_stop) {
    usleep(4000);
    std::memset(&local, 0, sizeof local);
    std::memset(&latest, 0, sizeof latest);
    // A changed layout can also move the timestamp or return an error.
    int status = get(client, 0, &local, &latest);
    if (Overrun(local) || Overrun(latest)) return 5;
    if (status != 0 || latest.body.time <= last) continue;
    // Time 0 gives a prediction. The pose at the time of the measurement is exact. The question is on CLOCK_MONOTONIC,
    // the answer on CLOCK_BOOTTIME: they differ by the time that the headset has slept.
    int64_t a = Now(CLOCK_MONOTONIC), boot = Now(CLOCK_BOOTTIME), b = Now(CLOCK_MONOTONIC);
    if (b - a > 1000000 || latest.body.time > boot) continue;
    std::memset(&local, 0, sizeof local);
    std::memset(&asked, 0, sizeof asked);
    int64_t at = a + (b - a) / 2 - (boot - latest.body.time);
    if (at <= 0) continue;
    status = get(client, at, &local, &asked);
    if (Overrun(local) || Overrun(asked)) return 5;
    if (status != 0) continue;
    last = latest.body.time;
    const Pose &h = asked.head;
    if (!Known(h)) continue;
    Row row{h.time, {{h.place[0], h.place[1], h.place[2]}, {h.turn[0], h.turn[1], h.turn[2], h.turn[3]}}, 0, {}};
    if (Known(local.head) && local.head.time == h.time) {
      auto r = Relative(local.head, h);
      if (!paired || Changed(r, previous)) {
        row.change = 1;
        row.localFromWorld = previous = r;
        paired = true;
      }
    } else if (paired) {
      paired = false;
      row.change = -1;
    }
    ssize_t size = offsetof(Row, localFromWorld);
    if (row.change == 1) size += sizeof(Transform);
    if (map) {
      // The map may be transient just after the first good head pose.
      // Compare once at startup and once after each settled transition.
      if (!valid || h.time - valid > 300000000 || row.change == 1)
        compareAt = h.time + 700000000;
      valid = h.time;
      const bool compare = compareAt && h.time >= compareAt;
      // After a long sleep the system can settle in a new map and find the old one
      // a moment later, without any break of the poses. Ask again, less and less often.
      if (!row.change && (compare || (!compareAt && h.time >= askAt))) {
        MapInfo current{};
        const int64_t start = Now(CLOCK_BOOTTIME);
        const bool good = map(client, &current) == 0 && Sane(current);
        bool changed = compare;
        if (good) {
          row.sample = {{}, start, Now(CLOCK_BOOTTIME), {}};
          std::memcpy(row.sample.stationary, current.value, sizeof(current.value));
          const bool same = std::memcmp(before.text, current.text, 36) == 0;
          if (before.text[0]) row.sample.delta = Difference(before, current);
          row.change = !compare ? 4 : !before.text[0] ? 3 : same ? 2 : -2;
          if (!same || row.sample.delta.metres > .001 || row.sample.delta.radians > .0002) changed = true;
          size += sizeof(Sample);
          before = current;
        } else if (compare) {
          before = {};
        }
        pause = changed ? kAsk : std::min(2 * pause, kAskLeast);
        compareAt = 0;
        askAt = h.time + pause;
      }
    }
    if (write(out, &row, size) != size) return 4;
  }
  return 0;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL Java_io_github_haor_overlap_PoseService_run(JNIEnv *, jclass, jint out) {
  return Run(out);
}

extern "C" JNIEXPORT void JNICALL Java_io_github_haor_overlap_PoseService_quit(JNIEnv *, jclass) {
  g_stop = true;
}
