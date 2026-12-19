package main

import (
	"crypto/rand"
	"flag"
	"fmt"
	"log"
	"os"
	"time"

	"go.bug.st/serial"
)

func main() {
	port := flag.String("port", "", "COM3 or /dev/ttyACM0")
	inbox := flag.String("in", "Received", "destination directory")
	share := flag.String("share", "", "folder available for download (optional)")
	flag.Parse()
	if *port == "" && flag.NArg() > 0 {
		*port = flag.Arg(0)
	}
	if flag.NArg() > 1 {
		*inbox = flag.Arg(1)
	}
	if *port == "" {
		controlPanel(*inbox, *share)
		return
	}
	s, e := newService(*inbox, *share)
	if e != nil {
		log.Fatal(e)
	}
	connect(*port, s)
}
func newService(inbox, share string) (*service, error) {
	if e := os.MkdirAll(inbox, 0700); e != nil {
		return nil, e
	}
	s := &service{inbox: inbox, key: rand.Text()[:10]}
	if share != "" {
		root, e := os.OpenRoot(share)
		if e != nil {
			return nil, e
		}
		s.share = root
	}
	return s, nil
}
func connect(port string, s *service) {
	fmt.Printf("DPass Hub | BLE + WiFi | %s\nReceive: %s\nPhone key: %s\n", port, s.inbox, s.key)
	for {
		p, e := serial.Open(port, &serial.Mode{BaudRate: 115200})
		if e == nil {
			e = p.SetReadTimeout(350 * time.Millisecond)
			if e == nil {
				log.Print("Connected")
				e = run(p, s)
			}
			p.Close()
		}
		log.Printf("%v; reconnecting...", e)
		time.Sleep(2 * time.Second)
	}
}
