package main

import (
	"errors"
	"fmt"
	"log/slog"
	"path/filepath"
	"slices"

	"github.com/egoist/mygo"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/engine"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/feedback"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/store"
	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
	"github.com/k1ssaten/overlap-vr/apps/desktop/look"
)

// Service does what the window and the card in SteamVR ask for. Its errors are in the words of the user, the log has the
// original.
type Service struct {
	log      *slog.Logger
	engine   *engine.Engine
	logPath  string
	updates  *updates
	feedback *feedback.Client
}

var _ look.Actions = (*Service)(nil)

// told gives the words of the user. The log keeps the words of the system.
func (s *Service) told(err error) error {
	if err == nil {
		return nil
	}
	if s.log != nil {
		s.log.Error("a press failed", "error", err)
	}
	return errors.New(words.Failure(words.Of(mygo.App.Locale()), err))
}

func (s *Service) press(name string) {
	if s.log != nil {
		s.log.Info("press pc." + name)
	}
}

// Do what a button says.
func (s *Service) Do(d words.Deed) error {
	s.press(string(d))
	var err error
	switch d {
	case words.SettingsFolder:
		err = mygo.Shell.OpenPath(s.engine.Store.Folder())
	case words.CheckUpdate:
		if s.updates != nil && s.updates.built {
			s.updates.checkNow()
		}
	case words.UpdatePC:
		if s.updates != nil {
			err = s.updates.start(mygo.Shell.OpenExternal)
		}
	case words.GetHeadset:
		err = mygo.Shell.OpenExternal(releasesPage)
	case words.GetSteamVR:
		err = mygo.Shell.OpenExternal("steam://install/250820")
	case words.StartSteamVR:
		err = mygo.Shell.OpenExternal("steam://run/250820")
	case words.EndSteamVR:
		err = s.engine.EndSteamVR()
	case words.Install:
		err = s.engine.InstallDriver()
	case words.Again:
		s.engine.AskAgain()
	case words.StopRival:
		err = s.engine.StopRival()
	case words.StopOld:
		err = s.engine.StopOld()
	case words.Look:
		err = s.engine.FindStations()
	case words.Refuse:
		s.engine.Refuse()
	case words.Restore:
		s.engine.Restore()
	default:
		err = fmt.Errorf("nothing to do for %q", d)
	}
	return s.told(err)
}

// About the app and its settings.
func (s *Service) About() look.About {
	a := look.About{
		Version: mygo.App.Version(), Settings: s.engine.Store.Settings(),
		Language: mygo.App.ChosenLocale(), StartAtLogin: mygo.App.OpenAtLogin(),
		Updates: s.updates != nil && s.updates.built,
	}
	for _, h := range s.engine.Store.Headsets() {
		a.Headsets = append(a.Headsets, look.Paired{ID: h.ID, Model: h.Model})
	}
	return a
}

// UpdateSettings keeps the edit and uses it at once.
func (s *Service) UpdateSettings(edit func(*store.Settings)) error {
	old, v, err := s.engine.Store.UpdateSettings(edit)
	if err != nil {
		return s.told(err)
	}
	if old.CheckUpdates != v.CheckUpdates && s.updates != nil {
		s.press("updates")
		s.updates.setEnabled(v.CheckUpdates)
	}
	if old.StationPower != v.StationPower {
		s.press("station_power")
		s.engine.StationPowerChanged()
	}
	if old.Appearance != v.Appearance {
		s.press("appearance")
		mygo.Theme.SetSource(themeOf(v))
	}
	if old.Address != v.Address {
		s.press("address")
		s.engine.Reconnect()
	}
	if old.WithSteamVR != v.WithSteamVR {
		s.press("follow")
		// Undo just this switch. Another edit may have finished during Look.
		if err := s.engine.Look(); err != nil {
			_, _, undo := s.engine.Store.UpdateSettings(func(v *store.Settings) { v.WithSteamVR = old.WithSteamVR })
			return s.told(errors.Join(err, undo))
		}
	}
	return nil
}

// themeOf says how the window looks: the title bar, the frame and the menus of Windows too. The tray follows the taskbar.
func themeOf(v store.Settings) mygo.ThemeSource {
	switch v.Appearance {
	case store.Light:
		return mygo.ThemeLight
	case store.Dark:
		return mygo.ThemeDark
	}
	return mygo.ThemeSystem
}

// SetStartAtLogin tells Windows. We keep no copy, because it would turn on again what the user has turned off there.
func (s *Service) SetStartAtLogin(on bool) error {
	s.press("auto_start")
	return s.told(mygo.App.SetOpenAtLogin(on))
}

// SetLanguage shows the app in another language: en, zh-Hans, zh-Hant, ja, ko, or empty for that of the system. MyGo keeps the
// choice and tells App.OnLocaleChanged.
func (s *Service) SetLanguage(tag string) error {
	s.press("language")

	if tag != "" && !slices.Contains(mygo.App.Languages(), tag) {
		return s.told(fmt.Errorf("no texts in %q", tag))
	}
	mygo.App.SetLocale(tag)
	return nil
}

// Forget a headset. It must ask for permission again.
func (s *Service) Forget(id string) error {
	s.press("forget")
	return s.told(s.engine.Forget(id))
}

// SetPart chooses a local tracker location. An empty part restores automatic detection.
func (s *Service) SetPart(id, part string) error { return s.told(s.engine.SetPart(id, part)) }

func (s *Service) CheckStations() { s.engine.CheckStations() }

func (s *Service) SwitchStations(on bool, serials ...string) error {
	return s.told(s.engine.SwitchStations(on, serials...))
}

// PowerOff requests shutdown of the selected controllers and trackers.
func (s *Service) PowerOff(ids ...string) error { return s.told(s.engine.PowerOff(ids...)) }

// InstallDriver puts our driver into SteamVR.
func (s *Service) InstallDriver() error {
	s.press("install_driver")
	return s.told(s.engine.InstallDriver())
}

// RemoveDriver takes our driver out of SteamVR.
func (s *Service) RemoveDriver() error {
	s.press("remove_driver")
	return s.told(s.engine.RemoveDriver())
}

// ShowLog opens the folder with the log file.
func (s *Service) ShowLog() error {
	s.press("log")

	if s.logPath == "" {
		if s.log != nil {
			s.log.Warn("fault pc.log_unavailable")
		}
		return s.told(errors.New("pc.log_unavailable"))
	}
	return s.told(mygo.Shell.OpenPath(filepath.Dir(s.logPath)))
}

// Reports is the feedback of the window. An export-only build has none.
func (s *Service) Reports() look.Reporter {
	if s.feedback == nil {
		return nil
	}
	return s.feedback
}

// ExportFeedback keeps the archive local and selects it in the file manager.
func (s *Service) ExportFeedback() error {
	s.press("export")

	dir, err := mygo.App.Path(mygo.PathDownloads)
	if err != nil {
		return s.told(err)
	}
	path, err := s.engine.Export(dir, mygo.App.Locale())
	if err != nil {
		return s.told(err)
	}
	mygo.Shell.ShowItemInFolder(path)
	return nil
}
