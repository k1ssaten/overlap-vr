// Package look has all that can be seen of the app: the window, the card in SteamVR, and the picture of the room that both
// of them show. The words come from core/words.
package look

import (
	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// Inks are the colors of a page. It has one paper and one ink, both without a tint. Color means something: a blue or an orange
// point belongs to one of two worlds that do not fit yet, and blue is also the one button to press. When the worlds are one,
// all points and words have the one ink, and only the floor keeps both colors, one at each side: see wash.go.
type Inks struct {
	Paper, Ink, Soft, Faint s.Color // Soft is for the second line of text, Faint for what is no text
	Fill, Over, Down        s.Color // of a quiet button, under the pointer, and while it is pressed
	Blue, Orange, Both      s.Color // Both is where the two overlap
	Press, PressOver        s.Color // the same for the one button to press
	PressDown, Alarm        s.Color
	Off                     s.Color // of a switch that is off
	Lift                    float64 // how much stronger the dots of the floor are where it has color during a sync
	Plain                   bool    // it has none
}

var (
	light = Inks{
		Paper: s.Hex("#f7f7f8"), Ink: s.Hex("#1b1b1f"), Soft: s.Hex("#5c5c66"), Faint: s.Hex("#a4a4ae"),
		Fill: s.Hex("#e8e8eb"), Over: s.Hex("#d9d9de"), Down: s.Hex("#c3c3cb"), Blue: s.Hex("#3d5bff"), Orange: s.Hex("#ea5520"), Both: s.Hex("#1b1b1f"),
		Press: s.Hex("#3d5bff"), PressOver: s.Hex("#2f4be0"), PressDown: s.Hex("#2138b8"), Alarm: s.Hex("#b2261b"), Off: s.Hex("#8a8a95"), Lift: 1,
	}
	dark = Inks{
		Paper: s.Hex("#1c1c1f"), Ink: s.Hex("#f4f4f6"), Soft: s.Hex("#a9a9b3"), Faint: s.Hex("#696973"),
		Fill: s.Hex("#36363c"), Over: s.Hex("#4b4b53"), Down: s.Hex("#666671"), Blue: s.Hex("#8499ff"), Orange: s.Hex("#ff7038"), Both: s.Hex("#f4f4f6"),
		Press: s.Hex("#3d5bff"), PressOver: s.Hex("#4a66ff"), PressDown: s.Hex("#2c45cc"), Alarm: s.Hex("#ffb0a6"), Off: s.Hex("#696973"), Lift: 1.75,
	}
)

// sharp is for those who want more contrast.
func (k Inks) sharp() *Inks {
	k.Soft, k.Faint, k.Off, k.Plain = k.Ink, k.Soft, k.Soft, true
	return &k
}

// each is these colors after a change.
func (k Inks) each(change func(s.Color) s.Color) *Inks {
	for _, c := range []*s.Color{&k.Paper, &k.Ink, &k.Soft, &k.Faint, &k.Fill, &k.Over, &k.Down, &k.Blue, &k.Orange, &k.Both, &k.Press, &k.PressOver, &k.PressDown, &k.Alarm, &k.Off} {
		*c = change(*c)
	}
	return &k
}

// at is these colors with a part of their strength.
func (k *Inks) at(part float32) *Inks {
	if part >= 1 {
		return k
	}
	return k.each(func(c s.Color) s.Color { return c.Alpha(part) })
}

// pale mixes them with the paper. What is drawn so still covers what is behind it.
func (k *Inks) pale(part float64) *Inks {
	if part >= 1 {
		return k
	}
	paper := k.Paper
	return k.each(func(c s.Color) s.Color { return paper.Mix(c, float32(part)) })
}

var lightSharp, darkSharp = light.sharp(), dark.sharp()

func inksOf(p *ui.Painter) *Inks {
	if p.Preferences().HighContrast {
		return pick(p.Theme().Dark, darkSharp, lightSharp)
	}
	return pick(p.Theme().Dark, &dark, &light)
}

// themes gives the colors to all that MyGo draws by itself, as the ring of the focus and the text in a field.
func themes(like ui.Preferences) (*ui.Theme, *ui.Theme) {
	of := func(t ui.Theme, k *Inks) *ui.Theme {
		// The edge of what lies over the page is fine, but not for those who need more contrast.
		t.Background, t.Text, t.TextMuted, t.Border, t.BorderStrong = k.Paper, k.Ink, k.Soft, pick(like.HighContrast, k.Faint, k.Over), k.Faint
		t.Surface, t.SurfaceHover, t.SurfacePressed = k.Fill, k.Over, k.Down
		t.Accent, t.AccentHover, t.AccentPressed, t.AccentText, t.InactiveAccent = k.Press, k.PressOver, k.PressDown, s.Hex("#ffffff"), s.Color{}
		t.Danger, t.Selection = k.Alarm, k.Blue.Alpha(.3)
		t.ScrollbarStyle = ui.ScrollbarStyle{ThumbWidth: 4, TrackWidth: 12, Thumb: k.Over, Hover: k.Faint, Active: k.Soft}
		t.Focus, t.FocusRingWidth, t.FocusRingOffset = pick(like.HighContrast, k.Ink, k.Off), ringWide, ringGap
		return &t
	}
	if like.HighContrast {
		return of(*ui.LightTheme(), lightSharp), of(*ui.DarkTheme(), darkSharp)
	}
	return of(*ui.LightTheme(), &light), of(*ui.DarkTheme(), &dark)
}

// Background of a window before its first picture, as MyGo wants it.
const Background = "light-dark(#f7f7f8, #1c1c1f)"

// face has the fonts of a language. Han characters have other shapes in Japan and in Korea.
func face(l words.Lang) s.Attr {
	switch l {
	case words.Chinese:
		return s.Font("Segoe UI Variable Text, Segoe UI, Microsoft YaHei UI, PingFang SC")
	case words.Hant:
		return s.Font("Segoe UI Variable Text, Segoe UI, Microsoft JhengHei UI, PingFang TC")
	case words.Japanese:
		return s.Font("Segoe UI Variable Text, Segoe UI, Yu Gothic UI, Meiryo, Hiragino Sans")
	case words.Korean:
		return s.Font("Segoe UI Variable Text, Segoe UI, Malgun Gothic, Apple SD Gothic Neo")
	}
	return s.Font("Segoe UI Variable Text, Segoe UI")
}

func circle(p *ui.Painter, x, y, r float64, c s.Color) {
	p.Fill(ui.Rect{X: float32(x - r), Y: float32(y - r), W: float32(2 * r), H: float32(2 * r)}, c, float32(r))
}
