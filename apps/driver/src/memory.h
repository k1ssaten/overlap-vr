// The driver's side of the shared memory.
#pragma once
#include <atomic>
#include <cstdint>
#include <mutex>

#include "pose.h"

namespace overlap {

class Memory {
 public:
  // Makes the memory. It is made once and stays until the process ends, because pose threads may still use it.
  bool Open();
  bool is_open() const { return ready_.load(std::memory_order_acquire); }
  bool has_applied() const { return applied_ != nullptr; }

  static double Now();
  void Beat(uint32_t state);  // zero at shutdown
  void AddHead(const overlap_pose &pose);
  bool SetDevice(uint32_t index, const overlap_device &d);  // true if the cached station pose can help
  // live: from the tap, not from the host's cache. Return false if the slot has changed hands.
  bool SetPose(uint32_t index, const overlap_pose *pose, int kind, bool live);
  // The app's move. false: leave the devices where they are.
  bool ReadMove(Move *out);
  void CountMoved();

 private:
  void Lock(std::atomic_flag &f);
  void Begin(overlap_shared *m, uint64_t session, int32_t pid);

  overlap_shared *m_ = nullptr;
  overlap_applied *applied_ = nullptr;
  std::atomic<bool> ready_{false};
  std::mutex move_lock_;
  std::atomic<uint32_t> saved_seq_{0};
  Move last_{};
  bool on_ = false;
  std::atomic_flag head_busy_ = ATOMIC_FLAG_INIT;
  std::atomic_flag busy_[OVERLAP_DEVICES] = {};
  bool skip_query_[OVERLAP_DEVICES] = {};
};

}  // namespace overlap
