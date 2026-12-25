package main

import (
	"strings"
	"testing"
)

func TestSaveKeepsEverythingElse(t *testing.T) {
	old := "# my notes\r\nbambu.currency-symbol=EUR\r\nbambu.printers.printer1.ip=192.168.1.5\r\nbambu.printers.printer1.timelapse=false\r\nbambu.printers.printer2.ip=192.168.1.6\r\nbambu.printers.printer2.tasmota=http://192.168.1.7\r\n"
	s := Settings{Password: `a=b#c"d`, Printers: []Printer{{ID: "printer1", Name: "Zoë's X1C", Model: "x1c", IP: "10.0.0.2", Serial: "00M00A000000001", Code: "12345678"}}}
	out := s.applyTo(old)
	for _, want := range []string{"# my notes\r\n", "bambu.currency-symbol=EUR\r\n", "printer1.timelapse=false\r\n", "printer1.ip=10.0.0.2\r\n", `name=Zo\u00eb's X1C`} {
		if !strings.Contains(out, want) {
			t.Errorf("missing %q in\n%s", want, out)
		}
	}
	if strings.Contains(out, "printer2") {
		t.Error("the removed printer is still there")
	}
	back := parseSettings(out)
	if back.Password != s.Password || len(back.Printers) != 1 || back.Printers[0].Name != "Zoë's X1C" || !back.Printers[0].Live {
		t.Errorf("read back as %+v", back)
	}
	if again := back.applyTo(out); again != out {
		t.Errorf("saving twice changed the file:\n%s", again)
	}
}

// A password typed into the file by hand can hold what the setup page refuses.
func TestSaveKeepsAHandWrittenPassword(t *testing.T) {
	line := `bambu.users.admin.password=back\\slash$2a`
	s := parseSettings(line + "\n")
	if s.Password != `back\slash$2a` {
		t.Fatalf("read as %q", s.Password)
	}
	if out := s.applyTo(line + "\n"); !strings.Contains(out, line+"\n") {
		t.Errorf("the password was changed:\n%s", out)
	}
}

func TestFirstSave(t *testing.T) {
	out := Settings{Password: "secret1", Printers: []Printer{{ID: "printer1", Name: "P1S", Model: "p1s"}}}.applyTo("")
	if !strings.Contains(out, "use-bouncy-castle=true\n") || !strings.Contains(out, "live-view=false\n") {
		t.Error(out)
	}
}

func TestPasswordRules(t *testing.T) {
	for _, bad := range []string{"short", "has space", `back\slash`, "dollar$sign", "naïveté"} {
		if validatePassword(bad) == nil {
			t.Errorf("%q was accepted", bad)
		}
	}
}

func TestOddIDsAreIgnored(t *testing.T) {
	s := parseSettings("bambu.printers.a b: x.ip=1.2.3.4\nbambu.printers.ok-1.ip = 1.2.3.4\nbambu.printers.ok-1.enabled=false\nbambu.printers.ok-1.stream.live-view=true\n")
	if len(s.Printers) != 1 || s.Printers[0].IP != "1.2.3.4" || s.Printers[0].Live {
		t.Errorf("%+v", s)
	}
}

// The app stores passwords as bcrypt hashes. The setup page has to write one back exactly as it was.
func TestHashedPasswordSurvives(t *testing.T) {
	const hash = "$2a$12$abcdefghijklmnopqrstuuVpZQ0bN1xJ5s8c7y6t5r4e3w2q1a0ZO"
	env := "bambu.users.admin.password=" + hash + "\nbambu.users.admin.role=admin\n"
	if got := parseSettings(parseSettings(env).applyTo(env)).Password; got != hash {
		t.Fatalf("got %q", got)
	}
}

func TestInstallDefaults(t *testing.T) {
	const etsy, ebay = "bambu.etsy.paste-sign-in=true", "bambu.ebay.paste-sign-in=true"
	if out := (Settings{Password: "secret1"}).applyTo(""); !strings.Contains(out, etsy+"\n") || !strings.Contains(out, ebay+"\n") {
		t.Errorf("a new install misses them:\n%s", out)
	}
	old := "a=1\r\nbambu.etsy.paste-sign-in=false"
	want := old + "\r\n" + ebay + "\r\n"
	if got := withInstallDefaults(old); got != want {
		t.Errorf("got %q", got)
	}
	if again := withInstallDefaults(want); again != want {
		t.Errorf("adding twice changed it: %q", again)
	}
}
