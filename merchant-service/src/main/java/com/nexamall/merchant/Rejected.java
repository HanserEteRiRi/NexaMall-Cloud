package com.nexamall.merchant;

final class Rejected extends RuntimeException {
    private static final long serialVersionUID = 1L;
    final int status;

    Rejected(int status) {
        this.status = status;
    }

    static void require(boolean condition, int status) {
        if (!condition) throw new Rejected(status);
    }
}
