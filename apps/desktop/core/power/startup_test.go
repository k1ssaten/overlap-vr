package power

import (
	"os"
	"testing"
	"testing/synctest"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
)

func TestPartialSteamVRListAfterAStoreLock(t *testing.T) {
	for _, held := range []bool{false, true} {
		t.Run(map[bool]string{true: "held", false: "available"}[held], func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				h := newHome(t)
				h.save(map[string]int{first: 1, second: 2})
				h.enable(true)
				h.stop()
				synctest.Wait()
				must := func(err error) {
					if err != nil {
						t.Fatal(err)
					}
				}
				if held {
					must(os.Rename(h.path, h.path+".saved"))
					must(os.Mkdir(h.path, 0700))
				}
				h.launch()
				defer h.stop()
				if held {
					must(os.Remove(h.path))
					must(os.Rename(h.path+".saved", h.path))
				}
				advance(2)
				if !h.c.store.Loaded() || len(h.c.store.PowerRoom()) != 2 || !h.c.store.Settings().StationPower {
					t.Fatal("reopen")
				}
				h.show(map[string]int{first: 1})
				h.up.Store(true)
				advance(75)
				n := len(store.Open(h.path).PowerRoom())
				t.Logf("saved stations after reopen=2 after SteamVR=%d scans=%d writes=%d", n, h.f.scans.Load(), len(h.f.writes))
				if n != 2 || len(h.f.writes) != 1 {
					t.Error("did not wake the second station and retain it")
				}
			})
		})
	}
}
