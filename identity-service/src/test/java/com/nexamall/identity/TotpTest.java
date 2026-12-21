package com.nexamall.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class TotpTest {
    @Test
    void rfc6238Sha1SixDigitSuffixAndWindow() {
        var seed="12345678901234567890".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        assertEquals("287082",Totp.at(seed,1));
        assertEquals("081804",Totp.at(seed,1111111109L/30));
        assertEquals(1,Totp.match(seed,"287082",-1,Instant.ofEpochSecond(60)));
        assertEquals(-1,Totp.match(seed,"287082",1,Instant.ofEpochSecond(59)));
        assertEquals(-1,Totp.match(seed,"287082",-1,Instant.ofEpochSecond(90)));
    }
}
