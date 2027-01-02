package feedback

import "strings"

type message struct{ contents, pc, absent, partial, questions string }

func instructions(language, headset string, pcPartial bool) string {
	lang, rest, _ := strings.Cut(strings.ToLower(language), "-")
	var m message
	if lang == "zh" && strings.HasPrefix(rest, "hant") {
		lang = "zh-hant"
	}
	switch lang {
	case "zh-hant":
		m = message{
			"包含可用的記錄檔、當機記錄、系統版本和測量數值，其中包含裝置在房間中的位置。這些檔案不含相機畫面、配對金鑰、使用者名稱、電腦名稱、IP 位址和裝置序號。應用程式不會自動傳送。",
			"電腦的部分記錄無法讀取。",
			"未收到頭戴式裝置的檔案，只有電腦的記錄。",
			"頭戴式裝置的記錄不完整，只保留了已完整接收的檔案。",
			"遇到什麼問題？\n\n大約幾點？\n\n差了多少，或看到了什麼？\n\n如果是輪廓或控制器對不準，請再附上一段錄影。",
		}
	case "zh":
		m = message{
			"包含可用的日志、崩溃记录、系统版本和测量数字，其中有房间里的位置。诊断记录不含相机画面、配对密钥、用户名、电脑名、IP 地址和设备序列号。应用不会自动发送。",
			"部分电脑记录未能读取。",
			"未收到头显文件，只有电脑记录。",
			"头显记录不完整，只保留了已收齐的文件。",
			"哪里不对？\n\n大约几点？\n\n差多少或看到了什么？\n\n如果是框或手柄对不准，请再附一段录像。",
		}
	case "ja":
		m = message{
			"ログ、クラッシュ記録、システムのバージョン、部屋の中の位置を含む測定値を、取得できた範囲で保存しました。診断記録にはカメラ画像、ペアリングキー、ユーザー名、PC 名、IP アドレス、シリアル番号は含まれません。自動送信はしません。",
			"PC の記録の一部を読み取れませんでした。",
			"ヘッドセットからファイルを受信していません。PC の記録のみです。",
			"ヘッドセットの記録は一部のみです。受信が完了したファイルだけを保存しました。",
			"何が起きましたか？\n\n何時ごろですか？\n\nどの程度ずれましたか？ 何が見えましたか？\n\n枠やコントローラーの位置がずれる場合は、動画も添付してください。",
		}
	case "ko":
		m = message{
			"수집한 로그, 충돌 기록, 시스템 버전, 방 안의 위치가 포함된 측정값을 저장했습니다. 진단 기록에는 카메라 이미지, 페어링 키, 사용자 이름, PC 이름, IP 주소, 일련번호는 포함하지 않습니다. 자동으로 전송하지 않습니다.",
			"일부 PC 기록을 읽지 못했습니다.",
			"헤드셋에서 받은 파일이 없습니다. PC 기록만 있습니다.",
			"헤드셋 기록이 불완전합니다. 수신이 완료된 파일만 저장했습니다.",
			"어떤 문제가 있나요?\n\n몇 시쯤이었나요?\n\n얼마나 어긋났거나 무엇이 보였나요?\n\n테두리나 컨트롤러의 위치가 맞지 않으면 녹화 영상도 첨부해 주세요.",
		}
	default:
		m = message{
			"Includes available logs, crash reports, system versions and measurements with positions in the room. Diagnostics exclude camera images, pairing keys, user and PC names, IP addresses and serial numbers. The app does not send files automatically.",
			"The app could not read some PC records.",
			"No files were received from the headset. Only PC records are included.",
			"The headset records are incomplete. Only fully received files are included.",
			"What went wrong?\n\nAt about what time?\n\nHow far off was it, or what did you see?\n\nIf an outline or a controller is in the wrong position, please attach a video.",
		}
	}
	text := m.contents + "\n"
	if pcPartial {
		text += m.pc + "\n"
	}
	switch headset {
	case "none":
		text += m.absent + "\n"
	case "partial":
		text += m.partial + "\n"
	}
	return text + "\n" + m.questions + "\n"
}
