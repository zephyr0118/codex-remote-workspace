package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"

	"github.com/skip2/go-qrcode"
)

func createQR(profile, image string) error {
	data, err := os.ReadFile(profile)
	if err != nil {
		return err
	}
	if len(data) > 2048 || !json.Valid(data) {
		return errors.New("invalid pairing file")
	}
	var fields map[string]any
	if err := json.Unmarshal(data, &fields); err != nil {
		return err
	}
	for _, key := range []string{"url", "token", "key"} {
		if value, ok := fields[key].(string); !ok || value == "" {
			return errors.New("missing pairing field")
		}
	}
	compact, err := json.Marshal(fields)
	if err != nil {
		return err
	}
	png, err := qrcode.Encode("codex-remote-pairing:"+string(compact), qrcode.Medium, -6)
	if err != nil {
		return err
	}
	return os.WriteFile(image, png, 0600)
}

func main() {
	if len(os.Args) != 3 {
		fmt.Fprintln(os.Stderr, "Expected the local pairing and output file paths.")
		os.Exit(2)
	}
	if err := createQR(os.Args[1], os.Args[2]); err != nil {
		fmt.Fprintln(os.Stderr, "Could not generate the local pairing image.")
		os.Exit(1)
	}
}
