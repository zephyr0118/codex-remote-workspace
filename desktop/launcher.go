package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
)

func main() {
	launcher, err := os.Executable()
	if err != nil {
		fmt.Fprintln(os.Stderr, "Codex Remote bridge cannot resolve its installation directory.")
		os.Exit(1)
	}
	directory := filepath.Dir(launcher)
	var runtime struct {
		NodePath string `json:"nodePath"`
	}
	if bytes, readErr := os.ReadFile(filepath.Join(directory, "runtime.json")); readErr == nil {
		_ = json.Unmarshal(bytes, &runtime)
	}
	if !filepath.IsAbs(runtime.NodePath) {
		runtime.NodePath, _ = exec.LookPath("node.exe")
	}
	if runtime.NodePath == "" {
		fmt.Fprintln(os.Stderr, "Codex Remote bridge requires Node.js 22 or later.")
		os.Exit(1)
	}
	arguments := append([]string{filepath.Join(directory, "bridge.mjs")}, os.Args[1:]...)
	command := exec.Command(runtime.NodePath, arguments...)
	command.Stdin = os.Stdin
	command.Stdout = os.Stdout
	command.Stderr = os.Stderr
	command.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	if err := command.Run(); err != nil {
		var exit *exec.ExitError
		if errors.As(err, &exit) {
			os.Exit(exit.ExitCode())
		}
		fmt.Fprintln(os.Stderr, "Codex Remote bridge cannot start its Node.js runtime.")
		os.Exit(1)
	}
}
