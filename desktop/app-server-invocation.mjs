const valueOptions = new Set([
  "-c", "--config", "--enable", "--disable", "--startup-client-info", "--cloud-skills-snapshot",
  "--code-mode-host", "--ws-auth", "--ws-token-file", "--ws-token-sha256",
  "--ws-shared-secret-file", "--ws-issuer", "--ws-audience", "--ws-max-clock-skew-seconds", "--sock",
]);
const controlOptions = new Set(["-h", "--help", "-V", "--version", "--print-startup-config"]);

// Daemon maintenance and generators are CLI commands, not a newline-delimited RPC connection.
export function isAppServerRpc(args) {
  const server = args.indexOf("app-server");
  if (server < 0) return false;
  for (let index = server + 1; index < args.length; index += 1) {
    const argument = args[index];
    if (controlOptions.has(argument)) return false;
    if (argument === "--listen") {
      if (args[++index] !== "stdio://") return false;
    } else if (argument.startsWith("--listen=")) {
      if (argument !== "--listen=stdio://") return false;
    } else if (argument === "--mcp-launch-cwd" || argument === "--plugin-mcp-launch-cwd") {
      if (index + 3 >= args.length) return false;
      index += 3;
    } else if (valueOptions.has(argument)) {
      index += 1;
    } else if (argument !== "proxy" && !argument.startsWith("-")) {
      return false;
    }
  }
  return true;
}
