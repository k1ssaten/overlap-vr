package look

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/feedback"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// mail is a server that takes nothing. It counts what would have been sent.
type mail struct {
	state feedback.State
	sent  []feedback.State
	saves int
	fail  error
}

func (m *mail) State() feedback.State { return m.state }
func (m *mail) Edit(text, contact string, files bool) {
	// As in feedback.Client: the same draft keeps its failure.
	if m.state.Text == text && m.state.Contact == contact && m.state.Files == files {
		return
	}
	m.state = feedback.State{Phase: "idle", Text: text, Contact: contact, Files: files, Screenshots: m.state.Screenshots}
}
func (m *mail) Submit(text, contact string, files bool) {
	m.Edit(text, contact, files)
	m.sent = append(m.sent, m.state)
	m.state.Phase = "collecting"
}
func (m *mail) Cancel()     { m.state.Phase = "idle" }
func (m *mail) Reset()      { m.state = feedback.State{Phase: "idle", Files: true} }
func (m *mail) Save() error { m.saves++; return m.fail }
func (m *mail) PickScreenshot() error {
	if m.fail == nil {
		m.state.Screenshots++
	}
	return m.fail
}
func (m *mail) RemoveScreenshot(int) { m.state.Screenshots-- }

func newMail() *mail { return &mail{state: feedback.State{Phase: "idle", Files: true}} }

// TestReport goes through the whole page in all languages and sizes.
func TestReport(t *testing.T) {
	for _, l := range tongues {
		for _, size := range sizes {
			p, m := play(l, size[0], size[1], false), newMail()
			p.SetPreferences(ui.Preferences{ReduceMotion: true, TextScale: 1})
			p.app.mail = m
			x, set := reportWords[l], sheetWords[l]
			var bad problems
			place := func(name string) {
				p.Advance(time.Second)
				for i, a := range p.leaves() {
					b := boxOf(a.UnclippedBounds)
					bad.add(b.left >= -.5 && b.right <= float64(size[0])+.5, "%s: %q is outside the window", name, a.Name)
					for _, o := range p.leaves()[i+1:] {
						if a.Bounds.H > 0 && o.Bounds.H > 0 && !p.overRoom(a, o) {
							bad.add(!boxOf(a.Bounds).hits(boxOf(o.Bounds), -.5), "%s: %q is on %q", name, o.Name, a.Name)
						}
					}
				}
			}
			click := func(name string) {
				// What is under the edge of a low window can be reached.
				for range 40 {
					a, ok := p.AccessNamed(name)
					mid := a.UnclippedBounds.Y + a.UnclippedBounds.H/2
					if !ok || a.Bounds.H > 0 && a.Bounds.Y+2 < mid && mid < a.Bounds.Y+a.Bounds.H-2 {
						break
					}
					p.Scroll(ui.Point{X: 60, Y: BarHeight + 70}, 0, pick[float32](mid < size[1]/2, -20, 20))
				}
				bad.add(p.Click(name) == nil, "no way to %q", name)
				p.Advance(time.Second / 2)
			}
			p.show(frame(t, "ceiling/settled"))
			p.Key(ui.Cmd, ui.KeyComma)
			p.Advance(time.Second)
			bad.add(!p.HasText(set.export), "two ways to tell the same")
			click(x.title)
			place("empty")
			bad.add(p.HasText(x.filesWhy), "it does not say what goes along")
			p.Click(x.send)
			bad.add(len(m.sent) == 0, "it sends an empty text")
			// The logs can be taken at any time. It takes some seconds, and nothing else happens.
			was, act := p.win.away, func() {}
			p.win.away = func(f func()) { act = f }
			click(set.export + " " + set.write)
			place("exports")
			_, still := p.AccessNamed(set.export + " " + set.write)
			bad.add(p.HasText(set.exporting) && !still, "it does not tell that it works")
			p.Click(set.export + " " + set.exporting)
			act()
			p.win.away = was
			p.Advance(time.Second / 2)
			place("exported")
			bad.add(m.saves == 1 && len(m.sent) == 0 && p.HasText(x.saved) && p.HasText(set.write), "%d files, %d sent", m.saves, len(m.sent))
			click(x.what)
			p.Type("The left controller is off")
			p.Advance(time.Second / 2)
			bad.add(!p.HasText(x.saved), "old news")
			click(set.export + " " + set.write)
			bad.add(m.saves == 2 && len(m.sent) == 0 && m.state.Text != "" && p.HasText(x.saved), "the draft is gone: %+v", m.state)
			m.fail = errors.New("no room on the disk")
			click(set.export + " " + set.write)
			bad.add(!p.HasText(x.saved) && p.HasText("no room on the disk"), "a failure is not told")
			m.fail = nil
			bad.add(m.state.Text == "The left controller is off" && len(m.sent) == 0, "no draft, or it was sent: %+v", m.state)
			p.Key(ui.Cmd, ui.KeyEnter)
			p.Advance(time.Second / 2)
			bad.add(len(m.sent) == 0, "keys in the text send it")
			for range 3 {
				click(x.add)
			}
			bad.add(m.state.Screenshots == 3 && !p.HasText(x.add), "%d screenshots", m.state.Screenshots)
			place("full")
			// The page can close. The draft stays.
			p.Key(0, ui.KeyEscape)
			p.Advance(time.Second)
			bad.add(p.win.settings.Peek() && !p.win.telling.Peek(), "it does not lead back to the settings")
			p.win.tell()
			place("again")
			click(x.send)
			bad.add(len(m.sent) == 1 && m.sent[0].Files && m.sent[0].Screenshots == 3 && m.sent[0].Contact == "" && p.HasText(x.sending), "sent %+v", m.sent)
			m.state.Phase, m.state.Part = "sending", .4
			place("sends")
			click(x.cancel)
			bad.add(p.HasText(x.title) && m.state.Text != "", "no way back from sending")
			for code, why := range x.wrong {
				m.state.Phase, m.state.Code = "failed", code
				p.win.telling.Set(false)
				p.Advance(time.Second / 10)
				p.win.tell()
				place(code)
				bad.add(p.HasText(why), "%s is not explained", code)
			}
			click(set.export + " " + set.write)
			bad.add(m.saves == 4 && p.HasText(x.saved), "the logs were not saved")
			click(x.again)
			bad.add(len(m.sent) == 2, "no second attempt")
			m.state.Phase, m.state.Number, m.state.Headset = "done", "7K2F3PX", "none"
			place("done")
			bad.add(p.HasText("7K2F3PX") && p.HasText(x.onlyPC), "no number, or it hides that the headset is missing")
			// Nobody can add what the headset did not have.
			m.state.Headset = "partial"
			p.win.telling.Set(false)
			p.Advance(time.Second / 10)
			p.win.tell()
			p.Advance(time.Second)
			bad.add(p.HasText("7K2F3PX") && p.HasText(x.someHeadset) && !p.HasText(x.onlyPC), "it asks for logs that it has, or hides that some are missing")
			click(x.done)
			bad.add(m.state.Text == "" && !p.win.telling.Peek(), "the sent draft stays")
			// From a page it leads back to the page.
			p.win.settings.Set(false)
			p.win.run(words.Feedback)
			p.Advance(time.Second)
			bad.add(p.HasText(x.title) && len(p.app.did) == 0, "the button of a page does something else")
			click(x.back)
			bad.add(!p.win.settings.Peek(), "it does not lead back to the page")
			report(t, bad, "%v %v", l, size)
			p.Close()
		}
	}
}

// A screenshot that cannot be read is told where it was chosen.
func TestBadScreenshot(t *testing.T) {
	p, m := play(words.English, 980, 660, false), newMail()
	defer p.Close()
	m.fail, p.app.mail = errors.New("no"), m
	p.show(frame(t, "ceiling/settled"))
	p.win.tell()
	p.Advance(time.Second)
	x := reportWords[words.English]
	if err := p.Click(x.add); err != nil {
		t.Fatal(err)
	}
	p.Advance(time.Second)
	if !p.HasText(x.noShot) || m.state.Screenshots != 0 {
		t.Error("nobody is told")
	}
}

// Without an address for it the user can still export.
func TestExportOnly(t *testing.T) {
	p := play(words.English, 980, 660, false)
	defer p.Close()
	p.show(frame(t, "ceiling/settled"))
	p.Key(ui.Cmd, ui.KeyComma)
	p.Advance(time.Second)
	if !p.HasText(sheetWords[words.English].export) {
		t.Error("no way to export")
	}
	p.Key(0, ui.KeyEscape)
	p.win.run(words.Feedback)
	p.Advance(time.Second)
	if p.app.exports != 1 || len(p.app.did) != 0 {
		t.Errorf("the button of a page exports %d times and does %v", p.app.exports, p.app.did)
	}
}

// REPORT_PICTURES is a folder for pictures of the page, REPORT the languages and the themes: "zh en;light dark".
func TestReportPictures(t *testing.T) {
	folder := os.Getenv("REPORT_PICTURES")
	if folder == "" {
		t.Skip("set REPORT_PICTURES and REPORT to draw pictures")
	}
	tongue, theme, _ := strings.Cut(os.Getenv("REPORT"), ";")
	texts := map[string]string{
		"zh": "左手柄偏高约 5 厘米，晚上 9 点左右出现。重新串流后恢复，过几分钟又出现。",
		"en": "The left controller is about 5 cm too high since 9 pm. A new stream repairs it for some minutes.",
		"ja": "21 時ごろから、左のコントローラーが約 5 cm 高く表示されます。ストリーミングし直すと直りますが、数分で再発します。",
		"ko": "저녁 9시쯤부터 왼쪽 컨트롤러가 약 5cm 높게 표시됩니다. 스트리밍을 다시 시작하면 잠시 괜찮아집니다.",
	}
	for l := range strings.FieldsSeq(tongue) {
		for th := range strings.FieldsSeq(theme) {
			for i, x := range []struct {
				name  string
				state feedback.State
			}{
				{"1-empty", feedback.State{Phase: "idle", Files: true}},
				{"2-filled", feedback.State{Phase: "idle", Files: true, Text: texts[l], Screenshots: 2}},
				{"3-sending", feedback.State{Phase: "sending", Part: .62, Files: true}},
				{"4-failed", feedback.State{Phase: "failed", Code: "network", Files: true, Text: texts[l], Screenshots: 2}},
				{"5-sent", feedback.State{Phase: "done", Number: "7K2F3PX", Headset: "none", Files: true}},
				{"6-page", feedback.State{Phase: "idle", Files: true}},
			} {
				_ = i
				p, m := play(words.Of(l), 980, 660, th == "dark"), newMail()
				p.SetScale(2)
				m.state, p.app.mail = x.state, m
				f := frame(t, "ceiling/settled")
				if x.name == "6-page" {
					f = frame(t, "four/disputed")
				}
				f.Status.Update = engine.Update{}
				p.show(f)
				if x.name != "6-page" {
					p.win.tell()
				}
				p.Advance(time.Second)
				save(t, filepath.Join(folder, x.name+"."+l+"."+th+".png"), p.picture(2))
				p.Close()
			}
		}
	}
}

// TestSleepingHeadset: who has taken the headset off to write learns how its logs can still go along, and can send at once.
func TestSleepingHeadset(t *testing.T) {
	for _, l := range tongues {
		p, m, x := play(l, 900, 640, false), newMail(), reportWords[l]
		p.app.mail = m
		p.app.about.Headsets = []Paired{{"x-69a5", "B3110"}}
		f := frame(t, "ceiling/settled")
		says := func(text string) bool {
			p.show(f)
			p.Advance(time.Second / 2)
			return p.HasText(whole(l, x.filesWhy+"\n"+text))
		}
		f.Status.HeadsetAsleep = true
		p.show(f)
		p.win.run(words.Feedback)
		if !says(x.asleep) {
			t.Errorf("%v: it does not tell that the headset sleeps", l)
		}
		p.win.letter.text.Set("The left controller is off")
		p.Advance(time.Second / 2)
		if p.Click(x.send) != nil || len(m.sent) != 1 {
			t.Errorf("%v: the feedback cannot be sent", l)
		}
		m.state.Phase = ""
		p.win.follow()
		// Without the logs there is nothing to tell.
		p.win.letter.files.Set(false)
		p.Advance(time.Second / 2)
		if says(x.asleep) {
			t.Errorf("%v: it speaks of logs that do not go along", l)
		}
		p.win.letter.files.Set(true)
		f.Status.HeadsetAsleep, f.Status.View.Linked = false, false
		if !says(x.offline) {
			t.Errorf("%v: it does not tell that the headset is offline", l)
		}
		f.Status.View.Linked = true
		p.show(f)
		p.Advance(time.Second / 2)
		if !p.HasText(whole(l, x.filesWhy)) {
			t.Errorf("%v: the headset is back, and the line stays", l)
		}
		p.Close()
	}
}
