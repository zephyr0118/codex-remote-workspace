package local.codex.remote;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class LanChallenge {
    private static final String ALGORITHM = "HmacSHA256";
    private static final Pattern NONCE = Pattern.compile("[A-Za-z0-9_-]{43}");

    private LanChallenge() {}

    static String phoneProof(String token, String nonce) throws GeneralSecurityException {
        if (!NONCE.matcher(nonce).matches()) throw new IllegalArgumentException("局域网配对质询格式无效。");
        byte[] verifier = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance(ALGORITHM);
        mac.init(new SecretKeySpec(verifier, ALGORITHM));
        byte[] proof = mac.doFinal(("codex-remote-lan-v1:phone:" + nonce).getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(64);
        for (byte octet : proof) {
            hex.append(Character.forDigit((octet & 0xff) >>> 4, 16));
            hex.append(Character.forDigit(octet & 0xf, 16));
        }
        return hex.toString();
    }
}
