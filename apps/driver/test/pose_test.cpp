#include "check.h"
#include "pose.h"
#include "station.h"

#include <limits>

using namespace overlap;

namespace {

vr::HmdQuaternion_t Unit(double w, double x, double y, double z) {
  double n = std::sqrt(w * w + x * x + y * y + z * z);
  return {w / n, x / n, y / n, z / n};
}

bool Near(double a, double b) { return std::fabs(a - b) < 1e-9; }

}  // namespace

int main() {
  overlap_device station{};
  StationInfo("Valve SR", "", station);
  CHECK(station.generation == 2 && station.channel == 0);
  StationInfo("", "16", station);
  CHECK(station.generation == 2 && station.channel == 16);
  StationInfo("HTC V2-XD/XE", "", station);
  CHECK(station.generation == 1 && station.channel == 0);
  for (auto label : {"A", "b", "c"}) {
    StationInfo("", label, station);
    CHECK(station.generation == 1 && station.channel == 0);
  }
  for (auto label : {"", "0", "1a", "17", "100"}) {
    StationInfo("unknown", label, station);
    CHECK(station.generation == 0 && station.channel == 0);
  }
  StationInfo("HTC V2-XD/XE", "3", station);
  CHECK(station.generation == 0 && station.channel == 0);

  vr::DriverPose_t pose{};
  pose.qWorldFromDriverRotation = Unit(1, 0.2, -0.4, 0.1);
  pose.vecWorldFromDriverTranslation[0] = 0.7;
  pose.vecWorldFromDriverTranslation[2] = -2;
  pose.qDriverFromHeadRotation = Unit(1, 0, 0.1, 0);
  pose.vecDriverFromHeadTranslation[1] = 0.05;
  pose.qRotation = Unit(0.3, 1, 0.2, 0.5);
  pose.vecPosition[0] = 1;
  pose.vecPosition[1] = 1.5;
  pose.vecPosition[2] = -0.5;

  // The move is the same as turning and shifting the raw pose.
  overlap_pose before, after;
  CHECK(RawPose(pose, 3, &before));
  Move m{Unit(0.9, 0.01, 0.4, -0.02), {0.3, -0.1, 2}};
  CHECK(Apply(m, pose));
  CHECK(RawPose(pose, 3, &after));
  Vec want = Add(Turn(m.q, Of(before.p)), m.p);
  CHECK(Near(after.p[0], want.x) && Near(after.p[1], want.y) && Near(after.p[2], want.z) && after.t == 3);
  vr::HmdQuaternion_t q = Mul(m.q, {before.q[0], before.q[1], before.q[2], before.q[3]});
  double same = q.w * after.q[0] + q.x * after.q[1] + q.y * after.q[2] + q.z * after.q[3];
  CHECK(Near(std::fabs(same), 1));

  // A matrix holds the same pose, for each of the four ways to read it.
  for (auto r : {Unit(1, 0.2, -0.3, 0.1), Unit(0.1, 1, 0.2, -0.3), Unit(-0.2, 0.1, 1, 0.3), Unit(0.05, -0.2, 0.3, 1)}) {
    vr::HmdMatrix34_t a{};
    for (int c = 0; c < 3; c++) {
      Vec v = Turn(r, {c == 0 ? 1. : 0., c == 1 ? 1. : 0., c == 2 ? 1. : 0.});
      a.m[0][c] = (float)v.x, a.m[1][c] = (float)v.y, a.m[2][c] = (float)v.z, a.m[c][3] = (float)c + 1;
    }
    overlap_pose got;
    CHECK(RawPose(a, 5, &got) && got.p[0] == 1 && got.p[1] == 2 && got.p[2] == 3 && got.t == 5);
    CHECK(std::fabs(std::fabs(r.w * got.q[0] + r.x * got.q[1] + r.y * got.q[2] + r.z * got.q[3]) - 1) < 1e-6);
    for (auto &row : a.m)
      for (float &v : row) {
        float saved = v;
        v = NAN;
        CHECK(!RawPose(a, 5, &got));
        v = saved;
      }
  }

  for (auto q : {&pose.qWorldFromDriverRotation, &pose.qRotation, &pose.qDriverFromHeadRotation})
    for (auto v : {&q->w, &q->x, &q->y, &q->z}) {
      double saved = *v;
      *v = NAN;
      CHECK(!RawPose(pose, 3, &after));
      *v = saved;
    }
  for (auto v : {pose.vecPosition, pose.vecWorldFromDriverTranslation, pose.vecDriverFromHeadTranslation})
    for (int i = 0; i < 3; ++i) {
      double saved = v[i];
      v[i] = INFINITY;
      CHECK(!RawPose(pose, 3, &after));
      v[i] = saved;
    }
  CHECK(!RawPose(pose, NAN, &after));

  // A bad world transform must not corrupt the remaining axes.
  auto &p = pose.vecWorldFromDriverTranslation;
  p[0] = NAN;
  p[1] = 1;
  CHECK(!Apply(m, pose));
  CHECK(std::isnan(p[0]) && p[1] == 1);
  p[0] = std::numeric_limits<double>::max();
  CHECK(!Apply({{1, 0, 0, 0}, {p[0], 0, 0}}, pose));
  CHECK(std::isfinite(p[0]));
  std::puts("poses: ok");
}
