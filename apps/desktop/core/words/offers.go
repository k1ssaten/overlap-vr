package words

import (
	"fmt"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
)

// offer is the newer version of one of the two apps. The PC comes first, and the headset waits until that is done: a click
// is enough on the PC, and there is one thing at a time. The PC cannot install anything on the headset, so that offer has
// no button: it says where to go.
func (l Lang) offer(all engine.Status) *Offer {
	u := all.Update
	o := l.offerPC(all)
	// The page that asks for a newer headset app has said it already.
	if !u.HeadsetOld || all.View.Say == align.UpdateHeadset || o != nil && u.PC != "" {
		return o
	}
	n := &Offer{Text: l.t("头显端新版本 %s", "Headset app %s available", "ヘッドセット版 %s が利用可能", "헤드셋 앱 새 버전 %s", u.Headset), Part: -1}
	n.More = l.t("请在头显应用中更新", "Update it in the headset app", "ヘッドセットのアプリで更新してください", "헤드셋 앱에서 업데이트하세요")
	return n
}

// byHand: Windows lets only an administrator write into the folder of this app. The button opens the page of the download, so
// nothing here may sound as if the app did the rest.
func (l Lang) byHand(u engine.Update) *Offer {
	o := &Offer{Part: -1, Version: u.PC, Text: l.t("新版本 %s", "Version %s available", "新しいバージョン %s", "새 버전 %s", u.PC),
		Button: &Button{l.t("下载", "Download", "ダウンロード", "다운로드"), UpdatePC, false},
		Then:   l.t("使用同一个 Windows 账户，设置和配对会保留。", "With the same Windows account, settings and pairings stay.", "同じ Windows アカウントなら、設定とペアリングは残ります。", "같은 Windows 계정을 사용하면 설정과 페어링이 유지됩니다."),
		ByHand: &ByHand{
			Title: l.t("手动更新", "Manual update", "手動で更新", "수동 업데이트"),
			Lead:  l.t("Overlap 所在的文件夹需要管理员权限，无法在应用内更新。", "The folder of Overlap needs administrator rights, so the app cannot update itself.", "Overlap のフォルダーには管理者権限が必要なため、アプリ内で更新できません。", "Overlap 폴더에 관리자 권한이 필요해 앱에서 업데이트할 수 없습니다."),
			Do: []string{
				l.t("下载安装包", "Download the installer", "インストーラーをダウンロード", "설치 프로그램을 다운로드하세요"),
				l.t("退出 SteamVR 和 Overlap", "Quit SteamVR and Overlap", "SteamVR と Overlap を終了", "SteamVR과 Overlap을 종료하세요"),
				l.t("以管理员身份运行安装包，安装位置保持不变", "Run the installer as administrator and keep the folder that it shows", "管理者としてインストーラーを実行（インストール先は変更しない）", "관리자 권한으로 설치 프로그램을 실행하고 폴더는 그대로 두세요"),
				l.t("照常打开 Overlap，不用管理员身份", "Open Overlap as usual, not as administrator", "Overlap を通常どおり起動（管理者としてではなく）", "평소처럼 Overlap을 여세요 (관리자 권한 아님)"),
			},
		}}
	if u.Stage == "failed" {
		o.Text = l.t("更新安装失败", "Installation failed", "インストールに失敗しました", "설치 실패")
	}
	return o
}

// check has the words of the headset app for the same thing.
func (l Lang) check(u engine.Update) Check {
	switch {
	case u.Stage == "ready":
		return Check{Text: l.t("新版本 %s", "%s available", "新バージョン %s", "새 버전 %s", u.PC), Found: true}
	case u.Check == "checking":
		return Check{Text: l.t("正在检查", "Checking", "確認中", "확인 중"), Busy: true}
	case u.Check == "latest":
		return Check{Text: l.t("已是最新", "Up to date", "最新です", "최신 버전")}
	case u.Check == "failed":
		return Check{Text: l.t("检查失败，重试", "Failed, try again", "失敗。再試行", "실패. 다시 시도")}
	}
	return Check{Text: l.t("立即检查", "Check now", "今すぐ確認", "지금 확인"), Busy: u.PC != "" && u.Stage != "failed" && u.Stage != "rolled-back"}
}

// news are the languages in which to look for what a version brings, the best one first.
func (l Lang) news() []string {
	return [...][]string{{"zh", "en"}, {"en"}, {"ja", "en"}, {"ko", "en"}, {"zh-Hant", "zh", "en"}}[l]
}

func (l Lang) offerPC(all engine.Status) *Offer {
	u := all.Update
	update := &Button{l.t("更新", "Update", "更新", "업데이트"), UpdatePC, false}
	again := &Button{l.t("重试", "Try again", "再試行", "다시 시도"), UpdatePC, false}
	if u.PC == "" {
		again = nil
	}
	o := &Offer{Part: -1}
	if u.Manual && u.PC != "" && (u.Stage == "ready" || u.Stage == "failed" && u.Failure == "files") {
		return l.byHand(u)
	}
	switch u.Stage {
	case "ready", "downloading", "installing", "restarting":
		o.Version, o.Text = u.PC, l.t("新版本 %s", "Version %s available", "新しいバージョン %s", "새 버전 %s", u.PC)
		for _, tag := range l.news() {
			if o.News = u.News[tag]; len(o.News) > 0 {
				break
			}
		}
		switch synced := all.View.Say == align.Aligned || all.View.Hold.On; {
		case u.DriverChanged:
			o.Then = l.t("更新后请重启 SteamVR", "Restart SteamVR afterwards", "更新後、SteamVR を再起動してください", "업데이트 후 SteamVR을 다시 시작하세요")
			if synced {
				o.Then = l.t("同步将中断，更新后请重启 SteamVR", "The sync stops. Restart SteamVR afterwards.", "同期が中断されます。更新後、SteamVR を再起動してください。", "동기화가 중단됩니다. 업데이트 후 SteamVR을 다시 시작하세요.")
			}
		case synced:
			o.Then = l.t("应用将重启，同步会短暂中断", "The app restarts. The sync pauses briefly.", "アプリが再起動し、同期が一時的に止まります", "앱이 다시 시작되고 동기화가 잠시 중단됩니다")
		default:
			o.Then = l.t("应用将重启", "The app restarts", "アプリが再起動します", "앱이 다시 시작됩니다")
		}
	}
	switch u.Stage {
	case "ready":
		o.Button = update
	case "downloading":
		o.Text, o.Part = l.t("正在下载 %s", "Downloading %s", "%s をダウンロード中", "%s 다운로드 중", u.PC), 0
		if u.Total > 0 {
			const mb = 1 << 20
			o.Part = min(1, float64(u.Downloaded)/float64(u.Total))
			o.More = fmt.Sprintf("%.1f / %.1f MB", float64(u.Downloaded)/mb, float64(u.Total)/mb)
		}
	case "installing":
		o.Text, o.Part = l.t("正在安装 %s", "Installing %s", "%s をインストール中", "%s 설치 중", u.PC), 1
	case "restarting":
		o.Text, o.Part = l.t("正在重启", "Restarting", "再起動中", "다시 시작하는 중"), 1
	case "failed":
		o.Button = again
		switch u.Failure {
		case "download":
			o.Text = l.t("更新下载失败", "Download failed", "ダウンロードに失敗しました", "다운로드 실패")
			o.More = l.t("请检查网络连接", "Check the network connection", "ネットワークを確認してください", "네트워크 연결을 확인하세요")
		case "signature":
			o.Text = l.t("更新文件校验失败", "Update file check failed", "更新ファイルの検証に失敗しました", "업데이트 파일 검증 실패")
			o.More = l.t("当前版本不受影响", "The current version is not affected", "現在のバージョンはそのまま使えます", "현재 버전은 그대로 사용할 수 있습니다")
		default:
			o.Text = l.t("更新安装失败", "Installation failed", "インストールに失敗しました", "설치 실패")
			o.More = l.t("请检查磁盘空间和文件夹权限", "Check disk space and permissions", "空き容量と書き込み権限を確認してください", "디스크 공간과 폴더 권한을 확인하세요")
		}
	case "rolled-back":
		o.Text = l.t("新版本无法启动", "The new version did not start", "新しいバージョンを起動できませんでした", "새 버전을 시작할 수 없음")
		o.More, o.Button = l.t("已恢复到之前的版本", "The previous version was restored", "以前のバージョンに戻しました", "이전 버전으로 복원했습니다"), again
	default:
		return nil
	}
	return o
}
