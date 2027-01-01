package words

import (
	"slices"
	"strconv"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
)

// Device is a station, a controller or a tracker, as the panel of the devices shows it.
type Device struct {
	ID   string `json:"id"`
	Kind string `json:"kind"` // as in align.Thing
	Name string `json:"name"`
	// Channel is how SteamVR tells a station 2.0 from the others.
	Channel    string `json:"channel"`
	Generation int    `json:"generation"` // of a station
	// Serial is empty for a station known only to the headset.
	Serial string `json:"serial"`
	// TurnsOff: the PC can switch it off. Nothing can switch it on but its own button.
	TurnsOff bool `json:"turnsOff"`
	// Switch lists the available station actions: on, off, both, or empty.
	Switch      string `json:"switch"`
	GroupSwitch string `json:"groupSwitch,omitempty"` // Actions for the entire saved room.
	Busy        bool   `json:"busy"`
	To          string `json:"to,omitempty"`      // on or off: what a busy station is on its way to
	Assumed     bool   `json:"assumed,omitempty"` // no motor readback
	// Tracked: SteamVR has its place now. While SteamVR is closed: the station is on.
	Tracked bool `json:"tracked"`
	// Note is what the picture says of a station, instead of a word about the tracking.
	Note string `json:"note"`
	// Help is what the user can do about that, on the page of this station. The list tells it for all of them together.
	Help string `json:"help,omitempty"`
	// Gone: it has no connection to its receiver, so it is most likely switched off.
	Gone bool `json:"gone"`
	// Battery is the charge in percent, -1: not known.
	Battery  int  `json:"battery"`
	Charging bool `json:"charging"`
	// Part is where a tracker is worn, as in align.Thing. Empty: not known.
	Part string `json:"part"`
	// Chosen: the user has said so. Otherwise the app has found it out.
	Chosen bool `json:"chosen"`
}

// Part is the name of a part of the body that wears a tracker, and empty for one that has none.
func Part(l Lang, part string) string {
	switch part {
	case align.PartChest:
		return l.t("胸", "Chest", "胸", "가슴")
	case align.PartWaist:
		return l.t("腰", "Waist", "腰", "허리")
	case align.PartLeftElbow:
		return l.t("左肘", "Left elbow", "左ひじ", "왼쪽 팔꿈치")
	case align.PartRightElbow:
		return l.t("右肘", "Right elbow", "右ひじ", "오른쪽 팔꿈치")
	case align.PartLeftKnee:
		return l.t("左膝", "Left knee", "左ひざ", "왼쪽 무릎")
	case align.PartRightKnee:
		return l.t("右膝", "Right knee", "右ひざ", "오른쪽 무릎")
	case align.PartLeftFoot:
		return l.t("左脚", "Left foot", "左足", "왼발")
	case align.PartRightFoot:
		return l.t("右脚", "Right foot", "右足", "오른발")
	}
	return ""
}

// devices are all things that have a name in the picture. The headset is none of them. While SteamVR is closed they are the
// stations of the room.
func (l Lang) devices(all engine.Status, names map[string]Name) (out []Device) {
	p := all.StationPower
	things := all.View.Things
	if byHand(all) {
		things = nil
	}
	for _, t := range things {
		n, ok := names[t.ID]
		if !ok {
			continue
		}
		d := Device{ID: t.ID, Kind: t.Kind, Name: n.Name, Channel: n.Channel, Tracked: t.Valid, Battery: -1, Part: t.Part, Chosen: t.Chosen, TurnsOff: t.CanPowerOff}
		if t.SteamVR != nil {
			d.Serial = t.ID
		}
		if t.Kind == "station" {
			// The headset can have seen one that SteamVR does not list.
			d.Tracked, d.Generation = t.Valid || t.Seen, t.Generation
			if t.Misplaced {
				d.Tracked, d.Note = false, n.Note
			}
			for _, st := range p.Stations {
				if st.Serial != t.ID {
					continue
				}
				// Losing Bluetooth alone does not invalidate tracking. A
				// previous sleep still outweighs a retained driver pose.
				if t.Valid && st.State == "no-answer" && st.LastKnown != "asleep" {
					d.GroupSwitch = groupSwitch(p, st)
					break
				}
				l.stationPower(&d, p, st)
				if t.Valid && st.State == "on" && d.GroupSwitch == "both" {
					d.GroupSwitch = "off"
				}
				break
			}
		}
		if t.Battery != nil {
			d.Battery = *t.Battery
		}
		d.Charging = t.Charging != nil && *t.Charging
		d.Gone = t.Connected != nil && !*t.Connected
		out = append(out, d)
	}
	// A station that sleeps may have no current pose. Keep its controls
	// alongside the devices that SteamVR does list.
	if hasStationRoom(p) {
		for _, st := range p.Stations {
			if slices.ContainsFunc(out, func(d Device) bool { return d.ID == st.Serial }) {
				continue
			}
			d := Device{ID: st.Serial, Kind: "station", Name: l.station(st.Number), Battery: -1}
			l.stationPower(&d, p, st)
			out = append(out, d)
		}
	}
	return out
}

// Keep the page reachable so opening it can find an adapter that arrived late.
func hasStationRoom(p engine.StationPower) bool {
	return p.Manual || p.State == "no-bluetooth" && len(p.Stations) > 0
}

// Only the closed SteamVR page replaces the picture with the saved room
// and refreshes it periodically. During play read once when the page opens.
func byHand(all engine.Status) bool {
	return all.StationPower.Manual && !all.StationPower.Running && !all.View.SteamVR &&
		!slices.ContainsFunc(all.View.Things, func(t align.Thing) bool { return t.SteamVR != nil })
}

// A missing readback does not remove a station from the room. The radio
// checks names again before sending any command.
func groupSwitch(p engine.StationPower, st engine.StationState) string {
	switch {
	case !p.Manual || blind(p):
		return ""
	case st.State == "waking":
		return "off"
	case st.State == "sleeping":
		return "on"
	case st.Assumed || st.Failure != "":
		return "both"
	case st.State == "on":
		return "off"
	case st.State == "asleep":
		return "on"
	default:
		return "both"
	}
}

func (l Lang) stationPower(d *Device, p engine.StationPower, st engine.StationState) {
	d.GroupSwitch = groupSwitch(p, st)
	d.Serial, d.Generation, d.Busy, d.Assumed = st.Serial, st.Generation, st.Busy, st.Assumed
	if d.Busy {
		d.To = pick(st.State == "sleeping", "off", "on")
	}
	if ch, err := strconv.Atoi(st.Channel); err == nil && ch > 0 && d.Channel == "" {
		d.Channel = l.channel(ch)
	}
	unknown := l.t("状态未知", "Unknown", "状態不明", "상태 알 수 없음")
	switch {
	case blind(p):
		if !d.Tracked || st.State == "asleep" {
			d.Tracked, d.Note = false, unknown
		}
	case st.Failure == "ambiguous":
		d.Tracked, d.Note, d.Help = false, unknown, l.sameName()
	case st.State == "on":
		d.Switch = "off"
		if !d.Tracked && d.Note == "" {
			d.Tracked, d.Note = !p.Running, l.t("已开启", "On", "オン", "켜짐")
		}
	case st.State == "asleep":
		d.Tracked, d.Note, d.Switch = false, l.asleep(), "on"
	case st.State == "waking":
		d.Tracked, d.Note = false, l.t("正在开启", "Turning on", "オンにしています", "켜는 중")
		if !st.Busy {
			d.Switch = "off"
			d.Note = l.t("正在唤醒", "Waking", "起動中", "켜는 중")
		}
	case st.State == "sleeping":
		d.Tracked, d.Note = true, l.t("正在关闭", "Turning off", "オフにしています", "끄는 중")
	case st.State == "no-answer" && st.Failure == refused:
		d.Tracked, d.Note, d.Help = false, l.noAccess(), l.t("请稍后重试", "Try again later", "後で再試行してください", "나중에 다시 시도하세요")
	case st.State == "no-answer":
		// It can answer the next press, for example after the user has plugged it in again.
		d.Tracked, d.Note, d.Switch = false, l.noAnswer(), "both"
		d.Help = l.t("请检查距离和电源，或重启电脑", "Check the distance and power, or restart the PC", "距離と電源を確認するか、PC を再起動してください", "거리와 전원을 확인하거나 PC를 다시 시작하세요")
	case p.State == "checking" && st.Time == 0:
		d.Note = l.t("正在检查", "Checking", "確認中", "확인 중")
	default:
		// The headset can see one that SteamVR does not use. That tells nothing about its motor.
		d.Tracked, d.Note, d.Switch = false, unknown, "both"
	}
	if !p.Manual || d.Busy {
		d.Switch = ""
	}
	if d.Busy {
		d.Help = "" // it is being tried again
	}
}
