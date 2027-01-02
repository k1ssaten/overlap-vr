#include "start.h"

#include <windows.h>

#include <string>

namespace overlap {
namespace {

// The DLL is four path components below the app.txt directory in driver-<version>/bin/win64.
std::wstring Home() {
  HMODULE self = nullptr;
  if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                          (LPCWSTR)&Home, &self))
    return L"";
  std::wstring path(32768, L'\0');
  path.resize(GetModuleFileNameW(self, path.data(), (DWORD)path.size()));
  for (int i = 0; i < 4; i++) {
    size_t at = path.find_last_of(L"\\/");
    if (at == std::wstring::npos) return L"";
    path.resize(at);
  }
  return path;
}

std::string Read(const std::wstring &path) {
  HANDLE f = CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, 0, nullptr);
  if (f == INVALID_HANDLE_VALUE) return "";
  char text[4096];
  DWORD n = 0;
  if (!ReadFile(f, text, sizeof text, &n, nullptr)) n = 0;
  CloseHandle(f);
  return std::string(text, n);
}

}  // namespace

const char *StartApp() {
  std::wstring home = Home();
  std::string text = home.empty() ? "" : Read(home + L"\\app.txt");
  if (text.empty()) return nullptr;
  // The user can edit app.txt. Never give that path SteamVR's elevated token.
  HANDLE token = nullptr;
  TOKEN_ELEVATION elevation{};
  DWORD size = 0;
  if (!OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &token)) return "cannot check SteamVR's token";
  BOOL known = GetTokenInformation(token, TokenElevation, &elevation, sizeof elevation, &size);
  CloseHandle(token);
  if (!known) return "cannot check SteamVR's token";
  if (elevation.TokenIsElevated) return "SteamVR is elevated; start the desktop app manually";
  HANDLE resident = OpenMutexW(SYNCHRONIZE, FALSE, L"Local\\overlap-app");
  if (resident || GetLastError() == ERROR_ACCESS_DENIED) {
    if (resident) CloseHandle(resident);
    return nullptr;
  }
  std::wstring app(text.size(), L'\0');
  app.resize(MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, text.data(), (int)text.size(), app.data(), (int)app.size()));
  DWORD kind = app.empty() ? INVALID_FILE_ATTRIBUTES : GetFileAttributesW(app.c_str());
  if (kind == INVALID_FILE_ATTRIBUTES || kind & FILE_ATTRIBUTE_DIRECTORY) return "the app is not where it was";
  // Start only the same short request as the SteamVR manifest. Explorer
  // starts the resident copy. No shell calls run on vrserver's threads.
  std::wstring line = L"\"" + app + L"\" -quiet -card";
  STARTUPINFOW with{};
  with.cb = sizeof with;
  PROCESS_INFORMATION made{};
  if (!CreateProcessW(app.c_str(), line.data(), nullptr, nullptr, FALSE, 0, nullptr, nullptr, &with, &made))
    return "cannot request the desktop app";
  CloseHandle(made.hThread);
  CloseHandle(made.hProcess);
  return nullptr;
}

}  // namespace overlap
