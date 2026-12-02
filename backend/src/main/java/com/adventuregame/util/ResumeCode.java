package com.adventuregame.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Resume codes look like K7Q2M9XD: 8 random characters (about a trillion possibilities).
 * The alphabet leaves out I, L, O and U so a code is easy to read out and type.
 */
public final class ResumeCode {
    private ResumeCode() { }

    private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final int LENGTH = 8;
    private static final SecureRandom RANDOM = new SecureRandom();

    public static String generate() {
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < LENGTH; i++) {
            code.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return code.toString();
    }

    /** Ignores case, spaces and dashes, and reads O as 0 and I or L as 1. Null when it cannot be a code. */
    public static String normalize(String input) {
        if (input == null) return null;
        StringBuilder clean = new StringBuilder();
        for (char character : input.toUpperCase().toCharArray()) {
            if (character == '-' || Character.isWhitespace(character)) continue;
            if (character == 'O') character = '0';
            if (character == 'I' || character == 'L') character = '1';
            if (ALPHABET.indexOf(character) < 0) return null;
            clean.append(character);
        }
        return clean.length() == LENGTH ? clean.toString() : null;
    }

    /** Only this hash is stored, so a leaked database does not reveal usable codes. */
    public static String hash(String normalizedCode) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(normalizedCode.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
