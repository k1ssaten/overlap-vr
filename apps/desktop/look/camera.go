package look

import (
	"math"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/geo"
)

// camera looks at the room through a long lens from above, as one looks at a model of it. Its lens is shifted, as in pictures
// of buildings: what stands upright in the room stands upright in the picture.
type camera struct {
	at              geo.V3
	yaw, pitch, far float64
	x, y, w, h      float64 // the picture in the page, px
}

// lens is the cotangent of half the angle of view, 30 degrees.
var lens = 1 / math.Tan(geo.Rad(15))

// spot is a place in the picture, px, and its distance from the eye, m.
type spot struct{ x, y, far float64 }

// edges are free space at the sides of the picture, px.
type edges struct{ left, top, right, bottom float64 }

func (c *camera) right() geo.V3 { return geo.V3{math.Cos(c.yaw), 0, -math.Sin(c.yaw)} }

// out goes from the target to the eye.
func (c *camera) out() geo.V3 {
	return geo.V3{math.Sin(c.yaw) * math.Cos(c.pitch), math.Sin(c.pitch), math.Cos(c.yaw) * math.Cos(c.pitch)}
}

// sides of the picture in the page.
func (c *camera) sides() box { return box{c.x, c.y, c.x + c.w, c.y + c.h} }

// inside is 1 for a point in the picture. It fades at the edge, so that no half of a point can be seen while the view moves.
func (c *camera) inside(at spot, r float64) float32 {
	s := c.sides()
	return float32(clamp(min(at.x-r-s.left, s.right-at.x-r, at.y-r-s.top, s.bottom-at.y-r)/8, 0, 1))
}
func (c *camera) up() geo.V3 { return c.out().Cross(c.right()) }

// toward is the way on which things grow. It is level, so that a thing has one size from its foot to its top.
func (c *camera) toward() geo.V3 {
	o := c.out()
	o[1] = 0
	return o
}

// scale is how many pixels 1 m has at this distance from the eye.
func (c *camera) scale(far float64) float64 { return lens * c.h / 2 / far }

// way is about how far things move in the picture from this view to another one, px.
func (c *camera) way(o *camera) float64 {
	return (o.at.Dist(c.at) + math.Abs(o.yaw-c.yaw) + math.Abs(o.pitch-c.pitch) + math.Abs(o.far-c.far)/c.far) * c.scale(max(1, c.far))
}

// shift is how one view of the same picture differs from another.
type shift struct {
	at              geo.V3
	yaw, pitch, far float64
}

func (c camera) from(o *camera) shift {
	return shift{c.at.Sub(o.at), c.yaw - o.yaw, c.pitch - o.pitch, math.Log(c.far / o.far)}
}

// plus is the view with a part of the difference.
func (c camera) plus(d shift, part float64) camera {
	c.at, c.yaw, c.pitch, c.far = c.at.Add(d.at.Mul(part)), c.yaw+d.yaw*part, c.pitch+d.pitch*part, c.far*math.Exp(d.far*part)
	return c
}

// view gives a function that is quick for many points.
func (c *camera) view() func(geo.V3) spot {
	r, u, o, k := c.right(), c.up(), c.toward(), lens*c.h/2
	x, y := c.x+c.w/2, c.y+c.h/2
	return func(p geo.V3) spot {
		p = p.Sub(c.at)
		far := max(.05, c.far-p.Dot(o))
		return spot{x + p.Dot(r)*k/far, y - p.Dot(u)*k/far, far}
	}
}

// fit moves the camera so that all points are in the picture and as large as possible.
func (c *camera) fit(points []geo.V3, e edges) {
	r, u, o, k := c.right(), c.up(), c.toward(), c.scale(1)
	left, right := max(1, c.w/2-e.left)/k, max(1, c.w/2-e.right)/k
	top, bottom := max(1, c.h/2-e.top)/k, max(1, c.h/2-e.bottom)/k
	// For eye depth d, each point requires x - right*(d-z) <= eyeX <= x + left*(d-z).
	// Intersect those intervals on both axes, independent of the previous view.
	inf := math.Inf(1)
	xMin, xMax, yMin, yMax, front, back := -inf, inf, -inf, inf, -inf, inf
	for _, p := range points {
		x, y, z := p.Dot(r), p.Dot(u), p.Dot(o)
		xMin, xMax = max(xMin, x+right*z), min(xMax, x-left*z)
		yMin, yMax = max(yMin, y+top*z), min(yMax, y-bottom*z)
		front, back = max(front, z), min(back, z)
	}
	z := (front + back) / 2
	d := max(z+1, front+.05, (xMin-xMax)/(left+right), (yMin-yMax)/(top+bottom))
	x, y := (xMin+xMax+(left-right)*d)/2, (yMin+yMax+(bottom-top)*d)/2
	// The place with these three coordinates. The last two directions do not stand at a right angle.
	cos, sin := math.Cos(c.pitch), math.Sin(c.pitch)
	c.at = r.Mul(x).Add(o.Mul(z / cos / cos)).Add(geo.V3{0, (y + z*sin/cos) / cos, 0})
	c.far = d - z
}
