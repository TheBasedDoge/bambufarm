package main

import (
	"fmt"
	"io"
	"net/http"
	"testing"
)

func TestDoorMovesOnTheSamePort(t *testing.T) {
	d, err := openDoor(false, 28484)
	if err != nil {
		t.Fatal(err)
	}
	var moveErr error
	d.serve(&http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/move" { // the way the setup page asks for it: over the door that is about to move
			moveErr = d.open(!d.lan)
		}
		_, _ = io.WriteString(w, "hello")
	})})
	defer d.srv.Close()
	get := func(path string) {
		t.Helper()
		resp, err := http.Get(fmt.Sprintf("http://127.0.0.1:%d%s", d.port, path))
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		if b, _ := io.ReadAll(resp.Body); string(b) != "hello" {
			t.Fatalf("%s: got %q", path, b)
		}
	}
	for _, want := range []bool{true, false, true} {
		get("/move")
		http.DefaultClient.CloseIdleConnections()
		get("/")
		if moveErr != nil || d.lan != want {
			t.Fatalf("lan %t, wanted %t: %v", d.lan, want, moveErr)
		}
	}
}
