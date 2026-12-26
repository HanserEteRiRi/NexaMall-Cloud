package com.nexamall.merchant;

import java.util.concurrent.*;

@FunctionalInterface
interface Clearance {
    record Balance(int orders, int refunds, int settlements) {}

    Balance check(String shopId) throws Exception;

    default boolean settled(String shopId) {
        var task = new FutureTask<>(() -> check(shopId));
        Thread.startVirtualThread(task);
        try {
            return new Balance(0,0,0).equals(task.get(300,TimeUnit.MILLISECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | TimeoutException unavailable) {
            return false;
        } finally {
            task.cancel(true);
        }
    }
}
