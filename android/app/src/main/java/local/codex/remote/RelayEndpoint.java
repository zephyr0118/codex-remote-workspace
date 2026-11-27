package local.codex.remote;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

record RelayEndpoint(URI uri, Mode mode) {
    enum Mode { TLS, LAN, DEBUG_PREVIEW }

    static final String CLEARTEXT_ROUTE = "codex-lan.invalid";

    static RelayEndpoint parse(String address, boolean allowDebugPreview, boolean requireLanAuth) {
        try {
            String input = address.trim();
            URI parsed = URI.create(input.contains("://") ? input : "wss://" + input);
            String host = parsed.getHost();
            int port = parsed.getPort();
            if (host == null || parsed.getRawUserInfo() != null || parsed.getRawQuery() != null
                || parsed.getRawFragment() != null || port == 0 || port > 65_535
                || parsed.getRawAuthority().endsWith(":")) {
                throw new IllegalArgumentException();
            }
            String scheme = parsed.getScheme().toLowerCase(Locale.ROOT);
            Mode mode = switch (scheme) {
                case "https", "wss" -> Mode.TLS;
                case "http", "ws" -> {
                    if (allowDebugPreview && !requireLanAuth && isDebugHost(host)) yield Mode.DEBUG_PREVIEW;
                    if (!isLanHost(host)) throw new IllegalArgumentException();
                    yield Mode.LAN;
                }
                default -> throw new IllegalArgumentException();
            };
            if (requireLanAuth && mode != Mode.LAN) throw new IllegalArgumentException();

            String path = parsed.getRawPath();
            if (path.endsWith("/v1/desktop")) path = path.substring(0, path.length() - 7) + "phone";
            if (!path.endsWith("/v1/phone")) path = path.replaceFirst("/+$", "") + "/v1/phone";
            String socketScheme = mode == Mode.TLS ? "wss" : "ws";
            return new RelayEndpoint(URI.create(socketScheme + "://" + parsed.getRawAuthority() + path), mode);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("请输入有效的 HTTPS、WSS 或局域网 WS 中转地址。", invalid);
        }
    }

    String socketUrl() {
        if (mode == Mode.TLS) return uri.toString();
        // Android's cleartext allowlist names hosts and cannot express IP ranges.
        // The dedicated DNS resolver binds this reserved origin to validated LAN addresses.
        int port = uri.getPort();
        return "ws://" + CLEARTEXT_ROUTE + (port == -1 ? "" : ":" + port) + uri.getRawPath();
    }

    List<InetAddress> approvedAddresses(List<InetAddress> resolved) throws UnknownHostException {
        List<InetAddress> privateAddresses = new ArrayList<>();
        boolean previewLoopback = mode == Mode.DEBUG_PREVIEW && !uri.getHost().equals("10.0.2.2");
        for (InetAddress address : resolved) {
            if ((previewLoopback && address.isLoopbackAddress())
                || (!previewLoopback && isPrivateIpv4(address.getAddress()))) {
                privateAddresses.add(address);
            }
        }
        if (privateAddresses.isEmpty()) throw new UnknownHostException("中转地址未解析到允许的局域网地址。");
        return privateAddresses;
    }

    private static boolean isDebugHost(String host) {
        return host.equals("127.0.0.1") || host.equalsIgnoreCase("localhost")
            || host.equals("10.0.2.2") || host.equals("[::1]");
    }

    private static boolean isLanHost(String host) {
        if (host.toLowerCase(Locale.ROOT).endsWith(".local")) return true;
        String[] octets = host.split("\\.", -1);
        if (octets.length != 4) return false;
        byte[] address = new byte[4];
        for (int index = 0; index < octets.length; index++) {
            String octet = octets[index];
            if (!octet.matches("0|[1-9][0-9]{0,2}")) return false;
            int value = Integer.parseInt(octet);
            if (value > 255) return false;
            address[index] = (byte) value;
        }
        return isPrivateIpv4(address);
    }

    private static boolean isPrivateIpv4(byte[] address) {
        if (address.length != 4) return false;
        int first = Byte.toUnsignedInt(address[0]);
        int second = Byte.toUnsignedInt(address[1]);
        return first == 10
            || first == 172 && second >= 16 && second <= 31
            || first == 192 && second == 168
            || first == 100 && second >= 64 && second <= 127;
    }
}
