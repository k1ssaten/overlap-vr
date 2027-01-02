package main

import (
	"fmt"
	"io"
	"strings"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/truth"
)

// face tells the user what to do, on the screen and with a voice: somebody who wears the headset does not see the screen.
type face struct {
	out   io.Writer
	clear bool // the console knows how to clear the screen
	voice voice
	beep  func(sound)

	shown  string
	said   string
	saidAt float64
}

type voice interface {
	// Say ends the last sentence and begins this one, in English when this computer has no Chinese voice.
	Say(text, english string)
	Chinese() bool
	// Silent is not 0 when nothing can be heard: a code of Windows, or 1.
	Silent() uint32
}

// patient is how often an instruction without a hint is repeated, s.
const patient = 15.0

// show the state of the guide. It may be called all the time.
func (f *face) show(s truth.Status, now float64) {
	say, hint := sayWords(s), hintWords(s)
	small := ""
	switch {
	case waits(s.Say):
	case s.Looks == 0:
		small = wordsIntro
	default:
		small = fmt.Sprintf("第 %d 个位置，一共 3 个。", s.Place+1)
	}
	f.draw(say, hint, small, f.note())
	if hint != "" {
		f.speak(hint, hintEnglish(s), now, truth.Again)
	} else {
		f.speak(say, sayEnglish(s), now, patient)
	}
}

// wait shows what is missing before the guide can begin.
func (f *face) wait(words, small string, now float64) {
	f.draw(words, small, f.note())
	f.speak(words, englishWait, now, 4*patient)
}

func (f *face) note() string {
	if f.voice.Silent() != 0 {
		return wordsNoVoice
	}
	if !f.voice.Chinese() {
		return wordsEnglish
	}
	return ""
}

func (f *face) speak(text, english string, now, again float64) {
	if text == f.said && now-f.saidAt < again {
		return
	}
	f.said, f.saidAt = text, now
	f.voice.Say(text, english)
}

func (f *face) draw(parts ...string) {
	var b strings.Builder
	b.WriteString(wordsTitle + "\n")
	for _, p := range parts {
		if p != "" {
			b.WriteString("\n" + p + "\n")
		}
	}
	if b.String() == f.shown {
		return
	}
	f.shown = b.String()
	if f.clear {
		io.WriteString(f.out, "\x1b[2J\x1b[3J\x1b[H")
	} else {
		io.WriteString(f.out, "\n\n")
	}
	io.WriteString(f.out, f.shown)
}

// end shows the result. The sentence that counts is the last line.
func (f *face) end(last, english string, lines ...string) {
	f.shown = ""
	f.draw(append(lines, last)...)
	f.shown, f.said = "", ""
	f.voice.Say(last, english)
}
