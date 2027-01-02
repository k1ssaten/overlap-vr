package feedback

import (
	"bytes"
	"errors"
	"image"
	"image/draw"
	_ "image/jpeg"
	"image/png"
	"io"
	"os"
	"slices"
)

var badPicture = errors.New("cannot add this screenshot")

func (c *Client) PickScreenshot() error {
	c.mu.Lock()
	rev := c.revision
	allowed := c.cancel == nil && c.state.Phase != "done" && len(c.shots) < 3
	c.mu.Unlock()
	if !allowed {
		return badPicture
	}
	path, err := c.pick()
	if err != nil || path == "" {
		return err
	}
	data, err := picture(path)
	if err != nil {
		return badPicture
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.revision != rev || len(c.shots) >= 3 {
		return badPicture
	}
	size := len(data)
	for _, shot := range c.shots {
		size += len(shot)
	}
	if size > maxZIP {
		return tooLarge
	}
	c.shots = append(c.shots, data)
	c.edit(c.state.Text, c.state.Contact, c.state.Files)
	return nil
}

func (c *Client) RemoveScreenshot(i int) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.cancel == nil && i >= 0 && i < len(c.shots) {
		c.shots = slices.Delete(c.shots, i, i+1)
		c.edit(c.state.Text, c.state.Contact, c.state.Files)
	}
}

// Read the selection once. Keep only rendered pixels, never a path, EXIF or a thumbnail.
func picture(path string) ([]byte, error) {
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Size() > maxZIP {
		return nil, badPicture
	}
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	raw, err := io.ReadAll(io.LimitReader(f, maxZIP+1))
	if err != nil || len(raw) > maxZIP {
		return nil, badPicture
	}
	cfg, kind, err := image.DecodeConfig(bytes.NewReader(raw))
	if err != nil || kind != "png" && kind != "jpeg" || cfg.Width <= 0 || cfg.Height <= 0 || cfg.Width > 8192 || cfg.Height > 8192 || cfg.Width*cfg.Height > 1<<24 {
		return nil, badPicture
	}
	img, _, err := image.Decode(bytes.NewReader(raw))
	if err != nil {
		return nil, badPicture
	}
	pixels := image.NewRGBA(img.Bounds())
	draw.Draw(pixels, pixels.Bounds(), img, image.Point{}, draw.Src)
	var out boundedBuffer
	if err := png.Encode(&out, pixels); err != nil {
		return nil, err
	}
	return out.buf.Bytes(), nil
}
