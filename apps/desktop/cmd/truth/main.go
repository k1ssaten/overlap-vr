// Command truth measures the real error of the aligned devices at the hands: one device is tied to the headset, and the
// user looks up, left, down and right in three places. It only reads the memory of the driver. It is a tool for tests
// and not a part of the installer.
package main

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime/debug"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/clock"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/truth"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

const (
	pollEvery = 4 * time.Millisecond
	openEvery = time.Second
	settled   = 0.3 // s: a state is shown when it has lasted so long, so that nothing flickers
)

// tool has all that a test exchanges.
type tool struct {
	watch func() (vr.Viewer, error)
	now   func() float64
	sleep func(time.Duration)
	date  func() time.Time
	face  *face
	dirs  []string // for the files: the first one that can be written
}

func main() {
	if len(os.Args) == 2 && os.Args[1] == voiceArg {
		speak(os.Stdin)
		return
	}
	prepareConsole()
	f := &face{out: os.Stdout, clear: clearsScreen(), voice: newVoice(), beep: beep}
	// Whatever goes wrong, the window must stay and say it.
	defer func() {
		if r := recover(); r != nil {
			f.end("程序出错了，请把这一屏拍下来。", englishFailed, fmt.Sprintf("%v\n%s", r, debug.Stack()))
			waitForEnter()
		}
	}()
	t := &tool{watch: vr.Watch, now: clock.Now, sleep: time.Sleep, date: time.Now, face: f, dirs: []string{os.TempDir()}}
	if exe, err := os.Executable(); err == nil {
		t.dirs = append([]string{filepath.Dir(exe)}, t.dirs...)
	}
	for {
		t.measure()
		if !waitForEnter() {
			return
		}
	}
}

// measure leads through one measurement and shows its result.
func (t *tool) measure() {
	for !t.follow(t.connect()) {
	}
}

// connect waits for SteamVR.
func (t *tool) connect() vr.Viewer {
	for {
		v, err := t.watch()
		if err == nil {
			return v
		}
		if errors.Is(err, vr.ErrVersion) {
			t.face.wait(wordsVersion, "", t.now())
		} else {
			t.face.wait(wordsNoSteamVR, wordsRestart, t.now())
		}
		t.sleep(openEvery)
	}
}

// follow returns false when SteamVR has ended before the measurement was finished.
func (t *tool) follow(v vr.Viewer) bool {
	defer v.Close()
	guide := truth.NewGuide()
	rec := &recorder{}
	var last truth.Status
	since := t.now()
	for {
		frame, err := v.Poll()
		now := t.now()
		if err != nil {
			if rec.looks > 0 {
				rec.save(t.dirs, t.date(), "")
			}
			return false
		}
		moved, on := v.Moved()
		s := guide.Step(frame, moved, on, now)
		rec.add(frame, moved, on, s, now)
		if s.Say != last.Say || s.Hint != last.Hint || s.Looks != last.Looks {
			if s.Looks > last.Looks {
				t.face.beep(soundLook)
			}
			since = now
		}
		last = s
		if s.Say == truth.Finished {
			t.finish(guide, s, rec)
			return true
		}
		if now-since >= settled || s.Looks > 0 && !waits(s.Say) {
			t.face.show(s, now)
		}
		t.sleep(pollEvery)
	}
}

func (t *tool) finish(g *truth.Guide, s truth.Status, rec *recorder) {
	r, device := g.Result()
	at := t.date()
	last, english := "", englishFailed
	var lines []string
	if s.Failure != truth.NoFailure {
		last = failureWords(s.Failure, r)
		t.face.beep(soundNo)
	} else {
		lines, last = resultWords(r)
		english = fmt.Sprintf("Finished. %d millimeters.", mm(r.All.Size))
		t.face.beep(soundDone)
	}
	path, err := rec.save(t.dirs, at, report(at, s, r, device, lines, last)+fmt.Sprintf("语音代码：%x\n", t.face.voice.Silent()))
	if err != nil {
		lines = append(lines, "结果没有存成文件，请把这一屏拍下来。")
	} else {
		lines = append(lines, "结果和原始数据存在："+path)
	}
	t.face.end(last, english, append(lines, wordsAgain)...)
}
