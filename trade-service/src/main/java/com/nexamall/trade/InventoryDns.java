package com.nexamall.trade;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.grpc.EquivalentAddressGroup;
import io.grpc.NameResolver;
import io.grpc.NameResolverProvider;
import io.grpc.Status;
import io.grpc.StatusOr;

// Re-resolve while the connection is healthy too. A scale-out need not break an existing stream.
public final class InventoryDns extends NameResolverProvider {
    @Override
    protected boolean isAvailable() {
        return true;
    }

    @Override
    protected int priority() {
        return 3;
    }

    @Override
    public String getDefaultScheme() {
        return "nm-inventory";
    }

    @Override
    public NameResolver newNameResolver(URI uri, NameResolver.Args args) {
        if (!getDefaultScheme().equals(uri.getScheme())) return null;
        int port = Integer.parseInt(uri.getPath().substring(1));
        return new NameResolver() {
            private final java.util.concurrent.ScheduledExecutorService refresh =
                    Executors.newSingleThreadScheduledExecutor();
            private volatile List<EquivalentAddressGroup> previous = List.of();

            @Override
            public String getServiceAuthority() {
                return "inventory-headless";
            }

            @Override
            public void start(Listener2 listener) {
                refresh.scheduleWithFixedDelay(() -> {
                    try {
                        var addresses = Arrays.stream(InetAddress.getAllByName(getServiceAuthority()))
                                .sorted(Comparator.comparing(InetAddress::getHostAddress))
                                .map(ip -> new EquivalentAddressGroup(new InetSocketAddress(ip, port))).toList();
                        if (!addresses.equals(previous) && !refresh.isShutdown()) {
                            var result = ResolutionResult.newBuilder()
                                    .setAddressesOrError(StatusOr.fromValue(addresses)).build();
                            // onResult2 must run on the channel's synchronization context, not the DNS executor.
                            args.getSynchronizationContext().execute(() -> {
                                if (!refresh.isShutdown() && listener.onResult2(result).isOk()) previous = addresses;
                            });
                        }
                    } catch (UnknownHostException failure) {
                        previous = List.of();
                        if (!refresh.isShutdown()) listener.onError(Status.UNAVAILABLE.withCause(failure));
                    }
                }, 0, 2, TimeUnit.SECONDS);
            }

            @Override
            public void shutdown() {
                refresh.shutdownNow();
            }
        };
    }
}
