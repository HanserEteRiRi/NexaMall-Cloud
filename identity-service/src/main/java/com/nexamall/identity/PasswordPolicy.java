package com.nexamall.identity;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;

final class PasswordPolicy {
    private static final String PREFIX = "{pbkdf2-sha256-600000}";
    private static final PasswordEncoder ENCODER = new Pbkdf2PasswordEncoder("", 16, 600_000,
            Pbkdf2PasswordEncoder.SecretKeyFactoryAlgorithm.PBKDF2WithHmacSHA256);

    private PasswordPolicy() {}

    static boolean accepts(String password) {
        int length = password.codePointCount(0, password.length());
        return length >= 15 && length <= 128 && !password.isBlank() && password.indexOf(0) < 0;
    }

    static String encode(String password) {
        if (!accepts(password)) throw new IllegalArgumentException();
        return PREFIX + ENCODER.encode(password);
    }

    static boolean matches(String password, String encoded) {
        return encoded != null && encoded.startsWith(PREFIX)
                && ENCODER.matches(password, encoded.substring(PREFIX.length()));
    }
}
