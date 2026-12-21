package com.nexamall.identity;

import com.eatthepath.otp.TimeBasedOneTimePasswordGenerator;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
final class Totp {
    private static final SecureRandom RNG = new SecureRandom();
    private final SecretKey key;

    Totp(JdbcTemplate db) {
        String wrap = Objects.requireNonNull(System.getenv("IDENTITY_WRAP_KEY"));
        byte[] raw = Base64.getDecoder().decode(wrap);
        if (raw.length!=32) throw new IllegalArgumentException("Missing wrapping key");
        key = new SecretKeySpec(raw,"AES");
        byte[] fingerprint=Login.digest(wrap+"."+Objects.requireNonNull(System.getenv("IDENTITY_SIGNING_KEY")));
        db.update("INSERT INTO identity.key_binding VALUES(true,?) ON CONFLICT DO NOTHING",fingerprint);
        byte[] saved = db.queryForObject("SELECT fingerprint FROM identity.key_binding",byte[].class);
        if (saved==null || !MessageDigest.isEqual(fingerprint,saved))
            throw new IllegalStateException("Incompatible identity keys");
    }

    static byte[] seed() {
        byte[] seed = new byte[20];
        RNG.nextBytes(seed);
        return seed;
    }

    static String at(byte[] seed,long step) {
        try {
            var generator = new TimeBasedOneTimePasswordGenerator(Duration.ofSeconds(30),6);
            return generator.generateOneTimePasswordString(new SecretKeySpec(seed,"HmacSHA1"),
                    Instant.ofEpochSecond(step*30),Locale.ROOT);
        } catch (InvalidKeyException ex) {
            throw new IllegalStateException("Invalid factor");
        }
    }

    static long match(byte[] seed,String input,long last,Instant now) {
        long step = now.getEpochSecond()/30;
        for (long i=step+1;i>=step-1 && i>last;i--) {
            if (MessageDigest.isEqual(at(seed,i).getBytes(StandardCharsets.UTF_8),input.getBytes(StandardCharsets.UTF_8)))
                return i;
        }
        return -1;
    }

    byte[] protect(UUID account,byte[] seed) {
        byte[] iv = new byte[12];
        RNG.nextBytes(iv);
        byte[] ct = crypt(account,iv,seed,Cipher.ENCRYPT_MODE);
        return java.nio.ByteBuffer.allocate(iv.length+ct.length).put(iv).put(ct).array();
    }

    byte[] open(UUID account,byte[] protectedSeed) {
        return crypt(account,Arrays.copyOf(protectedSeed,12),Arrays.copyOfRange(protectedSeed,12,protectedSeed.length),
                Cipher.DECRYPT_MODE);
    }

    private byte[] crypt(UUID account,byte[] iv,byte[] input,int mode) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode,key,new GCMParameterSpec(128,iv));
            cipher.updateAAD(account.toString().getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(input);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Factor unavailable");
        }
    }
}
