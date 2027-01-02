package words

import (
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
)

// Power is what the settings say under the switch that wakes the stations with SteamVR.
type Power struct {
	// Able: this PC has Bluetooth. Without it the switch cannot be turned on.
	Able bool `json:"able"`
	// Trouble: Text tells what is wrong, or what the user has to do first. Without it Text is empty.
	Trouble bool   `json:"trouble"`
	Text    string `json:"text"`
	// ByHand selects the stations-only page. Device.Switch also works during play.
	ByHand bool `json:"byHand"`
	// Room: the app knows the stations of this room, so Text belongs on the page of the devices too.
	Room bool `json:"room"`
}

func (l Lang) power(p engine.StationPower, names map[string]Name) Power {
	switch {
	case p.Failure == "denied":
		return Power{Able: true, Trouble: true, Text: l.bluetoothDenied()}
	case p.State == "no-bluetooth":
		return Power{Trouble: true, Text: l.noBluetooth()}
	case p.State == "bluetooth-off":
		return Power{Able: true, Trouble: true, Text: l.bluetoothOff()}
	}
	// Group only stations that need the same action. Use the same labels as the room.
	var missing, denied, ambiguous []string
	for _, st := range p.Stations {
		if st.State != "no-answer" && st.Failure != "ambiguous" {
			continue
		}
		name := names[st.Serial].Name
		if name == "" && st.Number > 0 {
			name = l.station(st.Number)
		} else if name == "" {
			name = l.t("一座基站", "a base station", "ベースステーション", "베이스 스테이션")
		}
		switch st.Failure {
		case "ambiguous":
			ambiguous = append(ambiguous, name)
		case refused:
			denied = append(denied, name)
		default:
			missing = append(missing, name)
		}
	}
	var notes []string
	if len(missing) > 0 {
		notes = append(notes, l.t("无法连接%s，请检查距离和电源，或重启电脑", "Cannot reach %s. Check the distance and power, or restart the PC", "%s に接続できません。距離と電源を確認するか、PC を再起動してください", "%s에 연결할 수 없습니다. 거리와 전원을 확인하거나 PC를 다시 시작하세요", l.together(missing)))
	}
	if len(denied) > 0 {
		notes = append(notes, l.t("无法连接%s，不能开关机，请稍后重试", "Cannot connect to %s to switch it. Try again later", "%s に接続できず、電源を操作できません。後で再試行してください", "%s에 연결할 수 없어 제어할 수 없습니다. 나중에 다시 시도하세요", l.together(denied)))
	}
	if len(ambiguous) > 0 {
		which := l.together(ambiguous)
		notes = append(notes, pick(l == English, l.sameName()+" as "+which, which+pick(l.Dense(), "：", ": ")+l.sameName()))
	}
	if len(notes) > 0 {
		return Power{Able: true, Trouble: true, Text: strings.Join(notes, "\n")}
	}
	if p.State == "idle" && len(p.Stations) == 0 {
		// It is on, but SteamVR has never named a station of this room.
		return Power{Able: true, Trouble: true, Text: l.t("首次使用前，请先手动打开基站", "Turn on the base stations manually before first use", "初回はベースステーションを手動でオンにしてください", "처음 사용하기 전에 베이스 스테이션을 직접 켜세요")}
	}
	return Power{Able: true} // the name of the switch says it all
}

// together names several stations in few words: "Stations 1, 2, 3". Six of them would fill three lines otherwise.
func (l Lang) together(names []string) string {
	and, kind := pick(l.Dense(), "、", ",\u00a0"), strings.TrimSuffix(l.station(0), "0")
	var numbers []string
	for _, name := range names {
		if n, ok := strings.CutPrefix(name, kind); ok {
			numbers = append(numbers, n)
		}
	}
	if len(names) < 2 || len(numbers) < len(names) {
		return strings.Join(names, and)
	}
	return pick(l == English, "Stations ", kind) + strings.Join(numbers, and)
}

// refused: Windows was denied the access to this one station, and nobody has proven why. The text names no reason, and the
// distance, the power and the privacy settings of Windows are none.
const refused = "refused"

// blind: nothing can be read or switched, and Power tells why.
func blind(p engine.StationPower) bool {
	return p.Failure == "denied" || p.State == "no-bluetooth" || p.State == "bluetooth-off"
}

func (l Lang) bluetoothDenied() string {
	return l.t("请在 Windows 隐私设置中允许使用蓝牙", "Allow Bluetooth in the Windows privacy settings", "Windows のプライバシー設定で Bluetooth を許可してください", "Windows 개인 정보 설정에서 블루투스를 허용하세요")
}

func (l Lang) noBluetooth() string {
	return l.t("未检测到蓝牙", "No Bluetooth detected", "Bluetooth が見つかりません", "블루투스가 감지되지 않음")
}

func (l Lang) bluetoothOff() string {
	return l.t("请打开 Windows 蓝牙", "Turn on Bluetooth in Windows", "Windows の Bluetooth をオンにしてください", "Windows에서 블루투스를 켜세요")
}

// sameName: a base station of somebody else can have the same last digits. None of them is switched then.
func (l Lang) sameName() string {
	return l.t("附近有名称相同的基站，无法区分", "Another base station nearby has the same name", "同じ名前のベースステーションが近くにあり、区別できません", "근처에 이름이 같은 베이스 스테이션이 있어 구분할 수 없습니다")
}

func (l Lang) asleep() string { return l.t("已休眠", "Asleep", "スリープ中", "절전 중") }
func (l Lang) noAccess() string {
	return l.t("无法连接", "No connection", "接続できません", "연결할 수 없음")
}
func (l Lang) noAnswer() string {
	return l.t("无响应", "No response", "応答なし", "응답 없음")
}
