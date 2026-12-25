// BambuFarm.exe - starts and looks after everything a stand-alone Windows install needs:
// the farm app (Java), the camera relay (mediamtx) and one local address in front of both.
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"time"
)

// Version is set by the build script.
var Version = "dev"

const defaultPort = 8484

type paths struct {
	app  string // program files, replaced by every upgrade
	home string // the person's own files, never touched by an upgrade
	data string // working directory of the farm app: .env, bambu-*.json, library
	logs string
}

func findPaths() (paths, error) {
	exe, err := os.Executable()
	if err != nil {
		return paths{}, err
	}
	home := os.Getenv("BAMBUFARM_HOME")
	if home == "" {
		base := os.Getenv("LOCALAPPDATA")
		if base == "" {
			if base, err = os.UserConfigDir(); err != nil {
				return paths{}, err
			}
		}
		home = filepath.Join(base, "BambuFarm")
	}
	p := paths{app: filepath.Dir(exe), home: home, data: filepath.Join(home, "data"), logs: filepath.Join(home, "logs")}
	for _, d := range []string{p.data, p.logs} {
		if err := os.MkdirAll(d, 0o700); err != nil {
			return p, err
		}
	}
	return p, nil
}

// runtimeInfo is how a second BambuFarm.exe (the shortcut, the installer) finds the running one.
type runtimeInfo struct {
	Port  int    `json:"port"`
	Token string `json:"token"`
	PID   int    `json:"pid"`
}

func (p paths) runtimeFile() string { return filepath.Join(p.home, "running.json") }

func readRuntime(p paths) (runtimeInfo, bool) {
	var ri runtimeInfo
	b, err := os.ReadFile(p.runtimeFile())
	if err != nil || json.Unmarshal(b, &ri) != nil || ri.Port == 0 {
		return ri, false
	}
	req, _ := http.NewRequest(http.MethodGet, fmt.Sprintf("http://127.0.0.1:%d/_launcher/ping", ri.Port), nil)
	req.Header.Set("X-Launcher-Token", ri.Token)
	resp, err := (&http.Client{Timeout: 3 * time.Second}).Do(req)
	if err != nil {
		return ri, false
	}
	resp.Body.Close()
	return ri, resp.StatusCode == http.StatusNoContent
}

// quitRunning asks a running copy to shut down cleanly and waits for it. The installer calls this before
// replacing any file, so a queue or history save is never cut in half.
func quitRunning(p paths) int {
	ri, ok := readRuntime(p)
	if !ok {
		return 0
	}
	req, _ := http.NewRequest(http.MethodPost, fmt.Sprintf("http://127.0.0.1:%d/_launcher/quit", ri.Port), nil)
	req.Header.Set("X-Launcher-Token", ri.Token)
	if resp, err := (&http.Client{Timeout: 5 * time.Second}).Do(req); err == nil {
		resp.Body.Close()
	}
	for end := time.Now().Add(45 * time.Second); time.Now().Before(end); time.Sleep(300 * time.Millisecond) {
		if !processAlive(ri.PID) {
			return 0
		}
	}
	return 1
}

func listen(host string, want int) (net.Listener, error) {
	var last error
	for i := 0; i < 20; i++ {
		l, err := net.Listen("tcp", fmt.Sprintf("%s:%d", host, want+i))
		if err == nil {
			return l, nil
		}
		last = err
	}
	return nil, last
}

func main() {
	quit := flag.Bool("quit", false, "shut down a running BambuFarm and wait for it")
	noBrowser := flag.Bool("background", false, "start without opening the browser")
	showVersion := flag.Bool("version", false, "write the version to version.txt in the data folder")
	flag.Parse()

	p, err := findPaths()
	if err != nil {
		messageBox("BambuFarm could not create its data folder.\n\n" + err.Error())
		os.Exit(1)
	}
	if *quit {
		os.Exit(quitRunning(p))
	}
	if *showVersion {
		_ = os.WriteFile(filepath.Join(p.home, "version.txt"), []byte(Version), 0o600)
		return
	}

	release, first := singleInstance()
	if !first {
		// Already running: the shortcut just opens the page. It may still be starting, so allow a moment.
		for i := 0; i < 20; i++ {
			if ri, ok := readRuntime(p); ok {
				openBrowser(fmt.Sprintf("http://localhost:%d/", ri.Port))
				return
			}
			time.Sleep(500 * time.Millisecond)
		}
		messageBox("BambuFarm is already running but is not answering.\n\nRight-click its icon near the clock and choose Quit, or restart the PC, then try again.")
		return
	}
	defer release()

	logFile := openLog(filepath.Join(p.logs, "launcher.log"))
	defer logFile.Close()
	log.SetOutput(logFile)
	log.Printf("BambuFarm %s starting, data in %s", Version, p.home)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	st, err := loadSettings(p)
	if err != nil {
		log.Printf("settings: %v", err)
		messageBox("BambuFarm could not read its settings file:\n" + p.envFile() + "\n\n" + err.Error())
		return
	}
	if err := backupOnUpgrade(p); err != nil {
		log.Printf("pre-upgrade backup failed: %v", err)
		messageBox("BambuFarm could not back up your data before its first start on this version, so it has not started.\n\n" + err.Error())
		return
	}

	if err := addInstallDefaults(p); err != nil {
		log.Printf("adding new settings: %v", err) // only the shop sign-in misses them
	}

	d, err := openDoor(st.AllowLAN, defaultPort)
	if err != nil {
		messageBox("BambuFarm could not open a local port.\n\n" + err.Error())
		return
	}
	port := d.port

	f := newFarm(p, st, port)
	f.door = d
	srv := &http.Server{Handler: f.handler(), ReadHeaderTimeout: 15 * time.Second}
	d.serve(srv)
	b, _ := json.Marshal(runtimeInfo{Port: port, Token: f.token, PID: os.Getpid()})
	if err := os.WriteFile(p.runtimeFile(), b, 0o600); err != nil {
		log.Printf("running.json: %v", err)
	}
	defer os.Remove(p.runtimeFile())

	go f.run(ctx)
	if !*noBrowser {
		openBrowser(f.homeURL())
	}
	runTray(f) // returns when Quit is chosen, here or by the installer
	log.Print("shutting down")
	cancel()
	f.stopAll()
	shut, done := context.WithTimeout(context.Background(), 2*time.Second)
	defer done()
	_ = srv.Shutdown(shut)
	log.Print("stopped")
}
