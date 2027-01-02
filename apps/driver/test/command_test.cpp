// Stop a real writer between stores to a shared mapping. The reader is the driver's Memory.
#include <signal.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <unistd.h>

#include <cmath>
#include <cstring>
#include <thread>

#include "check.h"
#include "memory.h"

namespace overlap {
overlap_shared *page;
overlap_applied applied;
bool Memory::Open() {
  static uint64_t session;
  applied_ = &applied;
  Begin(page, ++session, 1);
  return true;
}
double Memory::Now() { return 1; }
}  // namespace overlap

namespace {
using namespace overlap;

constexpr int publish = 13;
constexpr Move before{{1, 0, 0, 0}, {1, 2, 3}}, after{{.5, .5, .5, .5}, {4, 5, 6}};

// shared.go Move, including the check after taking ownership and recovery of a stranded odd sequence.
struct Writer {
  uint64_t session;
  uint32_t odd;
  bool current = true;

  void Step(int step) {
    if (!current) return;
    if (step == 1) {
      session = page->session;
      page->app_beat = 2;
      odd = page->move_seq | 1;
    } else if (step == 2) {
      __atomic_store_n(&page->move_seq, odd, __ATOMIC_SEQ_CST);
    } else if (step == 3) {
      current = __atomic_load_n(&page->session, __ATOMIC_SEQ_CST) == session;
    } else if (step <= 7) {
      page->move_q[step - 4] = .5;
    } else if (step <= 10) {
      page->move_p[step - 8] = step - 4;
    } else if (step <= 12) {
      page->move_on = step - 11;
    } else {
      uint32_t next = odd == UINT32_MAX ? 2 : odd + 1;
      __atomic_compare_exchange_n(&page->move_seq, &odd, next, false, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST);
    }
  }
};

void Expect(Memory &reader, const Move *want) {
  Move got;
  CHECK(reader.ReadMove(&got) == (want != nullptr));
  if (want) CHECK(!std::memcmp(&got, want, sizeof got));
}

void Start(Memory &reader) {
  CHECK(reader.Open());
  CHECK(!applied.seq);
  page->move_seq = 2;
  page->move_on = 1;
  page->move_p[0] = 1;
  page->move_p[1] = 2;
  page->move_p[2] = 3;
  Expect(reader, &before);
}

void KillAtEachStep(Memory &reader) {
  for (int cut = 0; cut <= publish; ++cut) {
    Start(reader);
    int ready[2], hold[2];
    CHECK(pipe(ready) == 0 && pipe(hold) == 0);
    pid_t child = fork();
    CHECK(child >= 0);
    if (!child) {
      close(ready[0]);
      close(hold[1]);
      Writer writer{};
      for (int i = 1; i <= cut; ++i) writer.Step(i);
      char signal = 1;
      if (write(ready[1], &signal, 1) == 1) (void)read(hold[0], &signal, 1);
      _exit(2);
    }
    close(ready[1]);
    close(hold[0]);
    char signal;
    CHECK(read(ready[0], &signal, 1) == 1);
    CHECK(kill(child, SIGKILL) == 0);
    int status;
    CHECK(waitpid(child, &status, 0) == child && WIFSIGNALED(status) && WTERMSIG(status) == SIGKILL);
    close(ready[0]);
    close(hold[1]);
    Expect(reader, cut == publish ? &after : &before);
    const Move &used = cut == publish ? after : before;
    CHECK(applied.session == page->session && applied.on && applied.seq && !(applied.seq & 1));
    CHECK(!std::memcmp(applied.q, &used.q, sizeof applied.q) && !std::memcmp(applied.p, &used.p, sizeof applied.p));
    Writer next{};
    for (int i = 1; i <= publish; ++i) next.Step(i);
    Expect(reader, &after);
  }
}

// Command.tla: Whole and Current. Vary when the reader samples, when the writer dies
// and where Begin runs. Begin never spans a read. A new writer can own the next session.
void Orders(Memory &reader) {
  for (int cut = 0; cut <= publish; ++cut)
    for (int restart = 0; restart <= publish + 1; ++restart)
      for (int sample = 0; sample <= publish; ++sample) {
        Start(reader);
        Writer writer{};
        for (int i = 0; i <= publish; ++i) {
          if (i && i <= cut) writer.Step(i);
          if (i == restart) CHECK(reader.Open());
          const Move *want = restart <= i ? nullptr : &before;
          if (i == publish && cut == publish && (restart == 0 || restart > i)) want = &after;
          if (i == sample || i == publish) Expect(reader, want);
        }
      }
}

void Fields(Memory &reader) {
  Start(reader);
  for (uint32_t seq : {0u, 1u, 2u, UINT32_MAX - 1, UINT32_MAX}) {
    page->move_seq = seq;
    page->move_p[0] = 4;
    if (!seq) Expect(reader, nullptr);
    else if (seq & 1) Expect(reader, &before);
    else {
      Move change = before;
      change.p.x = 4;
      Expect(reader, &change);
    }
    Start(reader);
  }
  page->move_seq = UINT32_MAX;
  Writer wrap{};
  for (int i = 1; i <= publish; ++i) wrap.Step(i);
  CHECK(page->move_seq == 2);
  Expect(reader, &after);
  for (uint32_t on : {0u, 1u, 2u, UINT32_MAX}) {
    Start(reader);
    page->move_on = on;
    page->move_seq += 2;
    Expect(reader, on ? &before : nullptr);
    CHECK(applied.on == (on != 0));
  }

  // Single-bit mutations plus explicit non-finite values at every input position.
  for (int col = 0; col < 7; ++col)
    for (int bit = 0; bit < 67; ++bit) {
      Start(reader);
      double &v = col < 4 ? page->move_q[col] : page->move_p[col - 4];
      if (bit < 64) {
        uint64_t bits;
        std::memcpy(&bits, &v, sizeof bits);
        bits ^= uint64_t{1} << bit;
        std::memcpy(&v, &bits, sizeof bits);
      } else {
        v = bit == 64 ? NAN : bit == 65 ? INFINITY : -INFINITY;
      }
      page->move_seq += 2;
      const auto &q = page->move_q;
      const auto &p = page->move_p;
      double n = q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3];
      Move want{{q[0], q[1], q[2], q[3]}, {p[0], p[1], p[2]}};
      Expect(reader, std::isfinite(v) && n > .98 && n < 1.02 ? &want : nullptr);
      if (!std::isfinite(v)) CHECK(!applied.on);
    }
}

void DeviceWriters(Memory &reader) {
  CHECK(reader.Open());
  overlap_device tracker{};
  tracker.kind = OVERLAP_TRACKER;
  auto &slot = page->device[OVERLAP_DEVICES - 1];
  for (unsigned i = 0; i <= sizeof tracker.serial; ++i) {
    std::memset(slot.serial, 'a', sizeof slot.serial);
    std::memset(tracker.serial, 'a', sizeof tracker.serial);
    if (i < sizeof tracker.serial) tracker.serial[i] = 'b';
    slot.kind = i % 2 ? INT32_MAX : OVERLAP_TRACKER;
    slot.seq = UINT32_MAX - 1;
    slot.valid = 1;
    reader.SetDevice(OVERLAP_DEVICES - 1, tracker);
    CHECK(slot.seq == 0 && slot.valid == (i == sizeof tracker.serial));
  }
  page->heads = UINT64_MAX;
  auto post = [&](double x) {
    overlap_pose pose{x, {x, x, x}, {1, 0, 0, 0}};
    for (int i = 0; i < 5000; ++i) {
      reader.AddHead(pose);
      CHECK(reader.SetPose(OVERLAP_DEVICES - 1, &pose, OVERLAP_TRACKER, ""));
    }
  };
  std::thread other(post, 1);
  post(2);
  other.join();
  CHECK(page->heads == 9999 && slot.seq == 20000 && slot.pose.t == slot.pose.p[2]);
  for (const auto &pose : page->head) CHECK((pose.t == 1 || pose.t == 2) && pose.t == pose.p[2]);
}
}  // namespace

int main() {
  using namespace overlap;
  page = static_cast<overlap_shared *>(mmap(nullptr, sizeof *page, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANON, -1, 0));
  CHECK(page != MAP_FAILED);
  Memory reader;
  KillAtEachStep(reader);
  Orders(reader);
  Fields(reader);
  DeviceWriters(reader);
  CHECK(munmap(page, sizeof *page) == 0);
  std::puts("commands: ok");
}
