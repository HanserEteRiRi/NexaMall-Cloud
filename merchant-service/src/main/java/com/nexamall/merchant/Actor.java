package com.nexamall.merchant;

import java.util.UUID;

record Actor(String domain,UUID subject,UUID request,String verifiedRecipient) {
    Actor(String domain,UUID subject,UUID request) {
        this(domain,subject,request,null);
    }

    String id() {
        return subject.toString();
    }

    @Override public String toString() { return "[actor]"; }
}
