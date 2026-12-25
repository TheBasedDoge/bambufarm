package main

import (
	"context"
	"crypto/tls"
	"io"
	"net"
	"time"
)

type checkResult struct {
	OK      bool   `json:"ok"`
	Message string `json:"message"`
	Serial  string `json:"serial,omitempty"`
}

// checkPrinter signs in to the printer the way the farm app will, without asking it to do anything.
func checkPrinter(ctx context.Context, p Printer) checkResult {
	d := tls.Dialer{NetDialer: &net.Dialer{Timeout: 5 * time.Second},
		Config: &tls.Config{InsecureSkipVerify: true, MinVersion: tls.VersionTLS12}} // printers sign their own certificates
	c, err := d.DialContext(ctx, "tcp", net.JoinHostPort(p.IP, "8883"))
	if err != nil {
		return checkResult{Message: "No answer from " + p.IP + ". Check that the printer is on, that it and this PC are on the same network, and that the address matches the one on the printer's screen."}
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(8 * time.Second))

	// The name on the printer's certificate is its serial number.
	serial := ""
	if certs := c.(*tls.Conn).ConnectionState().PeerCertificates; len(certs) > 0 && serialRe.MatchString(certs[0].Subject.CommonName) {
		serial = certs[0].Subject.CommonName
	}
	if _, err := c.Write(mqttConnect("bambufarm-setup", "bblp", p.Code)); err != nil {
		return checkResult{Message: "The printer closed the connection. Try again in a minute."}
	}
	ack := make([]byte, 4)
	if _, err := io.ReadFull(c, ack); err != nil || ack[0] != 0x20 {
		return checkResult{Message: "The printer closed the connection. The access code is probably wrong: it changes when LAN Only mode is switched or the code is refreshed."}
	}
	switch {
	case ack[3] == 4 || ack[3] == 5:
		return checkResult{Message: "The printer refused the access code. Check it on the printer's screen."}
	case ack[3] != 0:
		return checkResult{Message: "The printer is busy with other connections. Close Bambu Studio and try again."}
	}
	_, _ = c.Write([]byte{0xE0, 0}) // a polite goodbye
	res := checkResult{OK: true, Serial: serial, Message: "Connected."}
	switch {
	case serial == "" && p.Serial == "":
		res.OK, res.Message = false, "Connected, but the serial number could not be read. Type it in from the printer's screen."
	case serial != "" && p.Serial != "" && serial != p.Serial:
		res.Message = "Connected. The serial number was corrected to the one this printer reports."
	}
	if res.OK && p.rtsps() {
		if _, err := cameraFingerprint(p.IP); err != nil {
			res.Message += " The camera did not answer: switch on LAN Only Liveview on the printer to see it."
		}
	}
	if res.OK {
		res.Message += " This test can't see whether Developer Mode is on. If the printer refuses to start prints, switch it on (step 3 at the top)."
	}
	return res
}

// mqttConnect builds an MQTT 3.1.1 sign-in packet. All three values are short.
func mqttConnect(client, user, pass string) []byte {
	str := func(s string) []byte { return append([]byte{byte(len(s) >> 8), byte(len(s))}, s...) }
	body := append(str("MQTT"), 4, 0xC2, 0, 30)
	for _, s := range []string{client, user, pass} {
		body = append(body, str(s)...)
	}
	return append([]byte{0x10, byte(len(body))}, body...) // under 128 bytes, so one length byte is enough
}
