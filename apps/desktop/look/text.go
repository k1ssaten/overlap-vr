package look

import "github.com/k1ssaten/overlap-vr/apps/desktop/core/words"

// The words that stand still: the settings and the controls of the picture. What is said about the state comes from
// core/words. One row for each language, in the order of words.Lang. Traditional
// Chinese has the same words here as in core/words/hant.go.

type roomText struct{ label, views, room, body, reset string }

var roomWords = [5]roomText{
	words.Chinese:  {"房间三维视图。拖动或用方向键旋转，滚轮或加减键缩放，双击或按 Home 键复位。", "视图范围", "房间", "身体", "重置视角"},
	words.English:  {"3D room. Drag or use the arrow keys to rotate. Use the wheel or plus and minus keys to zoom. Double-click or press Home to reset.", "View", "Room", "Body", "Reset view"},
	words.Japanese: {"部屋の 3D 表示。ドラッグか矢印キーで回転、ホイールかプラスとマイナスのキーで拡大縮小、ダブルクリックか Home キーで視点を戻します。", "表示範囲", "部屋", "体", "視点を戻す"},
	words.Korean:   {"방 3D 보기. 드래그하거나 방향키로 회전하세요. 휠이나 더하기와 빼기 키로 확대하거나 축소하세요. 두 번 클릭하거나 Home 키로 시점을 초기화하세요.", "보기 범위", "방", "몸", "시점 초기화"},
	words.Hant:     {"房間立體檢視。拖曳或用方向鍵旋轉，滾輪或加減鍵縮放，按兩下或按 Home 鍵重設。", "檢視範圍", "房間", "身體", "重設視角"},
}

// deviceText belongs to the panel of the devices.
type deviceText struct {
	title, tracked, lost, charging string
	gone, turning                  string
	state, battery, model, serial  string
	auto, walk, only               string // how the app finds a part of the body, and what it can find
	unknown, choose, swap, worn    string // swap: another tracker is there, and they change places
	later, synced                  string // the same before there is a sync: only then the app can find it out
	off, allOff, sure, on          string // sure: the second press. on: how it comes back.
	start, allOn                   string // the way back for a station
	noCard                         string // what is missing with the card in SteamVR
	refusedOnce, refused           string // the same, because SteamVR runs as administrator. A restart of it helps, or not.
	hands, trackers, both          string // what somebody wears: controllers, trackers, or both of them
	stations, offThese             string // offThese takes the name of a group
	sureWorn                       string // the second press for all that somebody wears. It takes the number.
	affects, stops                 string // what it means for the tracking to switch off a station, or all of them
	again, againWith, againOf      string // what stands beside a switch then. againWith takes one of these two, againOf a number.
	comma                          string
}

var deviceWords = [5]deviceText{
	words.Chinese: {
		"设备", "正在追踪", "丢失追踪", "正在充电", "未连接", "正在关闭…",
		"状态", "电量", "型号", "序列号",
		"自动识别", "走动后尝试识别", "仅限腰和双脚",
		"部分追踪器未识别部位。\n走动几步，或手动选择。", "部分追踪器未设置部位。", "互换", "佩戴部位",
		"同步后走动几步可识别部位，\n也可以手动选择。", "同步后识别",
		"关闭", "全部关闭", "确认关闭", "需用设备按键开机", "开启", "全部开启",
		"SteamVR 中的 Overlap 卡片未能打开。电量、SteamVR 中设置的部位和关闭设备可能无法使用。",
		"SteamVR 正以管理员身份运行，Overlap 卡片、电量和关闭设备暂时无法使用。重启一次 SteamVR 后会自动恢复。",
		"SteamVR 正以管理员身份运行，Overlap 卡片、电量和关闭设备无法使用。以普通方式启动 SteamVR 后可恢复。",
		"手柄", "追踪器", "手柄和追踪器", "基站", "关闭%s",
		"确认关闭 %d 个设备", "可能影响追踪", "追踪会中断", "再按一次关闭", "再按一次关闭，%s", "再按一次关闭 %d 座基站", "，",
	},
	words.English: {
		"Devices", "Tracking", "Tracking lost", "Charging", "Disconnected", "Turning off…",
		"Status", "Battery", "Model", "Serial number",
		"Automatic", "tries after a few steps", "waist and feet only",
		"Some trackers have no body part.\nWalk a few steps, or choose one.", "Some trackers have no body part.", "swap", "Worn at",
		"Sync first, then walk a few steps\nor choose the body parts.", "after the sync",
		"Turn off", "Turn all off", "Yes, turn off", "Power on at the device", "Turn on", "Turn all on",
		"The Overlap card in SteamVR did not open. Battery, body parts from SteamVR and power off may not work.",
		"SteamVR runs as administrator, so the Overlap card, battery and power off do not work now. Restart SteamVR once to get them back.",
		"SteamVR runs as administrator, so the Overlap card, battery and power off do not work. Start SteamVR as usual to get them back.",
		"Controllers", "Trackers", "Controllers and trackers", "Base stations", "Turn off %s",
		"Yes, turn off %d devices", "May affect tracking", "Tracking stops", "Press again to turn off", "Press again, %s", "Press again to turn off %d", ", ",
	},
	words.Japanese: {
		"デバイス", "追跡中", "追跡なし", "充電中", "未接続", "オフにしています…",
		"状態", "バッテリー", "モデル", "シリアル番号",
		"自動認識", "歩くと認識を試行", "腰と両足のみ",
		"部位が未認識のトラッカーがあります。\n数歩歩くか、手動で選んでくだ\u2060さい。", "部位が未設定のトラッカーがあります。", "入れ替え", "装着部位",
		"同期後、数歩歩くと部位を認識します。\n手動で選ぶこともできます。", "同期後に認識",
		"オフ", "すべてオフ", "オフを確定", "電源は本体で入れます", "オン", "すべてオン",
		"SteamVR の Overlap カードを開けません。バッテリー残量、SteamVR で設定した部位、電源オフが使えない場合があります。",
		"SteamVR が管理者権限で動作しているため、Overlap カード、バッテリー残量、電源オフを使えません。SteamVR を一度再起動すると使えます。",
		"SteamVR が管理者権限で動作しているため、Overlap カード、バッテリー残量、電源オフを使えません。SteamVR を通常起動すると使えます。",
		"コントローラー", "トラッカー", "コントローラーとトラッカー", "ベースステーション", "%sをオフ",
		"%d 台のオフを確定", "追跡に影響", "追跡が停止", "もう一度押すとオフ", "もう一度押すと%s", "もう一度押すと %d 台オフ", "、",
	},
	words.Korean: {
		"기기", "추적 중", "추적 끊김", "충전 중", "연결 안 됨", "끄는 중…",
		"상태", "배터리", "모델", "일련번호",
		"자동 인식", "걸으면 인식 시도", "허리와 양발만",
		"부위가 인식되지 않은 트래커가 있습니다.\n몇 걸음 걷거나 직접 선택하세요.", "부위가 설정되지 않은 트래커가 있습니다.", "교환", "착용 부위",
		"동기화 후 몇 걸음 걸으면 인식합니다.\n직접 선택할 수도 있습니다.", "동기화 후 인식",
		"끄기", "모두 끄기", "끄기 확인", "켤 때는 기기 버튼으로", "켜기", "모두 켜기",
		"SteamVR의 Overlap 카드를 열 수 없습니다. 배터리 잔량, SteamVR에서 지정한 부위, 전원 끄기를 사용하지 못할 수 있습니다.",
		"SteamVR이 관리자 권한으로 실행 중이라 Overlap 카드, 배터리 잔량, 전원 끄기를 사용할 수 없습니다. SteamVR을 한 번 다시 시작하면 사용할 수 있습니다.",
		"SteamVR이 관리자 권한으로 실행 중이라 Overlap 카드, 배터리 잔량, 전원 끄기를 사용할 수 없습니다. SteamVR을 일반 권한으로 시작하면 사용할 수 있습니다.",
		"컨트롤러", "트래커", "컨트롤러와 트래커", "베이스 스테이션", "%s 끄기",
		"기기 %d대 끄기 확인", "추적에 영향", "추적 중단", "한 번 더 누르면 꺼짐", "한 번 더 누르면 %s", "한 번 더 누르면 %d대 꺼짐", ", ",
	},
	words.Hant: {
		"裝置", "正在追蹤", "失去追蹤", "正在充電", "未連線", "正在關機…",
		"狀態", "電量", "型號", "序號",
		"自動辨識", "走動幾步後自動辨識", "僅限腰部和雙腳",
		"部分追蹤器的部位尚未辨識。\n請走動幾步，或手動選擇。", "部分追蹤器未設定部位。", "互換", "佩戴部位",
		"同步後走動幾步可辨識部位，\n也可以手動選擇。", "同步後辨識",
		"關機", "全部關機", "確認關機", "請用裝置上的按鍵開機", "開機", "全部開機",
		"SteamVR 中的 Overlap 卡片未能開啟。電量、SteamVR 中設定的部位和關機功能可能無法使用。",
		"SteamVR 正以系統管理員身分執行，Overlap 卡片、電量和關機功能暫時無法使用。重新啟動 SteamVR 一次就會自動恢復。",
		"SteamVR 正以系統管理員身分執行，Overlap 卡片、電量和關機功能無法使用。以一般方式啟動 SteamVR 即可恢復。",
		"控制器", "追蹤器", "控制器和追蹤器", "基地台", "將%s關機",
		"確認 %d 個裝置關機", "可能影響追蹤", "追蹤會中斷", "再按一次關機", "再按一次關機，%s", "再按一次將 %d 個基地台關機", "，",
	},
}

type sheetText struct {
	settings, done, remove, install string
	enable                          string // in the place of install, for a driver that is switched off
	removes, uninstall, uninstalls  string // the second word is for the second press
	paired, offline                 string // offline: a headset that is not connected
	log                             string
	with, withNot, login, keep      string
	noTray                          string // Windows did not take the tray icon
	updates, news                   string // news stands over what a newer version brings
	power, powerNeeds               string
	together                        string
	language, system                string
	look, light, dark               string
	export, exporting, contents     string
	write                           string

	address, addressWhy, example, connect, cancel string
	connecting, notFound, noAddress               string // the first two take the address
}

var sheetWords = [5]sheetText{
	words.Chinese: {
		"设置", "完成", "移除", "安装", "启用",
		"确认移除", "卸载", "确认卸载",
		"已配对的头显", "未连接", "打开日志文件夹",
		"随 SteamVR 启动", "设置失败，请手动打开本应用", "随 Windows 启动", "关闭窗口后继续运行",
		"托盘图标未能显示。关闭窗口后仍在运行，\n再次打开本应用可回到窗口",
		"自动检查更新", "更新内容",
		"基站随 SteamVR 启停", "需要本应用保持运行",
		"使用 OpenHouse 基站位置",
		"语言", "跟随系统",
		"外观", "浅色", "深色",
		"导出日志", "正在导出…", "包含日志、测量数据和设备位置，\n不含照片。",
		"导出",
		"输入头显地址", "请在头显应用的“设置”中查看。", "例如 192.168.1.20", "连接", "取消",
		"正在连接 %s…", "尚未连接到 %s。请核对地址，并保持头显应用可见。", "请输入完整地址，例如 192.168.1.20。",
	},
	words.English: {
		"Settings", "Done", "Remove", "Install", "Turn on",
		"Confirm removal", "Uninstall", "Confirm uninstall",
		"Paired headsets", "Offline", "Open log folder",
		"Start with SteamVR", "Setup failed. Open this app manually", "Start with Windows", "Keep running when closed",
		"The tray icon is missing. The app still runs when closed.\nOpen it again to see the window",
		"Check for updates", "What’s new",
		"Auto base station power", "This app must keep running",
		"Use OpenHouse positions",
		"Language", "System",
		"Appearance", "Light", "Dark",
		"Export logs", "Exporting…", "Logs, measurements and device positions.\nNo photos.",
		"Export",
		"Enter the headset address", "Find it in Settings of the headset app.", "For example, 192.168.1.20", "Connect", "Cancel",
		"Connecting to %s…", "Not connected to %s yet. Check the address and keep the headset app visible.", "Enter a complete address, such as 192.168.1.20.",
	},
	words.Japanese: {
		"設定", "完了", "削除", "インストール", "有効化",
		"削除を確定", "アンインストール", "アンインストールを確定",
		"ペアリング済みのヘッドセット", "未接続", "ログフォルダーを開く",
		"SteamVR と同時に起動", "設定できませんでした。手動で起動してくだ\u2060さい", "Windows と同時に起動", "閉じても動作を続ける",
		"トレイアイコンを表示できません。閉じても動作は続き、\nもう一度起動するとウィンドウが開きます",
		"更新を自動で確認", "更新内容",
		"ステーションの電源連動", "このアプリの起動中のみ有効",
		"OpenHouse の位置を使う",
		"言語", "システム",
		"外観", "ライト", "ダーク",
		"ログを書き出す", "書き出し中…", "ログ、測定値、デバイスの位置を含み、\n写真は含みません。",
		"書き出す",
		"ヘッドセットの\nアドレスを入力", "ヘッドセットのアプリの「設定」で確認できます。", "例 192.168.1.20", "接続", "キャンセル",
		"%s に接続中…", "%s にまだ接続できていません。アドレスを確認し、ヘッドセットのアプリを表示したままにしてくだ\u2060さい。", "192.168.1.20 のように、アドレス全体を入力してくだ\u2060さい。",
	},
	words.Korean: {
		"설정", "완료", "제거", "설치", "켜기",
		"제거 확인", "제거", "제거 확인",
		"페어링된 헤드셋", "연결 안 됨", "로그 폴더 열기",
		"SteamVR과 함께 시작", "설정하지 못했습니다. 이 앱을 직접 여세요", "Windows와 함께 시작", "창을 닫아도 계속 실행",
		"트레이 아이콘을 표시할 수 없습니다. 창을 닫아도 계속 실행되며,\n다시 열면 창이 나타납니다",
		"업데이트 자동 확인", "업데이트 내용",
		"베이스 스테이션 전원 연동", "이 앱이 실행 중이어야 합니다",
		"OpenHouse 위치 사용",
		"언어", "시스템",
		"화면 모드", "라이트", "다크",
		"로그 내보내기", "내보내는 중…", "로그, 측정값, 기기 위치를 포함합니다.\n사진은 포함하지 않습니다.",
		"내보내기",
		"헤드셋 주소 입력", "헤드셋 앱의 “설정”에서 확인하세요.", "예: 192.168.1.20", "연결", "취소",
		"%s에 연결 중…", "아직 %s에 연결되지 않았습니다. 주소를 확인하고 헤드셋 앱을 열어 두세요.", "192.168.1.20과 같은 전체 주소를 입력하세요.",
	},
	words.Hant: {
		"設定", "完成", "移除", "安裝", "啟用",
		"確認移除", "解除安裝", "確認解除安裝",
		"已配對的頭戴式裝置", "未連線", "開啟記錄檔資料夾",
		"隨 SteamVR 啟動", "設定失敗，請手動開啟 Overlap", "隨 Windows 啟動", "關閉視窗後繼續執行",
		"系統匣圖示未能顯示。關閉視窗後仍會執行，\n再次開啟 Overlap 即可回到視窗",
		"自動檢查更新", "更新內容",
		"隨 SteamVR 開關基地台", "Overlap 執行時才有效",
		"使用 OpenHouse 的基地台位置",
		"語言", "使用系統設定",
		"外觀", "淺色", "深色",
		"匯出記錄檔", "正在匯出…", "包含記錄檔、測量資料和裝置位置，\n不含相機畫面。",
		"匯出",
		"輸入頭戴式裝置的\nIP 位址", "請在頭戴式裝置上的 Overlap「設定」中查看。", "例如 192.168.1.20", "連線", "取消",
		"正在連線到 %s…", "尚未連線到 %s。請確認 IP 位址，並讓頭戴式裝置停留在 Overlap 畫面。", "請輸入完整的 IP 位址，例如 192.168.1.20。",
	},
}

// reportText belongs to the page for feedback.
type reportText struct {
	title, back, what, add string
	shot, remove, noShot   string
	files, filesWhy        string
	asleep, offline        string // the logs of the headset can go along later
	send, again, saved     string
	sending, cancel        string
	sent, number, done     string
	onlyPC, someHeadset    string            // the logs of the headset are missing, or a part of them
	wrong                  map[string]string // by feedback.State.Code
}

var reportWords = [5]reportText{
	words.Chinese: {
		"反馈", "返回", "问题描述和出现时间", "添加截图",
		"截图 %d", "移除", "无法添加截图。",
		"附上日志", "包含测量数据和设备位置，不含房间照片",
		"头显已休眠，戴上后可附上头显日志", "头显未连接，连接后可附上头显日志",
		"提交", "重试", "已保存到“下载”文件夹。",
		"正在提交", "取消",
		"反馈已提交", "如需补充或删除，请提供此编号。", "完成",
		"本次只附上了电脑日志。如需补充，请注明此编号。",
		"只收到部分头显日志。",
		map[string]string{
			"text": "请填写问题描述。", "collect": "无法读取日志。请关闭“附上日志”后重试。",
			"network": "无法连接，请检查网络。", "timeout": "提交超时，未收到编号。请直接重试。", "receipt": "未收到有效的反馈编号，请直接重试。", "too_large": "文件过大。请移除截图，或关闭“附上日志”。",
			"limit": "今日提交额度已用完，北京时间早上 8 点重置。", "server": "服务器暂时无法接收，请稍后重试。",
		},
	},
	words.English: {
		"Feedback", "Back", "What happened, and when", "Add screenshot",
		"Screenshot %d", "Remove", "The screenshot could not be added.",
		"Attach logs", "Measurements and device positions, no photos of the room",
		"The headset is asleep. Put it on to attach its logs", "The headset is offline. Connect it to attach its logs",
		"Send", "Try again", "Saved to Downloads.",
		"Sending feedback", "Cancel",
		"Feedback sent", "Tell us this number to add to or delete your report.", "Done",
		"Only the logs of the PC are attached. If you send more, include this number.",
		"Only some of the headset logs were received.",
		map[string]string{
			"text": "Describe what happened.", "collect": "The logs could not be read. Turn off “Attach logs” and try again.",
			"network": "No connection. Check the network.", "timeout": "Timed out before a number came back. Try again without changes.", "receipt": "No valid feedback number came back. Try again without changes.", "too_large": "The files are too large. Remove screenshots or turn off “Attach logs”.",
			"limit": "The limit for today is reached. It resets at 00:00 UTC.", "server": "The server cannot accept feedback now. Try again later.",
		},
	},
	words.Japanese: {
		"フィードバック", "戻る", "問題の内容と発生した時刻", "画像を追加",
		"画像 %d", "削除", "画像を追加できませんでした。",
		"ログを添付", "測定値とデバイスの位置を含みます。部屋の写真は含みません",
		"ヘッドセットはスリープ中です。装着するとログも添付できます", "ヘッドセットは未接続です。接続するとログも添付できます",
		"送信", "再試行", "「ダウンロード」に保存しました。",
		"送信中", "キャンセル",
		"送信しました", "追記や削除の際は、この番号をお知らせくだ\u2060さい。", "完了",
		"PC のログのみ添付されました。追加で送る場合は、この番号を記入してくだ\u2060さい。",
		"ヘッドセットのログは一部のみ受信しました。",
		map[string]string{
			"text": "問題の内容を入力してくだ\u2060さい。", "collect": "ログを読み取れませんでした。「ログを添付」をオフにして、再試行してくだ\u2060さい。",
			"network": "接続できません。ネットワークを確認してくだ\u2060さい。", "timeout": "時間内に番号を受信できませんでした。そのまま再試行してくだ\u2060さい。", "receipt": "有効な番号を受信できませんでした。そのまま再試行してくだ\u2060さい。", "too_large": "ファイルが大きすぎます。画像を減らすか、「ログを添付」をオフにしてくだ\u2060さい。",
			"limit": "本日の受付数が上限に達しました。日本時間の午前 9 時にリセットされます。", "server": "サーバーが一時的に受け付けられません。しばらくしてから再試行してくだ\u2060さい。",
		},
	},
	words.Korean: {
		"피드백", "뒤로", "문제 내용과 발생 시각", "스크린샷 추가",
		"스크린샷 %d", "제거", "스크린샷을 추가할 수 없습니다.",
		"로그 첨부", "측정값과 기기 위치를 포함합니다. 방 사진은 포함하지 않습니다",
		"헤드셋이 절전 중입니다. 착용하면 로그도 첨부할 수 있습니다", "헤드셋이 연결되지 않았습니다. 연결하면 로그도 첨부할 수 있습니다",
		"보내기", "다시 시도", "“다운로드”에 저장했습니다.",
		"보내는 중", "취소",
		"피드백을 보냈습니다", "추가하거나 삭제하려면 이 번호를 알려 주세요.", "완료",
		"PC 로그만 첨부되었습니다. 추가로 보낼 때는 이 번호를 적어 주세요.",
		"헤드셋 로그는 일부만 받았습니다.",
		map[string]string{
			"text": "문제 내용을 입력하세요.", "collect": "로그를 읽을 수 없습니다. “로그 첨부”를 끄고 다시 시도하세요.",
			"network": "연결할 수 없습니다. 네트워크를 확인하세요.", "timeout": "시간 안에 번호를 받지 못했습니다. 그대로 다시 시도하세요.", "receipt": "유효한 번호를 받지 못했습니다. 그대로 다시 시도하세요.", "too_large": "파일이 너무 큽니다. 스크린샷 수를 줄이거나 “로그 첨부”를 끄세요.",
			"limit": "오늘 접수 한도를 초과했습니다. 한국 시간 오전 9시에 초기화됩니다.", "server": "서버가 일시적으로 받을 수 없습니다. 나중에 다시 시도하세요.",
		},
	},
	words.Hant: {
		"意見回饋", "返回", "問題描述和發生時間", "新增截圖",
		"截圖 %d", "移除", "無法新增截圖。",
		"附上記錄檔", "包含測量資料和裝置位置，不含相機畫面",
		"頭戴式裝置睡眠中，戴上後可附上它的記錄檔", "頭戴式裝置未連線，連線後可附上它的記錄檔",
		"傳送", "重試", "已儲存到「下載」資料夾。",
		"正在傳送", "取消",
		"意見回饋已傳送", "如需補充或刪除，請在新的意見回饋中註明此編號。", "完成",
		"這次只附上了電腦的記錄檔。如需補充，請註明此編號。",
		"頭戴式裝置的記錄檔只收到一部分。",
		map[string]string{
			"text": "請填寫問題描述。", "collect": "無法讀取記錄檔。請關閉「附上記錄檔」後重試。",
			"network": "無法連線，請檢查網路。", "timeout": "傳送逾時，無法確認是否送達。請直接重試。", "receipt": "無法確認是否送達，請直接重試。", "too_large": "檔案過大。請移除截圖，或關閉「附上記錄檔」。",
			"limit": "今天的傳送次數已達上限，早上 8 點（UTC+8）後可再傳送。", "server": "伺服器暫時無法接收，請稍後重試。",
		},
	},
}
