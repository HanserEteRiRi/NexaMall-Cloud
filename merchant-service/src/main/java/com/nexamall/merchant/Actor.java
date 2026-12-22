package com.nexamall.merchant;

import java.util.UUID;

record Actor(String domain, UUID subject, UUID request) {
    String id() {
        return subject.toString();
    }
}
