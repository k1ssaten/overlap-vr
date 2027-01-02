package steamvr

import (
	"errors"
	"fmt"
	"image"
	"log/slog"
	"time"
)

// panelOwner is who has the panel in SteamVR: a session in this process, or the part with the rights of SteamVR.
type panelOwner interface {
	adapter() int32
	bind(texture uintptr) error
	// raw hands over a picture in memory. SteamVR loads it later, and the panel is empty until then.
	raw(*image.RGBA) error
}

// surface is a texture on the graphics card that SteamVR reads directly.
type surface interface {
	put(*image.RGBA) (handle uintptr, err error)
	// ready waits until the last picture is in the texture, but no longer than this.
	ready(atMost time.Duration) error
	close() (texture, upload, context, device uint32)
}

// Picture tells where the last picture of the panel is.
type Picture int

const (
	OnCard    Picture = iota // on the graphics card. The next one costs little.
	Loaded                   // SteamVR has taken it from memory
	Loading                  // SteamVR takes it from memory now. Another one would come too early.
	NotLoaded                // SteamVR could not take it from memory
)

// firstPicture is how long the first picture of a new texture can take. This thread also asks SteamVR for its events.
const firstPicture = 100 * time.Millisecond

// canvas is the picture of the card. It always belongs to the process that draws.
type canvas struct {
	log     *slog.Logger
	open    func(adapter int32) (surface, error)
	surface surface
	size    image.Point // of the texture that the panel has
	memory  bool        // the graphics card had no room, so the pictures go through memory until hide
}

// Detach the compositor before releasing the texture that owns the handle.
func (c *canvas) hide(owner panelOwner) error {
	if c.surface == nil && !c.memory {
		return nil
	}
	c.memory = false
	err := owner.bind(0)
	c.release()
	return err
}

func (c *canvas) release() {
	c.size = image.Point{}
	if c.surface == nil {
		return
	}
	texture, upload, context, device := c.surface.close()
	c.surface = nil
	if c.log != nil {
		c.log.Info("panel graphics released", "texture_refs", texture, "upload_refs", upload, "context_refs", context, "device_refs", device)
	}
}

// show needs no room on the graphics card for its second way: SteamVR has a device of its own there.
func (c *canvas) show(owner panelOwner, img *image.RGBA) error {
	if img.Rect.Empty() {
		return errors.New("the picture is empty")
	}
	if !c.memory {
		err := c.draw(owner, img)
		if err == nil {
			return nil
		}
		if c.log != nil {
			c.log.Warn("the panel takes its pictures from memory", "error", err)
		}
		if c.surface != nil {
			owner.bind(0) // the error of the picture says enough
			c.release()
		}
		c.memory = true
	}
	if err := owner.raw(smaller(img)); err != nil {
		return fmt.Errorf("the panel from memory: %w", err)
	}
	return nil
}

func (c *canvas) draw(owner panelOwner, img *image.RGBA) error {
	if c.surface == nil {
		start := time.Now()
		adapter := owner.adapter()
		s, err := c.open(adapter)
		if err != nil {
			return fmt.Errorf("the graphics of the panel: %w", err)
		}
		c.surface = s
		if c.log != nil {
			c.log.Info("panel graphics created", "adapter", adapter, "device_ms", time.Since(start).Milliseconds())
		}
	}
	handle, err := c.surface.put(img)
	if err != nil {
		return err
	}
	// One registration per texture. OpenVR never receives a COM pointer
	// through which it could hold the producer's device or context.
	if c.size == img.Rect.Size() {
		return nil
	}
	// SteamVR reads the texture as soon as it has it, and a new one is empty until the graphics card has copied the picture.
	if err := c.surface.ready(firstPicture); err != nil && c.log != nil {
		c.log.Warn("the first picture of the panel comes late", "error", err)
	}
	if err := owner.bind(handle); err != nil {
		return err
	}
	c.size = img.Rect.Size()
	return nil
}

// smaller has three pixels for four in each direction: nearly half the memory, and the text stays easy to read.
func smaller(img *image.RGBA) *image.RGBA {
	w, h := img.Rect.Dx()/4*3, img.Rect.Dy()/4*3
	out := image.NewRGBA(image.Rect(0, 0, w, h))
	for y := range h {
		top, down := y/3*4+y%3, uint32(y%3+1)
		a, b := img.Pix[top*img.Stride:], img.Pix[(top+1)*img.Stride:]
		row := out.Pix[y*out.Stride:]
		for x := range w {
			i, right := (x/3*4+x%3)*4, uint32(x%3+1)
			for k := range 4 {
				above := uint32(a[i+k])*(4-right) + uint32(a[i+4+k])*right
				below := uint32(b[i+k])*(4-right) + uint32(b[i+4+k])*right
				row[x*4+k] = byte((above*(4-down) + below*down + 8) / 16)
			}
		}
	}
	return out
}
