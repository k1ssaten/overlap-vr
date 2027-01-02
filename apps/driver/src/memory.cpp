#include "memory.h"

#ifdef _WIN32
#include <windows.h>
#include <sddl.h>
#else
#include <thread>
#endif

#include <cstring>

namespace overlap {

namespace {

// Keep atomics out of the C layout shared with Go.
#ifdef _WIN32
uint32_t Load(uint32_t &v) { return (uint32_t)InterlockedCompareExchange((volatile LONG *)&v, 0, 0); }
void Next(uint32_t &v) { InterlockedIncrement((volatile LONG *)&v); }
void Next(uint64_t &v) { InterlockedIncrement64((volatile LONG64 *)&v); }
void Store(uint32_t &v, uint32_t n) { InterlockedExchange((volatile LONG *)&v, (LONG)n); }
void Reset(uint64_t &v) { InterlockedExchange64((volatile LONG64 *)&v, 0); }
#else
uint32_t Load(uint32_t &v) { return __atomic_load_n(&v, __ATOMIC_SEQ_CST); }
template <class T>
void Next(T &v) { __atomic_add_fetch(&v, 1, __ATOMIC_SEQ_CST); }
template <class T>
void Reset(T &v) { __atomic_store_n(&v, 0, __ATOMIC_SEQ_CST); }
void Store(uint32_t &v, uint32_t n) { __atomic_store_n(&v, n, __ATOMIC_SEQ_CST); }
#endif

template <class T>
T Payload(const T &v) {
#ifdef _WIN32
  return v;
#else
  // The test writer is a thread in this process, not a separate Go process.
  T value;
  __atomic_load(&v, &value, __ATOMIC_RELAXED);
  return value;
#endif
}

bool ReadCommand(overlap_shared *s, uint32_t seq, Move &m, bool &on) {
  if (!seq || (seq & 1)) return false;
  on = Payload(s->move_on) != 0;
  const double *q = s->move_q, *p = s->move_p;
  m = {{Payload(q[0]), Payload(q[1]), Payload(q[2]), Payload(q[3])}, {Payload(p[0]), Payload(p[1]), Payload(p[2])}};
  std::atomic_thread_fence(std::memory_order_seq_cst);
  if (Load(s->move_seq) != seq) return false;
  double n = m.q.w * m.q.w + m.q.x * m.q.x + m.q.y * m.q.y + m.q.z * m.q.z;
  on = on && n > 0.98 && n < 1.02 && std::isfinite(m.p.x + m.p.y + m.p.z);
  return true;
}

}  // namespace

#ifdef _WIN32
double Memory::Now() {
  static const double second = [] {
    LARGE_INTEGER f;
    QueryPerformanceFrequency(&f);
    return (double)f.QuadPart;
  }();
  LARGE_INTEGER n;
  QueryPerformanceCounter(&n);
  return (double)n.QuadPart / second;
}

bool Memory::Open() {
  LARGE_INTEGER n;
  QueryPerformanceCounter(&n);
  int32_t pid = (int32_t)GetCurrentProcessId();
  uint64_t session = (uint64_t)n.QuadPart ^ ((uint64_t)pid << 40);
  if (m_) {
    Begin(m_, session, pid);
    return true;
  }
  // SteamVR may run with more rights than the app. The user of this session may read and write, also without them.
  SECURITY_ATTRIBUTES sa{sizeof sa, nullptr, FALSE};
  PSECURITY_DESCRIPTOR sd = nullptr;
  if (ConvertStringSecurityDescriptorToSecurityDescriptorW(L"D:(A;;GA;;;OW)(A;;GRGW;;;IU)S:(ML;;NW;;;ME)", SDDL_REVISION_1,
                                                           &sd, nullptr))
    sa.lpSecurityDescriptor = sd;
  auto map = [&](const wchar_t *name, DWORD size) -> void * {
    HANDLE h = CreateFileMappingW(INVALID_HANDLE_VALUE, sd ? &sa : nullptr, PAGE_READWRITE, 0, size, name);
    if (!h) return nullptr;
    void *p = MapViewOfFile(h, FILE_MAP_READ | FILE_MAP_WRITE, 0, 0, size);
    if (!p) CloseHandle(h);  // keep the name available for later connections
    return p;
  };
  auto *m = (overlap_shared *)map(OVERLAP_NAME, sizeof(overlap_shared));
  if (m) applied_ = (overlap_applied *)map(OVERLAP_APPLIED_NAME, sizeof(overlap_applied));
  if (sd) LocalFree(sd);
  if (!m) return false;
  Begin(m, session, pid);
  return true;
}
#endif

// The app can still hold the mapping, even across a new Init in this process.
void Memory::Begin(overlap_shared *m, uint64_t session, int32_t pid) {
  on_ = false;
  for (bool &skip : skip_query_) skip = false;
  saved_seq_.store(0);
  m->beat = 0;
  // An old writer must see the end of its session before the sequence resets.
  Reset(m->session);
  std::memset(m, 0, sizeof *m);
  Store(m->move_seq, 0);
  if (applied_) Store(applied_->seq, 0);
  m->session = session;
  m->pid = pid;
  m->size = sizeof *m;
  m->version = OVERLAP_VERSION;
  m->move_q[0] = 1;
  std::atomic_thread_fence(std::memory_order_seq_cst);
  m->magic = OVERLAP_MAGIC;
  m_ = m;
  ready_.store(true, std::memory_order_release);
}

void Memory::Beat(uint32_t state) {
  if (!m_) return;
  // A live mapping must already describe the result of installing the tap.
  if (state) m_->state = state;
  std::atomic_thread_fence(std::memory_order_release);
  m_->beat = state ? Now() : 0;
}

void Memory::Lock(std::atomic_flag &f) {
  while (f.test_and_set(std::memory_order_acquire)) {
#ifdef _WIN32
    YieldProcessor();
#else
    std::this_thread::yield();
#endif
  }
}

void Memory::AddHead(const overlap_pose &pose) {
  if (!is_open()) return;
  Lock(head_busy_);
  m_->head[m_->heads % OVERLAP_HEADS] = pose;
  Next(m_->heads);
  head_busy_.clear(std::memory_order_release);
}

bool Memory::SetDevice(uint32_t index, const overlap_device &d) {
  if (!is_open() || index >= OVERLAP_DEVICES) return false;
  Lock(busy_[index]);
  overlap_device &to = m_->device[index];
  Next(to.seq);
  // Keep a station's first pose if it arrived before its properties.
  // Never publish a new identity together with its predecessor's pose.
  bool replaced = (to.kind != OVERLAP_NONE && to.kind != d.kind) ||
                  (to.serial[0] && d.serial[0] && std::strncmp(to.serial, d.serial, sizeof to.serial) != 0);
  if (replaced) {
    skip_query_[index] = true;
    to.valid = 0;
    to.pose = {};
  }
  to.kind = d.kind;
  to.generation = d.generation;
  to.channel = d.channel;
  to.role = d.role;
  if (replaced || d.serial[0]) std::memcpy(to.serial, d.serial, sizeof to.serial);
  std::memcpy(to.model, d.model, sizeof to.model);
  std::memcpy(to.system, d.system, sizeof to.system);
  Next(to.seq);
  bool ask = d.kind == OVERLAP_STATION && !skip_query_[index];
  busy_[index].clear(std::memory_order_release);
  return ask;
}

bool Memory::SetPose(uint32_t index, const overlap_pose *pose, int kind, bool live) {
  if (!is_open() || index >= OVERLAP_DEVICES) return false;
  Lock(busy_[index]);
  overlap_device &to = m_->device[index];
  bool same = to.kind == kind;
  // A live pose may arrive during the host's lookup of the cached one.
  if (live || (!skip_query_[index] && same)) {
    if (pose || (to.kind != OVERLAP_STATION && to.kind != OVERLAP_NONE)) {
      Next(to.seq);
      to.valid = pose != nullptr;
      if (pose) to.pose = *pose;
      if (live && pose) skip_query_[index] = true;
      Next(to.seq);
    }
  }
  busy_[index].clear(std::memory_order_release);
  return same;
}

bool Memory::ReadMove(Move *out) {
  if (!is_open()) return false;
  // Unchanged commands need no access to the shared fallback copy.
  uint32_t seq = Load(m_->move_seq);
  if (!seq) return false;
  bool on;
  if (seq == saved_seq_.load(std::memory_order_acquire) && ReadCommand(m_, seq, *out, on)) return on;
  std::lock_guard<std::mutex> guard(move_lock_);
  for (int i = 0; i < 3; i++) {
    seq = Load(m_->move_seq);
    if (seq & 1) break;
    if (!ReadCommand(m_, seq, *out, on)) continue;
    on_ = on;
    if (on) last_ = *out;
    if (applied_) {
      Store(applied_->seq, seq - 1);
      applied_->session = m_->session;
      applied_->on = on;
      std::memcpy(applied_->q, &out->q, sizeof applied_->q);
      std::memcpy(applied_->p, &out->p, sizeof applied_->p);
      Store(applied_->seq, seq);
    }
    saved_seq_.store(seq, std::memory_order_release);
    return on;
  }
  // Only a complete command can replace the last one, even if the app
  // never resumes. Keep transforming fresh poses, not replaying a pose.
  if (!on_) return false;
  *out = last_;
  return true;
}

void Memory::CountMoved() {
  if (m_) Next(m_->moved);
}

}  // namespace overlap
