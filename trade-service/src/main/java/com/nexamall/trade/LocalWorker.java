package com.nexamall.trade;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
record LocalWorker(WorkMapper work, LocalCheckpoint checkpoint) {
    private static final Logger LOG = LoggerFactory.getLogger(LocalWorker.class);

    void due() {
        due(true);
    }

    void due(boolean verbose) {
        work.expireExhausted("DUE");
        var lease = work.claim("DUE");
        if (lease == null) {
            if (verbose) LOG.info("work-empty kind=DUE");
            return;
        }
        LOG.info("work-claimed {}", lease);
        checkpoint.reach("claimed");
        try {
            LOG.info("work-register {} applied={}", lease, work.register(lease));
        } catch (RuntimeException failure) {
            int applied = work.fail(lease, failure.getClass().getSimpleName());
            LOG.warn("work-failed {} applied={}", lease, applied, failure);
        }
    }
}
