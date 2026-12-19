package main

import (
	"flag"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"strings"
	"time"

	"go.bug.st/serial"
)

func cliArgs(args []string) []string {
	if len(args) == 0 || strings.HasPrefix(args[0], "-") {
		return args
	}
	flags := []string{"-port", args[0]}
	args = args[1:]
	if len(args) > 0 && !strings.HasPrefix(args[0], "-") {
		// Keep the old COM5 C:\Received form for explicit paths.
		option := "-password"
		if filepath.IsAbs(args[0]) || args[0] == "." {
			option = "-in"
		}
		flags = append(flags, option, args[0])
		args = args[1:]
	}
	return append(flags, args...)
}
func main() {
	port := flag.String("port", "", "COM3 or /dev/ttyACM0")
	inbox := flag.String("in", "Received", "destination directory")
	share := flag.String("share", "", "folder available for download (optional)")
	password := flag.String("password", "", "set and remember PC access password")
	flag.CommandLine.Parse(cliArgs(os.Args[1:]))
	if flag.NArg() == 1 && *port != "" && *password == "" {
		*password = flag.Arg(0)
	} else if flag.NArg() != 0 {
		log.Fatal("Usage: DPass COM5 [password] [-in directory] [-share directory]")
	}
	if *port == "" {
		if *password != "" {
			log.Fatal("Specify -port with -password")
		}
		controlPanel(*inbox, *share)
		return
	}
	s, e := newService(*inbox, *share, *password)
	if e != nil {
		log.Fatal(e)
	}
	connect(*port, s)
}
func newService(inbox, share, password string) (*service, error) {
	if e := os.MkdirAll(inbox, 0700); e != nil {
		return nil, e
	}
	s := &service{inbox: inbox}
	if share != "" {
		root, e := os.OpenRoot(share)
		if e != nil {
			return nil, e
		}
		s.share = root
	}
	path, err := passwordFile()
	if err == nil {
		s.key, err = configurePassword(path, password)
	}
	if err != nil {
		if s.share != nil {
			s.share.Close()
		}
		return nil, err
	}
	return s, nil
}
func connect(port string, s *service) {
	fmt.Printf("DPass Hub 0.1.1 | BLE + WiFi | %s\nReceive: %s\n", port, s.inbox)
	if len(s.key) == 0 {
		log.Print("No PC password: BLE and LocalSend only. Set -password to enable /pc/.")
	}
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
