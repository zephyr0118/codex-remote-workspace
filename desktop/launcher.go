package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"syscall"
)

func isUsableCodex(path string) bool {
	if path == "" || !filepath.IsAbs(path) {
		return false
	}
	if !strings.HasSuffix(strings.ToLower(path), ".exe") {
		return false
	}
	if strings.EqualFold(filepath.Base(path), "codex-remote-launcher.exe") {
		return false
	}
	info, err := os.Stat(path)
	return err == nil && !info.IsDir()
}

func resolveCachedCodex(directory string, followChain bool) string {
	var pairing struct {
		CodexPath     string `json:"codexPath"`
		ChainPrevious string `json:"chainPrevious"`
	}
	if bytes, err := os.ReadFile(filepath.Join(directory, "desktop-pairing.json")); err == nil {
		if json.Unmarshal(bytes, &pairing) == nil {
			if followChain && isUsableCodex(pairing.ChainPrevious) {
				return pairing.ChainPrevious
			}
			if isUsableCodex(pairing.CodexPath) {
				return pairing.CodexPath
			}
		}
	}
	if envPath := os.Getenv("CODEX_REMOTE_OFFICIAL_PATH"); isUsableCodex(envPath) {
		return envPath
	}
	var cached struct {
		Path string `json:"path"`
	}
	if bytes, err := os.ReadFile(filepath.Join(directory, "resolved-codex.json")); err == nil {
		if json.Unmarshal(bytes, &cached) == nil && isUsableCodex(cached.Path) {
			return cached.Path
		}
	}
	return ""
}

func runDirect(executable string, args []string) int {
	env := make([]string, 0, len(os.Environ())+1)
	for _, kv := range os.Environ() {
		if strings.HasPrefix(strings.ToUpper(kv), "CODEX_CLI_PATH=") {
			continue
		}
		env = append(env, kv)
	}
	env = append(env, "CODEX_APP_RUNTIME_CLI_PATH="+executable)
	command := exec.Command(executable, args...)
	command.Env = env
	command.Stdin = os.Stdin
	command.Stdout = os.Stdout
	command.Stderr = os.Stderr
	command.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	if err := command.Run(); err != nil {
		var exit *exec.ExitError
		if errors.As(err, &exit) {
			return exit.ExitCode()
		}
		return 1
	}
	return 0
}

// Match the Node wrapper so maintenance continues to work when the desktop bridge is enabled.
func isAppServerRPC(args []string) bool {
	server := slices.Index(args, "app-server")
	if server < 0 {
		return false
	}
	for i := server + 1; i < len(args); i++ {
		argument := args[i]
		switch argument {
		case "-h", "--help", "-V", "--version", "--print-startup-config":
			return false
		case "--listen":
			i++
			if i >= len(args) || args[i] != "stdio://" {
				return false
			}
		case "--mcp-launch-cwd", "--plugin-mcp-launch-cwd":
			// Desktop sends a triple for each MCP launch directory.
			if i+3 >= len(args) {
				return false
			}
			i += 3
		case "-c", "--config", "--enable", "--disable", "--startup-client-info",
			"--cloud-skills-snapshot", "--code-mode-host", "--ws-auth", "--ws-token-file",
			"--ws-token-sha256", "--ws-shared-secret-file", "--ws-issuer", "--ws-audience",
			"--ws-max-clock-skew-seconds", "--sock":
			i++
		default:
			if strings.HasPrefix(argument, "--listen=") {
				if argument != "--listen=stdio://" {
					return false
				}
			} else if argument != "proxy" && !strings.HasPrefix(argument, "-") {
				return false
			}
		}
	}
	return true
}

func main() {
	launcher, err := os.Executable()
	if err != nil {
		fmt.Fprintln(os.Stderr, "Codex Remote bridge cannot resolve its installation directory.")
		os.Exit(1)
	}
	directory := filepath.Dir(launcher)
	args := os.Args[1:]
	rpc := isAppServerRPC(args)
	sidecar := slices.Contains(args, "--sidecar")
	followChain := !sidecar && (rpc || !slices.Contains(args, "app-server"))

	// Product CLI and daemon maintenance bypass Node.js when the Codex executable is cached.
	if !rpc && !sidecar {
		if direct := resolveCachedCodex(directory, followChain); direct != "" {
			os.Exit(runDirect(direct, args))
		}
	}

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
		// Fail-open: never block the official Codex client if Node.js is unavailable.
		if direct := resolveCachedCodex(directory, followChain); direct != "" {
			fmt.Fprintln(os.Stderr, "Codex Remote bridge Node.js runtime missing; falling back directly to Codex.")
			os.Exit(runDirect(direct, args))
		}
		fmt.Fprintln(os.Stderr, "Codex Remote bridge requires Node.js 22 or later.")
		os.Exit(1)
	}
	arguments := append([]string{filepath.Join(directory, "bridge.mjs")}, args...)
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
		// Fail-open if Node.js could not even start.
		if direct := resolveCachedCodex(directory, followChain); direct != "" {
			fmt.Fprintln(os.Stderr, "Codex Remote bridge failed to start Node.js; falling back directly to Codex.")
			os.Exit(runDirect(direct, args))
		}
		fmt.Fprintln(os.Stderr, "Codex Remote bridge cannot start its Node.js runtime.")
		os.Exit(1)
	}
}
