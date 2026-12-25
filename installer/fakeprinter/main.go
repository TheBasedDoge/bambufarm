// A stand-in X1C for tests: answers the printer's MQTT port with a self-signed certificate named after a
// serial number, accepts one access code, and sends a status report. It is not a real printer.
package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"flag"
	"fmt"
	"io"
	"log"
	"math/big"
	"net"
	"os"
	"strings"
	"sync"
	"time"
)

func readPacket(c net.Conn) (byte, []byte, error) {
	h := make([]byte, 1)
	if _, err := io.ReadFull(c, h); err != nil {
		return 0, nil, err
	}
	n, shift := 0, 0
	for {
		b := make([]byte, 1)
		if _, err := io.ReadFull(c, b); err != nil {
			return 0, nil, err
		}
		n |= int(b[0]&127) << shift
		if b[0] < 128 {
			break
		}
		shift += 7
	}
	body := make([]byte, n)
	_, err := io.ReadFull(c, body)
	return h[0], body, err
}

func publish(topic, msg string) []byte {
	body := append([]byte{byte(len(topic) >> 8), byte(len(topic))}, topic...)
	body = append(body, msg...)
	out := []byte{0x30}
	for n := len(body); ; {
		b := byte(n % 128)
		n /= 128
		if n > 0 {
			b |= 128
		}
		out = append(out, b)
		if n == 0 {
			break
		}
	}
	return append(out, body...)
}

func main() {
	serial := flag.String("serial", "00M00A000000001", "")
	code := flag.String("code", "12345678", "")
	addr := flag.String("addr", "127.0.0.1:8883", "")
	certOut := flag.String("cert", "", "also write cert and key here, for the camera stand-in")
	flag.Parse()
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	t := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: *serial}, NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(240 * time.Hour)}
	der, _ := x509.CreateCertificate(rand.Reader, t, t, &key.PublicKey, key)
	if *certOut != "" {
		kb, _ := x509.MarshalECPrivateKey(key)
		os.WriteFile(*certOut+".crt", pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}), 0o600)
		os.WriteFile(*certOut+".key", pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: kb}), 0o600)
	}
	l, err := tls.Listen("tcp", *addr, &tls.Config{Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: key}}})
	if err != nil {
		log.Fatal(err)
	}
	log.Print("fake X1C ready")
	for {
		c, err := l.Accept()
		if err != nil {
			continue
		}
		go serve(c, *serial, *code)
	}
}

func serve(c net.Conn, serial, code string) {
	defer c.Close()
	var mu sync.Mutex
	send := func(b []byte) bool { mu.Lock(); defer mu.Unlock(); _, err := c.Write(b); return err == nil }
	write := func(b []byte) { send(b) }
	for {
		t, body, err := readPacket(c)
		if err != nil {
			return
		}
		switch t >> 4 {
		case 1:
			if !strings.HasSuffix(string(body), code) {
				log.Print("wrong code")
				write([]byte{0x20, 2, 0, 5})
				return
			}
			log.Print("signed in")
			write([]byte{0x20, 2, 0, 0})
		case 8:
			log.Printf("subscribed %q", body[4:len(body)-1])
			write([]byte{0x90, 3, body[0], body[1], 0})
			go func() {
				for i := 0; ; i++ {
					if !send(publish("device/"+serial+"/report", fmt.Sprintf(`{"print":{"command":"push_status","msg":0,"sequence_id":"%d","gcode_state":"RUNNING","mc_percent":42,"mc_remaining_time":77,"layer_num":12,"total_layer_num":100,"nozzle_temper":219.5,"nozzle_target_temper":220,"bed_temper":54.9,"bed_target_temper":55,"chamber_temper":38,"gcode_file":"test_cube.gcode.3mf","subtask_name":"test_cube","wifi_signal":"-45dBm","print_type":"local"}}`, i))) {
						return
					}
					time.Sleep(5 * time.Second)
				}
			}()
		case 3:
			log.Printf("command %.200q", body)
		case 10:
			write([]byte{0xB0, 2, body[0], body[1]})
		case 14:
			return
		case 12:
			write([]byte{0xD0, 0})
		}
	}
}
