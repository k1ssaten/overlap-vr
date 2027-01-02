// Package words decides what a window or the card in SteamVR says now, in five languages. It only reads a status, so the
// same status always gives the same words. Titles are short and neutral. Nothing is told that was not measured, and no
// button is offered where there is nothing to press.
package words

import (
	"errors"
	"fmt"
	"io/fs"
	"regexp"
	"slices"
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
)

// Lang is a language of the app.
type Lang int

const (
	Chinese Lang = iota
	English
	Japanese
	Korean
	Hant // Traditional Chinese
)

// All languages of the app.
var All = []Lang{Chinese, English, Japanese, Korean, Hant}

// Of gives the language of a tag such as zh-Hans, zh-TW, ja or en-GB. Others read English.
func Of(tag string) Lang {
	parts := strings.FieldsFunc(strings.ToLower(tag), func(r rune) bool { return r == '-' || r == '_' })
	if len(parts) == 0 {
		return English
	}
	switch parts[0] {
	case "zh":
		// The script goes before the place: zh-Hans-HK is Simplified.
		if !slices.Contains(parts, "hans") && slices.ContainsFunc(parts, func(p string) bool { return slices.Contains([]string{"hant", "tw", "hk", "mo"}, p) }) {
			return Hant
		}
		return Chinese
	case "ja":
		return Japanese
	case "ko":
		return Korean
	}
	return English
}

// Dense languages have no spaces between their words.
func (l Lang) Dense() bool { return l == Chinese || l == Japanese || l == Hant }

var quoted = regexp.MustCompile(`“[^”]*”`)

// t chooses one of the texts and fills in the numbers and names, which are the same in all of them. Traditional Chinese has
// its texts in hant.go.
func (l Lang) t(zh, en, ja, ko string, args ...any) string {
	s := [...]string{zh, en, ja, ko, zh}[l]
	if text := hant[zh]; l == Hant && text != "" {
		s = text
	}
	if l == Japanese {
		// The end of a request stays in one line.
		s = strings.ReplaceAll(s, "ください", "くだ\u2060さい")
	}
	if l == Korean {
		// The name of a button stays in one line, with what is tied to it.
		s = quoted.ReplaceAllStringFunc(s, func(x string) string { return strings.ReplaceAll(x, " ", "\u00a0") + "\u2060" })
	}
	if len(args) == 0 {
		return s
	}
	return fmt.Sprintf(s, args...)
}

// Page is all that is said at one moment. Every part except Title can be empty.
type Page struct {
	// Synced: both worlds are the same now. Only then the two inks of the mark are one.
	Synced bool `json:"synced"`
	// Idle: the user has nothing to do. The words need one line then, and the room can have the rest of the window.
	Idle bool `json:"idle"`
	// Keeps: the page is soon over, or comes and goes with the one before it. It takes the place that this one had, and
	// Idle is only for a page that nothing was before. So the room does not grow and shrink again within some seconds.
	Keeps bool   `json:"keeps"`
	Title string `json:"title"`
	// Lead tells why, or how it stands.
	Lead string `json:"lead"`
	// Where tells in which place the user does what Do lists, or what the headset sees there.
	Place Place  `json:"place"`
	Where string `json:"where"`
	// Do is what the user does, one thing after another.
	Do []string `json:"do"`
	// Then is what happens after that.
	Then string `json:"then"`
	// Offer is a newer version, if there is one.
	Offer *Offer `json:"offer"`
	Check Check  `json:"check"`
	// Help is for somebody who is not content although nothing is wrong. It opens on demand.
	Help *Help `json:"help"`
	// Code has the six digits that the headset shows too.
	Code string `json:"code"`
	// Facts are measured numbers, each with its name.
	Facts   []string `json:"facts"`
	Buttons []Button `json:"buttons"`
	// Note is something to know that does not stand in the way.
	Note  *Note  `json:"note"`
	Links []Link `json:"links"`
	Inks  Inks   `json:"inks"`
	// Names has the words beside each thing in the picture of the room, by its ID.
	// Station is the word for one, for the picture before anybody knows how many there are.
	Station string          `json:"station"`
	Names   map[string]Name `json:"names"`
	// Devices are what the panel of the devices lists.
	Devices []Device `json:"devices"`
	// Power belongs to the settings.
	Power Power `json:"power"`
}

// Place is where the user has to do something.
type Place string

const (
	PC   Place = "pc"   // at the desk
	App  Place = "app"  // in the headset app, so not in a stream
	Worn Place = "worn" // with the headset on, also in a game
)

// Deed is what a button does.
type Deed string

const (
	SettingsFolder Deed = "settings-folder"

	GetSteamVR   Deed = "get-steamvr"
	Install      Deed = "install"
	StartSteamVR Deed = "steamvr"
	EndSteamVR   Deed = "end-steamvr"
	Again        Deed = "again"
	Address      Deed = "address" // asks for the address of the headset
	StopRival    Deed = "stop-rival"
	StopOld      Deed = "stop-old"
	Look         Deed = "look"
	Refuse       Deed = "refuse"
	Restore      Deed = "restore"
	UpdatePC     Deed = "update-pc"
	CheckUpdate  Deed = "check-update"
	GetHeadset   Deed = "get-headset"
	Feedback     Deed = "feedback" // opens the page where the user writes it
)

// Button in the order of the page. At most one is Main: nothing goes on until the user presses it.
type Button struct {
	Text string `json:"text"`
	Deed Deed   `json:"deed"`
	Main bool   `json:"main"`
}

// Offer is a newer version of one of the two apps. It has its place at the lower edge of the window, where it is in nobody's
// way. SteamVR's dashboard does not show it.
type Offer struct {
	Text string `json:"text"`
	// More tells what the user can do, or how much has been loaded.
	More   string  `json:"more"`
	Button *Button `json:"button"`
	// Then is what the update does to the app and to the sync.
	Then string `json:"then"`
	// Part is how much has been loaded, 0 to 1. Less: nothing is on its way.
	Part float64 `json:"part"`
	// Version is the number of the new version, as long as it is ready or on its way.
	Version string `json:"version"`
	// News are what the button brings. They come with the new version, so they can be missing.
	News []string `json:"news"`
	// ByHand is for an app that cannot replace itself. It stands in the place of News: the page of the download has them too.
	ByHand *ByHand `json:"byHand"`
}

// ByHand tells why the user has to run the installer, and how.
type ByHand struct {
	Title string   `json:"title"`
	Lead  string   `json:"lead"`
	Do    []string `json:"do"`
}

// Check is what a look for a newer version has found. A press looks again.
type Check struct {
	Text string `json:"text"`
	// Busy: it looks now. Found: there is a newer version, and its offer tells more.
	Busy, Found bool
	// Why says that the user has to install new versions, or is empty.
	Why string `json:"why"`
}

// Help is a question, and what the user does then.
type Help struct {
	Text string   `json:"text"`
	Do   []string `json:"do"`
}

// Note stands at the edge of the page.
type Note struct {
	Text   string  `json:"text"`
	Button *Button `json:"button"`
	// Soon: it ends the sync if the user does nothing. So it stands with the words.
	Soon bool `json:"soon"`
}

// Link is one of the four things that a sync needs, in the order in which the user gets them.
type Link struct {
	Name  string `json:"name"`
	State State  `json:"state"`
	// Text says how it is, for the settings.
	Text string `json:"text"`
	Here bool   `json:"here"` // the headset is connected, whatever else is wrong with it
}

// State of a link. At most one is Now.
type State string

const (
	Done State = "done"
	Now  State = "now" // the first one that is missing, if none is wrong
	Open State = "open"
	Bad  State = "bad" // something is wrong
)

// Inks are the words of the two colors in the picture of the room.
type Inks struct {
	Headset string `json:"headset"`
	SteamVR string `json:"steamvr"`
	// Hint explains the picture, or is empty.
	Hint string `json:"hint"`
	// Ring: SteamVR shows only possible places, so its points are rings.
	Ring bool `json:"ring,omitempty"`
}

// voice: the card is read in SteamVR, where the window of the headset app cannot be seen. The window is read anywhere.
type voice struct {
	Lang
	card bool
}

// rests tells which pages ask for nothing. A page with a step, with the main button, or with a warning is never one.
func rests(all engine.Status, p Page) (idle, keeps bool) {
	v, s := all.View, all.Setup
	switch {
	case !s.Found || !s.Driver || s.Unknown || s.Off || s.Restart || all.HeadsetOff():
		return false, false // the page is about this PC
	case len(p.Do) > 0 && !v.Look.On, p.Note != nil && p.Note.Soon && v.Say != align.Paused:
		return false, false
	}
	switch v.Say {
	case align.Aligned:
		// The sync goes on. A line about it, as for a controller that lies still, comes and goes again and again. The user has
		// asked for the look and knows what to do. Calibrate is an offer, not a step.
		return !slices.ContainsFunc(p.Buttons, func(b Button) bool { return b.Main }), v.Look.On
	case align.Paused:
		return true, true // the user opens and closes passthrough again and again
	case align.Asleep:
		return v.Hold.On, true
	case align.Holding:
		return true, false
	case align.Relook:
		return p.Lead != "" && !v.Look.On, p.Lead == "" // the places from before the sleep are in use
	case align.Joining, align.StationWait, align.Slept:
		return false, true
	case align.Look:
		return false, len(p.Do)+len(p.Buttons) == 0 && !v.FailedChecks // the comparison with SteamVR
	case align.NoHead:
		return false, v.Head // the stream falters
	}
	return false, false
}

// For gives the words of a status for the window.
func For(l Lang, s engine.Status) Page { return voice{Lang: l}.page(s) }

// ForCard gives them for the card in SteamVR.
func ForCard(l Lang, s engine.Status) Page { return voice{l, true}.page(s) }

func (l voice) page(s engine.Status) Page {
	p := l.say(s)
	if p.Where == "" {
		if l.card && p.Place == Worn {
			p.Place = "" // it is on
		}
		p.Where = l.where(p.Place)
	}
	if p.Buttons == nil {
		p.Buttons = []Button{}
	}
	if p.Do == nil {
		p.Do = []string{}
	}
	p.Facts, p.Offer, p.Check = l.facts(s.View), l.offer(s), l.check(s.Update)
	if s.Update.Manual {
		p.Check.Why = l.t("需手动更新", "Updates need the installer", "更新は手動です", "수동 업데이트 필요")
	}
	p.Links = l.links(s)
	// Let the user turn off an old add-on before starting SteamVR.
	if p.Synced || len(p.Do)+len(p.Buttons) == 0 || s.Setup.Old != "" && !s.Setup.Running {
		p.Note = l.note(s)
	}
	if p.Note != nil && p.Note.Soon {
		p.Help = nil
	}
	p.Idle, p.Keeps = rests(s, p)
	p.Inks, p.Names, p.Station = l.inks(s.View), l.names(s.View), l.t("基站", "Station", "ステーション", "스테이션")
	p.Devices, p.Power = l.devices(s, p.Names), l.power(s.StationPower, p.Names)
	p.Power.ByHand, p.Power.Room = byHand(s), hasStationRoom(s.StationPower)
	return p
}

func (l Lang) where(p Place) string {
	switch p {
	case PC:
		return l.t("在这台电脑上", "On this PC", "この PC で", "이 PC에서")
	case App:
		return l.t("在头显应用中", "In the headset app", "ヘッドセットのアプリで", "헤드셋 앱에서")
	case Worn:
		return l.t("戴着头显", "With the headset on", "ヘッドセットを装着して", "헤드셋을 쓰고")
	}
	return ""
}

// AtPC is for the card in SteamVR, where a step needs the keyboard.
func AtPC(l Lang) string {
	return l.t("请在电脑上操作。", "Do this on the PC.", "PC で操作してください。", "PC에서 진행하세요.")
}

// Failure tells what went wrong after a button was pressed.
func Failure(l Lang, err error) string {
	s := err.Error()
	has := func(parts ...string) bool {
		for _, p := range parts {
			if strings.Contains(strings.ToLower(s), strings.ToLower(p)) {
				return true
			}
		}
		return false
	}
	switch {
	// These two can hold an error of the file system, so they come before its words.
	case has("pc.driver_incomplete", "no packaged SteamVR driver", "packaged SteamVR driver is incomplete"):
		// Security software is only one possible reason.
		return l.t("驱动文件缺失，请重新运行安装程序。文件也可能被安全软件隔离。", "Driver files are missing. Run the installer again. Security software may have quarantined them.", "ドライバーのファイルがありません。インストーラーを再実行してください。セキュリティソフトに隔離された可能性もあります。", "드라이버 파일이 없습니다. 설치 프로그램을 다시 실행하세요. 보안 프로그램이 격리했을 수도 있습니다.")
	case has("pc.log_unavailable"):
		return l.t("日志未能创建。请检查磁盘空间和文件夹权限，再重新打开 Overlap。", "The log could not be created. Check disk space and folder permissions, then open Overlap again.", "ログを作成できませんでした。空き容量とフォルダーの権限を確認し、Overlap を開き直してください。", "로그를 만들지 못했습니다. 디스크 공간과 폴더 권한을 확인한 후 Overlap을 다시 여세요.")
	case errors.Is(err, setup.ErrFileHeld):
		return l.t("文件正被其他程序占用，请稍后重试。", "Another program is using the file. Try again in a moment.", "ファイルは他のプログラムが使用中です。しばらくしてからもう一度お試しください。", "다른 프로그램이 파일을 사용 중입니다. 잠시 후 다시 시도하세요.")
	case has("SteamVR is in use", "exit SteamVR", "SteamVR changed"):
		return l.t("请退出 SteamVR 后重试。", "Quit SteamVR and try again.", "SteamVR を終了して、再試行してください。", "SteamVR을 종료한 후 다시 시도하세요.")
	case errors.Is(err, fs.ErrPermission), has("access is denied", "permission denied", "read-only"): // Windows tells it in its own language
		return l.t("没有写入权限，请检查文件夹权限。", "No write permission. Check the folder permissions.", "書き込み権限がありません。フォルダーの権限を確認してください。", "쓰기 권한이 없습니다. 폴더 권한을 확인하세요.")
	case has("another Overlap driver", "belongs to another installation"):
		return l.t("驱动由另一份 Overlap 安装，请先在那里卸载。", "Another copy of Overlap installed this driver. Uninstall it there first.", "別の Overlap のドライバーです。先にそちらでアンインストールしてください。", "다른 Overlap이 설치한 드라이버입니다. 먼저 그 앱에서 제거하세요.")
	case has("did not disconnect", "power-off request", "powered off", "connection changed", "session ended"):
		return l.t("有设备未关闭，请使用设备上的按键。", "A device is still on. Use the button on it.", "電源を切れないデバイスがあります。本体のボタンで切ってください。", "꺼지지 않은 기기가 있습니다. 기기의 버튼을 사용하세요.")
	case has("SteamVR has started"):
		return l.t("SteamVR 已启动，操作已中断。", "SteamVR has started and interrupted the change.", "SteamVR が起動したため、操作が中断されました。", "SteamVR이 시작되어 작업이 중단되었습니다.")
	case has("Bluetooth is off"):
		return l.bluetoothOff()
	case has("no Bluetooth adapter"):
		return l.noBluetooth()
	case has("Bluetooth access denied"):
		return l.bluetoothDenied()
	case has("ambiguous base station name"):
		return l.sameName()
	case has("base station did not answer"):
		return l.t("基站无响应，请检查距离和电源。", "A base station does not respond. Check its distance and power.", "ベースステーションが応答しません。距離と電源を確認してください。", "베이스 스테이션이 응답하지 않습니다. 거리와 전원을 확인하세요.")
	case has("base station refused"):
		return l.t("无法连接基站，请稍后重试。", "Cannot connect to a base station. Try again later.", "ベースステーションに接続できません。後で再試行してください。", "베이스 스테이션에 연결할 수 없습니다. 나중에 다시 시도하세요.")
	case has("base station did not confirm"):
		return l.t("基站没有确认操作，请查看它的指示灯。", "A base station did not confirm the change. Check its light.", "ベースステーションの応答を確認できません。本体のランプを見てください。", "베이스 스테이션의 응답을 확인할 수 없습니다. 표시등을 확인하세요.")
	case has("station control not available", "station outside the saved room"):
		return l.t("现在无法开关基站，请稍后重试。", "Base stations cannot be switched now. Try again later.", "今はベースステーションを操作できません。しばらくしてから再試行してください。", "지금은 베이스 스테이션을 켜거나 끌 수 없습니다. 잠시 후 다시 시도하세요.")
	case has("SteamVR was not found"):
		return l.t("未找到 SteamVR。", "SteamVR was not found.", "SteamVR が見つかりません。", "SteamVR을 찾을 수 없습니다.")
	}
	return l.t("操作失败，原因不明。请重试，仍失败时请反馈。", "This failed for an unknown reason. Try again. If it fails again, send feedback.", "原因不明のエラーです。再試行しても失敗する場合は、フィードバックを送信してください。", "알 수 없는 이유로 실패했습니다. 다시 시도하고, 계속 실패하면 피드백을 보내세요.")
}
