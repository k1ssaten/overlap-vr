// The memory that the driver shares with the desktop app: "Local\overlap-driver" in the user's session.
// The Go side is apps/desktop/core/vr/shared.go; its test compares both.
//
// Times are QueryPerformanceCounter in seconds. Positions are in m, rotations are w x y z. All poses are in SteamVR's
// raw world, as the drivers report them, before this driver moves anything.
#pragma once
#include <stdint.h>

#define OVERLAP_NAME L"Local\\overlap-driver"
#define OVERLAP_APPLIED_NAME L"Local\\overlap-applied"
#define OVERLAP_MAGIC 0x504C564Fu /* "OVLP" */
#define OVERLAP_VERSION 1
#define OVERLAP_HEADS 256
#define OVERLAP_DEVICES 64

enum { OVERLAP_NONE, OVERLAP_HEAD, OVERLAP_STATION, OVERLAP_CONTROLLER, OVERLAP_TRACKER };

/* Bits of overlap_shared.state */
#define OVERLAP_TAPPED 1u  /* the driver sees the poses of the other drivers */
#define OVERLAP_RESTART 2u /* a setting was changed: SteamVR must start again */
#define OVERLAP_TAP_FAILED 4u /* initialization finished without a pose tap */

typedef struct {
  double t;
  double p[3];
  double q[4];
} overlap_pose;

typedef struct {
  uint32_t seq; /* odd while the driver writes */
  int32_t kind;
  int32_t generation; /* base stations: 1 or 2; 0: not known */
  int32_t channel;    /* base stations 2.0: 1 to 16; 0: not known */
  int32_t role;       /* controllers: 1 left, 2 right */
  int32_t valid;      /* the pose is good now */
  char serial[32];
  char model[32];
  char system[32]; /* name of the tracking system */
  overlap_pose pose;
} overlap_device;

typedef struct {
  uint32_t magic, version;
  uint32_t size; /* of this struct */
  int32_t pid;
  uint64_t session; /* another number at each start of SteamVR */
  double beat;      /* the driver is alive; 0: it has ended */
  uint32_t state;
  uint32_t moved; /* poses that were moved so far */

  /* Written by the app: x -> move_q * x + move_p for all lighthouse devices. */
  uint32_t move_seq; /* zero until published, odd while the app writes */
  uint32_t move_on;
  double move_q[4];
  double move_p[3];
  double app_beat;

  uint64_t heads; /* head poses written so far; the last ones are in head[n % OVERLAP_HEADS] */
  overlap_pose head[OVERLAP_HEADS];
  overlap_device device[OVERLAP_DEVICES];
} overlap_shared;

/* Separate mapping for an app taking over an interrupted write. The driver
 * publishes only accepted commands. Read a stable even nonzero seq and
 * require the live session of overlap_shared. The original layout stays at v1. */
typedef struct {
  uint32_t seq, on;
  uint64_t session;
  double q[4], p[3];
} overlap_applied;
