package main

import (
	"fmt"
	"math"
	"runtime/debug"
	"strings"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/truth"
)

const (
	wordsTitle     = "手柄误差测量"
	wordsIntro     = "先把一个追踪器或手柄绑紧在头显上，戴好头显，站到房间中间。\n接下来照着语音做就行。每听到“叮”一声，就是这一步成了。"
	wordsNoSteamVR = "连不上 SteamVR。请打开 SteamVR 和 Overlap，我会自动继续。"
	wordsRestart   = "两个都开着还看到这句话，就重启一次 SteamVR。"
	wordsVersion   = "Overlap 的版本对不上。请装好最新版，再重启 SteamVR。"
	wordsAgain     = "想再测一次，就按回车键。不测了，直接关掉窗口。"
	wordsNoVoice   = "（这次没有语音，请看屏幕。）"
	wordsEnglish   = "（这台电脑没有中文语音，会说英文：up 上，left 左，down 下，right 右，walk 走。）"

	englishWait   = "Not ready. Please look at the computer."
	englishFailed = "No result. Please look at the computer."
)

// waits tells the states in which the user has something else to do than to look somewhere.
func waits(s truth.Say) bool {
	return s == truth.Headset || s == truth.Alignment || s == truth.Device
}

// sayWords is the one thing to do now.
func sayWords(s truth.Status) string {
	switch s.Say {
	case truth.Headset:
		return "SteamVR 里没有头显的画面。请戴好头显，连上 SteamVR。"
	case truth.Alignment:
		return "Overlap 现在没有在对齐。请先完成对齐，我会自动继续。"
	case truth.Device:
		return "SteamVR 里看不到追踪器或手柄。请打开绑在头显上的那一个。"
	case truth.Level:
		return "先平视前方，等下一条提示。"
	case truth.Up:
		if s.Looks == 0 {
			return "准备好以后，抬头看天花板，停住。"
		}
		return "抬头看天花板，停住。"
	case truth.Left:
		return "看左边，停住。"
	case truth.Down:
		return "低头看前面的地板，停住。"
	case truth.Right:
		return "看右边，停住。"
	case truth.Walk:
		if s.Place == 1 {
			return "走两步，换个地方站好。"
		}
		return "再走两步，换到第三个地方站好。"
	}
	return ""
}

func hintWords(s truth.Status) string {
	switch s.Hint {
	case truth.Still:
		return "停住别动，等“叮”一声。"
	case truth.Hidden:
		return "基站看不到绑着的设备。别挡住它，保持这个姿势。"
	case truth.Further:
		switch s.Say {
		case truth.Up:
			return "头再抬高一点。"
		case truth.Left:
			return "再往左转一点。"
		case truth.Down:
			return "头再低一点。"
		case truth.Right:
			return "再往右转一点。"
		case truth.Walk:
			return "再走远一点。走不开就站着别动，等一会儿。"
		}
	}
	return ""
}

func sayEnglish(s truth.Status) string {
	switch s.Say {
	case truth.Level:
		return "Look straight ahead."
	case truth.Up:
		return "Look up."
	case truth.Left:
		return "Look left."
	case truth.Down:
		return "Look down."
	case truth.Right:
		return "Look right."
	case truth.Walk:
		return "Walk two steps."
	}
	return englishWait
}

func hintEnglish(s truth.Status) string {
	if s.Hint == truth.Further {
		return "A little more."
	}
	return "Hold still."
}

func failureWords(f truth.Failure, r truth.Result) string {
	switch f {
	case truth.NotTied:
		return "没有数字：没发现跟着头一起动的设备，请把一个追踪器或手柄绑紧在头显上，再测一次。"
	case truth.LooseTied:
		return "没有数字：绑在头显上的设备松动了，请绑紧一点，再测一次。"
	case truth.NotSeen:
		return "没有数字：基站经常看不到绑着的设备，请把它绑到头顶上露出来的地方，再测一次。"
	case truth.Jumped:
		return "没有数字：头显的定位刚才跳了一下，不用重新绑，直接再测一次。"
	case truth.FewLooks:
		if r.UpDown {
			return "没有数字：头的动作太小，下次请多抬头、多低头，再测一次。"
		}
		return "没有数字：头的动作太小，下次请向上下左右都多转一点，再测一次。"
	}
	return "没有数字：这次没有测成，请再测一次。"
}

func mm(v float64) int { return int(math.Round(v * 1000)) }

// sides names the side to which the devices are shown, when there is one.
func sides(e truth.Error) string {
	most := max(math.Abs(e.Mean[0]), math.Abs(e.Mean[1]), math.Abs(e.Mean[2]))
	if e.Mean.Len() < e.Size/2 {
		return ""
	}
	var out []string
	for i, w := range [3][2]string{{"右", "左"}, {"高", "低"}, {"近", "远"}} {
		if v := e.Mean[i]; v > most/2 {
			out = append(out, "偏"+w[0])
		} else if v < -most/2 {
			out = append(out, "偏"+w[1])
		}
	}
	return strings.Join(out, "、")
}

// resultWords has some lines, and then the one sentence.
func resultWords(r truth.Result) (lines []string, last string) {
	var each []string
	low, high := math.Inf(1), 0.0
	for _, p := range r.Places {
		each = append(each, fmt.Sprint(mm(p.Size)))
		low, high = min(low, p.Size), max(high, p.Size)
	}
	if len(each) == 1 {
		lines = append(lines, "只测了一个位置，没法比较房间里的不同地方。")
	} else {
		text := fmt.Sprintf("%d 个位置的误差：%s 毫米。", len(each), strings.Join(each, "、"))
		if r.Uneven && high-low > 0.005 {
			text += "房间里不同的地方真的不一样。"
		}
		lines = append(lines, text)
	}
	lines = append(lines, fmt.Sprintf("这个数字本身可能差 %d 毫米左右。左右远近，以你刚开始时面对的方向为准。", max(1, mm(r.All.SD))))
	if r.Corrected > 0.01 {
		lines = append(lines, fmt.Sprintf("测量的时候，Overlap 把设备挪动了 %d 毫米，所以数字是前后的平均。", mm(r.Corrected)))
	}
	if r.SlipP > 0 {
		lines = append(lines, fmt.Sprintf("绑着的设备中途松动了一点（大约 %d 毫米、%.0f 度），所以这次的数字没那么准。", mm(r.SlipP), geo.Deg(r.SlipR)))
	}
	size := mm(r.All.Size)
	switch side := sides(r.All); {
	case r.All.Size <= r.All.SD:
		last = fmt.Sprintf("手上的误差大约 %d 毫米，小到看不出偏向哪一边。", size)
	case side == "":
		last = fmt.Sprintf("手上的误差大约 %d 毫米，没有固定偏向哪一边。", size)
	default:
		last = fmt.Sprintf("手上的误差大约 %d 毫米：手柄显示的位置比真手%s。", size, side)
	}
	return lines, last
}

// report is the text of the result file.
func report(at time.Time, s truth.Status, r truth.Result, device int, lines []string, last string) string {
	var b strings.Builder
	p := func(format string, a ...any) { fmt.Fprintf(&b, format+"\n", a...) }
	p("%s  %s", wordsTitle, at.Format("2006-01-02 15:04"))
	p("")
	p("%s", last)
	for _, l := range lines {
		p("%s", l)
	}
	row := func(name string, e truth.Error) {
		p("%s：平均 %.1f 毫米，最差的点 %.1f；向右 %+.1f，向上 %+.1f，向自己 %+.1f；歪 %.2f 度；这些数本身可能差 %.1f",
			name, e.Size*1000, e.Most*1000, e.Mean[0]*1000, e.Mean[1]*1000, e.Mean[2]*1000, geo.Deg(e.Turn), e.SD*1000)
	}
	p("")
	if s.Failure == truth.NoFailure {
		row("合起来", r.All)
		for i, e := range r.Places {
			row(fmt.Sprintf("位置 %d", i+1), e)
		}
		p("误差 = 手柄显示的位置减去真实位置，在头前 0.3 到 0.7 米、头下 0.25 米的六个点上算。")
		p("")
		p("这个方法看不到的：")
		p("1. 跟着头一起动的误差。例如头显报的头部位置本身偏了，会被当成“设备就绑在那里”。")
		p("2. 头动得快时的延迟。这里只用头停住的时刻。")
		p("3. 两套定位的大小比例不一样。每差 1 %%，手上还会多大约 5 毫米。")
	} else {
		p("原因：%s", s.Failure)
	}
	p("")
	p("停住 %d 次，设备编号 %d", r.Holds, device)
	p("两套定位之间剩下的差：%.1f 毫米，%.2f 度", r.RestP*1000, geo.Deg(r.RestR))
	if r.SlipP > 0 || r.SlipR > 0 {
		p("设备中途移动了大约 %.0f 毫米、%.1f 度", r.SlipP*1000, geo.Deg(r.SlipR))
	}
	p("测量期间软件自己移动设备：最多 %.1f 毫米", r.Corrected*1000)
	p("程序：%s", revision())
	return b.String()
}

// revision is the commit from which this program was built.
func revision() string {
	info, ok := debug.ReadBuildInfo()
	if ok {
		for _, s := range info.Settings {
			if s.Key == "vcs.revision" {
				return s.Value
			}
		}
	}
	return "未知"
}
