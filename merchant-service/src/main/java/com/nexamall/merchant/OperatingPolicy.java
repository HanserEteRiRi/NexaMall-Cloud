package com.nexamall.merchant;

import com.nexamall.merchant.StateStore.State;

record OperatingPolicy(int version, String intent, String restriction, boolean closed, String reason,
                       boolean publish, boolean newOrders, boolean pay, boolean ship, boolean refundUnshipped,
                       boolean history, boolean refund, boolean support) {
    static OperatingPolicy evaluate(State state) {
        boolean clear = state.restriction().equals("NONE");
        boolean activeRisk = !state.closed() && state.restriction().equals("RISK");
        boolean pay = !state.closed() && clear;
        boolean open = pay && state.intent().equals("OPEN");
        String reason = state.closed() ? "CLOSED" : clear ? state.intent() : state.restriction();
        return new OperatingPolicy(state.version(),state.intent(),state.restriction(),state.closed(),reason,
                open,open,pay,!state.closed() && !activeRisk,activeRisk,true,true,true);
    }
}
