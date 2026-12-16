package com.nexamall.payment;

import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;

interface PaymentChannel {
    Outcome query(Operation request);
    Outcome open(Operation request);
    Outcome close(Operation request);
    Outcome refund(Operation request);
    Outcome queryRefund(Operation request);
}
