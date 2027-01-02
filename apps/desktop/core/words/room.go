package words

import (
	"math"
	"slices"
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
)

// Name is what stands beside a thing in the picture of the room.
type Name struct {
	Name string `json:"name"`
	// Channel is how SteamVR tells a station 2.0 from the others.
	Channel string `json:"channel"`
	// Note says what is not as usual with it.
	Note string `json:"note"`
	// Away stands in the place of Note when the thing is outside the picture.
	Away string `json:"away"`
	// Wanted: the page asks the user to look at this station now.
	Wanted bool `json:"wanted"`
}

// Head is the name of the point that stands for the user.
func Head(l Lang) string { return l.t("头显", "Headset", "ヘッドセット", "헤드셋") }

func (l Lang) station(n int) string {
	return l.t("基站 %d", "Station %d", "ステーション %d", "스테이션 %d", n)
}

func (l Lang) channel(n int) string {
	return l.t("频道 %d", "Channel %d", "チャンネル %d", "채널 %d", n)
}

func (l Lang) names(v align.View) map[string]Name {
	out := map[string]Name{}
	controllers, trackers, worn, some := 0, 0, 0, false
	listed, unpaired := false, false
	for _, t := range v.Things {
		some = some || t.Seen
		listed = listed || t.Kind == "station" && t.SteamVR != nil
		unpaired = unpaired || nameless(t)
	}
	// Only somebody who measures has to know which stations are left. Later they have their places from the list.
	measures := v.Say == align.Look || v.Say == align.Looking || v.Say == align.Glance
	number := numbers(v)
	var astray []string
	for _, t := range v.Things {
		if t.Headset == nil && t.SteamVR == nil {
			continue
		}
		var n Name
		switch t.Kind {
		case "station":
			// The same station can be there twice until the headset knows which one it is. Only what it has
			// measured has a number then. The list has none to give.
			n.Name = l.station(number[t.ID])
			if t.Channel > 0 {
				n.Channel = l.channel(t.Channel)
			}
			if listed && unpaired && !nameless(t) {
				n.Name, n.Channel = n.Channel, ""
				if n.Name == "" {
					n.Name = l.t("SteamVR 中的基站", "Station in SteamVR", "SteamVR のステーション", "SteamVR의 스테이션")
				}
			}
			switch {
			case t.Misplaced:
				n.Note = l.t("位置不一致", "Mismatch", "位置が不一致", "위치 불일치")
			case !measures || unpaired || t.Seen:
			case some:
				n.Note = l.t("头显未看到", "Not seen by headset", "ヘッドセットで未確認", "헤드셋에서 미확인")
			default:
				n.Note = l.t("未测量", "Not measured", "未測定", "측정 안 됨")
			}
			n.Wanted = wanted(v, t)
			out[t.ID] = n
			continue
		// Devices without a hand are numbered in the order in which SteamVR lists them.
		case "left":
			n.Name = l.t("左手柄", "Left", "左", "왼쪽")
		case "right":
			n.Name = l.t("右手柄", "Right", "右", "오른쪽")
		case "controller":
			controllers++
			n.Name = l.t("手柄 %d", "Controller %d", "コントローラー %d", "컨트롤러 %d", controllers)
		default:
			trackers++
			if n.Name = Part(l, t.Part); n.Name == "" {
				n.Name = l.t("追踪器 %d", "Tracker %d", "トラッカー %d", "트래커 %d", trackers)
			}
		}
		worn++
		if t.Headset == nil && t.Valid && v.Me != nil {
			if n.Note = l.astray(v, t.SteamVR); n.Note != "" {
				astray = append(astray, t.ID)
			}
		}
		n.Away = l.away(v, t)
		out[t.ID] = n
	}
	// When all are displaced, the picture and its key tell it once.
	if worn > 1 && len(astray) == worn {
		for _, id := range astray {
			n := out[id]
			n.Note = ""
			out[id] = n
		}
	}
	return out
}

func numbers(v align.View) map[string]int {
	var ids []string
	out := map[string]int{}
	twice := slices.ContainsFunc(v.Things, nameless)
	for _, t := range v.Things {
		if t.Kind == "station" && (t.Headset != nil || t.SteamVR != nil) && !(twice && !nameless(t) && t.Headset == nil) {
			ids = append(ids, t.ID)
			out[t.ID] = t.Number
		}
	}
	room.NumberStations(ids, out)
	return out
}

// nameless: a station that the headset has measured before SteamVR could say which one it is.
func nameless(t align.Thing) bool {
	return t.Kind == "station" && t.Headset != nil && t.SteamVR == nil && t.Seen && !t.Valid
}

// astray tells where SteamVR has a thing that the user wears, if that cannot be.
func (l Lang) astray(v align.View, p *align.Pose) string {
	under, away := 0., p.P.Dist(v.Me.P)
	if v.Floor {
		under = -p.P[1]
	}
	switch {
	// The places are a guess, good enough to say "below the floor" but not how far.
	case v.Rough && under > .5:
		return l.t("地面下方", "Below the floor", "床下", "바닥 아래")
	case v.Rough:
	case under > .5 || under > .2 && away < 2:
		return l.t("地面下方 %s", "%s below the floor", "床下 %s", "바닥 아래 %s", l.meters(under))
	case away > 2:
		return l.t("距头部 %s", "%s from the head", "頭から %s", "머리에서 %s", l.meters(away))
	}
	return ""
}

func (l Lang) away(v align.View, t align.Thing) string {
	if v.Rough || v.Placement < 0 || v.Say == align.Moved || v.Me == nil {
		return l.t("超出视野", "Out of view", "表示範囲外", "시야 밖")
	}
	far, height := 0., 0.
	for _, p := range []*align.Pose{t.SteamVR, t.Headset} {
		if p != nil && p.P.Dist(v.Me.P) > far {
			far, height = p.P.Dist(v.Me.P), p.P[1]
		}
	}
	switch {
	case v.Floor && height > 3:
		return l.t("地面上方 %s", "%s above the floor", "床から %s 上", "바닥 위 %s", l.meters(height))
	case v.Floor && height < -.5:
		return l.t("地面下方 %s", "%s below the floor", "床下 %s", "바닥 아래 %s", l.meters(-height))
	}
	return l.t("距头显 %s", "%s from headset", "ヘッドセットから %s", "헤드셋에서 %s", l.meters(far))
}

func (l Lang) inks(v align.View) Inks {
	k := Inks{
		Headset: l.t("头显测量", "From the headset", "ヘッドセットの測定", "헤드셋 측정"),
		SteamVR: l.t("SteamVR 数据", "From SteamVR", "SteamVR のデータ", "SteamVR 데이터"),
	}
	if v.Open != nil {
		k.Ring, k.Headset = true, l.t("基站", "Base stations", "ベースステーション", "베이스 스테이션")
		k.SteamVR = l.t("手柄可能的位置", "Possible controller positions", "コントローラーの候補位置", "컨트롤러의 가능한 위치")
		if onlyTracker(v) {
			k.SteamVR = l.t("追踪器可能的位置", "Possible tracker positions", "トラッカーの候補位置", "트래커의 가능한 위치")
		}
		return k
	}
	uncertain := v.Rough || v.Placement < 0 || v.Say == align.Moved
	parts := []string{k.SteamVR}
	if uncertain && slices.ContainsFunc(v.Things, func(t align.Thing) bool { return t.SteamVR != nil }) {
		if v.Say == align.Glance {
			parts = append(parts, l.t("精度较低", "low accuracy", "精度が低め", "정확도 낮음"))
		} else {
			parts = append(parts, l.t("未对齐", "not aligned", "位置合わせ前", "정렬 안 됨"))
		}
	} else if !uncertain && (math.Abs(v.Lower) >= .1 || math.Abs(v.Turned) >= 5) {
		parts = append(parts, l.t("未对齐", "not aligned", "位置合わせ前", "정렬 안 됨"))
	}
	k.SteamVR = strings.Join(parts, l.comma())
	lost, gone, waiting := 0, 0, false
	for _, t := range v.Things {
		placed := t.SteamVR != nil || t.Headset != nil
		waiting = waiting || !placed
		if placed && t.Kind != "station" && !t.Valid {
			if lost++; t.Connected != nil && !*t.Connected {
				gone++
			}
		}
	}
	switch {
	case waiting:
		k.Hint = l.t("等待设备位置", "Waiting for device positions", "デバイスの位置を待機中", "기기 위치 대기 중")
	case lost > 0 && gone == lost:
		k.Hint = l.t("空心表示未连接", "Outline: disconnected", "白抜きは未接続", "빈 표시는 연결 안 됨")
	case lost > 0 && v.StaleDevices == lost:
		k.Hint = l.t("空心表示位置未更新", "Outline: no recent position", "白抜きは最新の位置なし", "빈 표시는 최근 위치 없음")
	case lost > 0:
		k.Hint = l.t("空心表示丢失追踪", "Outline: tracking lost", "白抜きは追跡なし", "빈 표시는 추적 끊김")
	case len(v.Things) > 0 && !v.Floor:
		k.Hint = l.t("地面高度未知", "Floor height unknown", "床の高さは不明", "바닥 높이 알 수 없음")
	}
	return k
}

// onlyTracker: the device in the picture of an open order is none for the hand.
func onlyTracker(v align.View) bool {
	return v.Open != nil && len(v.Open.Device) > 0 && v.Open.Device[0].Kind == "tracker"
}
