package main

import (
	"archive/zip"
	"context"

	"github.com/egoist/mygo"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/feedback"
)

// Set this to an empty string for an export-only build.
const feedbackOrigin = "https://feedback.kissa.cc"

func (s *Service) Feedback() *feedback.Client { return s.feedback }

func (s *Service) enableFeedback() {
	s.feedback = feedback.New(feedbackOrigin, func(ctx context.Context, z *zip.Writer, summary *feedback.Summary) error {
		return s.engine.CollectFeedback(ctx, z, mygo.App.Locale(), summary)
	}, s.ExportFeedback, func() (string, error) {
		paths, err := mygo.Dialog.Open(mygo.OpenDialogOptions{Filters: []mygo.FileFilter{{Name: "PNG, JPEG", Extensions: []string{"png", "jpg", "jpeg"}}}})
		if err != nil || len(paths) == 0 {
			return "", err
		}
		return paths[0], nil
	})
}
