// Starts the desktop app together with SteamVR.
#pragma once

namespace overlap {

// The app writes its own path to app.txt in the folder that holds the driver's folder. Without that file nothing
// starts. The app asks Explorer to start the resident copy. Return nullptr or the reason the request failed.
const char *StartApp();

}  // namespace overlap
