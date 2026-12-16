package com.nexamall.trade;

import java.util.Comparator;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("local")
class LocalCheckout {
    private record Item(long shop, long sku) {}

    // Test quotes in whole yen. The same SKU may have a different quote in another shop.
    private static final Map<Item, Long> PRICES = Map.of(
            new Item(1, 87), 8000L, new Item(1, 88), 2000L, new Item(2, 87), 7500L);

    private final TradeMapper trades;

    LocalCheckout(TradeMapper trades) {
        this.trades = trades;
    }

    @Transactional
    public TradeMapper.Purchase prepare(long buyer, String key, String items) {
        if (buyer <= 0 || key.isBlank()) {
            throw new IllegalArgumentException("Missing buyer or key");
        }
        var quantities = new TreeMap<Item, Integer>(Comparator.comparingLong(Item::shop).thenComparingLong(Item::sku));
        for (String part : items.split(",", -1)) {
            String[] fields = part.split(":", -1);
            if (fields.length != 3) {
                throw new IllegalArgumentException("Expected shop:sku:quantity");
            }
            var item = new Item(Long.parseLong(fields[0]), Long.parseLong(fields[1]));
            int count = Integer.parseInt(fields[2]);
            if (item.shop <= 0 || item.sku <= 0 || count <= 0) {
                throw new IllegalArgumentException("Positive identifiers and quantities required");
            }
            quantities.merge(item, count, Math::addExact);
        }
        String request = quantities.entrySet().stream()
                .map(e -> e.getKey().shop + ":" + e.getKey().sku + ":" + e.getValue())
                .collect(Collectors.joining(","));
        var existing = trades.find(buyer, key);
        if (existing != null) {
            return replay(existing, request);
        }

        var totals = new TreeMap<Long, Long>();
        quantities.forEach((item, quantity) -> {
            Long price = PRICES.get(item);
            if (price == null) {
                throw new IllegalArgumentException("No local quote");
            }
            totals.merge(item.shop, Math.multiplyExact(price, quantity), Math::addExact);
        });
        long total = totals.values().stream().reduce(0L, Math::addExact);
        UUID id = UUID.randomUUID();
        if (trades.claim(id, buyer, key, request, total) == 0) {
            // PostgreSQL waited for the competing transaction. Read its committed snapshot.
            return replay(trades.find(buyer, key), request);
        }
        totals.forEach((shop, amount) -> trades.insertShop(id, shop, amount));
        quantities.forEach((item, quantity) -> trades.insertLine(id, item.shop, item.sku, quantity,
                PRICES.get(item), reservationId()));
        return new TradeMapper.Purchase(id, request, "PREPARING");
    }

    private static TradeMapper.Purchase replay(TradeMapper.Purchase existing, String request) {
        return existing.request().equals(request) ? existing
                : new TradeMapper.Purchase(existing.id(), existing.request(), "PARAMETER_CONFLICT");
    }

    private static UUID reservationId() {
        UUID random = UUID.randomUUID();
        // UUIDv7 uses a 48-bit millisecond timestamp and the same variant bits as v4.
        return new UUID((System.currentTimeMillis() << 16) | 0x7000L | (random.getMostSignificantBits() & 0xfffL),
                random.getLeastSignificantBits());
    }
}
