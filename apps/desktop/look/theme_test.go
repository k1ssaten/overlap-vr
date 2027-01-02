package look

import (
	"math"
	"testing"

	s "github.com/egoist/mygo/style"
)

// contrast is that of WCAG 2.
func contrast(a, b s.Color) float64 {
	bright := func(c s.Color) float64 {
		part := func(v uint8) float64 {
			x := float64(v) / 255
			return pick(x <= .03928, x/12.92, math.Pow((x+.055)/1.055, 2.4))
		}
		return .2126*part(c.R) + .7152*part(c.G) + .0722*part(c.B)
	}
	x, y := bright(a)+.05, bright(b)+.05
	return max(x, y) / min(x, y)
}

// TestContrast: both looks can be read, also under the pointer.
func TestContrast(t *testing.T) {
	for name, k := range map[string]*Inks{"light": &light, "dark": &dark, "light, high": lightSharp, "dark, high": darkSharp} {
		white := s.Hex("#ffffff")
		for _, x := range []struct {
			what       string
			ink, paper s.Color
			least      float64
		}{
			{"text", k.Ink, k.Paper, 7}, {"text on a button", k.Ink, k.Fill, 7}, {"text under the pointer", k.Ink, k.Over, 7}, {"text on a pressed button", k.Ink, k.Down, 4.5},
			{"second line", k.Soft, k.Paper, 4.5}, {"second line on a button", k.Soft, k.Fill, 4.5}, {"second line under the pointer", k.Soft.Mix(k.Ink, .3), k.Over, 4.5},
			{"alarm", k.Alarm, k.Paper, 4.5}, {"alarm on a button", k.Alarm, k.Fill, 4.5}, {"alarm under the pointer", k.Alarm, k.Over, 4.5},
			{"the button to press", white, k.Press, 4.5}, {"the button to press under the pointer", white, k.PressOver, 4.5}, {"the button to press, pressed", white, k.PressDown, 4.5},
			{"the line of the focus on a button", k.Ink, k.Fill, 3}, {"the line of the focus around the room", k.Soft, k.Paper, 3},
			{"blue", k.Blue, k.Paper, 3}, {"orange", k.Orange, k.Paper, 3}, {"a switch that is off", k.Off, k.Paper, 3},
		} {
			if c := contrast(x.ink, x.paper); c < x.least {
				t.Errorf("%s: %s has %.2f, not %.1f", name, x.what, c, x.least)
			}
		}
	}
}
