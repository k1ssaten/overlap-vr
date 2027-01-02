//go:build mygo_updates

package main

// MyGo sets this build tag only when the package has an update feed.
func init() {
	checkOnlyFeed = releasesPage + "/latest/download/" + pcManifest
}
