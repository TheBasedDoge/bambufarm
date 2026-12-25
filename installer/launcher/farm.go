package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"encoding/hex"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// farm owns the two child processes and knows how far along they are.
type farm struct {
	p       paths
	port    int // the address the person uses
	door    *door
	token   string // proves a request comes from this PC's own launcher
	appPort int
	rtsp    int
	hls     int
	webrtc  int
	rtcUDP  int

	noWebRTC atomic.Bool // the relay runs with HLS only

	saveMu sync.Mutex // one change of the settings at a time

	mu       sync.Mutex
	st       Settings
	ready    bool
	problem  string // shown on the starting page when the app keeps failing
	appProc  *child
	camProc  *child
	prints   map[string]string // printer id and address -> camera certificate fingerprint
	restart  chan struct{}
	quitOnce sync.Once
	quitCh   chan struct{}
}

// freePorts finds n free local ports. They come from below the range Windows hands out to outgoing
// connections, so none of them is taken by a browser between now and the moment it is used.
func freePorts(n int) []int {
	var ports []int
	for port := 18484; port < 32000 && len(ports) < n; port++ {
		addr := fmt.Sprintf("127.0.0.1:%d", port)
		l, err := net.Listen("tcp", addr)
		if err != nil {
			continue
		}
		l.Close()
		ports = append(ports, port)
	}
	for len(ports) < n {
		ports = append(ports, 32000+len(ports))
	}
	return ports
}

func newFarm(p paths, st Settings, port int) *farm {
	b := make([]byte, 24)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	free := freePorts(5)
	return &farm{p: p, st: st, port: port, token: hex.EncodeToString(b),
		appPort: free[0], rtsp: free[1], hls: free[2], webrtc: free[3], rtcUDP: free[4],
		prints: map[string]string{}, restart: make(chan struct{}, 1), quitCh: make(chan struct{})}
}

func (f *farm) settings() Settings {
	f.mu.Lock()
	defer f.mu.Unlock()
	s := f.st
	s.Printers = append([]Printer(nil), f.st.Printers...)
	return s
}

// exitRestart is the exit code with which the farm app asks to be started again with its new settings.
const exitRestart = 75

// reload takes over what is in data\.env now.
func (f *farm) reload() Settings {
	st, err := loadSettings(f.p)
	if err != nil {
		log.Printf("reading .env: %v", err) // keep what we had: an editor may be holding the file
		return f.settings()
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	f.st = st
	return st
}

func (s Settings) configured() bool { return (s.Password != "" || s.otherUser) && len(s.Printers) > 0 }

func (f *farm) homeURL() string {
	if !f.settings().configured() {
		return f.setupURL()
	}
	return fmt.Sprintf("http://localhost:%d/", f.port)
}

func (f *farm) setupURL() string {
	return fmt.Sprintf("http://localhost:%d/_setup?t=%s", f.port, f.token)
}

func (f *farm) requestQuit() { f.quitOnce.Do(func() { close(f.quitCh) }) }

// run keeps the camera relay and the farm app going until ctx ends.
func (f *farm) run(ctx context.Context) {
	go f.watchCameras(ctx)
	fails := 0
	for ctx.Err() == nil {
		// The app's own settings page or a text editor may have changed the file since the last start.
		st := f.reload()
		if !st.configured() {
			select {
			case <-ctx.Done():
				return
			case <-f.restart:
			}
			continue
		}
		// The app only answers this PC, or the network too, from its next start on. The address in front of it has to agree.
		if f.door != nil {
			if err := f.door.open(st.AllowLAN); err != nil {
				log.Printf("changing who can open BambuFarm: %v", err)
			}
		}
		started := time.Now()
		c, err := f.startApp()
		if err != nil {
			log.Printf("starting the farm app: %v", err)
			f.setProblem("The farm app could not be started: " + err.Error())
		} else {
			f.mu.Lock()
			f.appProc = c
			f.mu.Unlock()
			go f.waitReady(ctx, c)
			select {
			case <-ctx.Done():
				return // stopAll ends the process
			case <-f.restart:
				f.setReady(false)
				c.stop(20 * time.Second)
				fails = 0
				continue
			case <-c.done:
				f.setReady(false)
				if c.cmd.ProcessState.ExitCode() == exitRestart && time.Since(started) > 5*time.Second {
					log.Print("the farm app asked for a restart")
					fails = 0
					continue
				}
				log.Printf("the farm app stopped by itself: %v", c.err)
			}
		}
		if time.Since(started) > 5*time.Minute {
			fails = 0
		}
		fails++
		if fails >= 3 {
			f.setProblem("The farm app keeps stopping. The reason is at the end of logs\\console.log.")
		}
		wait := time.Duration(min(fails*fails*5, 120)) * time.Second
		select {
		case <-ctx.Done():
			return
		case <-f.restart:
			fails = 0
		case <-time.After(wait):
		}
	}
}

func (f *farm) setProblem(s string) { f.mu.Lock(); f.problem = s; f.mu.Unlock() }
func (f *farm) setReady(b bool) {
	f.mu.Lock()
	f.ready = b
	if b {
		f.problem = ""
	}
	f.mu.Unlock()
}

func (f *farm) startApp() (*child, error) {
	java := filepath.Join(f.p.app, "jre", "bin", "java.exe")
	if v := os.Getenv("BAMBUFARM_JAVA"); v != "" {
		java = v
	}
	args := []string{
		"-Xmx768m",
		"-javaagent:" + filepath.Join(f.p.app, "app", "stopper.jar"),
		"-Djdk.tls.useExtendedMasterSecret=false", // X1C file transfer needs this, see the README
		"-Dbambufarm.launcher=true",
		"-Dcamel.main.shutdown-timeout=10",
		"-Dfile.encoding=UTF-8",
		"-Dquarkus.http.host=127.0.0.1",
		// The app turns away addresses other than localhost by itself; phones on the network need theirs let in.
		fmt.Sprintf("-Dquarkus.http.host-validation.require-localhost=%t", !f.settings().AllowLAN),
		fmt.Sprintf("-Dquarkus.http.port=%d", f.appPort),
		"-Dquarkus.log.file.enable=true",
		"-Dquarkus.log.file.path=" + filepath.Join(f.p.logs, "app.log"),
		"-Dquarkus.log.file.rotation.max-file-size=10M",
		"-Dquarkus.log.file.rotation.max-backup-index=5",
		"-Dbambufarm.version=" + Version, // shown under Logout
		"-Dbambu.live-view-url=/_camerastream/",
		fmt.Sprintf("-Dbambu.mediamtx-rtsp-url=rtsp://127.0.0.1:%d", f.rtsp),
		"-Dbambu.ffmpeg-path=" + filepath.Join(f.p.app, "camera", "ffmpeg.exe"),
		"-jar", filepath.Join(f.p.app, "app", "bambu-web.jar"),
	}
	return startChild("app", java, args, f.p.data, filepath.Join(f.p.logs, "console.log"))
}

func (f *farm) waitReady(ctx context.Context, c *child) {
	cl := &http.Client{Timeout: 5 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	for {
		select {
		case <-ctx.Done():
			return
		case <-c.done:
			return
		case <-time.After(700 * time.Millisecond):
		}
		resp, err := cl.Get(fmt.Sprintf("http://127.0.0.1:%d/login", f.appPort))
		if err != nil {
			continue
		}
		resp.Body.Close()
		if resp.StatusCode < 500 {
			f.setReady(true)
			log.Print("the farm app is up")
			return
		}
	}
}

// changed stores new settings and restarts what depends on them.
func (f *farm) changed(st Settings) error {
	if err := st.save(f.p); err != nil {
		return err
	}
	f.mu.Lock()
	f.st = st
	f.ready = false
	f.problem = ""
	f.prints = map[string]string{}
	f.mu.Unlock()
	select {
	case f.restart <- struct{}{}:
	default:
	}
	return nil
}

func (f *farm) stopAll() {
	f.mu.Lock()
	app, cam := f.appProc, f.camProc
	f.mu.Unlock()
	if app != nil {
		app.stop(25 * time.Second)
	}
	if cam != nil {
		cam.stop(0)
	}
}

// cameraFingerprint reads the certificate the printer's camera presents. Printers use certificates no
// browser or library trusts, so the relay is told to accept exactly this one.
func cameraFingerprint(ip string) (string, error) {
	c, err := tls.DialWithDialer(&net.Dialer{Timeout: 4 * time.Second}, "tcp", net.JoinHostPort(ip, "322"),
		&tls.Config{InsecureSkipVerify: true, MinVersion: tls.VersionTLS12})
	if err != nil {
		return "", err
	}
	defer c.Close()
	sum := sha256.Sum256(c.ConnectionState().PeerCertificates[0].Raw)
	return hex.EncodeToString(sum[:]), nil
}

func (f *farm) relayConfig(st Settings, prints map[string]string, webrtc bool) string {
	var b strings.Builder
	fmt.Fprintf(&b, `# Written by BambuFarm on every start.
logLevel: warn
logDestinations: [stdout]
api: false
metrics: false
pprof: false
playback: false
rtmp: false
srt: false
moq: false
rtsp: true
rtspTransports: [tcp]
rtspAddress: 127.0.0.1:%d
hls: true
hlsAddress: 127.0.0.1:%d
hlsVariant: mpegts
webrtc: %t
webrtcAddress: 127.0.0.1:%d
`, f.rtsp, f.hls, webrtc, f.webrtc)
	if st.AllowLAN {
		b.WriteString("webrtcLocalUDPAddress: :8189\nwebrtcLocalTCPAddress: :8189\nwebrtcIPsFromInterfaces: true\n")
	} else {
		fmt.Fprintf(&b, "webrtcLocalUDPAddress: 127.0.0.1:%d\nwebrtcLocalTCPAddress: \"\"\nwebrtcIPsFromInterfaces: false\nwebrtcAdditionalHosts: [127.0.0.1]\n", f.rtcUDP)
	}
	// The camera takes one viewer at a time, so the relay only holds it while somebody is watching here.
	b.WriteString("pathDefaults:\n  rtspTransport: tcp\n  sourceOnDemand: true\n  sourceOnDemandStartTimeout: 15s\n  sourceOnDemandCloseAfter: 20s\npaths:\n")
	n := 0
	for _, p := range st.Printers {
		if fp := prints[p.ID]; fp != "" {
			fmt.Fprintf(&b, "  %s:\n    source: rtsps://bblp:%s@%s:322/streaming/live/1\n    sourceFingerprint: %s\n", p.ID, p.Code, p.IP, fp)
			n++
		}
	}
	if n == 0 {
		b.WriteString("  {}\n")
	}
	return b.String()
}

// watchCameras (re)starts the relay whenever a camera is first reached or its certificate changes. A
// printer that is switched off is simply tried again later.
func (f *farm) watchCameras(ctx context.Context) {
	var running string
	var started time.Time
	webrtc := true
	for first := true; ; first = false {
		if !first {
			select {
			case <-ctx.Done():
				return
			case <-time.After(5 * time.Second):
			}
		}
		st := f.reload()
		prints := map[string]string{}
		for _, p := range st.Printers {
			if !p.Live || net.ParseIP(p.IP) == nil || !codeRe.MatchString(p.Code) {
				continue // both go into the relay's own config file, so nothing odd gets that far
			}
			key := p.ID + " " + p.IP
			f.mu.Lock()
			known := f.prints[key]
			f.mu.Unlock()
			if known == "" {
				fp, err := cameraFingerprint(p.IP)
				if err != nil {
					continue
				}
				known = fp
				f.mu.Lock()
				f.prints[key] = fp
				f.mu.Unlock()
				log.Printf("camera of %s found", p.ID)
			}
			prints[p.ID] = known
		}
		if ctx.Err() != nil {
			return
		}
		f.mu.Lock()
		cam := f.camProc
		f.mu.Unlock()
		alive := cam != nil && !cam.exited()
		if len(prints) == 0 && !alive {
			continue
		}
		if cam != nil && !alive && webrtc && time.Since(started) < 40*time.Second {
			// The relay gives up altogether when it cannot open its WebRTC port. The page falls back to HLS
			// by itself, so a camera with a few seconds' delay beats none.
			log.Print("the camera relay stopped right away, trying without WebRTC")
			webrtc = false
			f.noWebRTC.Store(true)
		}
		conf := f.relayConfig(st, prints, webrtc)
		if alive && conf == running {
			continue
		}
		if cam != nil {
			cam.stop(0)
		}
		if len(prints) == 0 {
			continue
		}
		file := filepath.Join(f.p.home, "camera.yml")
		if err := writeAtomic(file, []byte(conf)); err != nil {
			log.Printf("camera.yml: %v", err)
			continue
		}
		c, err := startChild("camera", filepath.Join(f.p.app, "camera", "mediamtx.exe"), []string{file}, f.p.home, filepath.Join(f.p.logs, "camera.log"))
		if err != nil {
			log.Printf("starting the camera relay: %v", err)
			continue
		}
		running, started = conf, time.Now()
		f.mu.Lock()
		f.camProc = c
		f.mu.Unlock()
	}
}

// child is a started program whose output goes to a log file.
type child struct {
	name string
	cmd  *exec.Cmd
	in   io.Closer // closing it asks the farm app to stop, see stopper/Stopper.java
	done chan struct{}
	err  error
}

func startChild(name, exe string, args []string, dir, logPath string) (*child, error) {
	out := openLog(logPath)
	cmd := exec.Command(exe, args...)
	cmd.Dir = dir
	cmd.Stdout, cmd.Stderr = out, out
	prepare(cmd)
	in, err := cmd.StdinPipe()
	if err != nil {
		out.Close()
		return nil, err
	}
	if err := cmd.Start(); err != nil {
		out.Close()
		return nil, err
	}
	adopt(cmd.Process)
	log.Printf("%s started, pid %d", name, cmd.Process.Pid)
	c := &child{name: name, cmd: cmd, in: in, done: make(chan struct{})}
	go func() {
		c.err = cmd.Wait()
		out.Close()
		close(c.done)
	}()
	return c, nil
}

func (c *child) exited() bool {
	select {
	case <-c.done:
		return true
	default:
		return false
	}
}

// stop asks first, so the farm app can save its queue, and only then forces it. The camera relay has
// nothing to save and gets no patience.
func (c *child) stop(patience time.Duration) {
	if c.exited() {
		return
	}
	_ = c.in.Close()
	select {
	case <-c.done:
		log.Printf("%s stopped", c.name)
		return
	case <-time.After(patience):
	}
	if patience > 0 {
		log.Printf("%s did not stop in time, ending it", c.name)
	}
	_ = c.cmd.Process.Kill()
	<-c.done
}

// openLog appends to a log, keeping one older file once it passes 5 MB.
func openLog(file string) io.WriteCloser {
	if i, err := os.Stat(file); err == nil && i.Size() > 5<<20 {
		_ = os.Remove(file + ".old")
		_ = os.Rename(file, file+".old")
	}
	f, err := os.OpenFile(file, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		return nopWriter{}
	}
	return f
}

type nopWriter struct{}

func (nopWriter) Write(b []byte) (int, error) { return len(b), nil }
func (nopWriter) Close() error                { return nil }
