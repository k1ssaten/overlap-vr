package words

import (
	"cmp"
	"math"
	"slices"
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/setup"
)

const enough = 2 // stations for an alignment

// StreamPaused is also the tray tip during passthrough.
func StreamPaused(l Lang) string {
	return l.t("串流已暂停", "Stream paused", "ストリーミング\n一時停止中", "스트리밍\n일시 중지됨")
}

// A restored layout can be usable after a single observation.
func knownPositions(v align.View) int { return max(v.Found, v.Locked) }

// restoring: one look at a station can bring everything back. While the headset searches, it pauses between two looks,
// and all of these states must read the same.
func restoring(v align.View) bool {
	switch v.Say {
	case align.Relook:
		return !v.Kept
	case align.Slept:
		return v.Linked || v.Recalls
	case align.NoSteamVR, align.NoHead, align.NoStations:
		return v.Recalls
	}
	return false
}

// wanted: the page asks for a look, and this station is one that helps.
func wanted(v align.View, t align.Thing) bool {
	return t.Wanted && (v.Look.On || v.Say == align.Glance || v.Say == align.Relook && !v.Kept)
}

// lookAt tells where to look. A second look at the station that was in view all the time changes nothing. When only one is
// left, the text has the way to it: nobody knows the stations by their numbers. While positions come back there is no way
// yet, and the station has its mark in the picture.
func (l Lang) lookAt(v align.View, way engine.Way) string {
	left := 0
	for _, t := range v.Things {
		if wanted(v, t) {
			left++
		}
	}
	switch {
	case left == 1:
		if to := l.to(way); to != "" {
			return l.t("看向%s的基站", "Look at the base station %s", "%sのベースステーションを見る", "%s에 있는 베이스 스테이션을 바라보세요", to)
		}
		return l.t("看向图中标出的基站", "Look at the marked base station", "図に示したベースステーションを見る", "그림에 표시된 베이스 스테이션을 바라보세요")
	case left > 1 || v.Say == align.Glance:
		return l.t("看向另一座基站", "Look at another base station", "別のベースステーションを見る", "다른 베이스 스테이션을 바라보세요")
	}
	return l.anyStation()
}

func (l Lang) anyStation() string {
	return l.t("看向任意一座基站", "Look at any base station", "いずれかのベースステーションを見る", "베이스 스테이션 한 대를 바라보세요")
}

// to names a direction as the user has it now.
func (l Lang) to(way engine.Way) string {
	switch way {
	case "ahead":
		return l.t("前方", "ahead", "前", "앞쪽")
	case "ahead-right":
		return l.t("右前方", "ahead on the right", "右前", "오른쪽 앞")
	case "right":
		return l.t("右侧", "on the right", "右", "오른쪽")
	case "behind-right":
		return l.t("右后方", "behind you on the right", "右後ろ", "오른쪽 뒤")
	case "behind":
		return l.t("身后", "behind you", "後ろ", "뒤쪽")
	case "behind-left":
		return l.t("左后方", "behind you on the left", "左後ろ", "왼쪽 뒤")
	case "left":
		return l.t("左侧", "on the left", "左", "왼쪽")
	case "ahead-left":
		return l.t("左前方", "ahead on the left", "左前", "왼쪽 앞")
	}
	return ""
}

// sight tells what the headset sees while it looks for its place, and what helps. Both stand in lines that the page has
// anyway, so nothing moves when they change.
func (l Lang) sight(what string) (see, do string) {
	switch what {
	case "none":
		return l.t("头显还没看到基站", "No base station in view yet", "ベースステーションは未検出", "베이스 스테이션 미감지"),
			l.t("正对任意一座基站", "Turn to face a base station", "ベースステーションに顔を向ける", "베이스 스테이션을 정면으로 바라보세요")
	case "seen":
		return l.t("已看到基站，还不能确定位置", "Station seen, position unclear", "検出済み、位置は未確定", "감지됨, 위치는 아직 미확정"),
			l.t("换个角度，或看向另一座基站", "Try another angle or base station", "角度を変えるか、別のベースステーションを見る", "각도를 바꾸거나 다른 베이스 스테이션을 바라보세요")
	}
	return "", ""
}

func (l voice) say(all engine.Status) Page {
	v, s := all.View, all.Setup
	switch {
	case all.SettingsUnreadable:
		// Nobody knows the reason. The app tries again by itself, so nothing has to be pressed.
		p := Page{
			Title:   l.t("无法读取设置", "Cannot read\nthe settings", "設定を\n読み込めません", "설정을 읽을 수 없음"),
			Lead:    l.t("设置文件可能被其他程序占用，或没有读取权限。", "Another program may be using the file, or permission is missing.", "ファイルが使用中か、読み取り権限がない可能性があります。", "다른 프로그램이 파일을 사용 중이거나 읽기 권한이 없을 수 있습니다."),
			Then:    l.t("原有设置不会被覆盖，可以读取后自动继续。", "Your settings are kept. Overlap continues when it can read them.", "設定は上書きされません。読み込めると自動で続行します。", "기존 설정은 그대로 유지됩니다. 읽을 수 있으면 자동으로 계속합니다."),
			Buttons: []Button{{l.t("打开文件夹", "Open folder", "フォルダーを開く", "폴더 열기"), SettingsFolder, false}},
		}
		if l.card {
			p.Buttons = nil // the folder opens on the PC
		}
		return p
	case s.Unknown:
		return Page{Title: l.t("正在检查 SteamVR", "Checking SteamVR", "SteamVR を確認中", "SteamVR 확인 중")}
	case !s.Found:
		return Page{
			Title: l.t("未找到 SteamVR", "SteamVR not found", "SteamVR が\n見つかりません", "SteamVR을 찾을 수 없음"),
			Place: PC,
			Do: []string{
				l.t("如果未安装，先在 Steam 中安装 SteamVR", "If SteamVR is not installed, install it in Steam", "未導入の場合は Steam で SteamVR をインストール", "SteamVR이 없다면 Steam에서 설치하세요"),
				l.t("启动一次 SteamVR，再退出它", "Start SteamVR once, then quit it", "SteamVR を一度起動して終了", "SteamVR을 한 번 실행한 다음 종료하세요"),
			},
			Then:    l.t("检测到后自动继续。", "Setup continues automatically.", "検出されると自動で続行します。", "감지되면 자동으로 계속됩니다."),
			Buttons: []Button{{l.t("安装 SteamVR", "Install SteamVR", "SteamVR をインストール", "SteamVR 설치"), GetSteamVR, true}},
		}
	case !s.Driver && s.OtherDriver != "":
		return Page{
			Title: l.t("检测到另一份驱动", "Another driver found", "別のドライバーを検出", "다른 드라이버 발견"),
			Lead:  l.t("驱动目录：\n%s", "Driver folder:\n%s", "ドライバーのフォルダー：\n%s", "드라이버 폴더:\n%s", s.OtherDriver),
			Place: PC,
			Do: []string{
				// Only another copy of this app installs a driver of this name.
				l.t("退出本应用，在另一份 Overlap 的“设置”中卸载驱动", "Quit. Open the other copy of Overlap and uninstall its driver", "このアプリを終了し、もう一つの Overlap の「設定」でアンインストール", "이 앱을 종료하고 다른 Overlap의 “설정”에서 드라이버를 제거하세요"),
				l.t("重新打开本应用，安装驱动", "Open this app again and install the driver", "このアプリを開き直してインストール", "이 앱을 다시 열고 드라이버를 설치하세요"),
			},
		}
	case !s.Driver && s.Off:
		return l.off(s)
	case !s.Driver:
		p := Page{
			Title:   l.t("安装 SteamVR 驱动", "Install the SteamVR driver", "ドライバーを\nインストール", "SteamVR 드라이버 설치"),
			Lead:    l.t("同步需要此驱动，只需安装一次。", "Syncing requires this driver. You only need to install it once.", "同期に必要なドライバーです。インストールは一度だけです。", "동기화에 필요한 드라이버입니다. 한 번만 설치하면 됩니다."),
			Buttons: []Button{{l.t("安装驱动", "Install driver", "インストール", "드라이버 설치"), Install, true}},
		}
		if s.DriverFailure != nil {
			p.Lead = Failure(l.Lang, s.DriverFailure)
		}
		return p
	case all.HeadsetOff():
		return l.headsetOff(s)
	case (s.Restart || v.Say == align.OldDriver) && s.Hidden:
		var by string
		if s.Launcher != "" {
			by = l.t("由 %s 启动", "Started by %s", "起動元：%s", "실행한 앱: %s", s.Launcher)
		}
		return Page{
			Title:   l.t("SteamVR\n正在后台运行", "SteamVR is running\nin the background", "SteamVR の\nバックグラウンド実行", "SteamVR\n백그라운드 실행 중"),
			Lead:    l.t("请重启 SteamVR 以启用驱动。", "Restart SteamVR to load the driver.", "ドライバーを有効にするには SteamVR を再起動してください。", "드라이버를 적용하려면 SteamVR을 다시 시작하세요."),
			Then:    by,
			Buttons: []Button{{l.t("结束 SteamVR", "End SteamVR", "SteamVR を終了", "SteamVR 종료"), EndSteamVR, true}},
		}
	case (s.Restart || v.Say == align.OldDriver) && v.TapFailed:
		return Page{
			Title: l.t("驱动无法读取\n设备位置", "The driver cannot read positions", "ドライバーが\n位置を読み取れません", "드라이버가 위치를 읽을 수 없음"),
			Place: PC, Do: []string{l.t("重启 SteamVR", "Restart SteamVR", "SteamVR を再起動", "SteamVR을 다시 시작하세요")},
			Then: l.t("如果再次出现，请在 SteamVR 加载项中停用其他校准软件。", "If this happens again, turn off other calibration software in SteamVR.", "再び表示される場合は、SteamVR でほかの位置合わせソフトを無効にしてください。", "다시 나타나면 SteamVR에서 다른 보정 소프트웨어를 끄세요."),
		}
	case s.Restart || v.Say == align.OldDriver:
		return l.restart(l.t("请退出并重新启动 SteamVR，以启用新驱动。", "Quit SteamVR and start it again to load the new driver.", "SteamVR を再起動すると、新しいドライバーが有効になります。", "SteamVR을 종료한 다음 다시 시작하면 새 드라이버가 적용됩니다."))
	}

	n := knownPositions(v)
	// The user only tells what is wrong. Which place is right is for the app to find out, however many stations there are.
	var undo, refuse, calibrate []Button
	if v.Refused {
		undo = []Button{{l.t("撤销调整", "Undo change", "元に戻す", "변경 취소"), Restore, false}}
	}
	if v.Doubtful && v.Devices > 0 {
		refuse = []Button{{l.t("位置明显偏离", "Far off", "大きなずれ", "크게 어긋남"), Refuse, false}}
	}
	if v.CanLook && !v.Look.On {
		calibrate = []Button{{l.t("校准", "Calibrate", "位置合わせ", "보정"), Look, false}}
	}
	// After a headset is forgotten nothing asks it by itself.
	connect := []Button{
		{l.t("重新连接", "Reconnect", "再接続", "다시 연결"), Again, false},
		{l.t("输入地址", "Enter address", "アドレスを入力", "주소 입력"), Address, false},
	}
	start := Button{l.t("启动 SteamVR", "Start SteamVR", "SteamVR を起動", "SteamVR 시작"), StartSteamVR, true}
	syncing := l.t("正在同步", "Syncing", "同期中", "동기화 중")
	inUse := l.t("沿用原位置", "Using previous\npositions", "前回の位置を\n使用中", "이전 위치 사용 중")
	streaming := l.t("串流不稳定", "Unstable stream", "ストリーミングが\n不安定です", "스트리밍 불안정")
	lookAt := l.lookAt(v, all.LookWay)
	// Walls and furniture bring the positions back, as the headset says too. After two looks in vain, or when it needs a certain
	// station, the page names one.
	restore := lookAt
	if lookAt == l.anyStation() {
		restore = l.t("环顾四周", "Look around", "周囲を見回す", "주위를 둘러보세요")
	}

	// The headset looks for the stations in the background. Until it has seen them, the last sync stays in force.
	if v.Look.On && slices.Contains([]align.Say{align.Aligned, align.Slept, align.Relook}, v.Say) {
		p := Page{Synced: v.Say == align.Aligned, Title: l.t("正在校准", "Calibrating", "位置合わせ中", "보정 중"), Place: Worn, Do: []string{lookAt}}
		if v.Look.Seen > 0 {
			p.Do[0] = l.t("继续看着基站", "Keep looking at the base station", "そのままベースステーションを見る", "베이스 스테이션을 계속 바라보세요")
		}
		return p
	}
	// This stays the same while the headset looks, pauses and looks again.
	back := Page{
		Title: l.t("正在恢复位置", "Restoring positions", "位置を復元中", "위치 복원 중"),
		Place: Worn, Do: []string{restore}, Buttons: calibrate,
		Then: l.t("如果未恢复，请在头显应用中重新测量。", "If positions are not restored, measure again in the headset app.", "復元されない場合は、ヘッドセットのアプリで再測定してください。", "복원되지 않으면 헤드셋 앱에서 다시 측정하세요."),
	}
	if l.card {
		back.Then = l.t("如果未恢复，请退出 SteamVR 串流后重新测量。", "If positions are not restored, stop the SteamVR stream and measure again.", "復元されない場合は、SteamVR のストリーミングを終了して再測定してください。", "복원되지 않으면 SteamVR 스트리밍을 종료하고 다시 측정하세요.")
	}
	if see, do := l.sight(all.RecallSight); see != "" {
		back.Where, back.Do = see, []string{do}
	}
	if restoring(v) {
		// A room match is useful before streaming, but cannot sync the devices on its own.
		if !l.card && (v.Say == align.NoSteamVR || v.Say == align.NoHead || !v.Head) {
			back.Then = l.t("恢复后，请串流到 SteamVR。", "After that, stream to SteamVR.", "復元されたら、SteamVR へストリーミングしてください。", "복원되면 SteamVR로 스트리밍하세요.")
		}
		if v.Say == align.NoSteamVR && !s.Running {
			back.Buttons = []Button{start}
		}
		return back
	}

	switch v.Say {
	case align.UpdateHeadset:
		return Page{
			Title:   l.t("头显应用需要更新", "Headset app update required", "ヘッドセットの\nアプリの更新が必要", "헤드셋 앱 업데이트 필요"),
			Lead:    l.t("当前版本过低，无法同步。", "This version is too old to sync.", "現在のバージョンが古いため同期できません。", "현재 버전이 낮아 동기화할 수 없습니다."),
			Do:      []string{l.t("按发布页的步骤更新头显应用", "Follow the release page to update Overlap on the headset", "配布ページの手順でヘッドセットのアプリを更新", "배포 페이지의 안내에 따라 헤드셋 앱을 업데이트하세요")},
			Buttons: []Button{{l.t("打开发布页", "Open release page", "配布ページを開く", "배포 페이지 열기"), GetHeadset, true}},
		}
	case align.UpdatePC:
		p := Page{
			Title: l.t("电脑应用需要更新", "PC app update required", "PC 版アプリの\n更新が必要", "PC 앱 업데이트 필요"),
			Lead:  l.t("当前版本过低，无法同步。", "This version is too old to sync.", "現在のバージョンが古いため同期できません。", "현재 버전이 낮아 동기화할 수 없습니다."),
		}
		if l.card {
			p.Do = []string{l.t("在电脑上更新 Overlap", "Update Overlap on the PC", "PC で Overlap を更新", "PC에서 Overlap을 업데이트하세요")}
		} else if all.Update.PC == "" {
			// A version that the app has found has its own button at the lower edge of the window.
			p.Buttons = []Button{{l.t("打开发布页", "Open release page", "配布ページを開く", "배포 페이지 열기"), GetHeadset, true}}
		}
		return p
	case align.Aligned:
		if v.Look.Ended == "off" {
			// Another look finds the same. Only a new measurement helps.
			calibrate = nil
		}
		p := Page{
			Synced: true, Title: l.t("已同步", "Synced", "同期済み", "동기화됨"), Lead: l.syncedLead(v),
			Buttons: append(pick(v.Refused, undo, calibrate), refuse...),
		}
		if v.From == "openhouse" && reportedStations(v) != v.Stations {
			p.Then = l.stationSources(v)
		}
		if p.Lead == "" && !v.Refused {
			p.Help = l.help(v)
		}
		return p
	case align.Holding:
		return Page{
			Title: inUse,
			Lead:  l.t("电脑暂未收到头显应用发来的位置，收到后自动继续。", "The headset app sends no positions. The sync resumes automatically.", "ヘッドセットのアプリから位置が届いていません。受信すると自動で再開します。", "헤드셋 앱에서 위치가 오지 않습니다. 받으면 자동으로 계속됩니다."),
		}
	case align.Relook:
		// The places from before the sleep are in use. There is nothing to do, but nobody has checked them yet.
		if v.Rough || !v.Head {
			return Page{Title: back.Title}
		}
		return Page{
			Title:   inUse,
			Lead:    l.t("可以继续使用，位置会自动核对。", "You can keep playing. The app checks positions automatically.", "このまま使用できます。位置は自動で確認します。", "계속 사용할 수 있습니다. 위치는 자동으로 확인합니다."),
			Buttons: calibrate,
		}
	case align.Which, align.StepFarther, align.CarryDevice:
		if v.Devices == 0 {
			if title, lead := l.absent(v); title != "" {
				return Page{Title: title, Lead: lead, Buttons: undo}
			}
			return Page{
				Title:   l.t("打开手柄或追踪器", "Turn on a controller or tracker", "コントローラーか\nトラッカーをオン", "컨트롤러 또는 트래커 켜기"),
				Lead:    l.t("还无法确定设备位置。请拿起手柄或戴好追踪器。", "The device position is not known yet. Hold a controller or wear a tracker.", "位置を確認できません。コントローラーを持つか、トラッカーを装着してください。", "아직 기기 위치를 알 수 없습니다. 컨트롤러를 들거나 트래커를 착용하세요."),
				Buttons: undo,
			}
		}
		worn := onlyTracker(v)
		p := Page{
			Title:   l.t("看着基站左右移动", "Move sideways", "ベースステーションを\n見ながら左右に移動", "베이스 스테이션을\n보며 좌우로 이동"),
			Lead:    l.t("请手持手柄。", "Look at a base station and hold a controller.", "コントローラーを手に持ってください。", "컨트롤러를 손에 드세요."),
			Buttons: undo,
		}
		switch {
		case v.Say == align.StepFarther:
			p.Lead = l.t("请加大移动幅度。", "Look at a base station and move farther to the side.", "もっと大きく左右に動いてください。", "좌우로 더 크게 움직이세요.")
		case v.Say == align.CarryDevice && worn:
			p.Lead = l.t("请佩戴追踪器，再移动一次。", "Wear the tracker, look at a base station and move again.", "トラッカーを装着して、もう一度動いてください。", "트래커를 착용한 후 다시 움직이세요.")
		case v.Say == align.CarryDevice:
			p.Lead = l.t("请手持手柄，再移动一次。", "Hold the controller, look at a base station and move again.", "コントローラーを持って、もう一度動いてください。", "컨트롤러를 손에 들고 다시 움직이세요.")
		case worn:
			p.Lead = l.t("请佩戴追踪器。", "Look at a base station and wear a tracker.", "トラッカーを装着してください。", "트래커를 착용하세요.")
		}
		return p
	case align.Joining:
		if v.Matching {
			return l.checking()
		}
	case align.Look:
		switch {
		case v.Refused:
			return l.remeasure(v, l.t("需要重新测量", "New measurement required", "再測定が必要", "다시 측정 필요"), l.unplaced(), undo)
		case v.LowAccuracy:
			return l.imprecise(v)
		case v.FailedAgain:
			return l.disputed(v)
		case v.FailedChecks:
			return l.remeasure(v, l.mismatch(), l.t("头显的测量结果与 SteamVR 不一致。", "The measurement does not match the positions in SteamVR.", "ヘッドセットの測定結果が SteamVR の位置と一致しません。", "헤드셋의 측정 결과가 SteamVR의 위치와 다릅니다."), nil)
		case n >= enough:
			return l.checking()
		}
		return l.measure(v)
	case align.Looking:
		return Page{
			Title: l.t("正在测量基站", "Measuring base stations", "ベースステーションを\n測定中", "베이스 스테이션 측정 중"),
			Lead:  l.t("请按头显中的提示操作。", "Follow the instructions on the headset.", "ヘッドセットの指示に従ってください。", "헤드셋의 안내를 따르세요."),
		}
	case align.Slept:
		// The headset may have slept or found its place anew. Often its app needs no new measurement.
		p := Page{
			Title: back.Title,
			Place: App, Do: []string{l.open(), restore},
			Then: l.t("如果未恢复，请选择“重新测量”。", "If positions are not restored, select Measure again.", "復元されない場合は、「再測定」を選んでください。", "복원되지 않으면 “다시 측정”을 선택하세요."),
		}
		if back.Where != "" {
			p.Place, p.Where, p.Do = back.Place, back.Where, back.Do // its app is open, and searches
		} else if l.card {
			p.Place, p.Do = "", append(l.leave(v, false), l.openThere(), restore)
		}
		return p
	case align.Asleep:
		p := Page{
			Title: l.t("头显已休眠", "Headset asleep", "ヘッドセットは\nスリープ中", "헤드셋 절전 중"),
			Lead:  l.t("戴上头显后自动继续。", "The sync resumes when you put on the headset.", "装着すると自動で再開します。", "헤드셋을 쓰면 자동으로 계속됩니다."),
		}
		if v.Hold.On {
			p.Lead = l.t("仍沿用原位置。", "The previous positions are still in use.", "前回の位置を引き続き使用しています。", "이전 위치를 계속 사용 중입니다.")
		}
		return p
	case align.Moved:
		return l.remeasure(v, l.mismatch(), l.t("如果移动过基站，请重新测量。", "If you moved a base station, measure again.", "ベースステーションを移動した場合は、再測定してください。", "베이스 스테이션을 옮겼다면 다시 측정하세요."), nil)
	case align.Turn:
		return Page{Title: syncing, Place: Worn, Do: []string{l.t("缓慢左右转头", "Slowly turn your head left and right", "頭をゆっくり左右に動かす", "고개를 천천히 좌우로 돌리세요")}}
	case align.Rough:
		return Page{
			Title: l.t("头部运动不一致", "Head motion\ndoes not match", "頭の動きが\n一致しません", "머리 움직임 불일치"),
			Lead:  l.t("请确认 SteamVR 连接的是 %s。", "Make sure that SteamVR is connected to the %s.", "SteamVR が %s に接続しているか確認してください。", "SteamVR이 %s에 연결되어 있는지 확인하세요.", l.model(v)),
		}
	case align.NoHeadset:
		if all.HeadsetBusy {
			// It serves one PC at a time. An address leads to another headset.
			return Page{
				Title:   l.t("头显已连接\n另一台电脑", "Headset in use\nby another PC", "ヘッドセットは\n別の PC に接続中", "헤드셋이 다른 PC에\n연결됨"),
				Lead:    l.t("退出那台电脑上的 Overlap，这里会自动连接。", "Quit Overlap on that PC. This one then connects by itself.", "その PC で Overlap を終了すると、自動で接続します。", "그 PC에서 Overlap을 종료하면 자동으로 연결됩니다."),
				Buttons: connect,
			}
		}
		// Another network is still possible, so the page does not say that somebody has closed the app. The system of the
		// headset ends it with its window.
		if v.Head {
			then := "" // on the card there is no room for it, and no way to enter an address
			if !l.card {
				then = l.t("已保存的测量会保留。", "Saved measurements stay.", "保存済みの測定は残ります。", "저장된 측정은 유지됩니다.") +
					pick(l.Dense(), "\n", " ") + l.t("如果仍未连接，请检查网络或输入头显地址。", "If it still does not connect, check the network or enter the address.", "接続されない場合は、ネットワークを確認してください。", "계속 연결되지 않으면 네트워크를 확인하거나 주소를 입력하세요.")
			}
			return Page{
				Title:   l.t("头显中的 Overlap\n未连接", "Headset app\nnot connected", "ヘッドセットの\nOverlap が未接続", "헤드셋의 Overlap이\n연결되지 않음"),
				Lead:    l.t("头显正在串流，但其中的 Overlap 可能没有运行。", "The headset is streaming, but Overlap may not be running on it.", "ストリーミング中ですが、Overlap が起動していない可能性があります。", "스트리밍 중이지만 Overlap이 실행되지 않았을 수 있습니다."),
				Do:      append(l.inVR(v), l.t("在头显中打开 Overlap，并保持窗口打开", "Open Overlap on the headset and keep its window open", "ヘッドセットで Overlap を開き、ウィンドウを閉じない", "헤드셋에서 Overlap을 열고 창을 닫지 마세요")),
				Then:    then,
				Buttons: connect,
			}
		}
		return Page{
			Title:   l.t("连接头显", "Connect headset", "ヘッドセットに接続", "헤드셋 연결"),
			Lead:    l.t("请将头显和电脑连接到同一网络。", "Connect the headset and this PC to the same network.", "PC と同じネットワークに接続してください。", "헤드셋과 PC를 같은 네트워크에 연결하세요."),
			Do:      append(l.inVR(v), l.openThere()),
			Then:    l.t("如果未自动连接，请输入头显地址。", "If it does not connect, enter the address of the headset.", "接続されない場合は、アドレスを入力してください。", "자동으로 연결되지 않으면 헤드셋 주소를 입력하세요."),
			Buttons: connect,
		}
	case align.Allow:
		p := Page{
			Title: l.t("允许连接", "Allow the connection", "接続を許可", "연결 허용"), Place: App,
			Do: []string{l.t("选择“允许”", "Select Allow", "「許可」を選択", "“허용”을 선택하세요")},
		}
		if v.Pairing != nil {
			p.Code = v.Pairing.Code
			p.Do = append([]string{l.t("确认头显中显示相同的数字", "Make sure that the headset shows the same number", "ヘッドセットの番号が同じか確認", "헤드셋에 같은 번호가 표시되는지 확인하세요")}, p.Do...)
		}
		if l.card {
			p.Place, p.Do = "", append(l.leave(v, false), l.t("在头显应用中核对数字，选择“允许”", "Compare the number in the headset app and select Allow", "ヘッドセットのアプリで番号を確認し「許可」を選択", "헤드셋 앱에서 번호를 확인하고 “허용”을 선택하세요"))
		}
		return p
	case align.Denied:
		return Page{
			Title:   l.t("连接被拒绝", "Connection denied", "接続が\n拒否されました", "연결이 거부됨"),
			Lead:    l.t("请让头显应用保持可见，再重新请求。两端数字相同时，选择“允许”。", "Keep the headset app visible and request again. If both numbers match, select Allow.", "ヘッドセットのアプリを表示したまま再要求し、番号が同じなら「許可」を選んでください。", "헤드셋 앱을 열어 둔 채 다시 요청하고, 번호가 같으면 “허용”을 선택하세요."),
			Buttons: []Button{{l.t("重新请求", "Request again", "再要求", "다시 요청"), Again, true}},
		}
	case align.NoSteamVR:
		switch {
		case s.Running:
			return Page{
				Title: l.t("正在连接 SteamVR", "Connecting to SteamVR", "SteamVR に接続中", "SteamVR 연결 중"),
				Lead:  l.t("如果长时间未连接，请在 SteamVR 加载项中启用 overlap。", "If this takes too long, turn on overlap in the SteamVR add-ons.", "長くかかる場合は、SteamVR のアドオンで overlap を有効にしてください。", "오래 걸리면 SteamVR 추가 기능에서 overlap을 켜세요."),
			}
		case n < enough && !v.ChangedRoom:
			return l.measure(v)
		}
		p := Page{
			Title:   l.t("SteamVR 未运行", "SteamVR is not running", "SteamVR が\n起動していません", "SteamVR이 실행 중이 아님"),
			Lead:    l.t("请串流到 SteamVR，再看向基站。", "Stream to SteamVR, then look at a base station.", "SteamVR へストリーミングし、ベースステーションを見てください。", "SteamVR로 스트리밍한 다음 베이스 스테이션을 바라보세요."),
			Buttons: []Button{start},
		}
		if v.Located {
			p.Lead = l.t("请串流到 SteamVR。", "Stream to SteamVR.", "SteamVR へストリーミングしてください。", "SteamVR로 스트리밍하세요.")
		}
		return p
	case align.Paused:
		return Page{
			Title: StreamPaused(l.Lang),
			Lead:  l.t("关闭彩色透视或返回串流画面后，会自动恢复。", "Syncing resumes when you close passthrough or return to the stream.", "パススルーを閉じるか、ストリーミング画面に戻ると、自動で再開します。", "패스스루를 닫거나 스트리밍 화면으로 돌아가면 자동으로 다시 시작됩니다."),
		}
	case align.NoHead:
		switch {
		case v.Head:
			return Page{Title: streaming, Lead: l.t("头部追踪不连贯，请检查 SteamVR 串流。", "Head tracking is intermittent. Check the SteamVR stream.", "頭の追跡が途切れています。SteamVR のストリーミングを確認してください。", "머리 추적이 끊깁니다. SteamVR 스트리밍을 확인하세요.")}
		case v.Linked && !v.Hold.On && n < enough && !v.ChangedRoom:
			return l.measure(v)
		case l.card:
			// This is seen in SteamVR, so the stream is on.
			return Page{
				Title: l.t("等待头显", "Waiting for the headset", "ヘッドセット\n待機中", "헤드셋 대기 중"),
				Lead:  l.t("暂未收到头显位置。如果一直未恢复，请重新串流到 SteamVR。", "No headset position yet. If this does not change, stream to SteamVR again.", "位置を受信していません。続く場合は、SteamVR に再接続してください。", "헤드셋 위치가 아직 없습니다. 계속되면 SteamVR로 다시 스트리밍하세요."),
			}
		case !v.Linked || v.Hold.On || v.Away:
			// SteamVR cannot tell a headset on the table from a stream that has ended.
			return Page{
				Title: l.t("等待头显", "Waiting for the headset", "ヘッドセット\n待機中", "헤드셋 대기 중"),
				Lead:  l.t("请戴上头显。如果已断开，请重新串流到 SteamVR。", "Put on the headset. If it is disconnected, stream to SteamVR again.", "装着してください。切断された場合は、SteamVR へのストリーミングを再開してください。", "헤드셋을 쓰세요. 연결이 끊겼다면 SteamVR로 다시 스트리밍하세요."),
			}
		}
		p := Page{
			Title: l.t("串流到 SteamVR", "Stream to SteamVR", "SteamVR へ\nストリーミング", "SteamVR로 스트리밍"),
			Lead:  l.t("请在头显中开始串流，再看向基站。", "Start the stream in the headset, then look at a base station.", "ヘッドセットでストリーミングを開始し、ベースステーションを見てください。", "헤드셋에서 스트리밍을 시작한 다음 베이스 스테이션을 바라보세요."),
		}
		if v.Located {
			p.Lead = l.t("请在头显中开始串流。", "Start the stream in the headset.", "ヘッドセットでストリーミングを開始してください。", "헤드셋에서 스트리밍을 시작하세요.")
		}
		if s.Follows {
			p.Then = l.t("以后，本应用随 SteamVR 自动启动。", "From now on, this app starts together with SteamVR.", "次回から、このアプリは SteamVR と同時に起動します。", "다음부터 이 앱은 SteamVR과 함께 시작됩니다.")
		}
		return p
	case align.Glance:
		return Page{
			Title: l.t("精度较低", "Low accuracy", "精度が低めです", "정확도 낮음"),
			Place: Worn, Do: []string{lookAt}, Buttons: calibrate,
			Then: pick(l.card, l.t("如果精度未提高，请退出 SteamVR 串流后重新测量。", "If accuracy does not improve, stop the SteamVR stream and measure again.", "改善しない場合は、SteamVR のストリーミングを終了して再測定してください。", "나아지지 않으면 SteamVR 스트리밍을 종료하고 다시 측정하세요."), l.t("如果精度未提高，请在头显应用中重新测量。", "If accuracy does not improve, measure again in the headset app.", "改善しない場合は、ヘッドセットのアプリで再測定してください。", "나아지지 않으면 헤드셋 앱에서 다시 측정하세요.")),
		}
	case align.Remeasure:
		return l.remeasure(v, l.t("精度较低", "Low accuracy", "精度が低めです", "정확도 낮음"),
			l.t("可以继续使用。如有偏差，请重新测量。", "You can keep playing. If positions are off, measure again.", "このまま使用できます。ずれる場合は再測定してください。", "계속 사용할 수 있습니다. 어긋나면 다시 측정하세요."), nil)
	case align.Second, align.Early, align.StationWait:
		p := Page{Title: l.t("等待基站定位", "Locating\nbase stations", "ベースステーションの\n位置を確定中", "베이스 스테이션 위치 확정 중")}
		switch {
		case v.Say == align.Second:
			p.Title, p.Lead = l.oneStation()
		case v.Say == align.Early:
			p.Place, p.Do = Worn, []string{l.waist(v)}
			p.Lead = l.t("OpenHouse 正在定位基站，完成后自动继续。", "OpenHouse is locating them. The sync continues automatically.", "OpenHouse が位置を確定中です。完了すると自動で続行します。", "OpenHouse가 위치를 확정 중입니다. 끝나면 자동으로 계속됩니다.")
			if v.SurveyDelayed {
				p.Then = l.t("如果长时间未完成，请确认基站已开机，且没有被挡住。", "If this takes too long, make sure that each base station is on and has a clear view.", "時間がかかる場合は、ベースステーションの電源と周囲を確認してください。", "오래 걸리면 베이스 스테이션이 켜져 있고 가려지지 않았는지 확인하세요.")
			}
		case v.Matching && v.Stations < n:
			// Another look changes nothing: SteamVR does not have all that the headset has measured.
			p.Title = l.t("仅检测到 %d 座基站", "Only %d base\nstations detected", "ベースステーションが\n%d 台だけです", "베이스 스테이션 %d대만 감지됨", v.Stations)
			p.Lead = l.others()
		case v.Matching:
			// It takes longer than usual. Only OpenHouse can still move a station.
			p.Title, p.Place = l.checking().Title, Worn
			p.Do = []string{l.t("依次看向各座基站", "Look at each base station in turn", "各ベースステーションを順に見る", "각 베이스 스테이션을 차례로 바라보세요")}
			if v.From == "openhouse" {
				p.Do[0] = l.t("将手柄或追踪器保持在腰部高度，依次看向各座基站", "Hold a controller or tracker at waist height and look at each base station in turn", "コントローラーかトラッカーを腰の高さで持ち、各ベースステーションを順に見る", "컨트롤러나 트래커를 허리 높이로 들고 각 베이스 스테이션을 차례로 바라보세요")
			}
		default:
			p.Lead = l.t("基站位置还不稳定，稳定后自动继续。", "Base station positions are not stable yet. The sync continues automatically.", "ベースステーションの位置がまだ安定していません。安定すると自動で続行します。", "베이스 스테이션 위치가 아직 안정되지 않았습니다. 안정되면 자동으로 계속됩니다.")
		}
		return p
	case align.NoStations:
		if all.StationPower.State == "waking" {
			// They answer after some seconds. Until then nothing is wrong with their power.
			return Page{
				Title: l.t("正在唤醒基站", "Waking base stations", "ベースステーション\n起動中", "베이스 스테이션 켜는 중"),
				Lead:  l.t("通常需要十几秒。", "This usually takes 10 to 20 seconds.", "通常 10～20 秒かかります。", "보통 10~20초 걸립니다."),
			}
		}
		p := Page{
			Title: l.t("未检测到基站", "No base stations detected", "ベースステーション\n未検出", "베이스 스테이션 감지 안 됨"),
			Do:    []string{l.t("确认基站、手柄和追踪器已开机", "Make sure that the base stations, controllers and trackers are on", "ベースステーションとデバイスの電源を確認", "베이스 스테이션, 컨트롤러, 트래커의 전원을 확인하세요")},
		}
		if v.Stations == 1 {
			p.Title, p.Lead = l.oneStation()
			if v.Devices > 0 {
				p.Do = nil
			}
		}
		if n < enough {
			need := l.t("同步至少需要两座基站。", "Syncing requires at least two base stations.", "同期には 2 台以上必要です。", "동기화하려면 베이스 스테이션이 두 대 이상 필요합니다.")
			// The headset looks for itself. It does not need the list of SteamVR for that.
			if v.Linked && !v.ChangedRoom {
				p.Then = l.t("也可以先在头显应用中测量基站。", "You can still measure in the headset app.", "先にヘッドセットで測定することもできます。", "헤드셋 앱에서 먼저 측정할 수도 있습니다.")
			}
			if p.Lead == "" {
				p.Lead = need
			} else {
				gap := " "
				if l.Dense() {
					gap = ""
				}
				p.Then = strings.TrimSpace(need + gap + p.Then)
			}
		} else if v.Stations == 0 {
			// The headset shows them, so the page must tell who misses them.
			p.Lead = l.t("SteamVR 未检测到已测量的基站。", "SteamVR cannot see the base stations that you measured.", "測定したベースステーションを SteamVR で検出できません。", "측정한 베이스 스테이션을 SteamVR이 찾지 못합니다.")
		}
		return p
	case align.Other:
		return Page{
			Title: l.t("同步已暂停", "Sync paused", "同期を一時停止中", "동기화 일시 중지됨"),
			Lead:  l.t("LHSync 正在同步，请退出 LHSync。", "LHSync is syncing. Quit LHSync to continue.", "LHSync が同期中です。LHSync を終了してください。", "LHSync가 동기화 중입니다. LHSync를 종료하세요."),
		}
	case align.Conflict:
		if slices.ContainsFunc(list(s.Waiting), func(x string) bool { return strings.Contains(v.Rival, x) }) {
			return l.restart(l.waiting())
		}
		return Page{
			Title:   l.t("检测到冲突", "Conflict detected", "競合を検出", "충돌 감지"),
			Lead:    l.t("其他校准软件也在调整设备位置，本应用已暂停。", "Other calibration software is running. This app is paused.", "ほかの位置合わせソフトが動作中のため、一時停止しています。", "다른 보정 소프트웨어가 실행 중이라 일시 중지했습니다."),
			Buttons: []Button{{l.turnOff(), StopRival, true}},
		}
	}
	// Joining, and what a later version may add: there is nothing to do but wait.
	return Page{Title: syncing}
}

// mismatch is the one name for a measurement that does not fit the stations of SteamVR.
func (l Lang) mismatch() string {
	return l.t("基站位置不一致", "Base stations\ndo not match", "ベースステーションの\n位置が不一致", "베이스 스테이션 위치 불일치")
}

// disputed: two measurements agree with each other, so a third one cannot help. A driver of Valve never locates a station
// anew for a controller, and there is nothing that the user can do about its list.
func (l Lang) disputed(v align.View) Page {
	who := "SteamVR"
	if v.From == "openhouse" {
		who = "OpenHouse"
	}
	return Page{
		Title:   l.mismatch(),
		Lead:    l.t("重测后仍与 %s 不一致，无法同步。请提交反馈。", "After a new measurement, %s still has other positions. Cannot sync. Send feedback.", "再測定後も %s と一致せず、同期できません。フィードバックを送信してください。", "다시 측정해도 %s 위치와 달라 동기화할 수 없습니다. 피드백을 보내 주세요.", who),
		Buttons: []Button{{l.t("反馈", "Feedback", "フィードバック", "피드백"), Feedback, true}},
	}
}

// waist: OpenHouse checks the height with every controller that is tracked, and with a tracker only without them.
func (l Lang) waist(v align.View) string {
	if onlyTracker(v) {
		return l.t("将一个追踪器举到腰部高度", "Hold one tracker at waist height", "トラッカーを 1 台、腰の高さで持つ", "트래커 하나를 허리 높이로 드세요")
	}
	return l.t("将使用中的手柄都放在腰部高度", "Hold all controllers in use at waist height", "使用中のコントローラーをすべて腰の高さで持つ", "사용 중인 컨트롤러를 모두 허리 높이로 드세요")
}

func (l Lang) checking() Page {
	return Page{
		Title: l.t("正在核对基站位置", "Checking\nbase stations", "ベースステーションの\n位置を確認中", "베이스 스테이션 위치 확인 중"),
		Lead:  l.t("通常需要十几秒。", "This usually takes 10 to 20 seconds.", "通常 10～20 秒かかります。", "보통 10~20초 걸립니다."),
	}
}

func pick[T any](first bool, a, b T) T {
	if first {
		return a
	}
	return b
}

func (l Lang) openThere() string {
	return l.t("在头显中打开 Overlap", "Open Overlap on the headset", "ヘッドセットで Overlap を開く", "헤드셋에서 Overlap을 여세요")
}

func (l Lang) open() string {
	return l.t("打开 Overlap", "Open Overlap", "Overlap を開く", "Overlap을 여세요")
}

// inVR: on the card this step comes first, for the window there is nothing to leave.
func (l voice) inVR(v align.View) []string {
	if !l.card {
		return nil
	}
	return l.leave(v, false)
}

// leave comes before a step in the headset app, which nobody can see in SteamVR. Who reads the card is there. For the
// window it is only known that SteamVR has the head. [again]: the user can also go on without that step.
func (l voice) leave(v align.View, again bool) []string {
	switch {
	case !l.card && !v.Head:
		return nil
	case again:
		return []string{l.t("如需重测，先退出 SteamVR 串流", "To measure again, first stop the SteamVR stream", "再測定する場合は、先にストリーミングを終了", "다시 측정하려면 먼저 SteamVR 스트리밍을 종료하세요")}
	case l.card:
		return []string{l.t("退出 SteamVR 串流", "Stop the SteamVR stream", "ストリーミングを終了", "SteamVR 스트리밍을 종료하세요")}
	}
	return []string{l.t("如果已进入 SteamVR，先退出 SteamVR 串流", "If you are in SteamVR, stop the SteamVR stream first", "SteamVR に入っている場合は、先にストリーミングを終了", "SteamVR에 들어가 있다면 먼저 SteamVR 스트리밍을 종료하세요")}
}

// off: the driver is there, but switched off. After a crash SteamVR does that itself. Nothing here knows why it has crashed,
// so the page does not guess.
func (l voice) off(s engine.Setup) Page {
	p := Page{
		Title: l.t("Overlap 驱动已停用", "Overlap driver\nis turned off", "Overlap の\nドライバーが無効", "Overlap 드라이버\n꺼짐"),
		Lead:  l.t("已在 SteamVR 的加载项中停用，无法同步。", "It is off in the SteamVR add-ons and cannot sync.", "このままでは同期できません。", "SteamVR 추가 기능에서 꺼져 있어 동기화할 수 없습니다."),
	}
	if s.Blocked {
		p.Title = l.t("SteamVR\n上次异常退出", "SteamVR ended\nunexpectedly", "SteamVR が前回\n異常終了", "지난번 SteamVR\n비정상 종료됨")
		p.Lead = l.t("SteamVR 因此停用了加载项，包括 Overlap 的驱动。", "It turned off its add-ons, including the Overlap driver.", "アドオンが無効になりました。", "그래서 Overlap 드라이버를 포함한 추가 기능이 꺼졌습니다.")
	}
	var rest []string
	if s.HeadsetBlocked != "" {
		rest = append(rest, l.t("%s 会一起启用。", "%s will be turned on too.", "%s も有効になります。", "%s도 함께 켜집니다.", streamer(s.HeadsetBlocked)))
	}
	if x := s.StillBlocked; x != "" && !l.card { // the desk is the place for that
		rest = append(rest, l.t("其他加载项仍停用：%s", "Other add-ons stay off: %s", "ほかのアドオンは無効のまま：%s", "다른 추가 기능은 계속 꺼짐: %s", l.several(x, 2)))
	}
	return l.turnOn(s, p, strings.Join(rest, "\n"))
}

// headsetOff: Overlap is on, but SteamVR does not load the driver that brings the headset.
func (l Lang) headsetOff(s engine.Setup) Page {
	name := streamer(s.HeadsetBlocked + s.HeadsetDisabled)
	p := Page{Title: l.t("%s\n已停用", "%s\nis turned off", "%s が\n無効", "%s\n꺼짐", name)}
	if s.HeadsetBlocked != "" {
		p.Lead = l.t("SteamVR 上次异常退出后停用了它的驱动。", "SteamVR ended unexpectedly and turned off its driver.", "ドライバーが無効になりました。", "SteamVR이 비정상 종료된 후 드라이버가 꺼졌습니다.")
		return l.turnOn(s, p, "")
	}
	use := l.t("启用 %s", "Turn on %s", "%s を有効にする", "%s 켜기", name)
	if s.HeadsetChoices != "" {
		p.Title = l.t("头显驱动已停用", "Headset driver off", "ヘッドセットの\nドライバーが無効", "헤드셋 드라이버\n꺼짐")
		p.Lead = l.t("SteamVR 上次异常退出后停用了：%s", "SteamVR turned off: %s", "無効：%s", "SteamVR이 비정상 종료된 후 꺼진 항목: %s", l.several(s.HeadsetChoices, 3))
		use = l.t("启用正在使用的一个", "Turn on the one that you use", "使用するものを有効にする", "사용하는 항목을 켜세요")
	} else {
		p.Lead = l.t("已在 SteamVR 的加载项中停用。如需使用，请启用。", "It is off in SteamVR. Turn it on if you use it.", "SteamVR のアドオンで無効です。使用する場合は有効にしてください。", "SteamVR 추가 기능에서 꺼져 있습니다. 사용하려면 켜세요.")
	}
	p.Place, p.Do = PC, []string{
		l.t("打开 SteamVR 的“设置”", "Open the SteamVR settings", "SteamVR の設定を開く", "SteamVR 설정을 여세요"),
		l.t("进入“启动/关闭”，选择“管理加载项”", "Select Startup / Shutdown, then Manage Add-ons", "「アドオンの管理」を開く", "추가 기능 관리를 여세요"),
		use,
		l.t("重新启动 SteamVR", "Start SteamVR again", "SteamVR をもう一度起動する", "SteamVR을 다시 시작하세요"),
	}
	return p
}

// streamer is the name that users know of the app that brings the headset into SteamVR.
func streamer(driver string) string { return cmp.Or(setup.Streamer(driver), driver) }

// several has the names of some drivers. A long list ends with their number.
func (l Lang) several(names string, most int) string {
	all := list(names)
	for i, x := range all {
		all[i] = strings.ReplaceAll(streamer(x), " ", "\u00a0") // a name stays on one line
	}
	and := pick(l.Dense(), "、", ", ")
	if len(all) > most {
		return l.t("%s 等 %d 个", "%s and more, %d in all", "%s など %d 件", "%s 등 %d개", strings.Join(all[:most], and), len(all))
	}
	return strings.Join(all, and)
}

// turnOn has the way back for a driver that is switched off. That works only after SteamVR has ended: it writes its settings
// then. rest is what else the button does and does not.
func (l Lang) turnOn(s engine.Setup, p Page, rest string) Page {
	gap := pick(l.Dense(), "\n", " ")
	p.Then = rest
	switch {
	case !s.Running:
		p.Lead += gap + l.t("启用后，请重新启动 SteamVR。", "Turn on the driver, then start SteamVR again.", "ドライバーを有効化してから、SteamVR を再起動してください。", "드라이버를 켠 다음 SteamVR을 다시 시작하세요.")
		p.Buttons = []Button{{l.t("启用驱动", "Turn on driver", "ドライバーを有効化", "드라이버 켜기"), Install, true}}
	case s.Hidden:
		p.Lead += gap + l.t("请先结束 SteamVR，再启用驱动。", "End SteamVR, then turn on the driver.", "SteamVR を終了してから、ドライバーを有効化してください。", "SteamVR을 종료한 다음 드라이버를 켜세요.")
		p.Buttons = []Button{{l.t("结束 SteamVR", "End SteamVR", "SteamVR を終了", "SteamVR 종료"), EndSteamVR, true}}
	default:
		p.Place, p.Do = PC, []string{
			l.t("退出 SteamVR", "Quit SteamVR", "SteamVR を終了する", "SteamVR을 종료하세요"),
			l.t("在 Overlap 中启用驱动", "Turn on the driver in Overlap", "Overlap でドライバーを有効化", "Overlap에서 드라이버를 켜세요"),
			l.t("重新启动 SteamVR", "Start SteamVR again", "SteamVR をもう一度起動する", "SteamVR을 다시 시작하세요"),
		}
	}
	return p
}

func (l Lang) restart(why string) Page {
	return Page{Title: l.t("需要重启 SteamVR", "SteamVR restart required", "SteamVR の\n再起動が必要", "SteamVR 다시 시작 필요"), Lead: why}
}

// measure is the first measurement. The stations come before the stream: a streaming app would take the headset away
// from the one that looks for them.
func (l voice) measure(v align.View) Page {
	// The button there is another one after an interruption, so this names none.
	p := Page{
		Title: l.t("测量基站", "Measure base stations", "ベースステーションを\n測定", "베이스 스테이션 측정"),
		Do:    []string{l.t("在头显应用中测量基站", "Measure the base stations in the headset app", "ヘッドセットのアプリで測定", "헤드셋 앱에서 베이스 스테이션을 측정하세요")},
		Then:  l.t("测完后，请按头显提示串流到 SteamVR。", "After the measurement, follow the headset and stream to SteamVR.", "測定後、SteamVR へストリーミングしてください。", "측정이 끝나면 헤드셋 안내에 따라 SteamVR로 스트리밍하세요."),
	}
	p.Do = append(l.leave(v, false), p.Do...)
	return p
}

// help is for small errors that the app cannot see.
func (l voice) help(v align.View) *Help {
	look := l.t("戴上头显，看向任意一座基站", "Put on the headset and look at any base station", "ヘッドセットを装着し、いずれかのベースステーションを見る", "헤드셋을 쓰고 베이스 스테이션 한 대를 바라보세요")
	if l.card {
		look = l.lookAt(v, engine.NoWay)
	}
	if v.CanLook {
		look = l.t("选择“校准”，再看向任意一座基站", "Select Calibrate, then look at any base station", "「位置合わせ」を選び、いずれかのベースステーションを見る", "“보정”을 선택한 후 베이스 스테이션 한 대를 바라보세요")
	}
	off := l.t("如果仍有偏差，请在头显应用中重新测量", "If they stay off, measure again in the headset app", "まだずれている場合は、ヘッドセットで再測定", "그래도 어긋나면 헤드셋 앱에서 다시 측정하세요")
	if l.card || v.Head {
		off = l.t("如果仍有偏差，退出 SteamVR 串流后重新测量", "If they stay off, stop the SteamVR stream and measure again", "まだずれている場合は、SteamVR のストリーミングを終了して再測定", "그래도 어긋나면 SteamVR 스트리밍을 종료하고 다시 측정하세요")
	}
	return &Help{
		Text: l.t("位置有偏差？", "Positions slightly off?", "位置がずれていますか？", "위치가 어긋나나요?"),
		Do:   []string{look, off},
	}
}

func (l voice) remeasure(v align.View, title, why string, more []Button) Page {
	// The first step is outside the headset app, so no place stands over them.
	p := Page{Title: title, Lead: why, Buttons: more, Do: []string{l.t("在头显应用中选择“重新测量”", "Select Measure again in the headset app", "ヘッドセットで「再測定」を選択", "헤드셋 앱에서 “다시 측정”을 선택하세요")}}
	p.Do = append(l.leave(v, v.Say == align.Remeasure), p.Do...)
	return p
}

func (l Lang) unplaced() string {
	return l.t("用这次测量无法确定设备位置。", "The devices cannot be placed with this measurement.", "今回の測定ではデバイスの位置を特定できません。", "이번 측정으로는 기기 위치를 정할 수 없습니다.")
}

// imprecise: the same measurement again would fail again, so the page tells what has to be different. "Low accuracy" is for
// places that can be used.
func (l voice) imprecise(v align.View) Page {
	title := l.t("测量精度不足", "Accuracy too low", "測定精度が不足", "측정 정확도 부족")
	if v.FailedAgain {
		return Page{
			Title:   title,
			Lead:    l.t("重测后仍无法确定设备位置。请提交反馈。", "The devices still cannot be placed after a new measurement. Send feedback.", "再測定後もデバイスの位置を特定できません。フィードバックを送信してください。", "다시 측정해도 기기 위치를 정할 수 없습니다. 피드백을 보내 주세요."),
			Buttons: []Button{{l.t("反馈", "Feedback", "フィードバック", "피드백"), Feedback, true}},
		}
	}
	p := l.remeasure(v, title, l.unplaced(), nil)
	p.Do = append(p.Do, l.t("测量时，左右移动至少一步", "While you measure, move at least one step sideways", "測定中、左右に一歩以上移動", "측정할 때 좌우로 한 걸음 이상 이동하세요"))
	return p
}

// absent is for controllers and trackers that SteamVR knows, but that have no position now. SteamVR tells if they are
// connected. A position that only got old proves neither. Without a record of a device it is empty.
func (l Lang) absent(v align.View) (title, lead string) {
	known, on, off := 0, 0, 0
	for _, t := range v.Things {
		if t.Kind == "station" {
			continue
		}
		if known++; t.Connected != nil {
			if *t.Connected {
				on++
			} else {
				off++
			}
		}
	}
	switch {
	case known > 0 && off == known:
		return l.t("设备未连接", "Devices disconnected", "デバイス未接続", "기기 연결 안 됨"),
			l.t("手柄和追踪器未连接，请检查电源和接收器。", "No controller or tracker is connected. Check the power and the receivers.", "デバイス未接続です。電源とレシーバーを確認してください。", "연결된 컨트롤러나 트래커가 없습니다. 전원과 수신기를 확인하세요.")
	case v.StaleDevices > 0:
		return l.t("位置未更新", "No recent position", "最新の位置なし", "최근 위치 없음"),
			l.t("手柄或追踪器的位置未更新，请确认已开机，且没有被挡住。", "No recent device positions. Check the power and the line of sight.", "デバイスの位置が更新されていません。電源と障害物を確認してください。", "기기의 최근 위치가 없습니다. 전원과 가려짐을 확인하세요.")
	case on > 0:
		return l.t("丢失追踪", "Tracking lost", "追跡なし", "추적 끊김"),
			l.t("已连接但没有位置。请让基站照到手柄或追踪器。", "Devices are connected but not tracked. Keep them in view of the base stations.", "接続済みですが、位置がありません。ベースステーションから見える場所に置いてください。", "연결되어 있지만 위치가 없습니다. 베이스 스테이션에서 보이는 곳에 두세요.")
	}
	return "", ""
}

// syncedLead has something to tell only if the last deed changed nothing or if there is nothing to see.
func (l voice) syncedLead(v align.View) string {
	for _, t := range v.Things {
		if !t.Misplaced {
			continue
		}
		// The picture has the same name for it.
		if name := l.names(v)[t.ID].Name; name != "" {
			return l.t("可以继续使用，但%s 附近的设备可能有偏差。如果移动过它，请重新测量。", "You can keep playing, but devices near %s may be off. If you moved it, measure again.", "%s の近くでずれる場合があります。ステーションを動かした場合は再測定してください。", "계속 사용할 수 있지만 %s 근처 기기가 어긋날 수 있습니다. 스테이션을 옮겼다면 다시 측정하세요.", name)
		}
	}
	switch {
	case v.Look.Ended == "none":
		if !v.CanLook {
			return l.t("头显没看到基站，请看向基站。", "No base station in view. Look at one.", "ベースステーションが見つかりませんでした。ベースステーションを見てください。", "헤드셋이 베이스 스테이션을 보지 못했습니다. 베이스 스테이션을 바라보세요.")
		}
		return l.t("头显没看到基站。请看向基站，再次选择“校准”。", "No base station in view. Look at one and select Calibrate again.", "見つかりませんでした。ベースステーションを見て、もう一度「位置合わせ」を選んでください。", "헤드셋이 베이스 스테이션을 보지 못했습니다. 바라보면서 “보정”을 다시 선택하세요.")
	case v.Look.Ended == "off" && l.card:
		return l.t("基站位置不一致。请退出 SteamVR 串流后重新测量。", "Base stations do not match. Stop the SteamVR stream and measure again.", "位置が一致しません。SteamVR のストリーミングを終了して再測定してください。", "베이스 스테이션 위치가 맞지 않습니다. SteamVR 스트리밍을 종료하고 다시 측정하세요.")
	case v.Look.Ended == "off":
		return l.t("校准未完成：基站位置不一致。请在头显应用中重新测量。", "Base stations do not match. Measure again in the headset app.", "位置が一致しません。ヘッドセットのアプリで再測定してください。", "베이스 스테이션 위치가 맞지 않습니다. 헤드셋 앱에서 다시 측정하세요.")
	case v.Devices == 0:
		if title, lead := l.absent(v); title != "" {
			return lead
		}
		return l.t("未检测到手柄或追踪器，请检查电源。", "No controller or tracker detected. Make sure that they are on.", "デバイスが検出されていません。電源を確認してください。", "컨트롤러나 트래커가 감지되지 않았습니다. 전원을 확인하세요.")
	case v.Doubtful && v.Refused:
		return l.t("已调整设备位置。如果仍明显偏离，请再次选择“位置明显偏离”。", "The positions were changed. If they are still far off, select Far off again.", "位置を変更しました。まだ大きくずれる場合は、もう一度「大きなずれ」を選んでください。", "위치를 변경했습니다. 여전히 크게 어긋나면 “크게 어긋남”을 다시 선택하세요.")
	case v.Doubtful:
		return l.t("如果手柄或追踪器明显偏离，请选择“位置明显偏离”。", "If controllers or trackers are far off, select Far off.", "デバイスが大きくずれている場合は、「大きなずれ」を選んでください。", "컨트롤러나 트래커가 크게 어긋나면 “크게 어긋남”을 선택하세요.")
	}
	return ""
}

func (l voice) note(all engine.Status) *Note {
	s, v := all.Setup, all.View
	if !s.Driver || s.Restart || v.Say == align.Conflict || v.Say == align.Other {
		return nil
	}
	switch {
	case s.Old != "" && slices.Contains(list(s.Waiting), s.Old):
		return &Note{Text: l.waiting()}
	case s.Old != "":
		name := s.Old
		if strings.EqualFold(name, "lhsync") {
			name = "LHSync"
		}
		return &Note{
			Text:   l.t("%s 加载项已启用，设备位置可能跳动。", "The %s add-on is on. Devices may jump.", "%s のアドオンが有効です。デバイスの位置が跳ぶことがあります。", "%s 추가 기능이 켜져 있어 기기 위치가 튈 수 있습니다.", name),
			Button: &Button{l.t("停用加载项", "Turn off add-on", "アドオンを無効化", "추가 기능 끄기"), StopOld, false},
		}
	case v.Pauses && s.Running && v.Say != align.Asleep && (v.Linked || v.Say == align.Holding):
		if l.card {
			return &Note{Soon: true, Text: l.t("返回头显应用后，请允许后台运行，否则同步可能停止。", "When you are back in the headset app, allow background activity, or the sync may stop.", "同期を続けるには、アプリに戻ってバックグラウンド実行を許可してください。", "동기화를 유지하려면 앱으로 돌아가 백그라운드 실행을 허용하세요.")}
		}
		return &Note{Soon: true, Text: l.t("头显应用未获准在后台运行，切换应用后同步可能停止。", "The headset app has no permission to run in the background. The sync may stop after you switch apps.", "バックグラウンド実行の許可がなく、アプリを切り替えると同期が停止する場合があります。", "헤드셋 앱에 백그라운드 실행 권한이 없습니다. 앱을 전환하면 동기화가 멈출 수 있습니다.")}
	case v.Say == align.Aligned && v.FloorChangeCM != 0:
		cm, up := max(v.FloorChangeCM, -v.FloorChangeCM), v.FloorChangeCM > 0
		switch {
		case v.FloorComparedToHeadset && up:
			return &Note{Text: l.t("SteamVR 地面偏高约 %d 厘米，可重新串流恢复。", "The SteamVR floor is about %d cm too high. Restart the stream to correct it.", "SteamVR の床が約 %d cm 高めです。ストリーミングの再開で直せます。", "SteamVR 바닥이 약 %dcm 높습니다. 스트리밍을 다시 시작해 맞출 수 있습니다.", cm)}
		case v.FloorComparedToHeadset:
			return &Note{Text: l.t("SteamVR 地面偏低约 %d 厘米，可重新串流恢复。", "The SteamVR floor is about %d cm too low. Restart the stream to correct it.", "SteamVR の床が約 %d cm 低めです。ストリーミングの再開で直せます。", "SteamVR 바닥이 약 %dcm 낮습니다. 스트리밍을 다시 시작해 맞출 수 있습니다.", cm)}
		case up:
			return &Note{Text: l.t("地面比上次高约 %d 厘米，可在 %s 安全边界中重设。", "The floor is about %d cm higher than last time. You can reset it in the %s boundary settings.", "床が前回より約 %d cm 高くなりました。%s の境界設定で再設定できます。", "바닥이 지난번보다 약 %dcm 높아졌습니다. %s 안전 경계에서 다시 설정할 수 있습니다.", cm, maker)}
		}
		return &Note{Text: l.t("地面比上次低约 %d 厘米，可在 %s 安全边界中重设。", "The floor is about %d cm lower than last time. You can reset it in the %s boundary settings.", "床が前回より約 %d cm 低くなりました。%s の境界設定で再設定できます。", "바닥이 지난번보다 약 %dcm 낮아졌습니다. %s 안전 경계에서 다시 설정할 수 있습니다.", cm, maker)}
	}
	return nil
}

// ---- What a sync needs ----

func (l Lang) links(all engine.Status) []Link {
	links := []Link{l.driver(all), l.headset(all.View), l.stations(all.View), l.stream(all)}
	bad := slices.ContainsFunc(links, func(x Link) bool { return x.State == Bad })
	if i := slices.IndexFunc(links, func(x Link) bool { return x.State == Open }); i >= 0 && !bad {
		links[i].State = Now
	}
	return links
}

func (l Lang) driver(all engine.Status) Link {
	v, s := all.View, all.Setup
	x := Link{Name: l.t("驱动", "Driver", "ドライバー", "드라이버"), State: Open}
	switch {
	case s.Unknown:
		x.Text = l.t("正在检查", "Checking", "確認中", "확인 중")
	case !s.Found:
		x.Text = l.t("未找到 SteamVR", "SteamVR not found", "SteamVR が見つかりません", "SteamVR을 찾을 수 없음")
	case !s.Driver && s.Blocked:
		x.Text = l.t("已被 SteamVR 停用", "Turned off by SteamVR", "SteamVR により無効", "SteamVR이 끔")
	case !s.Driver && s.Off:
		x.Text = l.t("已停用", "Turned off", "無効", "꺼짐")
	case !s.Driver:
		x.Text = l.t("未安装", "Not installed", "未インストール", "설치 안 됨")
	case v.Say == align.Conflict:
		x.State, x.Text = Bad, l.t("与其他校准软件冲突", "Conflict with other calibration software", "ほかの位置合わせソフトと競合", "다른 보정 소프트웨어와 충돌")
	case s.Restart || v.Say == align.OldDriver:
		x.Text = l.t("需要重启 SteamVR", "SteamVR restart required", "SteamVR の再起動が必要", "SteamVR 다시 시작 필요")
	default:
		x.State, x.Text = Done, l.t("已安装", "Installed", "インストール済み", "설치됨")
	}
	return x
}

// maker is the name that users know of the headset. The headset tells only its model, which can be a code such as B3110.
// A second kind of headset needs its name here.
const maker = "PICO"

func (l Lang) model(v align.View) string { return cmp.Or(v.Headset, maker) }

func (l Lang) headset(v align.View) Link {
	x := Link{Name: l.t("头显", "Headset", "ヘッドセット", "헤드셋"), State: Open, Here: v.Linked}
	switch {
	case v.Say == align.Denied:
		x.State, x.Text = Bad, l.t("连接被拒绝", "Denied", "拒否", "거부됨")
	case v.Say == align.UpdateHeadset:
		x.State, x.Text = Bad, l.t("需要更新", "Update required", "更新が必要", "업데이트 필요")
	case v.Say == align.Allow:
		x.Text = l.t("等待允许", "Waiting for permission", "許可待ち", "허용 대기 중")
	case v.Say == align.Holding:
		x.Text = l.t("未收到位置数据", "No position data", "位置データなし", "위치 데이터 없음")
	case !v.Linked:
		x.Text = l.t("未连接", "Not connected", "未接続", "연결 안 됨")
	case v.Say == align.Asleep:
		x.Text = l.t("已休眠", "Asleep", "スリープ中", "절전 중")
	default:
		x.State, x.Text = Done, l.t("已连接", "Connected", "接続済み", "연결됨")
	}
	return x
}

// The driver frame supplies the plotted stations. OpenHouse can still know
// the position of a station that is absent from that frame.
func reportedStations(v align.View) int {
	n := 0
	for _, t := range v.Things {
		if t.Kind == "station" && t.Valid {
			n++
		}
	}
	return n
}

func (l Lang) stationSources(v align.View) string {
	reported := reportedStations(v)
	if reported == v.Stations {
		return l.t("SteamVR 中 %d 座，由 OpenHouse 定位", "%d in SteamVR, located by OpenHouse", "SteamVR に %d 台（OpenHouse の位置）", "SteamVR에 %d대(OpenHouse 위치)", reported)
	}
	return l.t("OpenHouse 记录 %d 座，SteamVR 检测到 %d 座", "OpenHouse has %d, SteamVR detects %d", "OpenHouse の記録 %d 台、SteamVR の検出 %d 台", "OpenHouse 기록 %d대, SteamVR 감지 %d대", v.Stations, reported)
}

// SteamVR has one station. The headset may have measured more, so the text tells who misses the others.
func (l Lang) oneStation() (title, lead string) {
	return l.t("仅检测到一座基站", "Only one base\nstation detected", "ベースステーションが\n1 台だけです", "베이스 스테이션 한 대만 감지됨"), l.others()
}

func (l Lang) others() string {
	return l.t("SteamVR 未检测到其他基站，请检查电源。", "SteamVR cannot see the others. Check that they are on.", "SteamVR でほかを検出できません。電源を確認してください。", "SteamVR이 나머지를 찾지 못합니다. 전원을 확인하세요.")
}

func (l Lang) stations(v align.View) Link {
	x := Link{Name: l.t("基站", "Base stations", "ベースステーション", "베이스 스테이션"), State: Open}
	n := v.Found
	switch v.Say {
	case align.Moved:
		x.State, x.Text = Bad, l.t("位置不一致", "Mismatch", "位置が不一致", "위치 불일치")
		return x
	case align.Look, align.Looking, align.NoStations, align.Slept, align.Which, align.StepFarther, align.CarryDevice, align.Second, align.Early, align.StationWait, align.Glance, align.Remeasure:
	default:
		if !v.Matching && !restoring(v) && (knownPositions(v) >= enough || v.Hold.On || v.Recalls) {
			x.State = Done
		}
	}
	var parts []string
	switch {
	case restoring(v) || v.ChangedRoom && n == 0:
		parts = append(parts, l.t("待恢复", "Not restored", "未復元", "복원 안 됨"))
	case n > 0:
		parts = append(parts, l.t("已测量 %d 座", "%d measured", "%d 台測定済み", "%d대 측정됨", n))
	case v.Recalls:
		parts = append(parts, l.t("已有测量，待恢复", "Measured before, not restored yet", "測定済み、復元待ち", "이전 측정 있음, 복원 대기"))
	case x.State == Done:
		parts = append(parts, l.t("沿用上次测量", "Using the last measurement", "前回の測定を使用中", "이전 측정 사용 중"))
	default:
		parts = append(parts, l.t("未测量", "Not measured", "未測定", "측정 안 됨"))
	}
	if s := v.CheckedS; s >= 0 && n > 0 {
		parts = append(parts, l.checked(s))
	}
	if v.SteamVR && v.Stations > 0 && !v.ProvisionalLayout {
		in := l.t("SteamVR 中 %d 座", "%d in SteamVR", "SteamVR に %d 台", "SteamVR에 %d대", v.Stations)
		if v.From == "openhouse" {
			in = l.stationSources(v)
		}
		parts = append(parts, in)
	}
	x.Text = strings.Join(parts, l.comma())
	return x
}

func (l Lang) stream(all engine.Status) Link {
	v, s := all.View, all.Setup
	x := Link{Name: l.t("串流", "Stream", "ストリーミング", "스트리밍"), State: Open}
	switch {
	case s.Running && !v.SteamVR:
		x.Text = l.t("正在连接 SteamVR", "Connecting to SteamVR", "SteamVR に接続中", "SteamVR 연결 중")
	case !v.SteamVR:
		x.Text = l.t("SteamVR 未运行", "SteamVR is not running", "SteamVR は停止中", "SteamVR 실행 안 됨")
	case v.Away:
		x.Text = l.t("等待头显", "Waiting for the headset", "ヘッドセット\n待機中", "헤드셋 대기 중")
	case v.Say == align.Paused:
		x.Text = l.t("已暂停", "Paused", "一時停止中", "일시 중지됨")
	case !v.Head:
		x.Text = l.t("SteamVR 中没有头显", "No headset in SteamVR", "SteamVR にヘッドセットなし", "SteamVR에 헤드셋 없음")
	default:
		x.State, x.Text = Done, l.t("%d 个设备", "%d devices", "デバイス %d 台", "기기 %d대", v.Devices)
		if v.Devices == 1 && l == English {
			x.Text = "1 device"
		}
		if v.StaleDevices > 0 {
			x.Text = l.t("追踪中 %d 个，另有 %d 个位置未更新", "%d tracked, %d without recent positions", "追跡中 %d 台、位置未更新 %d 台", "추적 중 %d대, 최근 위치 없음 %d대", v.Devices, v.StaleDevices)
		}
		if v.Say == align.Rough {
			x.State, x.Text = Bad, l.t("头部运动不一致", "Head motion\ndoes not match", "頭の動きが\n一致しません", "머리 움직임 불일치")
		}
	}
	return x
}

// ---- Numbers and names ----

func (l Lang) comma() string { return l.t("，", ", ", "、", ", ") }

func list(s string) (out []string) {
	for x := range strings.SplitSeq(s, ",") {
		if x = strings.TrimSpace(x); x != "" {
			out = append(out, x)
		}
	}
	return out
}

// turnOff is for other calibration software, whatever its name is.
func (l Lang) turnOff() string {
	return l.t("停用该软件", "Turn off that software", "そのソフトを無効化", "해당 소프트웨어 끄기")
}

func (l Lang) waiting() string {
	return l.t("加载项将在 SteamVR 退出后停用，请保持本应用运行。", "The add-on is turned off after SteamVR ends. Keep this app running.", "アドオンは SteamVR の終了後に無効になります。このアプリを終了しないでください。", "추가 기능은 SteamVR 종료 후 꺼집니다. 이 앱을 계속 실행하세요.")
}

// checked tells when the headset last compared a station with its measured place, which it does by itself.
func (l Lang) checked(s float64) string {
	m, h := int(math.Round(s/60)), int(math.Round(s/3600))
	switch {
	case s < 45:
		return l.t("刚刚核对", "checked just now", "たった今確認", "방금 확인")
	case m < 60:
		return l.t("%d 分钟前核对", "checked %d min ago", "%d 分前に確認", "%d분 전 확인", m)
	}
	return l.t("%d 小时前核对", "checked %d h ago", "%d 時間前に確認", "%d시간 전 확인", h)
}

// facts tells how exact the places are, each with a name: a number alone would look like that of everything.
func (l Lang) facts(v align.View) []string {
	out := []string{}
	if v.Rough || v.Say != align.Aligned && v.Say != align.Holding {
		return out
	}
	put := func(name string, m *float64) {
		if m == nil || *m == 0 {
			return
		}
		mm := *m * 1000
		// From 10 mm on one millimetre more or less means nothing. The headset app uses the same steps.
		if math.Round(mm) >= 10 {
			mm = 5 * math.Round(mm/5)
		}
		out = append(out, name+" ±"+l.length(mm/1000))
	}
	put(l.t("基站位置", "Base stations", "ベースステーション", "베이스 스테이션"), v.StationError)
	put(l.t("手柄与追踪器", "Controllers and trackers", "コントローラーとトラッカー", "컨트롤러와 트래커"), v.HandError)
	return out
}

func (l Lang) length(m float64) string {
	switch {
	case m < .1:
		return l.t("%d 毫米", "%d mm", "%d mm", "%dmm", int(max(1, math.Round(m*1000))))
	case m < 1:
		return l.t("%d 厘米", "%d cm", "%d cm", "%dcm", int(math.Round(m*100)))
	}
	return l.meters(m)
}

func (l Lang) meters(m float64) string { return l.t("%.1f 米", "%.1f m", "%.1f m", "%.1fm", m) }
