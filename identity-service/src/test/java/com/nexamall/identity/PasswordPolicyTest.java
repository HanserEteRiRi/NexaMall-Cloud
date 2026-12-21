package com.nexamall.identity;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class PasswordPolicyTest {
    @Test
    void adaptiveEncodingUsesIndependentSalts() {
        String raw = "实验 " + UUID.randomUUID();
        String first = PasswordPolicy.encode(raw);
        assertTrue(PasswordPolicy.matches(raw, first));
        assertFalse(PasswordPolicy.matches(raw, null));
        assertFalse(PasswordPolicy.accepts("short"));
        assertFalse(PasswordPolicy.accepts(" ".repeat(40)));
        assertFalse(PasswordPolicy.accepts("a".repeat(129)));
        long[] elapsed = new long[5];
        for (int i = 0; i < elapsed.length; i++) {
            long start = System.nanoTime();
            String encoded = PasswordPolicy.encode(raw);
            elapsed[i] = (System.nanoTime() - start) / 1_000_000;
            assertFalse(first.equals(encoded) || encoded.contains(raw));
        }
        System.out.println("M7-A.4 PBKDF2 iterations=600000 encode_ms=" + Arrays.toString(elapsed));
    }
}
