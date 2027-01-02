// Package feedback creates a filtered archive from an explicit list of diagnostic files.
package feedback

import (
	"archive/zip"
	"cmp"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/link"
)

type PC struct {
	App, Language, SteamVR, Streamer   string
	DriverConfig, SteamVRElevated      string
	SteamVRRunning, Running, Restart   bool
	OpenHouse, OpenHouseReady          bool
	OpenHouseSeen, OpenHouseSettled    bool
	Serials                            []string
	ServerEvents                       []byte
	Page, Update                       string
	Stations, Generation1, Generation2 int
}

// Export writes only filtered text. A failed write must not leave a broken archive in Downloads.
func Export(ctx context.Context, downloads, data string, pc PC, client *link.Client) (string, error) {
	if err := os.MkdirAll(downloads, 0700); err != nil {
		return "", err
	}
	path := filepath.Join(downloads, "Overlap-"+time.Now().Format("20060102-150405.zip"))
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if errors.Is(err, os.ErrExist) {
		path = filepath.Join(downloads, "Overlap-"+time.Now().Format("20060102-150405.000000000.zip"))
		f, err = os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	}
	if err != nil {
		return "", err
	}
	z := zip.NewWriter(f)
	err = errors.Join(Collect(ctx, z, data, pc, client, &Summary{}), z.Close(), f.Close())
	if err != nil {
		return "", errors.Join(err, os.Remove(path))
	}
	return path, nil
}

// Collect feeds the same filtered files to the local export and to explicit submissions.
func Collect(ctx context.Context, z *zip.Writer, data string, pc PC, client *link.Client, summary *Summary) error {
	filter := newFilter(pc.Serials)
	add := func(name string, b []byte) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		w, err := z.Create(name)
		if err == nil {
			_, err = w.Write(b)
		}
		return err
	}
	logs := map[string][]byte{}
	*summary = Summary{Schema: 2, Crashes: []string{}}
	record := func(side, name string, b []byte) error {
		path := side + "/" + name
		if strings.HasPrefix(name, "log.") {
			logs[path] = b
			return nil
		}
		if len(b) > 0 {
			summary.Crashes = append(summary.Crashes, path)
		}
		return add(path, b)
	}
	pcPartial := false
	for _, name := range []string{"log.txt", "log.txt.old", "crash.txt", "crash.txt.old"} {
		path := filepath.Join(data, name)
		s, err := os.Lstat(path)
		if errors.Is(err, os.ErrNotExist) && name != "log.txt" {
			continue
		}
		if err != nil || !s.Mode().IsRegular() {
			pcPartial = true
			continue
		}
		if s.Size() == 0 && strings.HasPrefix(name, "crash") {
			continue
		}
		f, err := os.Open(path)
		if err != nil {
			pcPartial = true
			continue
		}
		raw, err := io.ReadAll(io.LimitReader(f, 2<<20))
		f.Close()
		if err != nil || s.Size() > 2<<20 {
			pcPartial = true
		}
		text := filter.text(name, raw)
		if err = record("pc", name, text); err != nil {
			return err
		}
	}
	kept, skipped := false, false
	headset, err := client.Collect(ctx, func(name string, raw []byte) error {
		numbers := strings.HasPrefix(name, "numbers/")
		if numbers && !filter.numbers(raw) {
			skipped = true
			return nil
		}
		kept = true
		if numbers {
			return add(name, raw)
		}
		return record("headset", name, filter.text(name, raw))
	})
	if err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	osVersion, gpu := hardware(filter)
	summary.Version, summary.System = filter.field(pc.App), filter.field(osVersion)
	switch {
	case !kept:
		summary.Headset = "none"
	case headset.Complete && !skipped:
		summary.Headset = "complete"
	default:
		summary.Headset = "partial"
	}
	distinctLogs(logs)
	for _, name := range []string{"pc/log.txt", "pc/log.txt.old", "headset/log.txt", "headset/log.txt.old"} {
		if text, ok := logs[name]; ok {
			if err := add(name, text); err != nil {
				return err
			}
		}
	}
	if len(pc.ServerEvents) > 0 {
		if err := add("steamvr.txt", pc.ServerEvents); err != nil {
			return err
		}
	}
	summary.GPU, summary.SteamVR = gpu, filter.field(pc.SteamVR)
	summary.HeadsetVersion, summary.HeadsetSystem, summary.HeadsetModel = filter.field(headset.App), filter.field(headset.System), filter.field(headset.Model)
	summary.ThisRun = runHistory{Seen: pc.OpenHouseSeen || pc.OpenHouse, Ready: pc.OpenHouseSettled || pc.OpenHouseReady}
	summary.AtExport = exportState{SteamVRRunning: pc.SteamVRRunning, Restart: pc.Restart,
		runtimeState: runtimeState{
			Driver: pc.Running, Config: filter.field(pc.DriverConfig), House: pc.OpenHouse, Ready: pc.OpenHouseReady,
			Stations: pc.Stations, Gen1: pc.Generation1, Gen2: pc.Generation2, Streamer: filter.field(pc.Streamer),
			SteamVRElevated: cmp.Or(pc.SteamVRElevated, "unknown"), AppElevated: AppElevated(),
		}}
	if pc.Page != "" {
		summary.AtExport.PCState = "pc." + pc.Page
	}
	if pc.Update != "" {
		summary.AtExport.PCUpdate = "pc." + pc.Update
	}
	slices.Sort(summary.Crashes)
	history := summary.events(logs)
	if len(history) > 0 {
		records, err := json.Marshal(history)
		if err != nil {
			return err
		}
		if err := add("sessions.json", records); err != nil {
			return err
		}
	}
	report, err := json.Marshal(summary)
	if err != nil {
		return err
	}
	if err := add("summary.json", report); err != nil {
		return err
	}
	var system strings.Builder
	field := func(key, value string) {
		if value == "" {
			value = "unknown"
		}
		fmt.Fprintf(&system, "%s = %s\n", key, value)
	}
	field("PC app", filter.field(pc.App))
	field("PC language", filter.field(pc.Language))
	field("Windows", filter.field(osVersion))
	fmt.Fprintf(&system, "elevated=%t\n", Elevated())
	field("GPU / driver", gpu)
	field("SteamVR", filter.field(pc.SteamVR))
	state := func(prefix string, r runtimeState) {
		fmt.Fprintf(&system, "%s.driverActive = %t\n", prefix, r.Driver)
		field(prefix+".driverConfig", r.Config)
		field(prefix+".streamer", r.Streamer)
		field(prefix+".steamVRElevated", r.SteamVRElevated)
		field(prefix+".appElevated", r.AppElevated)
		fmt.Fprintf(&system, "%s.OpenHouseActive = %t\n%s.OpenHouseLayoutReady = %t\n", prefix, r.House, prefix, r.Ready)
		fmt.Fprintf(&system, "%s.stationsInLayout = %d\n%s.stationsV1 = %d\n%s.stationsV2 = %d\n", prefix, r.Stations, prefix, r.Gen1, prefix, r.Gen2)
	}
	field("atExport.pcState", summary.AtExport.PCState)
	field("atExport.pcUpdate", summary.AtExport.PCUpdate)
	fmt.Fprintf(&system, "atExport.steamVRRunning = %t\natExport.driverRestartRequired = %t\n", pc.SteamVRRunning, pc.Restart)
	state("atExport", summary.AtExport.runtimeState)
	fmt.Fprintf(&system, "thisPCRun.OpenHouseSeen = %t\nthisPCRun.OpenHouseLayoutWasReady = %t\n", summary.ThisRun.Seen, summary.ThisRun.Ready)
	if last := summary.LastSession; last != nil {
		field("lastSession.eventTime", last.At)
		field("lastSession.event", last.Phase)
		state("lastSession", last.runtimeState)
	} else {
		field("lastSession", "not recorded")
	}
	if !headset.LastHeard.IsZero() {
		field("Headset app", summary.HeadsetVersion)
		field("Headset model", summary.HeadsetModel)
		field("Headset system", summary.HeadsetSystem)
		field("Headset language", filter.field(headset.Language))
		field("Headset last heard", headset.LastHeard.UTC().Format(time.RFC3339Nano))
		field("Headset last state", headset.LastState)
	}
	if err := add("system.txt", []byte(system.String())); err != nil {
		return err
	}
	return add("说明.txt", []byte(instructions(pc.Language, summary.Headset, pcPartial)))
}
