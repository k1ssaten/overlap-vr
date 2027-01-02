package look

import (
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// TestNews: the button of an update tells what is new, to the pointer and to a screen reader. It fits in
// every language and size, also when the news are as long as they can be.
func TestNews(t *testing.T) {
	f := frame(t, "ceiling/search")
	// tools/release_news.py takes no longer ones.
	long := map[string][]string{
		"en": slices.Repeat([]string{strings.Repeat("Longer news ", 7)[:80]}, 4),
		"zh": slices.Repeat([]string{strings.Repeat("更长的新内容", 7)[:120]}, 4), "zh-Hant": slices.Repeat([]string{strings.Repeat("更長的新內容", 7)[:120]}, 4),
		"ja": slices.Repeat([]string{strings.Repeat("長い更新内容", 7)[:120]}, 4), "ko": slices.Repeat([]string{strings.Repeat("긴 새 소식 ", 7)[:88]}, 4),
	}
	for _, l := range tongues {
		for _, size := range sizes {
			var bad problems
			p := play(l, size[0], size[1], false)
			p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			for name, news := range map[string]map[string][]string{"news": news, "long": long} {
				f.Status.Update = engine.Update{PC: "0.13.1", Stage: "ready", News: news}
				p.show(f)
				o := p.win.page.Peek().Offer
				first, button := whole(l, o.News[0]), o.Button.Text
				at, _ := p.AccessByRole(ui.RoleButton, button)
				bad.add(strings.Contains(at.Description, o.News[0]) && strings.Contains(at.Description, o.Then), "%s: a screen reader hears %q", name, at.Description)
				bad.add(!p.Tester.HasText(first), "%s: the news are open", name)
				narrow := layoutOf(ui.Size{Width: size[0], Height: size[1]}).narrow
				if narrow {
					// It can stand below the edge of the page.
					err := p.Click(o.Text)
					for range 20 {
						if err == nil {
							break
						}
						p.Scroll(ui.Point{X: 60, Y: size[1] / 2}, 0, 20)
						err = p.Click(o.Text)
					}
					bad.add(err == nil, "%s: no line to press: %v", name, err)
				} else {
					p.Hover(button)
				}
				p.Advance(time.Second)
				p.Frame()
				after, _ := p.AccessByRole(ui.RoleButton, button)
				bad.add(narrow || after.Bounds == at.Bounds, "%s: the button moves from %v to %v", name, at.Bounds, after.Bounds)
				for _, x := range append(o.News, o.Then) {
					// A narrow page scrolls.
					r, ok := p.Find(whole(l, x))
					bad.add(ok && r.X >= 12 && r.X+r.W <= size[0]-12 && (narrow || r.Y >= BarHeight+36 && r.Y+r.H <= after.Bounds.Y-24), "%s: %v %+v for %q", name, ok, r, x)
				}
				// They stand in the place of the words, and not over them.
				_, words := p.AccessByRole(ui.RoleHeading, p.win.page.Peek().Title)
				bad.add(words == narrow, "%s: the words of the page are there: %v", name, words)
				p.Key(0, ui.KeyEscape)
				p.Advance(time.Second)
				bad.add(!p.Tester.HasText(first), "%s: Escape does not close the news", name)
				p.MoveTo(ui.Point{X: 2, Y: 2})
				p.Advance(time.Second)
			}
			report(t, bad, "%v %v", l, size)
			p.Close()
		}
	}
	p := play(words.Chinese, 980, 660, false)
	defer p.Close()
	hover := func(news map[string][]string) {
		f.Status.Update.News = news
		p.MoveTo(ui.Point{X: 2, Y: 2})
		p.show(f)
		p.Advance(time.Second)
		p.Hover("更新")
		p.Advance(time.Second)
	}
	then := whole(words.Chinese, "应用将重启")
	if hover(nil); !p.HasText(then) {
		t.Error("without news it does not tell what the update does")
	}
	if hover(map[string][]string{"en": {"Only English."}}); !p.HasText("Only English.") {
		t.Error("no news in English where there are none in Chinese")
	}
	hover(news)
	first := whole(words.Chinese, news["zh"][0])
	title := func() bool { _, ok := p.AccessByRole(ui.RoleHeading, p.win.page.Peek().Title); return ok }
	if !p.HasText(first) || title() {
		t.Errorf("the news do not take the place of the words: %v", p.Texts())
	}
	// The words come back as soon as the pointer goes to them.
	p.MoveTo(ui.Point{X: 60, Y: 200})
	p.Advance(time.Second)
	if p.HasText(first) || !title() {
		t.Error("the news stay without the pointer")
	}
	// A pointer that passes opens nothing.
	p.Hover("更新")
	p.Advance(100 * time.Millisecond)
	p.MoveTo(ui.Point{X: 700, Y: 300})
	p.Advance(time.Second)
	if p.HasText(first) {
		t.Error("the news open for a pointer that passes")
	}
	p.Hover("更新")
	p.Advance(time.Second)
	// A press begins the update. A bar takes the place of the button.
	p.Click("更新")
	f.Status.Update.Stage, f.Status.Update.Downloaded, f.Status.Update.Total = "downloading", 5<<20, 10<<20
	p.show(f)
	p.Advance(time.Second)
	_, button := p.AccessByRole(ui.RoleButton, "更新")
	if !slices.Contains(p.app.did, words.UpdatePC) || !p.HasText(first) || !p.HasText("正在下载 0.13.1") || !p.HasText("5.0 / 10.0 MB") || button {
		t.Errorf("after the press: %v %v", p.app.did, p.Texts())
	}
	p.MoveTo(ui.Point{X: 700, Y: 300})
	p.Advance(time.Second)
	if p.HasText(first) || !p.HasText("正在下载 0.13.1") {
		t.Errorf("the news stay over the page while it loads: %v", p.Texts())
	}
}

// TestCheck: a press looks for a newer version at once, also while the app does not look by itself. What it found leads to
// the page.
func TestCheck(t *testing.T) {
	f := frame(t, "ceiling/settled")
	p, x := play(words.Chinese, 980, 700, false), sheetWords[words.Chinese]
	defer p.Close()
	p.show(f)
	p.win.open()
	p.Advance(time.Second)
	press := func(text string) {
		t.Helper()
		if err := p.Click(x.updates + " " + text); err != nil {
			t.Error(err)
		}
		p.Advance(time.Second / 2)
	}
	if press("立即检查"); !slices.Contains(p.app.did, words.CheckUpdate) {
		t.Errorf("a press does nothing: %v", p.app.did)
	}
	for check, says := range map[string]string{"checking": "正在检查", "latest": "已是最新", "failed": "检查失败，重试"} {
		f.Status.Update = engine.Update{Check: check}
		p.show(f)
		p.app.did = nil
		press(says)
		if (len(p.app.did) == 0) != (check == "checking") {
			t.Errorf("%s: %v", check, p.app.did)
		}
	}
	f.Status.Update = engine.Update{PC: "0.13.2", Stage: "ready"}
	p.show(f)
	p.app.did = nil
	if press("新版本 0.13.2"); p.win.settings.Peek() || len(p.app.did) != 0 {
		t.Errorf("a newer version does not lead to the page, or begins at once: %v", p.app.did)
	}
}
