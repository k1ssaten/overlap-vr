package look

import (
	"math"

	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// Before the first measurement there is no room to show. The picture has a floor for each of the two worlds then. A floor
// is gray until its world is there, and each step has a movement that shows what it is for: light looks for SteamVR or for
// the headset, the user looks at one station after the other, or SteamVR comes to the headset. Nobody knows how many
// stations there are, so only one is there at a time.

// before is how far that picture is.
type before struct {
	step  int        // the thing that is missing next: driver, headset, stations or stream
	lit   [2]bool    // if SteamVR and the headset are there
	color [2]float64 // how far the color has come over their floors, 0 to 1
	head  float64    // how much of the user can be seen, and of the stations
	hangs float64
	t     float64 // how long the movement of this step goes on, s
	name  string
	rises bool // there is a room, and SteamVR is what is missing
	stuck bool // something is wrong with this step, so nothing goes on
}

const (
	// The movement ends after about this time, s. Nobody looks at the window for longer, and a game may run.
	plays = 45.
	// How long the color needs to cover a floor, and a thing to appear, s.
	colors, appears = 1.1, .5
	// The light goes out over a floor for so long, and then there is a pause, s.
	travels, rests = 1.9, .9
)

// periods are how long the movement of each step lasts, s.
var periods = [...]float64{travels + rests, travels + rests, sight * float64(len(sights)), 4.2}

const (
	// One station is looked at for so long, s, and at this time in it the picture can stop.
	sight, pause = 3.2, 2.2
)

// sights are where the user looks for a station, and stands where they are on the empty floor, m.
var (
	sights = [3]geo.V3{{-1.7, 1.5, -1.7}, {1.7, 1.5, -1.5}, {-.3, 1.6, -2.1}}
	stands = geo.V3{0, 1.1, .5}
)

// show takes the newest state. At once: nobody has seen the last one.
func (b *before) show(v align.View, p words.Page, empty, atOnce bool) (changed bool) {
	was := *b
	b.step, b.name, b.stuck = len(p.Links), p.Station, false
	for i, l := range p.Links {
		if l.State != words.Done {
			b.step, b.stuck = i, l.State == words.Bad
			break
		}
	}
	if len(p.Links) > 1 {
		b.lit = [2]bool{p.Links[0].State == words.Done, p.Links[1].State == words.Done}
	}
	b.rises = !empty && b.step == 3 && (v.Say == align.NoSteamVR || v.Say == align.NoHead) && !v.Away
	if atOnce {
		for i, on := range b.lit {
			b.color[i] = pick(on, 1., 0.)
		}
		b.head, b.hangs = b.goals()
	}
	if b.step != was.step || b.rises != was.rises || b.stuck != was.stuck || atOnce {
		b.t = 0
	}
	return b.step != was.step || b.stuck != was.stuck || b.lit != was.lit || b.rises != was.rises || b.name != was.name
}

func (b *before) goals() (head, hangs float64) {
	return pick(b.step >= 1, 1., 0.), pick(b.step == 2, 1., 0.)
}

// turn moves it on. It tells if something has changed, and if that is only the movement that explains the step.
func (b *before) turn(dt float64, calm, empty bool) (moves, plays bool) {
	if calm {
		dt = math.Inf(1)
	}
	to := func(x *float64, goal, time float64) {
		if was := *x; was != goal {
			*x = clamp(goal, was-dt/time, was+dt/time)
			moves = true
		}
	}
	if empty {
		for i, on := range b.lit {
			to(&b.color[i], pick(on, 1., 0.), pick(on, colors, appears))
		}
		head, hangs := b.goals()
		to(&b.head, head, appears)
		to(&b.hangs, hangs, appears)
	}
	if _, on := b.at(); !on || !empty && !b.rises {
		return
	}
	b.t += dt
	return moves, !calm
}

// at is the time in the movement of this step. It ends when it has come round.
func (b *before) at() (t float64, on bool) {
	if b.stuck || b.step >= len(periods) {
		return 0, false
	}
	period := periods[b.step]
	if b.t >= math.Ceil(plays/period)*period+pick(b.step == 2, pause, 0) {
		return 0, false
	}
	return math.Mod(b.t, period), true
}

// tide is light that goes out over a floor from one point.
type tide struct {
	from geo.V3
	r    float64
	ink  s.Color
	part float64 // 1: all that it has passed keeps the color. Less: only a ring has it, and so much.
}

// on gives the color of a dot of the floor, and how much larger it is.
func (t *tide) on(at geo.V3, ink s.Color) (s.Color, float64) {
	far := math.Hypot(at[0]-t.from[0], at[2]-t.from[2]) - t.r
	if t.part < 1 {
		k := math.Exp(-far*far/.16) * t.part
		if k < .02 {
			return ink, 1
		}
		return ink.Mix(t.ink, float32(min(1, 1.2*k))), 1 + .8*k
	}
	return ink.Mix(t.ink, float32(clamp(.5-far/.5, 0, 1))), 1 + .6*math.Exp(-(far+.2)*(far+.2)/.1)
}

// floors are the two floors. They come closer with each thing that is there.
func (b *before) floors(cam camera, far float64, k *Inks, light glow, part float32) *floors {
	f := &floors{cam: cam, ground: empty}
	t, on := b.at()
	for i, ink := range [2]s.Color{k.Orange, k.Blue} {
		part := part * float32(light[[2]int{ofSteamVR, ofHeadset}[i]])
		x := screen{lamps: grain, ink: k.Faint.Alpha(part), move: geo.Still}
		if i == 0 {
			x.move = apart(far)
		}
		from := geo.V3{stands[0], 0, stands[2]}
		switch c := b.color[i]; {
		case c == 1:
			x.ink = ink.Alpha(part)
		case c > 0:
			x.tide = tide{from, 3.6 * c * (2 - c), ink.Alpha(part), 1}
		case on && b.step == i && t < travels:
			u := t / travels
			x.tide = tide{from, .15 + 2.9*u, ink.Alpha(part), .95 * math.Sqrt(math.Sin(math.Pi*u))}
		}
		f.screens = append(f.screens, x)
	}
	return f
}

// rise is the floor of SteamVR on its way to a room that is measured.
func (b *before) rise(here []lamp, k *Inks) (screen, bool) {
	t, on := b.at()
	if !b.rises || !on {
		return screen{}, false
	}
	u := 1 - ease(clamp(t/1.7, 0, 1))
	way := geo.Move{Q: geo.Yaw(.4 * u), P: geo.V3{.5 * u, -.7 * u, .35 * u}}
	seen := min(clamp(t/.4, 0, 1), clamp((3.1-t)/.6, 0, 1))
	if seen == 0 {
		return screen{}, false
	}
	light := make([]lamp, len(here))
	for i, l := range here {
		light[i] = lamp{way.At(l.p), way.Q.Rot(l.way)}
	}
	return screen{lamps: light, ink: k.Orange.Alpha(float32(seen)), move: way}, true
}

func ease(u float64) float64 { return u * u * (3 - 2*u) }

// look is the station that the user looks at, how much of it can be seen, and how far it is measured.
func (b *before) look(t float64) (at, way geo.V3, part, done float64) {
	to := func(i int) geo.V3 {
		d := sights[i%len(sights)].Sub(stands)
		return d.Mul(1 / d.Len())
	}
	i, u := int(t/sight), math.Mod(t, sight)
	way = to(i+len(sights)-1).Mix(to(i), ease(clamp(u/.8, 0, 1)))
	part = min(clamp((u-.3)/.45, 0, 1), clamp((sight-u)/.45, 0, 1))
	return sights[i%len(sights)], way.Mul(1 / max(.1, way.Len())), part, clamp((u-.9)/1.1, 0, 1)
}

// waiting puts the user on the empty floor, and the station that is looked at.
func (d *drawing) waiting() {
	b, k := &d.before, d.k
	_, x, y := d.stands(b)
	by := clamp((b.head-.5)/.5, 0, 1)
	if by > 0 {
		d.lay(x, y, d.wide(d.headName))
	}
	d.floor(d.p, k, k.Blue, d.script(by))
	d.sketch(b)
}

// stands is where the head of the user is, and where its name begins.
func (d *drawing) stands(b *before) (at geo.V3, x, y float64) {
	_, half := d.row()
	at = stands
	at[1] *= ease(b.head)
	sp := d.view(at)
	return at, sp.x + 9, sp.y + d.Room.radius("head", sp) + half + 3
}

// sketch draws the user on the empty floors, and the station for which they look.
func (d *drawing) sketch(b *before) {
	if b.head == 0 {
		return
	}
	k, full := d.k.pale(d.glow[ofPerson]), b.color[1]
	_, half := d.row()
	at, x, y := d.stands(b)
	r := d.Room.radius("head", d.view(at))
	t, on := b.at()
	where, way, part, done := b.look(pick(on && b.step == 2, t, pause))
	// stand gives the place of a thing that grows from the floor.
	stand := func(at geo.V3, part float64, ink s.Color) spot {
		at[1] *= ease(part)
		sp := d.view(at)
		d.p.StrokePath(line(sp, d.view(geo.V3{at[0], 0, at[2]})), 1.25, ink.Alpha(float32(.45*part)))
		return sp
	}
	name := func(text string, x, y, part float64) { d.text(text, x, y, k.Soft.Alpha(float32(part))) }
	if part *= b.hangs; part > 0 {
		sp, r := stand(where, part, k.Blue), d.Room.radius("station", d.view(where))-1
		circle(d.p, sp.x, sp.y, r+3, k.Paper.Alpha(float32(part)))
		step := float32(r * 2 * math.Pi / 8)
		d.p.StrokePath(new(ui.Path).Circle(float32(sp.x), float32(sp.y), float32(r)).Cap(ui.ButtCap).Dash(0, step*.55, step*.45), 2, k.Blue.Alpha(float32(part)))
		if done > 0 {
			d.p.StrokePath(arc(sp, r, done), 3, k.Blue.Alpha(float32(part)))
			circle(d.p, sp.x, sp.y, r*.42, k.Blue.Alpha(float32(part*clamp(done*4-3, 0, 1))))
		}
		name(b.name, sp.x-d.wide(b.name)/2, sp.y-r-half-7, part)
	}
	sp := stand(stands, b.head, k.Ink)
	if b.hangs > 0 {
		d.cone(at, way, 1.1*b.hangs, float32(d.glow[ofPerson]))
	}
	circle(d.p, sp.x, sp.y, r+2, k.Paper.Alpha(float32(b.head)))
	if full < 1 {
		d.p.StrokePath(new(ui.Path).Circle(float32(sp.x), float32(sp.y), float32(r-1)), 2, k.Faint.Alpha(float32(b.head)))
	}
	if full > 0 {
		circle(d.p, sp.x, sp.y, r*mix(.4, 1, full), k.Ink.Alpha(float32(full*b.head)))
	}
	name(d.headName, x, y, b.head)
}

// arc is the part of a circle that begins at its top.
func arc(at spot, r, part float64) *ui.Path {
	var path ui.Path
	n := 2 + int(40*part)
	for i := range n + 1 {
		a := 2 * math.Pi * part * float64(i) / float64(n)
		x, y := float32(at.x+r*math.Sin(a)), float32(at.y-r*math.Cos(a))
		if i == 0 {
			path.MoveTo(x, y)
		} else {
			path.LineTo(x, y)
		}
	}
	return &path
}
