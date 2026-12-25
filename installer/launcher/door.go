package main

import (
	"fmt"
	"log"
	"net"
	"net/http"
	"sync"
	"time"
)

// door is the address people open. It can be moved between "this PC only" and "the whole network" while
// BambuFarm runs, so changing that setting needs no restart.
type door struct {
	srv  *http.Server
	port int

	mu  sync.Mutex
	l   net.Listener
	lan bool
}

func doorHost(lan bool) string {
	if lan {
		return "0.0.0.0"
	}
	return "127.0.0.1"
}

// openDoor takes the first free port from want on.
func openDoor(lan bool, want int) (*door, error) {
	l, err := listen(doorHost(lan), want)
	if err != nil {
		return nil, err
	}
	return &door{l: l, lan: lan, port: l.Addr().(*net.TCPAddr).Port}, nil
}

func (d *door) serve(srv *http.Server) {
	d.srv = srv
	go d.accept(d.l)
}

func (d *door) accept(l net.Listener) {
	err := d.srv.Serve(l)
	d.mu.Lock()
	current := d.l == l
	d.mu.Unlock()
	if current && err != http.ErrServerClosed {
		log.Printf("front server: %v", err)
	}
}

// open moves the door, on the same port. Pages that are open keep their connection, also the one asking for this.
func (d *door) open(lan bool) error {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.lan == lan {
		return nil
	}
	old := d.l
	d.l = nil
	old.Close()
	l, err := listenOn(doorHost(lan), d.port)
	if err == nil {
		d.lan = lan
	} else {
		var back error
		if l, back = listenOn(doorHost(d.lan), d.port); back != nil {
			return fmt.Errorf("%w; and going back: %v", err, back)
		}
	}
	d.l = l
	go d.accept(l)
	return err
}

// listenOn wants exactly this port, which Windows may need a moment to let go of.
func listenOn(host string, port int) (l net.Listener, err error) {
	for i := 0; i < 10; i++ {
		if l, err = net.Listen("tcp", fmt.Sprintf("%s:%d", host, port)); err == nil {
			return l, nil
		}
		time.Sleep(200 * time.Millisecond)
	}
	return nil, err
}
