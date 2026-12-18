package main

import "testing"

func TestAppServerInvocation(t *testing.T) {
	tests := []struct {
		name string
		args []string
		rpc  bool
	}{
		{"desktop MCP directories", []string{"app-server", "--analytics-default-enabled", "-c", "a=b", "--plugin-mcp-launch-cwd", "p", "m", "C:/one two", "--mcp-launch-cwd", "server", "C:/root", "C:/cwd"}, true},
		{"maintenance after MCP directories", []string{"app-server", "--analytics-default-enabled", "-c", "a=b", "--plugin-mcp-launch-cwd", "p", "m", "C:/one two", "--mcp-launch-cwd", "server", "C:/root", "C:/cwd", "daemon", "stop"}, false},
		{"regular desktop", []string{"app-server"}, true},
		{"stdio flag", []string{"app-server", "--listen", "stdio://"}, true},
		{"daemon proxy", []string{"app-server", "proxy", "--sock", "C:/temp/control.sock"}, true},
		{"remote code helper", []string{"app-server", "--code-mode-host", "ws://127.0.0.1:8999"}, true},
		{"cockpit daemon stop", []string{"app-server", "-c", "sandbox_mode=\"read-only\"", "daemon", "stop"}, false},
		{"daemon restart", []string{"app-server", "daemon", "restart"}, false},
		{"schema generator", []string{"app-server", "generate-json-schema", "--out", "C:/temp/schema"}, false},
		{"non-stdio transport", []string{"app-server", "--listen=unix://C:/temp/codex.sock"}, false},
		{"config probe", []string{"app-server", "--print-startup-config"}, false},
		{"subcommand help", []string{"app-server", "proxy", "--help"}, false},
		{"regular CLI command", []string{"--version"}, false},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			if got := isAppServerRPC(test.args); got != test.rpc {
				t.Errorf("isAppServerRPC(%q) = %t, want %t", test.args, got, test.rpc)
			}
		})
	}
}
