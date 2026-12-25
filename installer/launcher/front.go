package main

import (
	"context"
	"crypto/subtle"
	"embed"
	"encoding/json"
	"fmt"
	"html/template"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"strings"
	"time"
)

//go:embed setup.html starting.html
var pages embed.FS

var (
	setupPage    = template.Must(template.ParseFS(pages, "setup.html"))
	startingPage = template.Must(template.ParseFS(pages, "starting.html"))
)

const setupCookie = "bambufarm_setup"

// handler is the one address the browser sees. It does what nginx does on a full farm: camera paths go to
// the relay, but only for someone logged in to the app, and everything else goes to the app.
func (f *farm) handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/_launcher/ping", f.fromLauncher(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusNoContent) }))
	mux.HandleFunc("/_launcher/quit", f.fromLauncher(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		w.WriteHeader(http.StatusAccepted)
		f.requestQuit()
	}))
	mux.HandleFunc("/_launcher/state", f.state)
	mux.HandleFunc("/_setup", f.setup)
	mux.HandleFunc("/_setup/test", f.setupTest)
	mux.HandleFunc("/_setup/save", f.setupSave)
	mux.Handle("/_hlsstream/", f.camera("/_hlsstream", f.hls))
	mux.Handle("/_camerastream/", f.camera("/_camerastream", f.webrtc))
	mux.HandleFunc("/_auth/", http.NotFound)
	app := f.proxy(f.appPort, "")
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if !f.settings().configured() {
			f.starting(w, r, true)
			return
		}
		f.mu.Lock()
		ready := f.ready
		f.mu.Unlock()
		if !ready {
			f.starting(w, r, false)
			return
		}
		app.ServeHTTP(w, r)
	})
	return mux
}

func loopback(r *http.Request) bool {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	ip := net.ParseIP(host)
	return err == nil && ip != nil && ip.IsLoopback()
}

func (f *farm) validToken(t string) bool {
	return subtle.ConstantTimeCompare([]byte(t), []byte(f.token)) == 1
}

func (f *farm) fromLauncher(h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !loopback(r) || !f.validToken(r.Header.Get("X-Launcher-Token")) {
			http.NotFound(w, r)
			return
		}
		h(w, r)
	}
}

func (f *farm) proxy(port int, strip string) http.Handler {
	target := &url.URL{Scheme: "http", Host: fmt.Sprintf("127.0.0.1:%d", port)}
	return &httputil.ReverseProxy{
		FlushInterval: -1,
		ErrorLog:      log.New(io.Discard, "", 0), // a closed tab is not worth a log line
		Rewrite: func(pr *httputil.ProxyRequest) {
			pr.SetURL(target)
			pr.Out.Host = pr.In.Host
			pr.SetXForwarded()
			if strip != "" {
				pr.Out.URL.Path = strings.TrimPrefix(pr.In.URL.Path, strip)
				pr.Out.URL.RawPath = ""
			}
		},
		ModifyResponse: func(resp *http.Response) error {
			// The relay redirects to /<camera>/...; put its prefix back or the player ends up at the app.
			if loc := resp.Header.Get("Location"); strip != "" && strings.HasPrefix(loc, "/") {
				resp.Header.Set("Location", strip+loc)
			}
			return nil
		},
		ErrorHandler: func(w http.ResponseWriter, _ *http.Request, _ error) { w.WriteHeader(http.StatusBadGateway) },
	}
}

func (f *farm) camera(prefix string, port int) http.Handler {
	next := f.proxy(port, prefix)
	cl := &http.Client{Timeout: 10 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		req, err := http.NewRequestWithContext(r.Context(), http.MethodGet, fmt.Sprintf("http://127.0.0.1:%d/_auth/stream", f.appPort), nil)
		if err != nil {
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		req.Host = r.Host
		if c := r.Header.Get("Cookie"); c != "" {
			req.Header.Set("Cookie", c)
		}
		resp, err := cl.Do(req)
		if err != nil {
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusNoContent {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		if prefix == "/_camerastream" && f.noWebRTC.Load() && !strings.HasSuffix(r.URL.Path, "/whep") {
			// The Cameras page embeds the relay's own player; show its HLS one instead.
			path := strings.Trim(strings.TrimPrefix(r.URL.Path, prefix), "/")
			http.Redirect(w, r, "/_hlsstream/"+path+"/", http.StatusFound)
			return
		}
		next.ServeHTTP(w, r)
	})
}

func pageHeaders(w http.ResponseWriter) {
	h := w.Header()
	h.Set("Content-Type", "text/html; charset=utf-8")
	h.Set("Cache-Control", "no-store")
	h.Set("Referrer-Policy", "no-referrer")
	h.Set("X-Frame-Options", "DENY")
	h.Set("X-Content-Type-Options", "nosniff")
}

func (f *farm) starting(w http.ResponseWriter, r *http.Request, needsSetup bool) {
	if !strings.Contains(r.Header.Get("Accept"), "text/html") {
		w.WriteHeader(http.StatusServiceUnavailable)
		return
	}
	f.mu.Lock()
	problem := f.problem
	f.mu.Unlock()
	pageHeaders(w)
	w.WriteHeader(http.StatusServiceUnavailable)
	_ = startingPage.Execute(w, map[string]any{"NeedsSetup": needsSetup, "Problem": problem})
}

func (f *farm) state(w http.ResponseWriter, _ *http.Request) {
	f.mu.Lock()
	defer f.mu.Unlock()
	writeJSON(w, map[string]any{"ready": f.ready, "problem": f.problem})
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(v)
}

// mayConfigure: the setup page shows and changes printer access, so it only answers this PC, under its own
// name (another site could point a name of its own at 127.0.0.1), and only with this run's token.
func (f *farm) mayConfigure(r *http.Request) bool {
	host, _, err := net.SplitHostPort(r.Host)
	if err != nil || (host != "localhost" && host != "127.0.0.1") || !loopback(r) {
		return false
	}
	c, err := r.Cookie(setupCookie)
	return err == nil && f.validToken(c.Value)
}

type setupPrinter struct {
	Printer
	HasCode bool
}

func (f *farm) setup(w http.ResponseWriter, r *http.Request) {
	if t := r.URL.Query().Get("t"); t != "" && loopback(r) && f.validToken(t) {
		http.SetCookie(w, &http.Cookie{Name: setupCookie, Value: t, Path: "/_setup", HttpOnly: true, SameSite: http.SameSiteStrictMode})
		// A page of our own instead of a redirect: a Strict cookie is not sent on a redirect that began in another program.
		pageHeaders(w)
		_, _ = io.WriteString(w, `<!doctype html><title>BambuFarm</title><script>location.replace("/_setup")</script>`)
		return
	}
	if !f.mayConfigure(r) {
		pageHeaders(w)
		w.WriteHeader(http.StatusForbidden)
		_, _ = io.WriteString(w, `<!doctype html><title>BambuFarm</title><p style="font:16px system-ui;margin:3em">To change these settings, right-click the BambuFarm icon near the clock and choose <b>Printers and password</b>.</p>`)
		return
	}
	st := f.settings()
	ps := []setupPrinter{}
	for _, p := range st.Printers {
		sp := setupPrinter{Printer: p, HasCode: p.Code != ""}
		sp.Code = "" // never sent back to the browser
		ps = append(ps, sp)
	}
	pageHeaders(w)
	if err := setupPage.Execute(w, map[string]any{"Printers": ps, "Models": models, "HasPassword": st.Password != "", "AllowLAN": st.AllowLAN, "Version": Version}); err != nil {
		log.Printf("setup page: %v", err)
	}
}

func (f *farm) readPost(w http.ResponseWriter, r *http.Request, v any) bool {
	if r.Method != http.MethodPost || !f.mayConfigure(r) || !strings.HasPrefix(r.Header.Get("Content-Type"), "application/json") {
		w.WriteHeader(http.StatusForbidden)
		return false
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10)).Decode(v); err != nil {
		w.WriteHeader(http.StatusBadRequest)
		return false
	}
	return true
}

// tidy trims what people paste and fills in a saved access code the page left blank.
func (f *farm) tidy(p Printer) Printer {
	p.Name, p.IP = strings.TrimSpace(p.Name), strings.TrimSpace(p.IP)
	p.Serial, p.Code = strings.ToUpper(strings.TrimSpace(p.Serial)), strings.TrimSpace(p.Code)
	if p.Code == "" && p.ID != "" {
		for _, old := range f.settings().Printers {
			if old.ID == p.ID {
				p.Code = old.Code
			}
		}
	}
	return p
}

func (f *farm) setupTest(w http.ResponseWriter, r *http.Request) {
	var p Printer
	if !f.readPost(w, r, &p) {
		return
	}
	p = f.tidy(p)
	if p.Name == "" {
		p.Name = "Printer"
	}
	if err := p.validate(); err != nil {
		writeJSON(w, map[string]any{"ok": false, "message": err.Error()})
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	writeJSON(w, checkPrinter(ctx, p))
}

func (f *farm) setupSave(w http.ResponseWriter, r *http.Request) {
	var in Settings
	if !f.readPost(w, r, &in) {
		return
	}
	f.saveMu.Lock()
	defer f.saveMu.Unlock()
	fail := func(msg string) { writeJSON(w, map[string]any{"ok": false, "message": msg}) }
	old := f.settings()
	st := Settings{Password: in.Password, AllowLAN: in.AllowLAN}
	if st.Password == "" {
		st.Password = old.Password
	}
	if st.Password == "" {
		fail("Choose a password first.")
		return
	}
	// A password that isn't being changed stays as it is: the app saves it as a hash, which has a $ in it.
	if in.Password != "" {
		if err := validatePassword(in.Password); err != nil {
			fail(err.Error())
			return
		}
	}
	if len(in.Printers) == 0 || len(in.Printers) > 50 {
		fail("Add at least one printer.")
		return
	}
	used, serials := map[string]bool{}, map[string]bool{}
	for _, p := range old.Printers {
		used[p.ID] = true // the id of a removed printer is not handed to another one
	}
	taken := map[string]bool{}
	for _, p := range in.Printers {
		p = f.tidy(p)
		if !used[p.ID] || taken[p.ID] {
			p.ID = ""
		}
		if err := p.validate(); err != nil {
			fail(p.Name + ": " + err.Error())
			return
		}
		if p.Serial == "" {
			fail(p.Name + ": the serial number is missing. Press Test connection to fill it in, or type it.")
			return
		}
		if serials[p.Serial] {
			fail(p.Name + ": this printer is in the list twice.")
			return
		}
		serials[p.Serial] = true
		for n := 1; p.ID == ""; n++ {
			if id := fmt.Sprintf("printer%d", n); !used[id] && !taken[id] {
				p.ID = id
			}
		}
		taken[p.ID] = true
		st.Printers = append(st.Printers, p)
	}
	if err := f.changed(st); err != nil {
		log.Printf("saving settings: %v", err)
		fail("Could not save: " + err.Error())
		return
	}
	if err := f.door.open(st.AllowLAN); err != nil {
		log.Printf("changing who can open BambuFarm: %v", err)
		writeJSON(w, map[string]any{"ok": true, "restartNeeded": true})
		return
	}
	writeJSON(w, map[string]any{"ok": true})
}
