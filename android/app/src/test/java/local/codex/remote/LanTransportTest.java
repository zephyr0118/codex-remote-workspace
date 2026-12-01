package local.codex.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

import org.junit.Test;

public final class LanTransportTest {
    @Test public void sameRelayOriginDoesNotMergeIndependentDesktopProfiles() throws Exception {
        String address = "wss://relay.example.test";
        String keyA = java.util.Base64.getEncoder().encodeToString(new byte[32]);
        byte[] independent = new byte[32];
        java.util.Arrays.fill(independent, (byte) 0x5a);
        String keyB = java.util.Base64.getEncoder().encodeToString(independent);
        var first = new ConnectionConfig(address, "a".repeat(32), keyA, false, "", "Desktop A");
        var second = new ConnectionConfig(address, "b".repeat(32), keyB, false, "", "Desktop B");
        assertEquals(first.endpoint(), second.endpoint());
        assertEquals(false, first.samePairing(second));
        var restored = ConnectionConfig.decodeProfiles(ConnectionConfig.encodeProfiles(
            new ConnectionConfig.Profiles(first.id(), List.of(first, second))));
        assertEquals(2, restored.entries().size());
        assertEquals(first.id(), restored.active().id());
        assertEquals(second.id(), restored.entries().get(1).id());
        assertEquals(false, restored.entries().get(0).samePairing(restored.entries().get(1)));
    }

    @Test public void defaultNetworkChangesValidateOrReplaceThePreviousConnection() {
        assertEquals(RemoteLink.NetworkAction.PROBE, RemoteLink.networkAction(RemoteLink.State.ONLINE, true, true));
        assertEquals(RemoteLink.NetworkAction.RECONNECT, RemoteLink.networkAction(RemoteLink.State.ONLINE, true, false));
        assertEquals(RemoteLink.NetworkAction.NONE, RemoteLink.networkAction(RemoteLink.State.ONLINE, false, true));
        assertEquals(RemoteLink.NetworkAction.NONE, RemoteLink.networkAction(RemoteLink.State.CONNECTING, false, true));
        assertEquals(RemoteLink.NetworkAction.RECONNECT, RemoteLink.networkAction(RemoteLink.State.CONNECTING, true, true));
        assertEquals(RemoteLink.NetworkAction.RECONNECT, RemoteLink.networkAction(RemoteLink.State.RETRYING, true, true));
        assertEquals(RemoteLink.NetworkAction.RECONNECT, RemoteLink.networkAction(RemoteLink.State.NO_NETWORK, true, false));
        assertEquals(RemoteLink.NetworkAction.NONE, RemoteLink.networkAction(RemoteLink.State.REJECTED, true, true));
    }

    @Test public void aSingleMissedPublicProbeDoesNotDropInFlightOperations() {
        assertEquals(false, RemoteLink.reconnectAfterMissedProbes(false, false, 0));
        assertEquals(false, RemoteLink.reconnectAfterMissedProbes(false, false, 1));
        assertEquals(true, RemoteLink.reconnectAfterMissedProbes(false, false, 2));
        assertEquals(true, RemoteLink.reconnectAfterMissedProbes(true, false, 1));
        assertEquals(true, RemoteLink.reconnectAfterMissedProbes(false, true, 1));
    }

    @Test public void oldPairingAndNewProfilesRetainTheirOwnIdentityAndRoute() throws Exception {
        String token = "fixture-phone-token-for-test-only";
        String key = java.util.Base64.getEncoder().encodeToString(new byte[32]);
        ConnectionConfig old = ConnectionConfig.fromPairingText(Json.of(
            "url", "wss://desktop.example", "token", token, "key", key).toString());
        ConnectionConfig dual = ConnectionConfig.fromPairingText(Json.of("primaryUrl", "ws://192.168.2.7:8100",
            "fallbackUrl", "wss://fallback.example", "token", token, "key", key, "name", "Work PC", "lanMode", true).toString());
        var encoded = ConnectionConfig.encodeProfiles(new ConnectionConfig.Profiles(dual.id(), List.of(old, dual)));
        var reloaded = ConnectionConfig.decodeProfiles(encoded);
        assertEquals(2, reloaded.entries().size());
        assertEquals(dual.id(), reloaded.active().id());
        assertEquals("Work PC", reloaded.active().name());
        assertEquals("wss://fallback.example/v1/phone", reloaded.active().fallbackEndpoint());
        assertEquals("", reloaded.entries().get(0).fallbackEndpoint());
        assertThrows(IllegalArgumentException.class,
            () -> new ConnectionConfig("ws://192.168.2.7", token, key, true, "ws://10.0.0.2", "Wrong"));
    }

    @Test public void onlyRetryablePrimaryErrorsCanFailOverAndReturnPreservesPendingCalls() {
        assertEquals(1_800, RemoteLink.FAST_LAN_TIMEOUT_MS);
        assertEquals(true, RemoteLink.useBackupOnFailure(true, false, true));
        assertEquals(false, RemoteLink.useBackupOnFailure(true, false, false));
        assertEquals(false, RemoteLink.useBackupOnFailure(true, true, true));
        assertEquals(false, RemoteLink.canReturnToPrimary(true, true, true, 1));
        assertEquals(false, RemoteLink.canReturnToPrimary(true, false, true, 0));
        assertEquals(false, RemoteLink.canReturnToPrimary(true, true, false, 0));
        assertEquals(true, RemoteLink.canReturnToPrimary(true, true, true, 0));
    }

    @Test public void privateLanAddressesAndExistingTlsProfilesAreAccepted() {
        for (String host : List.of("10.0.0.1", "172.16.0.1", "172.31.255.254", "192.168.0.1",
            "100.64.0.1", "100.127.255.254", "relay.office.local", "Relay.LOCAL")) {
            RelayEndpoint endpoint = RelayEndpoint.parse("http://" + host + ":18765", false, false);
            assertEquals(RelayEndpoint.Mode.LAN, endpoint.mode());
            assertEquals("ws://" + host + ":18765/v1/phone", endpoint.uri().toString());
            assertEquals("ws://codex-lan.invalid:18765/v1/phone", endpoint.socketUrl());
        }
        RelayEndpoint tls = RelayEndpoint.parse("https://relay.example.com/prefix/v1/desktop", false, false);
        assertEquals(RelayEndpoint.Mode.TLS, tls.mode());
        assertEquals("wss://relay.example.com/prefix/v1/phone", tls.socketUrl());
    }

    @Test public void publicAndAmbiguousCleartextAddressesAreRejected() {
        for (String host : List.of("example.com", "8.8.8.8", "127.0.0.1", "[::1]", "localhost",
            "172.15.255.254", "172.32.0.1", "100.63.255.254", "100.128.0.1", "192.169.0.1",
            "192.168.001.1", "192.168.1", "192.168.1.1.", "relay.local.", "relay.local.example",
            "0xc0.0xa8.1.1", "3232235777", "192.168.1.1:0", "192.168.1.1:65536",
            "192.168.1.1?redirect=example.com", "relay.local@8.8.8.8", "%31%30.0.0.1")) {
            assertThrows(host, IllegalArgumentException.class, () -> RelayEndpoint.parse("ws://" + host, false, false));
        }
    }

    @Test public void debugLoopbackKeepsLegacyAuthAndExplicitLanProfilesUseTheChallenge() {
        for (String host : List.of("127.0.0.1", "localhost", "[::1]", "10.0.2.2")) {
            assertEquals(RelayEndpoint.Mode.DEBUG_PREVIEW,
                RelayEndpoint.parse("ws://" + host + ":8765", true, false).mode());
        }
        assertEquals(RelayEndpoint.Mode.LAN, RelayEndpoint.parse("ws://10.0.2.2:18765", true, true).mode());
        assertEquals(RelayEndpoint.Mode.LAN, RelayEndpoint.parse("ws://10.0.2.2:18765", false, false).mode());
        assertThrows(IllegalArgumentException.class, () -> RelayEndpoint.parse("ws://localhost", true, true));
        assertThrows(IllegalArgumentException.class, () -> RelayEndpoint.parse("wss://remote.example", false, true));
    }

    @Test public void privateNameRoutingUsesOnlyApprovedResolvedAddresses() throws Exception {
        RelayEndpoint lan = RelayEndpoint.parse("ws://relay.local", false, false);
        InetAddress privateAddress = InetAddress.getByName("192.168.1.8");
        InetAddress publicAddress = InetAddress.getByName("8.8.8.8");
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        assertEquals(List.of(privateAddress), lan.approvedAddresses(List.of(publicAddress, loopback, privateAddress)));
        assertThrows(UnknownHostException.class, () -> lan.approvedAddresses(List.of(publicAddress, loopback)));

        RelayEndpoint preview = RelayEndpoint.parse("ws://localhost", true, false);
        assertEquals(List.of(loopback), preview.approvedAddresses(List.of(privateAddress, loopback)));
    }

    @Test public void challengeProofMatchesTheSharedWireVectorAndValidatesTheNonce() throws Exception {
        String nonce = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8";
        String token = "fixture-phone-token-for-test-only";
        assertEquals("5df65c43ced53b5c26754a4bc1c3477d36ef821aa38de4ccbabd0ae7ad24aa28",
            LanChallenge.phoneProof(token, nonce));
        assertThrows(IllegalArgumentException.class, () -> LanChallenge.phoneProof(token, nonce + "="));
    }
}
