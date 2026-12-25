package main

import (
	"archive/zip"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// Printer is one printer as entered on the setup page.
type Printer struct {
	ID     string `json:"id"` // printer1, printer2... also the camera path name, so no underscores
	Name   string `json:"name"`
	Model  string `json:"model"`
	IP     string `json:"ip"`
	Serial string `json:"serial"`
	Code   string `json:"code"`
	Live   bool   `json:"-"` // camera goes through the relay (stream.live-view)
}

// Settings is what the setup page asks for. It lives in the farm app's own data\.env and nowhere else, so
// the app's settings page, the setup page and a text editor all change the same thing.
type Settings struct {
	Password  string    `json:"password"`
	AllowLAN  bool      `json:"allowLan"`
	Printers  []Printer `json:"printers"`
	otherUser bool      // somebody else than admin can log in, so a missing admin password is no reason for setup
}

type model struct{ Key, Label string }

var models = []model{{"x1c", "X1 Carbon / X1"}, {"x1e", "X1E"}, {"p1s", "P1S"}, {"p1p", "P1P"}, {"a1", "A1"}, {"a1mini", "A1 mini"}, {"h2d", "H2D"}}

// rtsps reports whether this model's camera is the RTSPS one that goes through the camera relay.
func (p Printer) rtsps() bool { return p.Model == "x1c" || p.Model == "x1e" || p.Model == "h2d" }

func (p paths) envFile() string { return filepath.Join(p.data, ".env") }

const printerPrefix = "bambu.printers."

// loadSettings reads what the launcher needs out of data\.env. A missing file means "not set up yet".
func loadSettings(p paths) (Settings, error) {
	b, err := os.ReadFile(p.envFile())
	if errors.Is(err, os.ErrNotExist) {
		return Settings{}, nil
	}
	if err != nil {
		return Settings{}, err
	}
	return parseSettings(string(b)), nil
}

func parseSettings(text string) Settings {
	var s Settings
	byID := map[string]*Printer{}
	var order []string
	off := map[string]bool{}
	for _, line := range strings.Split(text, "\n") {
		k, v, ok := splitProp(line)
		if !ok {
			continue
		}
		switch k {
		case "bambu.users.admin.password":
			s.Password = v
		case "bambufarm.allow-lan":
			s.AllowLAN = v == "true"
		}
		if strings.HasPrefix(k, "bambu.users.") && strings.HasSuffix(k, ".password") && v != "" {
			s.otherUser = true
		}
		rest, isPrinter := strings.CutPrefix(k, printerPrefix)
		id, field, found := strings.Cut(rest, ".")
		if !isPrinter || !found || !idRe.MatchString(id) {
			continue
		}
		p := byID[id]
		if p == nil {
			p = &Printer{ID: id, Name: id, Model: "unknown"}
			byID[id] = p
			order = append(order, id)
		}
		switch field {
		case "name":
			p.Name = v
		case "model":
			p.Model = v
		case "ip":
			p.IP = v
		case "device-id":
			p.Serial = v
		case "access-code":
			p.Code = v
		case "stream.live-view":
			p.Live = v == "true"
		case "enabled":
			off[id] = v == "false"
		}
	}
	for _, id := range order {
		p := *byID[id]
		p.Live = p.Live && !off[id]
		s.Printers = append(s.Printers, p)
	}
	return s
}

// splitProp reads one "key=value" line of a properties file.
func splitProp(line string) (key, value string, ok bool) {
	t := strings.TrimSpace(line)
	if t == "" || t[0] == '#' || t[0] == '!' {
		return "", "", false
	}
	k, v, found := strings.Cut(t, "=")
	return strings.TrimSpace(k), propUnescape(strings.TrimLeft(v, " \t")), found
}

func propUnescape(s string) string {
	if !strings.Contains(s, `\`) {
		return s
	}
	var b strings.Builder
	for i := 0; i < len(s); i++ {
		if s[i] != '\\' || i+1 == len(s) {
			b.WriteByte(s[i])
			continue
		}
		i++
		if s[i] == 'u' && i+4 < len(s) {
			if n, err := strconv.ParseUint(s[i+1:i+5], 16, 32); err == nil {
				b.WriteRune(rune(n))
				i += 4
				continue
			}
		}
		b.WriteByte(s[i])
	}
	return b.String()
}

// writeAtomic never leaves a half-written file behind if the PC loses power.
func writeAtomic(file string, b []byte) error {
	tmp := file + ".tmp"
	f, err := os.OpenFile(tmp, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	if _, err = f.Write(b); err == nil {
		err = f.Sync()
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return err
	}
	return os.Rename(tmp, file)
}

var (
	idRe     = regexp.MustCompile(`^[A-Za-z0-9-]{1,40}$`)
	serialRe = regexp.MustCompile(`^[0-9A-Z]{10,20}$`)
	codeRe   = regexp.MustCompile(`^[0-9A-Za-z]{6,16}$`)
	nameRe   = regexp.MustCompile(`^[\p{L}\p{N} ()#&+.,'_-]{1,40}$`)
	// These go into a properties file, where \ and $ have a meaning of their own.
	passwordRe = regexp.MustCompile(`^[\x21-\x7e]{6,64}$`)
)

func validModel(key string) bool {
	for _, m := range models {
		if m.Key == key {
			return true
		}
	}
	return false
}

func (p Printer) validate() error {
	switch {
	case !nameRe.MatchString(p.Name):
		return errors.New("Give the printer a name of up to 40 letters and numbers.")
	case !validModel(p.Model):
		return errors.New("Choose the printer's model.")
	case net.ParseIP(p.IP) == nil || net.ParseIP(p.IP).To4() == nil:
		return errors.New("The IP address should look like 192.168.1.50.")
	case !codeRe.MatchString(p.Code):
		return errors.New("The access code is the 8-character code on the printer's network screen.")
	case p.Serial != "" && !serialRe.MatchString(p.Serial):
		return errors.New("The serial number is 15 letters and numbers, with no spaces.")
	}
	return nil
}

func validatePassword(s string) error {
	if !passwordRe.MatchString(s) || strings.ContainsAny(s, `\$`) {
		return errors.New(`Choose a password of 6 to 64 letters, numbers or symbols. It can't have spaces, accented letters, \ or $.`)
	}
	return nil
}

// save changes only the setup page's own keys in data\.env. Comments, order and every other option stay.
func (s Settings) save(p paths) error {
	old, err := os.ReadFile(p.envFile())
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	return writeAtomic(p.envFile(), []byte(s.applyTo(string(old))))
}

const newEnv = `# BambuFarm settings. The setup page and the app change this file; you can also edit it with Notepad
# while BambuFarm is closed.
bambu.dark-mode=true
# X1C needs this for its SD card
bambu.use-bouncy-castle=true
quarkus.http.limits.max-body-size=300M
`

// Options this kind of install needs that are off in the app itself. A line that is there already stays as it is.
// http://localhost is not an address Etsy and eBay can send people back to, so signing in there works by pasting.
var installDefaults = [][2]string{
	{"bambu.etsy.paste-sign-in", "true"},
	{"bambu.ebay.paste-sign-in", "true"},
}

func withInstallDefaults(text string) string {
	have := map[string]bool{}
	for _, l := range strings.Split(text, "\n") {
		if k, _, ok := splitProp(l); ok {
			have[k] = true
		}
	}
	nl := "\n"
	if strings.Contains(text, "\r\n") {
		nl = "\r\n"
	}
	for _, d := range installDefaults {
		if have[d[0]] {
			continue
		}
		if text != "" && !strings.HasSuffix(text, "\n") {
			text += nl
		}
		text += d[0] + "=" + d[1] + nl
	}
	return text
}

// addInstallDefaults brings the settings of an earlier version up to date before the app starts.
func addInstallDefaults(p paths) error {
	b, err := os.ReadFile(p.envFile())
	if errors.Is(err, os.ErrNotExist) {
		return nil // the setup page writes them
	}
	if err != nil {
		return err
	}
	if text := withInstallDefaults(string(b)); text != string(b) {
		return writeAtomic(p.envFile(), []byte(text))
	}
	return nil
}

func (s Settings) applyTo(text string) string {
	if strings.TrimSpace(text) == "" {
		text = withInstallDefaults(newEnv)
	}
	nl := "\n"
	if strings.Contains(text, "\r\n") {
		nl = "\r\n"
	}
	lines := strings.Split(strings.TrimRight(strings.ReplaceAll(text, "\r\n", "\n"), "\n"), "\n")
	keep := map[string]bool{}
	for _, p := range s.Printers {
		keep[p.ID] = true
	}
	// Printers taken off the page go, with all their options.
	kept := lines[:0]
	for _, l := range lines {
		if k, _, ok := splitProp(l); ok {
			if rest, is := strings.CutPrefix(k, printerPrefix); is {
				if id, _, _ := strings.Cut(rest, "."); idRe.MatchString(id) && !keep[id] {
					continue
				}
			}
		}
		kept = append(kept, l)
	}
	lines = kept
	set := func(key, value string) {
		done := false
		for i, l := range lines {
			if k, _, ok := splitProp(l); ok && k == key {
				lines[i], done = key+"="+value, true // every copy, since the last one would win
			}
		}
		if !done {
			lines = append(lines, key+"="+value)
		}
	}
	set("bambu.users.admin.password", propValue(s.Password))
	set("bambu.users.admin.role", "admin")
	set("bambufarm.allow-lan", strconv.FormatBool(s.AllowLAN))
	for _, p := range s.Printers {
		k := printerPrefix + p.ID + "."
		set(k+"name", propValue(p.Name))
		set(k+"model", p.Model)
		set(k+"ip", p.IP)
		set(k+"device-id", p.Serial)
		set(k+"access-code", p.Code)
		set(k+"stream.live-view", strconv.FormatBool(p.rtsps()))
	}
	return strings.Join(lines, nl) + nl
}

// propValue escapes a backslash and anything outside ASCII the way Java properties files expect.
func propValue(s string) string {
	var b strings.Builder
	for _, r := range s {
		if r == '\\' {
			b.WriteString(`\\`)
		} else if r < 0x7f {
			b.WriteRune(r)
		} else if r <= 0xffff {
			fmt.Fprintf(&b, `\u%04x`, r)
		}
	}
	return b.String()
}

// backupOnUpgrade zips the data files the first time a new version starts, so a bad upgrade can be undone.
func backupOnUpgrade(p paths) error {
	marker := filepath.Join(p.home, "last-version.txt")
	old, err := os.ReadFile(marker)
	prev := strings.TrimSpace(string(old))
	if prev == Version {
		return nil
	}
	if err == nil && prev != "" {
		files, _ := filepath.Glob(filepath.Join(p.data, "*.json"))
		files = append(files, p.envFile())
		dir := filepath.Join(p.home, "upgrade-backups")
		if err := os.MkdirAll(dir, 0o700); err != nil {
			return err
		}
		name := filepath.Join(dir, fmt.Sprintf("before-%s-%s.zip", Version, time.Now().Format("20060102-150405")))
		if err := zipFiles(name, files); err != nil {
			return err
		}
		pruneBackups(dir, 5)
	}
	return writeAtomic(marker, []byte(Version))
}

func pruneBackups(dir string, keep int) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	type item struct {
		path string
		mod  time.Time
	}
	var zips []item
	for _, e := range entries {
		if i, err := e.Info(); err == nil && strings.HasPrefix(e.Name(), "before-") && strings.HasSuffix(e.Name(), ".zip") {
			zips = append(zips, item{filepath.Join(dir, e.Name()), i.ModTime()})
		}
	}
	for len(zips) > keep {
		oldest := 0
		for i := range zips {
			if zips[i].mod.Before(zips[oldest].mod) {
				oldest = i
			}
		}
		_ = os.Remove(zips[oldest].path)
		zips = append(zips[:oldest], zips[oldest+1:]...)
	}
}

func zipFiles(name string, files []string) error {
	out, err := os.OpenFile(name, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	z := zip.NewWriter(out)
	add := func(f string) error {
		in, err := os.Open(f)
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		if err != nil {
			return err
		}
		defer in.Close()
		w, err := z.Create(filepath.Base(f))
		if err != nil {
			return err
		}
		_, err = io.Copy(w, in)
		return err
	}
	for _, f := range files {
		if err = add(f); err != nil {
			break
		}
	}
	if cerr := z.Close(); err == nil {
		err = cerr
	}
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	return err
}
