// Closes the copies of shared memory handles that the SpatialML library leaves open.
//
// SpatialML 6.x copies the handle of each written tensor and of each model with ASharedMemory_dupFromJava, gives it to
// the service, and never closes it. The call has ended by then: nobody can use the copy any more. Each region of this
// app has a name of its own, so the copy can be told from every other handle of the process.
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/ashmem.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <unistd.h>

namespace {

enum Kind { kOther, kAshmem, kMemfd, kDmabuf };

Kind Look(int fd, char (&name)[256]) {
  char path[32] = "/proc/self/fd/";
  char *end = path + std::strlen(path);
  char digits[12];
  int n = 0;
  for (int v = fd; v || !n; v /= 10)
    digits[n++] = char('0' + v % 10);
  while (n)
    *end++ = digits[--n];
  *end = 0;
  ssize_t size = readlink(path, name, sizeof name - 1);
  if (size <= 0) return kOther;
  name[size] = 0;
  if (!std::strncmp(name, "/memfd:", 7)) return kMemfd;
  if (std::strstr(name, "dmabuf")) return kDmabuf;
  if (std::strncmp(name, "/dev/ashmem", 11)) return kOther;
  // The link names only the device.
  std::memset(name, 0, sizeof name);
  return ioctl(fd, ASHMEM_GET_NAME, name) < 0 ? kOther : kAshmem;
}

template <class F> bool Each(F use) {
  DIR *d = opendir("/proc/self/fd");
  if (!d) return false;
  while (dirent *e = readdir(d)) {
    char *end;
    long fd = std::strtol(e->d_name, &end, 10);
    if (end == e->d_name || *end || fd == dirfd(d)) continue;
    char name[256];
    if (Kind k = Look(int(fd), name)) use(int(fd), k, name);
  }
  closedir(d);
  return true;
}

} // namespace

/** Closes every handle of the region with this name. Java must have closed its own before. Returns how many. */
extern "C" JNIEXPORT jint JNICALL Java_io_github_haor_overlap_Shared_close(JNIEnv *env, jclass,
                                                                                      jstring name) {
  const char *own = env->GetStringUTFChars(name, nullptr);
  if (!own) return 0;
  size_t length = std::strlen(own);
  int closed = 0;
  Each([&](int fd, Kind k, const char *is) {
    // Only the orphan from this call has the full name. Never close by a saved fd number.
    if (k == kMemfd) {
      is += 7;  // /memfd:
      if (std::strncmp(is, own, length) || std::strcmp(is + length, " (deleted)")) return;
    } else if (k != kAshmem || std::strcmp(is, own)) {
      return;
    }
    if (close(fd) == 0) ++closed;
  });
  env->ReleaseStringUTFChars(name, own);
  return closed;
}

/** Number of shared regions, number of graphics buffers, and the bytes of both. Null if unknown. */
extern "C" JNIEXPORT jlongArray JNICALL Java_io_github_haor_overlap_Shared_held(JNIEnv *env, jclass) {
  jlong sum[3] = {};
  if (!Each([&](int fd, Kind k, const char *) {
        ++sum[k == kDmabuf];
        struct stat s;
        // The size of an ashmem region is not in its file status.
        int64_t size = k == kAshmem ? ioctl(fd, ASHMEM_GET_SIZE, nullptr) : fstat(fd, &s) == 0 ? s.st_size : 0;
        if (size > 0) sum[2] += size;
      }))
    return nullptr;
  jlongArray out = env->NewLongArray(3);
  if (out) env->SetLongArrayRegion(out, 0, 3, sum);
  return out;
}
