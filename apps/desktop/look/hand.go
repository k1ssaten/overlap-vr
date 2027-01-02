package look

import "math"

// hand is a pointer in the picture of the room, the laser of a controller or a mouse. It puts a ring around a device, opens
// its page, or turns the room. The card and the window have the same one. They tell where it is on the page, and do what it
// gives.
type hand struct {
	room  *Room
	in    spot                 // the upper left corner of the picture on the page. It moves with the picture, and the hand does not.
	opens func(id string) bool // this thing has a page now
	free  float64              // so far it can go before it turns the room, px
	loose float64              // and so far if it went down on a device: a press shakes the hand

	over  string // the device that it points at
	at    spot   // where it was last
	held  bool   // it is down
	on    string // the device on which it went down
	from  spot   // where it went down, or where the room has followed it to
	pulls bool   // it turns the room
	done  bool   // it has opened a page. What the view brings to it now is not meant.
	last  bool   // the last press has opened one
}

// device is what a press would open here.
func (h *hand) device(at spot) string {
	if id := h.room.find(spot{x: at.x - h.in.x, y: at.y - h.in.y}, h.over); id != "" && h.opens(id) {
		return id
	}
	return ""
}

func (h *hand) near(at spot, px float64) bool { return math.Hypot(at.x-h.from.x, at.y-h.from.y) <= px }

// waits tells if it has not moved since it opened a page, while the view is still on its way.
func (h *hand) waits(at spot) bool {
	h.done = h.done && h.near(at, h.loose) && h.room.cam != h.room.goal
	return h.done
}

// down is a press. It counts for the device that is here now, wherever that goes. again: it is the next one of a double click.
// It tells if there is nothing here.
func (h *hand) down(at spot, again bool) (free bool) {
	id := ""
	if h.last = h.last && again; !h.waits(at) && !h.last {
		id, free = h.device(at), true
	}
	h.at, h.from, h.held, h.pulls, h.on, h.over = at, at, true, false, id, id
	return free && id == ""
}

// move gives how far the room has to turn.
func (h *hand) move(at spot) (x, y float64) {
	h.at = at
	switch {
	case !h.held:
		h.over = ""
		if !h.waits(at) {
			h.over = h.device(at)
		}
		return
	case !h.pulls && h.near(at, pick(h.on != "", h.loose, h.free)):
		return
	case !h.pulls && h.on != "":
		// Only what goes beyond that turns the room, or it would jump.
		part := h.loose / math.Hypot(at.x-h.from.x, at.y-h.from.y)
		h.from.x, h.from.y = mix(h.from.x, at.x, part), mix(h.from.y, at.y, part)
	}
	x, y = at.x-h.from.x, at.y-h.from.y
	h.pulls, h.on, h.over, h.from = true, "", "", at
	return
}

// up gives the device whose page opens now.
func (h *hand) up(at spot) string {
	id := h.on
	if !h.near(at, h.loose) || id != "" && !h.opens(id) {
		id = ""
	}
	h.at, h.held, h.pulls, h.on, h.over = at, false, false, "", ""
	if id != "" {
		h.done, h.last = true, true
	}
	return id
}

// leave takes it away, and a press with it.
func (h *hand) leave() { h.held, h.pulls, h.on, h.over = false, false, "", "" }

// check takes the ring away if its device has gone from here, or is no more. It tells if that was so.
func (h *hand) check() bool {
	if h.over == "" || h.held && h.opens(h.over) || !h.held && h.device(h.at) == h.over {
		return false
	}
	h.over = ""
	return true
}
