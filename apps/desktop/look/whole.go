package look

import (
	"cmp"
	"slices"
	"strings"
	"unicode"

	s "github.com/egoist/mygo/style"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// terms are the words of the Chinese texts by their first sign, the long ones first. Windows does not find them by itself.
// The Simplified and the Traditional ones have no word in common that would be wrong in the other texts.
var terms = func() map[rune][][]rune {
	out := map[rune][][]rune{}
	for _, x := range strings.Fields(chinese + traditional) {
		w := []rune(x)
		out[w[0]] = append(out[w[0]], w)
	}
	for _, all := range out {
		slices.SortStableFunc(all, func(a, b []rune) int { return len(b) - len(a) })
	}
	return out
}()

const chinese = `
上半身 文件夹 服务器 追踪器 正中间 不一致
一致 三维 上方 上次 上限 下方 下载 不对 不要 不足 丢失 两侧 中央 中断 中间 串流 之前 互换 今天 仍然 从头 以后 任意 休眠 位置 佩戴 使用 例如 依次 保存 保持 保留 偏差 偏离
停止 停用 允许 充电 光点 全屏 全部 关闭 其他 再次 写入 冲突 准备 准确 出现 分钟 切换 刚刚 删除 前方 加大 加载 包含 匹配 区分 十几 占用 即将 厘米 双击 双脚 反馈 取消 可以 可能
右侧 同步 后台 后方 否则 启动 启用 命名 响应 唤醒 四周 圆圈 圆点 地址 地面 基站 填写 墙面 处理 复位 失败 头显 头部 如果 始终 存储 安全 安装 完成 完整 定位 对齐 寻找 导出 小时
尚未 尝试 左侧 左右 已有 幅度 平移 序列 应用 开始 开机 当前 影响 恢复 截图 房间 所有 手动 手持 手柄 打开 找到 拒绝 拖动 按键 接收 描述 提交 提供 提示 提高 操作 收到 数字 数据 数量
文件 断开 方向 旋转 无法 日志 时间 明天 明显 显存 显示 暂停 暂时 更改 更新 有效 有误 本机 权限 来自 查看 查询 校准 校验 核对 检查 检测到 检测 正在 此处 毫米 没有 沿用 测量 添加 清理 游戏
照片 版本 状态 环顾 生效 电源 电脑 电量 画面 目前 直接 相同 相机 短暂 确定 确认 磁盘 移动 移除 稍后 稳定 空心 空间 窗口 立即 等待 简体 精度 系统 结束 结果 继续 缓慢 编号 缩放
缺少 网络 置于 腰部 自动 至少 范围 蓝牙 补充 表示 要求 视图 视角 视野 角度 记录 设备 设置 识别 语言 请勿 请求 读取 调整 走动 起来 超出 超时 距离 跟着 跟随 跳动 身体 转头 软件 输入
边界 运行 返回 这里 进入 进度 远离 连接 追踪 退出 选择 通常 遮挡 部位 部分 重合 重启 重新 重置 重试 问题 附上 附近 隐私 需要 靠近 面向 频道 首次 驱动 高处 高度 看向 看着 戴上
拿起 戴好 另一份 挡住 卸载 本应用 撤销 连贯 重测 管理员 账户 所在 身份 安装包 图标 托盘 可见 加载项 目录 运动 暂未 发来 获准 额度 注明 只有 还无法 一直 看到 本次 工作
`

const traditional = `
系統管理員 安裝程式 帳戶 身分 不需要 所在 頭戴式裝置 本應用程式 原應用程式 應用程式 驅動程式 附加元件 意見回饋 解除安裝 安全邊界 控制器 追蹤器 基地台 記錄檔 資料夾 伺服器 隱私權 精確度 接收器 長時間 看不到
下載 不明 中斷 之後 今天 仍然 任一 位址 依序 依照 偵測到 偵測 傳來 傳送 儲存 允許 充電 先前 內容 公分 公尺 公釐 分鐘 切換 刪除 剛剛 動作 匯出 十幾 占用 同步 啟動 啟用 喚醒 嘗試
回到 回應 地板 型號 執行 填寫 外觀 失去 寫入 對齊 小時 尚未 手肘 雙腳 復原 恢復 截圖 戴上 戴好 戴著 房間 手動 拒絕 遭到 拖曳 按鍵 接收 收到 數字 數值 新增 旋轉 早上 明顯 時間 暫停 暫時 核對
檔案 檢查 檢視 權限 沒有 測量 滾輪 無法 狀態 獲准 用完 發生 目前 睡眠 短暫 確定 確認 磁碟 稍後 穩定 立體 等待 範圍 系統 結束 網路 編號 緩慢 縮放 繼續 腰部 胸部 頭部 舉到 衝突 裝置
視窗 視角 視野 記錄 設定 註明 語言 調整 讀取 資料 走動 距離 身體 軟體 輸入 轉頭 辨識 追蹤 連線 連貫 逾時 遮擋 選擇 還原 開啟 開始 開機 開關 關閉 電源 電腦 電量 需要 頻道 額度 顯示 驗證 還無法
拿著 看著 偏移 過大 過舊 按兩下 圓點 兩邊 範圍內 問題 描述 測量 序號 如果 如需 這次 這台
`

// tied tells for each sign of a Chinese text that no line may begin with it.
func tied(text []rune) []bool {
	out := make([]bool, len(text))
	tie := func(from, to int) {
		for i := from + 1; i < to; i++ {
			out[i] = true
		}
	}
	for i := 0; i < len(text); i++ {
		for _, w := range terms[text[i]] {
			if len(w) <= len(text)-i && slices.Equal(text[i:i+len(w)], w) {
				tie(i, i+len(w))
				i += len(w) - 1
				break
			}
		}
	}
	quote := -1
	for i, r := range text {
		before := i > 0 && unicode.Is(unicode.Han, text[i-1])
		switch {
		case r == '“' || r == '「':
			quote = i
		case (r == '”' || r == '」') && quote >= 0 && i-quote < 10:
			// The name of a button.
			tie(quote, i+1)
		case r == '的' && (before || i > 0 && strings.ContainsRune("”」", text[i-1])):
			out[i] = true
		case i > 0 && unicode.Is(unicode.Han, r) && strings.ContainsRune("请再未已并仍請並", text[i-1]):
			out[i] = true
		case i > 1 && text[i-1] == ' ' && unicode.IsDigit(text[i-2]) && strings.ContainsRune("座个秒厘毫分個公小", r):
			// A number stays with what it counts.
			out[i] = true
		}
	}
	return out
}

// closing marks belong to the sign before them.
const closing = "、。，；：！？」”"

// A phrase in Japanese ends with one of these.
const ends = "をにはがでとのへもやかてたるいばずくな"

// joined tells if a line in Japanese must not end between the two characters: a line ends after a phrase, not inside one.
func joined(a, b rune) bool {
	hiragana := func(r rune) bool { return r >= 'ぁ' && r <= 'ゖ' }
	katakana := func(r rune) bool { return r >= 'ァ' && r <= 'ヺ' || r == 'ー' }
	kanji := func(r rune) bool { return unicode.Is(unicode.Han, r) }
	letter := func(r rune) bool { return hiragana(r) || katakana(r) || kanji(r) }
	switch {
	case hiragana(b):
		return a == ' ' || a == '」' || letter(a)
	case hiragana(a):
		return kanji(b) && !strings.ContainsRune(ends, a)
	}
	// The last ones belong to the word before: ストリーミング後.
	return (katakana(a) || kanji(a)) && strings.ContainsRune("後中前時用", b) || katakana(a) && katakana(b) || kanji(a) && kanji(b)
}

// whole prepares a text that can take more than one line. Chinese and Japanese have no spaces, so a line could end inside a
// word. The words of Chinese and the phrases of Japanese stay together.
func whole(l words.Lang, t string) string {
	if !l.Dense() {
		return t
	}
	text := []rune(t)
	var ties []bool
	if l != words.Japanese {
		ties = tied(text)
	}
	var b strings.Builder
	for i, r := range text {
		// Balanced lines can leave a full stop alone at the beginning of the next one.
		if i > 0 && (strings.ContainsRune(closing, r) || ties != nil && ties[i] || ties == nil && begun(text, i)) {
			b.WriteRune('\u2060')
		}
		b.WriteRune(r)
	}
	return b.String()
}

// begun tells if a line in Japanese must not begin with this sign.
func begun(text []rune, i int) bool {
	if text[i] == '台' && text[i-1] == ' ' {
		return true
	}
	again := text[i] == 'も' && i+1 < len(text) && text[i+1] == 'う'
	return !again && joined(text[i-1], text[i])
}

// parts are the pieces of a prepared text that have to stay in one line.
func parts(t string) (out []string) {
	text := []rune(t)
	begin := 0
	for i := 1; i < len(text); i++ {
		last, r := text[i-1], text[i]
		splits := last > 0x2E80 || r > 0x2E80 || last == ' '
		if !splits || last == '\u2060' || r == '\u2060' || strings.ContainsRune(closing, r) || strings.ContainsRune("「“", last) {
			continue
		}
		out = append(out, string(text[begin:i]))
		begin = i
	}
	return append(out, string(text[begin:]))
}

func widest(t string) string {
	return strings.TrimSpace(slices.MaxFunc(parts(t), func(a, b string) int { return cmp.Compare(signs(a), signs(b)) }))
}

// signs is how wide a text is, in signs of Chinese.
func signs(t string) (n float64) {
	for _, r := range strings.ReplaceAll(t, "\u2060", "") {
		n += pick(r < 0x2E80, .55, 1)
	}
	return n
}

// evenly makes the lines about equally long. row is how many signs fit in one. Not where a line would become shorter than a
// part of the text that must stay together: the system cuts it then.
func evenly(l words.Lang, prepared string, row float64) s.Attr {
	return s.Balance(even(l, prepared, row))
}

func even(l words.Lang, prepared string, row float64) bool {
	if !l.Dense() {
		return true
	}
	lines, line := 1., 0.
	for _, x := range parts(prepared) {
		if line > 0 && line+signs(strings.TrimSpace(x)) > row {
			lines, line = lines+1, 0
		}
		line += signs(x)
	}
	return signs(widest(prepared))+.5 <= signs(prepared)/lines
}

// keepWords is a text in Korean whose lines break only between words. MyGo breaks them so in the window, but knows no language
// where it only measures.
func keepWords(t string) string {
	var b strings.Builder
	last := ' '
	for _, r := range t {
		if unicode.IsLetter(last) && unicode.IsLetter(r) && (unicode.Is(unicode.Hangul, last) || unicode.Is(unicode.Hangul, r)) {
			b.WriteRune('\u2060')
		}
		b.WriteRune(r)
		last = r
	}
	return b.String()
}
