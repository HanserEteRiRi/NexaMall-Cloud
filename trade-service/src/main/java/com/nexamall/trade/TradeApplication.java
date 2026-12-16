package com.nexamall.trade;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class TradeApplication {
    public static void main(String[] args) {
        // The local runner handles a single invocation and opens no inbound port.
        SpringApplication.run(TradeApplication.class, args).close();
    }
}
