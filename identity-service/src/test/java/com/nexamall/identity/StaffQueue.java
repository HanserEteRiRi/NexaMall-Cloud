package com.nexamall.identity;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;

final class StaffQueue {
    private StaffQueue() {}

    static List<Integer> race(MerchantScene s, String shop, Callable<Integer> first, Callable<Integer> second)
            throws Exception {
        var ds = Objects.requireNonNull(s.lab.db().getDataSource());
        try (var pool = Executors.newVirtualThreadPerTaskExecutor();
                var holder = ds.getConnection();
                var observer = ds.getConnection();
                var monitor = observer.createStatement();
                var lock = holder.prepareStatement("""
                        SELECT pg_advisory_xact_lock(hashtextextended(business_id::text,1))
                        FROM merchant.shop WHERE id=?
                        """)) {
            holder.setAutoCommit(false);
            try {
                lock.setObject(1, UUID.fromString(shop));
                try (var rows = lock.executeQuery()) {
                    assertTrue(rows.next());
                }
                var a = pool.submit(first);
                ReviewRaceIT.awaitWaiters(monitor, 1);
                var b = pool.submit(second);
                ReviewRaceIT.awaitWaiters(monitor, 2);
                holder.commit();
                return List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
            } finally {
                holder.rollback();
            }
        }
    }
}
