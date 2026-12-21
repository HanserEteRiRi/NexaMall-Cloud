package com.nexamall.payment;

@FunctionalInterface
interface PaymentTask {
    void runOnce() throws Exception;
}
