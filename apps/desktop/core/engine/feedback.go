package engine

import (
	"archive/zip"
	"context"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/align"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/feedback"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/room"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/vr"
)

func (e *Engine) feedbackPC(language string) feedback.PC {
	status := e.Status()
	active, ready := room.OpenHouseNow()
	seen, settled := e.aligner.OpenHouseHistory()
	current := e.aligner.RuntimeSummary()
	pc := feedback.PC{
		Serials: e.aligner.FeedbackSerials(),
		Page:    status.PageCode(), Update: status.Update.Stage, ServerEvents: e.steam.ServerEvents(),
		Stations: current.Count, Generation1: current.One, Generation2: current.Two, Streamer: current.Streamer,
		App: e.o.Version, Language: language, SteamVR: e.steam.Version(),
		SteamVRElevated: string(status.Setup.elevation),
		DriverConfig:    status.Setup.driverConfig, SteamVRRunning: status.Setup.Running || current.Driver,
		Running: current.Driver, Restart: status.Setup.Restart || status.View.Say == align.OldDriver,
		OpenHouse: active, OpenHouseReady: ready, OpenHouseSeen: seen || active, OpenHouseSettled: settled || ready,
	}
	if current.Driver {
		return pc
	}
	if viewer, err := vr.Watch(); err == nil {
		frame, err := viewer.Poll()
		viewer.Close()
		if err == nil && !frame.Stalled {
			pc.Streamer = frame.Streamer
			for _, device := range frame.Devices {
				pc.Serials = append(pc.Serials, device.Serial)
			}
		}
	}
	return pc
}

func (e *Engine) CollectFeedback(ctx context.Context, z *zip.Writer, language string, summary *feedback.Summary) error {
	return feedback.Collect(ctx, z, e.o.Data, e.feedbackPC(language), e.client, summary)
}

func (e *Engine) Export(downloads, language string) (string, error) {
	path, err := feedback.Export(context.Background(), downloads, e.o.Data, e.feedbackPC(language), e.client)
	if err != nil {
		e.o.Log.Error("feedback export failed", "error", err)
	}
	return path, err
}
