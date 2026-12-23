// Command awghelper is Trames' AmneziaWG helper (shipped as libawg.so).
//
// It runs the unmodified amneziawg-go device on a userspace network stack
// (gVisor netstack) and exposes it to the app as a local SOCKS5 proxy, the
// same way the Xray and Hysteria cores do. It also generates WireGuard keys
// and scans WARP endpoints by completing real handshakes.
//
//	libawg.so run  -c config.json   tunnel + SOCKS5 (prints "READY" when usable)
//	libawg.so scan -c scan.json     handshake probe, one JSON line per target
//	libawg.so genkey                {"private_key":"…","public_key":"…"}
//	libawg.so version
package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"os"
)

const helperVersion = "1.0.0"

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: awghelper run|scan|genkey|version [-c config.json]")
		os.Exit(2)
	}
	var err error
	switch os.Args[1] {
	case "run":
		err = cmdRun(os.Args[2:])
	case "scan":
		err = cmdScan(os.Args[2:])
	case "genkey":
		err = cmdGenkey()
	case "version":
		fmt.Printf("awghelper %s (amneziawg-go v3)\n", helperVersion)
	default:
		err = fmt.Errorf("unknown command %q", os.Args[1])
	}
	if err != nil {
		fmt.Printf("ERROR %s\n", err)
		os.Exit(1)
	}
}

func configPath(args []string, name string) (string, error) {
	fs := flag.NewFlagSet(name, flag.ContinueOnError)
	path := fs.String("c", "", "config file (JSON)")
	if err := fs.Parse(args); err != nil {
		return "", err
	}
	if *path == "" {
		return "", fmt.Errorf("-c is required")
	}
	return *path, nil
}

func readJSON(path string, v any) error {
	data, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	if err := json.Unmarshal(data, v); err != nil {
		return fmt.Errorf("bad config: %w", err)
	}
	return nil
}

func cmdGenkey() error {
	priv, pub, err := generateKeyPair()
	if err != nil {
		return err
	}
	out, _ := json.Marshal(map[string]string{"private_key": priv, "public_key": pub})
	fmt.Println(string(out))
	return nil
}
