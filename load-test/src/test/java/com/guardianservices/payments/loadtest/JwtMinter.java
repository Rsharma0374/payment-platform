package com.guardianservices.payments.loadtest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Signs RS256 access tokens the way UAM does, with a private key whose public half the services trust through
 * {@code PAYMENTS_JWKS_URI}. The key is read from a PKCS#8 PEM file given by the caller; nothing is stored in the repo.
 */
final class JwtMinter {

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private final PrivateKey key;
    private final String kid;
    private final String issuer;

    JwtMinter(Path pem, String kid, String issuer) throws Exception {
        String body = Files.readAllLines(pem).stream().filter(l -> !l.startsWith("-----")).collect(Collectors.joining());
        this.key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(body)));
        this.kid = kid;
        this.issuer = issuer;
    }

    String mint(String subject, List<String> roles, long validForSeconds) throws Exception {
        long now = Instant.now().getEpochSecond();
        String header = json("{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"" + kid + "\"}");
        String roleJson = roles.stream().map(r -> "\"" + r + "\"").collect(Collectors.joining(","));
        String claims = json("{\"sub\":\"" + subject + "\",\"iss\":\"" + issuer + "\",\"product\":\"payments\",\"roles\":["
                + roleJson + "],\"iat\":" + now + ",\"exp\":" + (now + validForSeconds) + "}");
        String signingInput = header + "." + claims;
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(key);
        signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        return signingInput + "." + B64.encodeToString(signature.sign());
    }

    private static String json(String s) {
        return B64.encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }
}
