package engine

import (
	"cmp"
	"fmt"
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/feedback"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
)

// PageCode follows the setup pages before the live alignment state. Never log the translated page.
func (s Status) PageCode() string {
	switch {
	case s.SettingsUnreadable:
		return "settings_unreadable"
	case s.Setup.Unknown:
		return "starting"
	case !s.Setup.Found:
		return "steam_missing"
	case !s.Setup.Driver && (s.Setup.driverConfig == "blocked_by_safe_mode" || s.Setup.driverConfig == "disabled_in_steamvr"):
		return "driver_disabled"
	case !s.Setup.Driver && s.Setup.OtherDriver != "":
		return "driver_other"
	case !s.Setup.Driver:
		return "driver_missing"
	case s.HeadsetOff():
		return "headset_blocked"
	case s.Setup.Restart || s.View.Say == align.OldDriver:
		if s.Setup.Hidden {
			return "driver_hidden"
		}
		if s.View.TapFailed {
			return "driver_tap"
		}
		return "driver_restart"
	case s.View.FailedAgain:
		return "repeat_failed"
	case s.View.FailedChecks:
		return "check_failed"
	case s.View.FloorChangeCM != 0:
		return "floor_change"
	case s.View.Say == align.NoHead && s.View.Away:
		return "stream_lost"
	case s.View.Say == align.NoHeadset && s.HeadsetBusy:
		return "headset_busy"
	case s.View.Say == align.NoHeadset && s.View.Head:
		return "headset_app_unlinked" // SteamVR has the headset, but its Overlap app does not answer
	case s.View.Say == align.Second:
		return "waiting_for_second_station"
	case s.View.Say == align.Relook:
		return "checking_stations_again"
	}
	return string(s.View.Say)
}

// HeadsetOff: SteamVR cannot find the headset, because the driver of its streaming app is switched off. One that the user has
// switched off matters only while SteamVR runs without a headset: another app may be in use now.
func (s Status) HeadsetOff() bool {
	x := s.Setup
	return x.Driver && (x.HeadsetBlocked != "" || x.HeadsetChoices != "" || x.HeadsetDisabled != "" && x.Running && !s.View.Head)
}

// PageEvent identifies a change of driver even if the conflict page stays open.
func (s Status) PageEvent() string {
	code := s.PageCode()
	if code == "conflict" {
		return code + " driver_category=" + setup.DriverCategory(s.View.Rival)
	}
	return code
}

// Keep the history in the existing rotating log, including when the window is closed.
type steamSample struct {
	active, house, ready   bool
	total, one, two        int
	streamer, driverConfig string
	elevated               setup.Elevation
}

func (e *Engine) sample() steamSample {
	frame := e.aligner.RuntimeSummary()
	s := steamSample{active: frame.Driver, house: frame.House, ready: frame.Ready, total: frame.Count, one: frame.One, two: frame.Two, streamer: "unknown", elevated: setup.NoElevation}
	// A runtime can supply arbitrary device names. Retain only the product family.
	name := strings.ToLower(frame.Streamer)
	for _, product := range []string{"pico", "virtual desktop", "virtualdesktop", "steam link", "oculus", "alvr", "vive", "index"} {
		if strings.Contains(name, product) {
			s.streamer = strings.ReplaceAll(product, " ", "")
			break
		}
	}
	return s
}

func (e *Engine) recordSession(phase string, s steamSample) {
	switch phase {
	case "server_off":
		phase = "last_sample_before_steamvr_stopped"
	case "pc_exit":
		phase = "last_sample_before_pc_exit"
	}
	e.o.Log.Info(fmt.Sprintf("steam_session %s driver_active=%t OpenHouse_active=%t OpenHouse_layout_ready=%t stations_in_layout=%d stations_v1=%d stations_v2=%d streamer=%s driver_config=%s steamvr_elevated=%s app_elevated=%s",
		phase, s.active, s.house, s.ready, s.total, s.one, s.two, s.streamer, s.driverConfig, cmp.Or(s.elevated, setup.NoElevation), feedback.AppElevated()))
}
