// Pose arithmetic. No Windows and no state, so it is tested on any computer.
#pragma once
#include <cmath>

#include "openvr.h"
#include "shared.h"

namespace overlap {

struct Vec {
  double x, y, z;
};

struct Move {
  vr::HmdQuaternion_t q{1, 0, 0, 0};
  Vec p{0, 0, 0};
};

inline Vec Add(Vec a, Vec b) { return {a.x + b.x, a.y + b.y, a.z + b.z}; }

inline Vec Turn(const vr::HmdQuaternion_t &q, Vec v) {
  Vec t{2 * (q.y * v.z - q.z * v.y), 2 * (q.z * v.x - q.x * v.z), 2 * (q.x * v.y - q.y * v.x)};
  return {v.x + q.w * t.x + q.y * t.z - q.z * t.y, v.y + q.w * t.y + q.z * t.x - q.x * t.z,
          v.z + q.w * t.z + q.x * t.y - q.y * t.x};
}

inline vr::HmdQuaternion_t Mul(const vr::HmdQuaternion_t &a, const vr::HmdQuaternion_t &b) {
  return {a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z, a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
          a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x, a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w};
}

inline Vec Of(const double v[3]) { return {v[0], v[1], v[2]}; }

// The place and the direction of the device in SteamVR's raw world. false: the numbers cannot be used.
inline bool RawPose(const vr::DriverPose_t &pose, double t, overlap_pose *out) {
  Vec head = Turn(pose.qRotation, Of(pose.vecDriverFromHeadTranslation));
  Vec p = Add(Turn(pose.qWorldFromDriverRotation, Add(Of(pose.vecPosition), head)), Of(pose.vecWorldFromDriverTranslation));
  vr::HmdQuaternion_t q = Mul(Mul(pose.qWorldFromDriverRotation, pose.qRotation), pose.qDriverFromHeadRotation);
  double n = std::sqrt(q.w * q.w + q.x * q.x + q.y * q.y + q.z * q.z);
  if (!std::isfinite(p.x + p.y + p.z + t) || !std::isfinite(n) || n < 0.5) return false;
  *out = {t, {p.x, p.y, p.z}, {q.w / n, q.x / n, q.y / n, q.z / n}};
  return true;
}

// The same from the matrix in which SteamVR gives poses back.
inline bool RawPose(const vr::HmdMatrix34_t &a, double t, overlap_pose *out) {
  const auto &m = a.m;
  // The largest of the four is found first; the others follow from it.
  double s[4] = {1. + m[0][0] + m[1][1] + m[2][2], 1. + m[0][0] - m[1][1] - m[2][2], 1. - m[0][0] + m[1][1] - m[2][2],
                 1. - m[0][0] - m[1][1] + m[2][2]};
  int k = 0;
  for (int i = 1; i < 4; i++)
    if (s[i] > s[k]) k = i;
  double x = double(m[2][1]) - m[1][2], y = double(m[0][2]) - m[2][0], z = double(m[1][0]) - m[0][1];
  double xy = double(m[0][1]) + m[1][0], yz = double(m[1][2]) + m[2][1], zx = double(m[2][0]) + m[0][2];
  double q[4][4] = {{s[0], x, y, z}, {x, s[1], xy, zx}, {y, xy, s[2], yz}, {z, zx, yz, s[3]}};
  double n = std::sqrt(q[k][0] * q[k][0] + q[k][1] * q[k][1] + q[k][2] * q[k][2] + q[k][3] * q[k][3]);
  double at = double(m[0][3]) + m[1][3] + m[2][3];
  if (!std::isfinite(at + n + t) || n < 0.5) return false;
  *out = {t, {m[0][3], m[1][3], m[2][3]}, {q[k][0] / n, q[k][1] / n, q[k][2] / n, q[k][3] / n}};
  return true;
}

inline bool Same(const Move &a, const Move &b) {
  return a.q.w == b.q.w && a.q.x == b.q.x && a.q.y == b.q.y && a.q.z == b.q.z && a.p.x == b.p.x && a.p.y == b.p.y &&
         a.p.z == b.p.z;
}

// Puts the move between the driver's world and SteamVR's. Speeds are in the driver's world, so they follow.
inline bool Apply(const Move &m, vr::DriverPose_t &pose) {
  Vec p = Add(Turn(m.q, Of(pose.vecWorldFromDriverTranslation)), m.p);
  auto q = Mul(m.q, pose.qWorldFromDriverRotation);
  if (!std::isfinite(p.x) || !std::isfinite(p.y) || !std::isfinite(p.z) ||
      !std::isfinite(q.w) || !std::isfinite(q.x) || !std::isfinite(q.y) || !std::isfinite(q.z))
    return false;
  pose.qWorldFromDriverRotation = q;
  pose.vecWorldFromDriverTranslation[0] = p.x;
  pose.vecWorldFromDriverTranslation[1] = p.y;
  pose.vecWorldFromDriverTranslation[2] = p.z;
  return true;
}

}  // namespace overlap
