package com.jblors.rlm.plugins.gecopilot;

import com.jblors.rlm.plugins.gecopilot.MarketModels.CompletedFlip;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * FIFO buy/sell matcher with partial-fill accounting, unknown cost-basis tagging,
 * and session/all-time stats (Section 9).
 */
public final class FifoProfitTracker
{
    public static final class BuyLot
    {
        public int itemId;
        public long remainingQty;
        public long unitPrice;
        public long boughtAt;

        public BuyLot()
        {
        }

        public BuyLot(int itemId, long remainingQty, long unitPrice, long boughtAt)
        {
            this.itemId = itemId;
            this.remainingQty = remainingQty;
            this.unitPrice = unitPrice;
            this.boughtAt = boughtAt;
        }
    }

    public static final class Stats
    {
        public long totalProfitGp;
        public long totalTaxGp;
        public int flipsCompleted;
        public double gpPerHour;
        public double avgRoiPct;
        public String bestItemName;
        public long bestItemProfit;
        public String worstItemName;
        public long worstItemProfit;
    }

    private final Set<Integer> taxExempt;
    private final Map<Integer, Deque<BuyLot>> openLots = new HashMap<>();
    private final List<CompletedFlip> completedFlips = new ArrayList<>();

    public FifoProfitTracker(Set<Integer> taxExempt)
    {
        this.taxExempt = taxExempt;
    }

    public synchronized void recordBuy(int itemId, long qty, long unitPrice, long timestamp)
    {
        if (qty <= 0)
        {
            return;
        }
        openLots.computeIfAbsent(itemId, k -> new ArrayDeque<>()).addLast(new BuyLot(itemId, qty, unitPrice, timestamp));
    }

    public synchronized List<CompletedFlip> recordSell(int itemId, String itemName, long qty, long unitPrice, long timestamp)
    {
        List<CompletedFlip> created = new ArrayList<>();
        if (qty <= 0)
        {
            return created;
        }
        long remaining = qty;
        long unitTax = GeMaths.geTax(unitPrice, itemId, taxExempt);
        Deque<BuyLot> lots = openLots.computeIfAbsent(itemId, k -> new ArrayDeque<>());

        while (remaining > 0 && !lots.isEmpty())
        {
            BuyLot lot = lots.peekFirst();
            long matched = Math.min(remaining, lot.remainingQty);
            long taxTotal = unitTax * matched;
            long profit = (unitPrice * matched) - taxTotal - (lot.unitPrice * matched);

            CompletedFlip flip = new CompletedFlip();
            flip.itemId = itemId;
            flip.itemName = itemName != null ? itemName : ("#" + itemId);
            flip.quantity = matched;
            flip.buyPrice = lot.unitPrice;
            flip.sellPrice = unitPrice;
            flip.taxGp = taxTotal;
            flip.profitGp = profit;
            flip.unknownCostBasis = false;
            flip.boughtAt = lot.boughtAt;
            flip.soldAt = timestamp;

            created.add(flip);
            completedFlips.add(0, flip); // newest first for UI

            lot.remainingQty -= matched;
            remaining -= matched;
            if (lot.remainingQty <= 0)
            {
                lots.pollFirst();
            }
        }

        if (remaining > 0)
        {
            CompletedFlip flip = new CompletedFlip();
            flip.itemId = itemId;
            flip.itemName = itemName != null ? itemName : ("#" + itemId);
            flip.quantity = remaining;
            flip.buyPrice = null;
            flip.sellPrice = unitPrice;
            flip.taxGp = unitTax * remaining;
            flip.profitGp = null;
            flip.unknownCostBasis = true;
            flip.boughtAt = null;
            flip.soldAt = timestamp;
            created.add(flip);
            completedFlips.add(0, flip);
        }

        while (completedFlips.size() > 500)
        {
            completedFlips.remove(completedFlips.size() - 1);
        }
        return created;
    }

    public synchronized Map<Integer, Long> getOpenCostBasis()
    {
        Map<Integer, Long> out = new HashMap<>();
        for (Map.Entry<Integer, Deque<BuyLot>> e : openLots.entrySet())
        {
            long qty = 0L;
            long cost = 0L;
            for (BuyLot lot : e.getValue())
            {
                qty += lot.remainingQty;
                cost += lot.remainingQty * lot.unitPrice;
            }
            if (qty > 0)
            {
                out.put(e.getKey(), cost / qty);
            }
        }
        return out;
    }

    public synchronized List<CompletedFlip> getRecentFlips(int max)
    {
        int n = Math.min(max, completedFlips.size());
        return new ArrayList<>(completedFlips.subList(0, n));
    }

    public synchronized List<BuyLot> exportOpenLots()
    {
        List<BuyLot> out = new ArrayList<>();
        for (Deque<BuyLot> d : openLots.values())
        {
            out.addAll(d);
        }
        return out;
    }

    public synchronized void restore(List<BuyLot> lots, List<CompletedFlip> flips)
    {
        openLots.clear();
        completedFlips.clear();
        if (lots != null)
        {
            for (BuyLot l : lots)
            {
                if (l != null && l.remainingQty > 0)
                {
                    openLots.computeIfAbsent(l.itemId, k -> new ArrayDeque<>()).addLast(l);
                }
            }
        }
        if (flips != null)
        {
            completedFlips.addAll(flips);
        }
    }

    public synchronized Stats computeSessionStats(long sessionStartEpochSec, long now)
    {
        Stats st = new Stats();
        Map<String, Long> perItem = new HashMap<>();
        double roiSum = 0.0;
        int roiCount = 0;

        for (CompletedFlip f : completedFlips)
        {
            if (f.soldAt < sessionStartEpochSec)
            {
                continue;
            }
            st.totalTaxGp += f.taxGp;
            if (f.unknownCostBasis || f.profitGp == null)
            {
                continue;
            }
            st.flipsCompleted++;
            st.totalProfitGp += f.profitGp;
            String name = f.itemName != null ? f.itemName : ("#" + f.itemId);
            perItem.merge(name, f.profitGp, Long::sum);
            if (f.buyPrice != null && f.buyPrice > 0 && f.quantity > 0)
            {
                roiSum += (double) f.profitGp / (double) (f.buyPrice * f.quantity);
                roiCount++;
            }
        }

        double hours = Math.max((now - sessionStartEpochSec) / 3600.0, 0.25);
        st.gpPerHour = st.flipsCompleted > 0 ? (st.totalProfitGp / hours) : 0.0;
        st.avgRoiPct = roiCount > 0 ? (roiSum / roiCount) * 100.0 : 0.0;

        for (Map.Entry<String, Long> e : perItem.entrySet())
        {
            if (st.bestItemName == null || e.getValue() > st.bestItemProfit)
            {
                st.bestItemName = e.getKey();
                st.bestItemProfit = e.getValue();
            }
            if (st.worstItemName == null || e.getValue() < st.worstItemProfit)
            {
                st.worstItemName = e.getKey();
                st.worstItemProfit = e.getValue();
            }
        }
        return st;
    }
}
