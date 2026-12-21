package com.nexamall.identity;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
final class IdentityErrors {
    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<String> malformed() {
        return ResponseEntity.badRequest().body("INVALID_REQUEST");
    }

    @ExceptionHandler(RuntimeException.class)
    ResponseEntity<String> unavailable() {
        return ResponseEntity.status(503).body("UNAVAILABLE");
    }
}
