package com.jblors.rlm.plugins.gecopilot;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * GE tax (2%, floored, capped at 5M gp, <50 gp tax-free, config-loaded exempt list)
 * and 4-hour rolling buy-limit tracker (Sections 4.2 and 4.3).
 */
public final class GeMaths
{
    public static final long TAX_CAP_GP = 5_000_000L;
    public static final long FOUR_HOURS_SECONDS = 4L * 3600L;

    private static volatile Set<Integer> cachedExemptIds;

    private GeMaths()
    {
    }

    public static Set<Integer> getTaxExemptIds()
    {
        if (cachedExemptIds != null)
        {
            return cachedExemptIds;
        }
        Set<Integer> ids = new HashSet<>();
        try (InputStream is = GeMaths.class.getResourceAsStream("tax_exempt.json"))
        {
            if (is != null)
            {
                JsonObject root = new JsonParser().parse(new InputStreamReader(is, StandardCharsets.UTF_8)).getAsJsonObject();
                JsonArray arr = root.getAsJsonArray("exempt_items");
                if (arr != null)
                {
                    for (JsonElement el : arr)
                    {
                        if (el.isJsonObject() && el.getAsJsonObject().has("id"))
                        {
                            ids.add(el.getAsJsonObject().get("id").getAsInt());
                        }
                    }
                }
            }
        }
        catch (Exception ignored)
        {
        }
        cachedExemptIds = Collections.unmodifiableSet(ids);
        return cachedExemptIds;
    }

    public static long geTax(long sellPrice, int itemId)
    {
        return geTax(sellPrice, itemId, getTaxExemptIds());
    }

    public static long geTax(long sellPrice, int itemId, Set<Integer> taxExempt)
    {
        if (sellPrice < 0)
        {
            throw new IllegalArgumentException("sellPrice must be non-negative");
        }
        if (taxExempt != null && taxExempt.contains(itemId))
        {
            return 0L;
        }
        return Math.min((sellPrice * 2L) / 100L, TAX_CAP_GP);
    }

    public static long netMargin(long buyPrice, long sellPrice, int itemId)
    {
        return netMargin(buyPrice, sellPrice, itemId, getTaxExemptIds());
    }

    public static long netMargin(long buyPrice, long sellPrice, int itemId, Set<Integer> taxExempt)
    {
        return sellPrice - geTax(sellPrice, itemId, taxExempt) - buyPrice;
    }

    public static double netRoi(long buyPrice, long sellPrice, int itemId, Set<Integer> taxExempt)
    {
        if (buyPrice <= 0)
        {
            return 0.0;
        }
        return (double) netMargin(buyPrice, sellPrice, itemId, taxExempt) / (double) buyPrice;
    }

    public static final class BuyEvent
    {
        public int itemId;
        public long quantity;
        public long timestamp;

        public BuyEvent()
        {
        }

        public BuyEvent(int itemId, long quantity, long timestamp)
        {
            this.itemId = itemId;
            this.quantity = quantity;
            this.timestamp = timestamp;
        }
    }

    public static final class BuyLimitResult
    {
        public final int itemId;
        public final Integer limit;
        public final long boughtLast4h;
        public final long remaining;
        public final boolean unknownLimit;

        public BuyLimitResult(int itemId, Integer limit, long boughtLast4h, long remaining, boolean unknownLimit)
        {
            this.itemId = itemId;
            this.limit = limit;
            this.boughtLast4h = boughtLast4h;
            this.remaining = remaining;
            this.unknownLimit = unknownLimit;
        }
    }

    public static final class BuyLimitTracker
    {
        private final Map<Integer, List<BuyEvent>> eventsByItem = new HashMap<>();

        public synchronized void recordBuy(int itemId, long qty, long timestamp)
        {
            if (qty <= 0)
            {
                return;
            }
            eventsByItem.computeIfAbsent(itemId, k -> new ArrayList<>()).add(new BuyEvent(itemId, qty, timestamp));
        }

        public synchronized void loadEvents(List<BuyEvent> events)
        {
            eventsByItem.clear();
            if (events == null)
            {
                return;
            }
            for (BuyEvent ev : events)
            {
                if (ev != null && ev.quantity > 0)
                {
                    eventsByItem.computeIfAbsent(ev.itemId, k -> new ArrayList<>()).add(ev);
                }
            }
        }

        public synchronized List<BuyEvent> exportActiveEvents(long now)
        {
            long cutoff = now - FOUR_HOURS_SECONDS;
            List<BuyEvent> out = new ArrayList<>();
            for (List<BuyEvent> list : eventsByItem.values())
            {
                Iterator<BuyEvent> it = list.iterator();
                while (it.hasNext())
                {
                    BuyEvent ev = it.next();
                    if (ev.timestamp <= cutoff)
                    {
                        it.remove();
                    }
                    else
                    {
                        out.add(ev);
                    }
                }
            }
            return out;
        }

        public synchronized BuyLimitResult getRemaining(int itemId, Integer buyLimit, long now, long vol4h, long vol24h)
        {
            long cutoff = now - FOUR_HOURS_SECONDS;
            long bought = 0L;
            List<BuyEvent> list = eventsByItem.get(itemId);
            if (list != null)
            {
                for (BuyEvent ev : list)
                {
                    if (ev.timestamp > cutoff)
                    {
                        bought += ev.quantity;
                    }
                }
            }

            if (buyLimit == null || buyLimit <= 0)
            {
                long base4h = vol4h > 0 ? vol4h : (vol24h / 6L);
                long cap = base4h <= 0 ? 1L : Math.max(1L, (long) (base4h * 0.05));
                return new BuyLimitResult(itemId, null, bought, Math.max(0L, cap - bought), true);
            }

            return new BuyLimitResult(itemId, buyLimit, bought, Math.max(0L, buyLimit - bought), false);
        }
    }
}
