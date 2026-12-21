package com.nexamall.identity;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Test;

class EmailTest {
    @Test
    void aliasesAreDistinctAndMalformedInputsAreRejected() {
        var plain = Email.parse("test@example.invalid").key();
        assertNotEquals(plain, Email.parse("te.st@example.invalid").key());
        assertNotEquals(plain, Email.parse("test+a@example.invalid").key());
        for (String invalid : List.of("", "x@x", "ab@@ex.invalid", "ab..c@ex.invalid", "a@ex.δ", "a@.invalid",
                "bad name@ex.invalid", "a@-ex.invalid", "a@ex.invalid.", "x".repeat(65) + "@ex.invalid")) {
            assertThrows(IllegalArgumentException.class, () -> Email.parse(invalid));
        }
    }
}
