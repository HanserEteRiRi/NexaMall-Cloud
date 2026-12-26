package com.nexamall.access;

import java.util.Locale;
import java.util.regex.Pattern;

public record MailAddress(String delivery, String key) {
    private static final Pattern LOCAL = Pattern.compile("[A-Za-z0-9!#$%&'*+/=?^_`{|}~.-]{1,64}");
    private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?");

    public static MailAddress parse(String input) {
        String address = input.strip();
        int at = address.indexOf('@');
        if (at < 1 || address.length() > 254) throw new IllegalArgumentException();
        String local = address.substring(0, at);
        String[] labels = address.substring(at + 1).split("\\.", -1);
        if (!LOCAL.matcher(local).matches() || local.startsWith(".") || local.endsWith(".")
                || local.contains("..") || labels.length < 2) throw new IllegalArgumentException();
        for (String label : labels) {
            if (!LABEL.matcher(label).matches()) throw new IllegalArgumentException();
        }
        return new MailAddress(address, address.toLowerCase(Locale.ROOT));
    }

    @Override
    public String toString() {
        return "[email]";
    }
}
