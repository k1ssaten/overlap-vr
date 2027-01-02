// Private PICO OS 6 queries. Only the app's :anchors process loads this library.
#include <cstring>
#include <dlfcn.h>
#include <jni.h>
#include <new>
#include <string>

#include "map.h"

namespace {

// Scalar-first rotation, followed by position. The client assigns to a live NDK string.
struct Reply {
  std::string echo;
  float poses[14];
  uint8_t valid;
};
static_assert(offsetof(Reply, poses) == 24 && offsetof(Reply, valid) == 80 && sizeof(Reply) == 88);

bool Plausible(const float *v) {
  double length = 0;
  for (int i = 0; i < 4; ++i) length += double(v[i]) * v[i];
  if (!(std::abs(length - 1) < .001)) return false;
  for (int i = 4; i < 7; ++i)
    if (!(std::abs(v[i]) < 10000)) return false;
  return true;
}

// 0: found, 1: no fix, 2: no getter, 3: no anchor. Negative means stop this installation.
int Read(const char *id, float *values) {
  if (!id) return 3;
  static void *lib = dlopen("libmr_alg_client.pxr.so", RTLD_NOW | RTLD_LOCAL);
  if (!lib) return 2;
  static auto get = reinterpret_cast<int (*)(const char *, Reply *)>(dlsym(lib, "GetAnchorPose"));
  if (!get) return 2;

  alignas(64) unsigned char storage[16384]{};
  auto *r = new (storage) Reply{};
  int code = get(id, r);
  for (size_t i = sizeof(Reply); i < sizeof(storage); ++i)
    if (storage[i]) return -1;
  // Never inspect or destroy a C++ object after a layout violation.
  if (code == 0) {
    if (r->valid != 1 || !Plausible(r->poses) || !Plausible(r->poses + 7) ||
        r->echo.size() != 36 || r->echo != id)
      return -1;
    std::memcpy(values, r->poses, sizeof(r->poses));
  } else if (code != -1) {
    return -1;
  }
  r->~Reply();
  return code == 0 ? 0 : 1;
}

// Compare to the survey, not the last poll. No map identifier crosses the process boundary.
bool Map(bool survey, float *values) {
  static char original[36]{};
  if (survey) std::memset(original, 0, sizeof(original));
  static void *lib = [] {
    auto *handle = dlopen("/system_ext/lib64/libtrackingclient.pxr.so", RTLD_NOW | RTLD_LOCAL);
    return handle ? handle : dlopen("libtrackingclient.pxr.so", RTLD_NOW | RTLD_LOCAL);
  }();
  if (!lib) return true;
  static auto create = reinterpret_cast<void *(*)()>(dlsym(lib, "CreateClient"));
  static auto get = reinterpret_cast<int (*)(void *, MapInfo *)>(dlsym(lib, "GetRelocMapInfo"));
  if (!create || !get) return true;
  static void *client = create();
  if (!client) return true;
  MapInfo row{};
  int status = get(client, &row);
  for (uint8_t byte : row.spare)
    if (byte) return false;
  if (status != 0 || !row.text[0]) return true;
  if (!Sane(row)) return false;
  if (survey) std::memcpy(original, row.text, sizeof(original));
  std::memcpy(values + 14, row.value, sizeof(row.value));
  if (original[0]) values[21] = std::memcmp(row.text, original, sizeof(original)) == 0 ? 1 : -1;
  return true;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL Java_io_github_haor_overlap_AnchorService_read(
    JNIEnv *env, jobject, jstring id, jboolean survey, jfloatArray out) {
  float values[22]{};
  if (env->GetArrayLength(out) != 22) return -1;
  const char *key = id ? env->GetStringUTFChars(id, nullptr) : nullptr;
  if (id && !key) return -1;
  int code = Read(key, values);
  if (key) env->ReleaseStringUTFChars(id, key);
  if (code < 0 || !Map(survey, values)) return -1;
  env->SetFloatArrayRegion(out, 0, 22, values);
  return code;
}
