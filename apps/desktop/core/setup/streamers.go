package setup

import "strings"

// streamers are the apps that bring a headset into SteamVR, by the name of their driver. Another app needs one line here.
var streamers = map[string]string{
	"pico":           "PICO Connect",
	"virtualdesktop": "Virtual Desktop",
	"alvr_server":    "ALVR",
}

// Streamer is the name that users know of the app with this driver. It is empty for every other driver.
func Streamer(driver string) string { return streamers[strings.ToLower(driver)] }
