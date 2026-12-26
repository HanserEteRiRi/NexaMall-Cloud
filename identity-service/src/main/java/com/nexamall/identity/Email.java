package com.nexamall.identity;

import com.nexamall.access.MailAddress;

record Email(String delivery,String key) {
    static Email parse(String input) {
        var address = MailAddress.parse(input);
        return new Email(address.delivery(),address.key());
    }

    @Override public String toString() { return "[email]"; }
}
