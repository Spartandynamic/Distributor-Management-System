package com.spartan.dms.security;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/*
 * Normal-aa BCrypt dhaan. Staff portal la irundhu vandha DP login password
 * "{portal}" + portal hash nu save aagum — portal hash = BCrypt(sha256(password))
 * (pazhaya rows BCrypt(password)). Appo DP staff portal la use panna adhe
 * password-oda DMS la login pannalaam. DMS la password maathunaa normal BCrypt aagidum.
 */
public class PortalCompatiblePasswordEncoder implements PasswordEncoder {

    public static final String PORTAL_PREFIX = "{portal}";

    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();

    @Override
    public String encode(CharSequence raw) {
        return bcrypt.encode(raw);
    }

    @Override
    public boolean matches(CharSequence raw, String stored) {
        if (raw == null || stored == null) return false;
        if (stored.startsWith(PORTAL_PREFIX)) {
            String h = stored.substring(PORTAL_PREFIX.length());
            if (!h.startsWith("$2")) return false;
            return bcrypt.matches(sha256(raw.toString()), h) || bcrypt.matches(raw, h);
        }
        return bcrypt.matches(raw, stored);
    }

    static String sha256(String s) {
        try {
            byte[] b = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder h = new StringBuilder();
            for (byte x : b) h.append(String.format("%02x", x));
            return h.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
