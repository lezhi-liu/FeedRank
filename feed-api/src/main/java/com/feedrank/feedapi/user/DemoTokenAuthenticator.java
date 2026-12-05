package com.feedrank.feedapi.user;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Resolves the caller from {@code Authorization: Bearer <demo token>} (design doc §4: identity is
 * server-side; a user id in the request is never trusted). Only the token's sha256 is stored, so the
 * lookup hashes the presented token. Tokens are 256-bit random values, so an unsalted hash is enough.
 */
@Component
public class DemoTokenAuthenticator {

    /** "dt_" + 32 random bytes in unpadded base64url; same format as offline/create_demo_users.py. */
    private static final Pattern TOKEN = Pattern.compile("dt_[A-Za-z0-9_-]{43}");
    private static final String BEARER = "Bearer ";

    private final UserRepository userRepository;

    public DemoTokenAuthenticator(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    /** Returns the caller's user id, or throws {@link UnauthenticatedException}. One SQL statement. */
    @Transactional(readOnly = true)
    public long authenticate(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isEmpty()) {
            throw new UnauthenticatedException("missing Authorization: Bearer <demo token>");
        }
        if (!authorizationHeader.startsWith(BEARER)
                || !TOKEN.matcher(authorizationHeader.substring(BEARER.length())).matches()) {
            throw new UnauthenticatedException("malformed demo token");
        }
        String token = authorizationHeader.substring(BEARER.length());
        return userRepository.findByDemoTokenSha256(sha256Hex(token))
                .map(User::getUserId)
                .orElseThrow(() -> new UnauthenticatedException("unknown demo token"));
    }

    static String sha256Hex(String s) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
