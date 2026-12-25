//go:build windows

package main

import (
	_ "embed"
	"log"

	"fyne.io/systray"
)

//go:embed icon.ico
var icon []byte

// runTray shows the icon near the clock and returns once BambuFarm should shut down.
func runTray(f *farm) {
	go func() { <-f.quitCh; systray.Quit() }()
	systray.Run(func() {
		systray.SetIcon(icon)
		systray.SetTooltip("BambuFarm " + Version)
		open := systray.AddMenuItem("Open BambuFarm", "")
		setup := systray.AddMenuItem("Printers and password...", "")
		logs := systray.AddMenuItem("Open data folder", "")
		auto := systray.AddMenuItemCheckbox("Start with Windows", "", startsWithWindows())
		systray.AddSeparator()
		quit := systray.AddMenuItem("Quit", "")
		go func() {
			for {
				select {
				case <-open.ClickedCh:
					openBrowser(f.homeURL())
				case <-setup.ClickedCh:
					openBrowser(f.setupURL())
				case <-logs.ClickedCh:
					shellOpen(f.p.home)
				case <-auto.ClickedCh:
					on := !auto.Checked()
					if err := setStartWithWindows(on); err != nil {
						log.Printf("start with Windows: %v", err)
						continue
					}
					if on {
						auto.Check()
					} else {
						auto.Uncheck()
					}
				case <-quit.ClickedCh:
					f.requestQuit()
				case <-f.quitCh:
					return
				}
			}
		}()
	}, func() {})
}
