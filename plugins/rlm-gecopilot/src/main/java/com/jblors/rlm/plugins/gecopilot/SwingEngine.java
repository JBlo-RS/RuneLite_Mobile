package com.jblors.rlm.plugins.gecopilot;

import com.jblors.rlm.plugins.gecopilot.GeMaths.BuyLimitTracker;
import com.jblors.rlm.plugins.gecopilot.MarketModels.AllocationResult;
import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemMapping;
import com.jblors.rlm.plugins.gecopilot.MarketModels.LatestPrice;
import com.jblors.rlm.plugins.gecopilot.MarketModels.OpenOffer;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PortfolioState;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PriceBucket;
import com.jblors.rlm.plugins.gecopilot.MarketModels.RiskProfile;
import com.jblors.rlm.plugins.gecopilot.MarketModels.Suggestion;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java Overnight / Daily-Cycle Swing Trading Engine (4h-24h horizon).
 *
 * Operates on a completely different timescale and item universe than Flipping Copilot's
 * crowded 5m/30m active-flipping pool:
 * - Scans all tradeable OSRS items (including 100-2,000+ daily-volume mid-tier items)
 *   using up to 7-8 days of /1h candle history.
 * - Detects mean-reverting dips (2-6%+ below 24h/7d VWAP) and repeatable UTC hour-of-day
 *   troughs ahead of EU/US evening rebound hours.
 * - Rejects structural multi-day downtrends / falling knives and thin pump spikes.
 * - Places patient limit bids at/below active support with 3-12% net after-tax rebound targets.
 */
public final class SwingEngine
{
    private static final NumberFormat NF = NumberFormat.getIntegerInstance(Locale.US);

    public static final class SwingCandidate
    {
        public final int itemId;
        public final String itemName;
        public final boolean members;
        public final long buyPrice;
        public final long sellPrice;
        public final long unitMargin;
        public final double netRoi;
        public final long qty;
        public final long expectedProfit;
        public final double dipVs24h;
        public final double dipVs7d;
        public final double trend7d;
        public final double seasonalLift;
        public final int peakUtcHour;
        public final int etaMin;
        public final double confidence;
        public final double score;
        public final long vol24h;
        public final long vwap24h;
        public final long vwap7d;

        public SwingCandidate(
            int itemId, String itemName, boolean members,
            long buyPrice, long sellPrice, long unitMargin, double netRoi,
            long qty, long expectedProfit,
            double dipVs24h, double dipVs7d, double trend7d, double seasonalLift,
            int peakUtcHour, int etaMin, double confidence, double score,
            long vol24h, long vwap24h, long vwap7d
        )
        {
            this.itemId = itemId;
            this.itemName = itemName;
            this.members = members;
            this.buyPrice = buyPrice;
            this.sellPrice = sellPrice;
            this.unitMargin = unitMargin;
            this.netRoi = netRoi;
            this.qty = qty;
            this.expectedProfit = expectedProfit;
            this.dipVs24h = dipVs24h;
            this.dipVs7d = dipVs7d;
            this.trend7d = trend7d;
            this.seasonalLift = seasonalLift;
            this.peakUtcHour = peakUtcHour;
            this.etaMin = etaMin;
            this.confidence = confidence;
            this.score = score;
            this.vol24h = vol24h;
            this.vwap24h = vwap24h;
            this.vwap7d = vwap7d;
        }
    }

    private final Set<Integer> taxExempt;

    public SwingEngine(Set<Integer> taxExempt)
    {
        this.taxExempt = taxExempt != null ? taxExempt : GeMaths.getTaxExemptIds();
    }

    public AllocationResult allocate(
        PortfolioState req,
        WikiMarketClient wiki,
        BuyLimitTracker buyLimits,
        long nowSec,
        Set<Integer> playerBlocklist,
        Set<Integer> skippedItems,
        Map<Integer, Long> costBasisByItem,
        boolean dataStale,
        String staleReason,
        CrowdFeedbackTracker crowdTracker
    )
    {
        boolean members = req.members;
        boolean effectiveMembers = members && !req.f2pOnly;
        int totalSlots = members ? 8 : 3;
        long coins = req.coins;
        RiskProfile rp = req.riskProfile != null ? req.riskProfile : RiskProfile.BALANCED;
        boolean sellOnly = req.sellOnly;
        long minProfitGp = Math.max(0L, req.minPredictedProfitGp);
        int reservedSlots = Math.max(0, Math.min(totalSlots - 1, req.reservedSlots));
        int cashReservePct = Math.max(0, Math.min(90, req.cashReservePct));

        Set<Integer> blocked = new HashSet<>();
        if (playerBlocklist != null) blocked.addAll(playerBlocklist);
        blocked.add(AlphaV5Engine.EXCLUDED_BOND_ID);
        Set<Integer> skipped = skippedItems != null ? skippedItems : Collections.emptySet();
        Map<Integer, Long> costs = costBasisByItem != null ? costBasisByItem : Collections.emptyMap();

        Set<Integer> occupiedSlots = new HashSet<>();
        Set<Integer> activeItemIds = new HashSet<>();
        Set<Integer> openBuyingIds = new HashSet<>();
        List<OpenOffer> activeOffers = new ArrayList<>();
        if (req.offers != null)
        {
            for (OpenOffer o : req.offers)
            {
                if (o == null) continue;
                String st = o.state != null ? o.state.toUpperCase(Locale.ROOT) : "EMPTY";
                if (o.slot >= 0 && o.slot < totalSlots && !"EMPTY".equals(st) && o.itemId > 0)
                {
                    occupiedSlots.add(o.slot);
                    activeItemIds.add(o.itemId);
                    activeOffers.add(o);
                    if ("BUYING".equals(st))
                    {
                        openBuyingIds.add(o.itemId);
                    }
                }
            }
        }

        List<Integer> freeSlots = new ArrayList<>();
        for (int s = 0; s < totalSlots; s++)
        {
            if (!occupiedSlots.contains(s)) freeSlots.add(s);
        }

        List<Suggestion> suggestions = new ArrayList<>();
        Map<Integer, LatestPrice> latestMap = wiki != null ? wiki.getLatestPrices() : Collections.emptyMap();

        // 1. Patient swing open-offer management (no 5m undercut spam)
        for (OpenOffer o : activeOffers)
        {
            int slot = o.slot;
            int iid = o.itemId;
            String st = o.state.toUpperCase(Locale.ROOT);
            long remQty = Math.max(1L, o.total - o.filled);
            double elapsedMin = Math.max(0.0, (nowSec - o.updatedAt) / 60.0);
            LatestPrice lp = latestMap.get(iid);
            String name = wiki != null ? wiki.getItemName(iid) : ("Item #" + iid);
            long curLow = (lp != null && lp.low != null && lp.low > 0L) ? lp.low : o.price;
            long curHigh = (lp != null && lp.high != null && lp.high > 0L) ? lp.high : o.price;
            long reboundTarget = wiki != null ? estimateReboundSellTarget(wiki, iid, curHigh, nowSec) : curHigh;

            if ("BOUGHT".equals(st) && o.filled > 0)
            {
                long avgBuy = o.spent > 0L ? (o.spent / o.filled) : o.price;
                long beSell = AlphaV5Engine.breakEvenSell(avgBuy, iid, taxExempt);
                long sellP = sellOnly ? Math.max(1L, curHigh - 1L) : Math.max(beSell, reboundTarget);
                long expP = GeMaths.netMargin(avgBuy, sellP, iid, taxExempt) * o.filled;
                Suggestion s = makeSuggestion(
                    "sell", slot, iid, name, sellP, o.filled, expP, 360, 0.80,
                    "Swing buy filled · list at rebound target " + NF.format(sellP) + " gp",
                    expP < 0L, sellP
                );
                suggestions.add(s);
            }
            else if ("BUYING".equals(st))
            {
                if (sellOnly)
                {
                    if (o.filled > 0)
                    {
                        long avgBuy = o.spent > 0L ? (o.spent / o.filled) : o.price;
                        long sellP = Math.max(1L, curHigh - 1L);
                        suggestions.add(makeSuggestion(
                            "sell", slot, iid, name, sellP, o.filled,
                            GeMaths.netMargin(avgBuy, sellP, iid, taxExempt) * o.filled,
                            10, 0.85, "Sell-only: cancel swing buy and sell filled units", false, sellP
                        ));
                    }
                    else
                    {
                        suggestions.add(makeSuggestion(
                            "cancel", slot, iid, name, o.price, remQty, 0L, 1, 0.95,
                            "Sell-only: abort open swing buy", false, 0L
                        ));
                    }
                }
                else if (elapsedMin >= 240.0 && curLow > (long) (o.price * 1.035))
                {
                    // Offer has been sitting >4h and market already bounced >3.5% away
                    long newBuy = Math.min(curLow, Math.round(curLow * 0.995));
                    long newM = GeMaths.netMargin(newBuy, reboundTarget, iid, taxExempt);
                    if (newM > 0L && ((double) newM / newBuy) >= 0.025)
                    {
                        suggestions.add(makeSuggestion(
                            "reprice", slot, iid, name, newBuy, remQty, newM * remQty, 240, 0.75,
                            "Swing bid >4h stale · lift to " + NF.format(newBuy) + " gp",
                            false, reboundTarget
                        ));
                    }
                    else
                    {
                        suggestions.add(makeSuggestion(
                            "cancel", slot, iid, name, o.price, remQty, 0L, 1, 0.85,
                            "Dip already bounced — abort swing bid to redeploy slot", false, 0L
                        ));
                    }
                }
            }
            else if ("SELLING".equals(st))
            {
                Long knownCostObj = costs.get(iid);
                boolean hasKnownCost = knownCostObj != null && knownCostObj > 0L;
                long costBasis = hasKnownCost ? knownCostObj : curLow;
                long beSell = hasKnownCost ? AlphaV5Engine.breakEvenSell(knownCostObj, iid, taxExempt) : 1L;
                long marketAsk = Math.max(1L, curHigh - 1L);

                if (sellOnly && elapsedMin >= 5.0 && marketAsk < o.price)
                {
                    long nm = GeMaths.netMargin(costBasis, marketAsk, iid, taxExempt);
                    suggestions.add(makeSuggestion(
                        "reprice", slot, iid, name, marketAsk, remQty, nm * remQty, 10, 0.85,
                        "Sell-only: modify swing sell -> " + NF.format(marketAsk) + " gp",
                        hasKnownCost && nm < 0L, 0L
                    ));
                }
                else if (hasKnownCost && curHigh < (long) (knownCostObj * 0.91) && elapsedMin >= 180.0 && marketAsk < o.price)
                {
                    long nm = GeMaths.netMargin(costBasis, marketAsk, iid, taxExempt);
                    suggestions.add(makeSuggestion(
                        "reprice", slot, iid, name, marketAsk, remQty, nm * remQty, 30, 0.78,
                        "Swing stop-loss (>9% drop): modify -> " + NF.format(marketAsk) + " gp",
                        true, 0L
                    ));
                }
                else if (elapsedMin >= 360.0)
                {
                    // After 6h unsold, gently step down toward rebound target / active ask without selling at a loss
                    long floor = hasKnownCost ? beSell : 1L;
                    long target = Math.max(floor, Math.min(reboundTarget, marketAsk));
                    if (target <= o.price - Math.max(1L, (long) (o.price * 0.005)))
                    {
                        long nm = GeMaths.netMargin(costBasis, target, iid, taxExempt);
                        suggestions.add(makeSuggestion(
                            "reprice", slot, iid, name, target, remQty, nm * remQty, 120, 0.80,
                            "Swing sell >6h · step down to " + NF.format(target) + " gp",
                            false, 0L
                        ));
                    }
                }
            }
        }

        // 2. Held inventory + opt-in bank sells
        Map<Integer, Long> held = new LinkedHashMap<>();
        if (req.inventory != null)
        {
            for (Map.Entry<Integer, Integer> e : req.inventory.entrySet())
            {
                if (e.getKey() != 995 && e.getValue() != null && e.getValue() > 0)
                {
                    held.merge(e.getKey(), (long) e.getValue(), Long::sum);
                }
            }
        }
        if (req.bank != null)
        {
            for (Map.Entry<Integer, Integer> e : req.bank.entrySet())
            {
                if (e.getKey() != 995 && e.getValue() != null && e.getValue() > 0)
                {
                    held.merge(e.getKey(), (long) e.getValue(), Long::sum);
                }
            }
        }
        for (Map.Entry<Integer, Long> e : held.entrySet())
        {
            if (freeSlots.isEmpty()) break;
            int iid = e.getKey();
            long qty = e.getValue();
            if (blocked.contains(iid) || skipped.contains(iid)) continue;
            if (!sellOnly && openBuyingIds.contains(iid)) continue;
            LatestPrice lp = latestMap.get(iid);
            if (lp == null || lp.high == null || lp.high <= 0L) continue;
            ItemMapping m = wiki != null ? wiki.getMappings().get(iid) : null;
            if (!effectiveMembers && m != null && m.members) continue;

            Long costObj = costs.get(iid);
            long reboundSell = wiki != null ? estimateReboundSellTarget(wiki, iid, lp.high, nowSec) : lp.high;
            long sellP;
            if (sellOnly)
            {
                sellP = Math.max(1L, lp.high - 1L);
            }
            else if (costObj != null && costObj > 0L)
            {
                sellP = Math.max(AlphaV5Engine.breakEvenSell(costObj, iid, taxExempt), reboundSell);
            }
            else
            {
                sellP = reboundSell;
            }
            long refCost = (costObj != null && costObj > 0L) ? costObj : (lp.low != null ? lp.low : sellP);
            long expP = GeMaths.netMargin(refCost, sellP, iid, taxExempt) * qty;
            int slot = freeSlots.remove(0);
            String name = wiki != null ? wiki.getItemName(iid) : ("Item #" + iid);
            suggestions.add(makeSuggestion(
                "sell", slot, iid, name, sellP, qty, expP, 360, 0.80,
                "Sell held swing position @ rebound target", expP < 0L, sellP
            ));
            activeItemIds.add(iid);
        }

        // 3. Scan new Overnight / Daily-Cycle Swing BUY candidates
        int buySlotBudget = Math.max(0, freeSlots.size() - reservedSlots);
        long usableCash = (long) (coins * (1.0 - cashReservePct / 100.0));

        if (!dataStale && !sellOnly && buySlotBudget > 0 && usableCash >= 50_000L && wiki != null)
        {
            List<SwingCandidate> cands = scanCandidates(
                wiki, buyLimits, nowSec, effectiveMembers, rp, usableCash, minProfitGp,
                blocked, skipped, activeItemIds, crowdTracker
            );

            long remCash = usableCash;
            for (SwingCandidate c : cands)
            {
                if (buySlotBudget <= 0 || remCash < c.buyPrice) break;
                long qty = Math.min(c.qty, remCash / c.buyPrice);
                if (qty <= 0L) continue;
                long expProfit = c.unitMargin * qty;
                if (minProfitGp > 0L && expProfit < minProfitGp) continue;

                int slot = freeSlots.remove(0);
                remCash -= qty * c.buyPrice;
                buySlotBudget--;

                double bestDipPct = Math.max(c.dipVs24h, c.dipVs7d) * 100.0;
                String reason = String.format(
                    Locale.US,
                    "Swing dip -%.1f%% vs avg · +%.1f%% net target · peak ~%02d:00 UTC",
                    Math.max(0.0, bestDipPct), c.netRoi * 100.0, c.peakUtcHour
                );
                Suggestion s = makeSuggestion(
                    "buy", slot, c.itemId, c.itemName, c.buyPrice, qty, expProfit,
                    c.etaMin, c.confidence, reason, false, c.sellPrice
                );
                s.passedFilters.add(String.format(Locale.US, "Dip vs 24h VWAP (%s gp): %+.2f%%", NF.format(c.vwap24h), -c.dipVs24h * 100.0));
                s.passedFilters.add(String.format(Locale.US, "Dip vs 7d VWAP (%s gp): %+.2f%%", NF.format(c.vwap7d), -c.dipVs7d * 100.0));
                s.passedFilters.add(String.format(Locale.US, "7d Trend Stability: %+.2f%% (downtrend shield OK)", c.trend7d * 100.0));
                if (c.seasonalLift > 0.002)
                {
                    s.passedFilters.add(String.format(Locale.US, "UTC Daily Cycle: +%.2f%% lift into %02d:00 UTC peak", c.seasonalLift * 100.0, c.peakUtcHour));
                }
                s.passedFilters.add("24h Volume: " + NF.format(c.vol24h) + " units");
                s.passedFilters.add(String.format(Locale.US, "Rebound Sell Target: %s gp (+%.2f%% after 2%% tax)", NF.format(c.sellPrice), c.netRoi * 100.0));
                if (crowdTracker != null)
                {
                    s.passedFilters.add("Anti-Crowd: " + crowdTracker.statusSummary(c.itemId, nowSec));
                }
                suggestions.add(s);
            }
        }

        AllocationResult res = new AllocationResult();
        res.suggestions = suggestions;
        res.dataStale = dataStale;
        res.staleReason = staleReason;
        res.generatedAt = nowSec;
        res.mlActive = false;
        res.engineLabel = TradingMode.SWING.engineLabel;
        return res;
    }

    public List<SwingCandidate> scanCandidates(
        WikiMarketClient wiki,
        BuyLimitTracker buyLimits,
        long nowSec,
        boolean effectiveMembers,
        RiskProfile rp,
        long usableCash,
        long minProfitGp,
        Set<Integer> blocked,
        Set<Integer> skipped,
        Set<Integer> activeItemIds,
        CrowdFeedbackTracker crowdTracker
    )
    {
        Map<Integer, LatestPrice> latestMap = wiki.getLatestPrices();
        Map<Integer, ItemMapping> mappingsMap = wiki.getMappings();
        Map<Integer, Map<Long, PriceBucket>> b1All = wiki.getBuckets1h();
        if (latestMap == null || latestMap.isEmpty() || b1All == null || b1All.isEmpty())
        {
            return Collections.emptyList();
        }

        double maxSlotPct;
        double minNetRoi;
        double maxNetRoi;
        double maxWeeklyDrop;
        double minDipReq;
        if (rp == RiskProfile.SAFE)
        {
            maxSlotPct = 0.25;
            minNetRoi = 0.025;
            maxNetRoi = 0.095;
            maxWeeklyDrop = 0.055;
            minDipReq = 0.018;
        }
        else if (rp == RiskProfile.AGGRESSIVE)
        {
            maxSlotPct = 0.40;
            minNetRoi = 0.030;
            maxNetRoi = 0.160;
            maxWeeklyDrop = 0.100;
            minDipReq = 0.012;
        }
        else
        {
            maxSlotPct = 0.32;
            minNetRoi = 0.030;
            maxNetRoi = 0.125;
            maxWeeklyDrop = 0.075;
            minDipReq = 0.015;
        }

        long maxItemCash = Math.max(50_000L, (long) (usableCash * maxSlotPct));
        long effMinProfit = minProfitGp > 0L
            ? minProfitGp
            : Math.min(80_000L, Math.max(15_000L, (long) (usableCash * 0.00025)));
        long minDailyGpVol = effectiveMembers ? 12_000_000L : 3_000_000L;

        Map<Integer, Long> buyLimUsed = new HashMap<>();
        if (buyLimits != null)
        {
            for (GeMaths.BuyEvent ev : buyLimits.exportActiveEvents(nowSec))
            {
                if (ev != null && ev.itemId > 0 && ev.quantity > 0L)
                {
                    buyLimUsed.merge(ev.itemId, ev.quantity, Long::sum);
                }
            }
        }

        int currentUtcHour = ZonedDateTime.ofInstant(Instant.ofEpochSecond(nowSec), ZoneOffset.UTC).getHour();
        long cut24h = nowSec - 24L * 3600L;
        long cut7d = nowSec - 168L * 3600L;
        long cut4h = nowSec - 4L * 3600L;

        List<SwingCandidate> out = new ArrayList<>();

        for (Map.Entry<Integer, LatestPrice> entry : latestMap.entrySet())
        {
            int iid = entry.getKey();
            if (iid == AlphaV5Engine.EXCLUDED_BOND_ID) continue;
            if (blocked.contains(iid) || skipped.contains(iid) || activeItemIds.contains(iid)) continue;

            LatestPrice lp = entry.getValue();
            if (lp == null || lp.low == null || lp.high == null || lp.low <= 0L || lp.high <= 0L) continue;
            long loNow = Math.min(lp.low, lp.high);
            long hiNow = Math.max(lp.low, lp.high);
            double midNow = 0.5 * (loNow + hiNow);
            if (midNow < 500.0) continue;

            long loT = lp.lowTime != null ? lp.lowTime : nowSec;
            long hiT = lp.highTime != null ? lp.highTime : nowSec;
            double maxAgeMin = Math.max(0.0, (nowSec - Math.min(loT, hiT)) / 60.0);
            if (maxAgeMin > 240.0) continue;

            ItemMapping m = mappingsMap != null ? mappingsMap.get(iid) : null;
            boolean isMembers = m == null || m.members;
            if (!effectiveMembers && isMembers) continue;
            String name = (m != null && m.name != null) ? m.name : ("Item #" + iid);
            int buyLimit = (m != null && m.buyLimit != null && m.buyLimit > 0) ? m.buyLimit : 100;

            Map<Long, PriceBucket> b1Map = b1All.get(iid);
            if (b1Map == null || b1Map.size() < 18) continue;

            List<PriceBucket> bars = new ArrayList<>(b1Map.size());
            for (PriceBucket pb : b1Map.values())
            {
                if (pb != null && pb.timestamp >= cut7d && pb.timestamp <= nowSec + 3600L)
                {
                    bars.add(pb);
                }
            }
            if (bars.size() < 18) continue;
            bars.sort(Comparator.comparingLong(b -> b.timestamp));

            double pv24 = 0.0, vt24 = 0.0;
            double pv7d = 0.0, vt7d = 0.0;
            double pvPrior = 0.0, vtPrior = 0.0;
            long h24 = 0L, l24 = 0L;
            long h4 = 0L, l4 = 0L;
            double mid4hAgo = 0.0;

            double[] mids = new double[bars.size()];
            double[] lows = new double[bars.size()];
            double[] highs = new double[bars.size()];
            int midCnt = 0, loCnt = 0, hiCnt = 0;

            double[] hrSum = new double[24];
            int[] hrCnt = new int[24];

            for (PriceBucket b : bars)
            {
                double bl = (b.avgLowPrice != null && b.avgLowPrice > 0.0) ? b.avgLowPrice : 0.0;
                double bh = (b.avgHighPrice != null && b.avgHighPrice > 0.0) ? b.avgHighPrice : 0.0;
                double bm = (bl > 0.0 && bh > 0.0) ? 0.5 * (bl + bh) : (bl > 0.0 ? bl : bh);
                if (bm <= 0.0) continue;

                long v = Math.max(1L, b.highPriceVolume + b.lowPriceVolume);
                pv7d += bm * v;
                vt7d += v;
                mids[midCnt++] = bm;
                if (bl > 0.0) lows[loCnt++] = bl;
                if (bh > 0.0) highs[hiCnt++] = bh;

                if (b.timestamp >= cut24h)
                {
                    pv24 += bm * v;
                    vt24 += v;
                    h24 += b.highPriceVolume;
                    l24 += b.lowPriceVolume;
                }
                else
                {
                    pvPrior += bm * v;
                    vtPrior += v;
                }

                if (b.timestamp >= cut4h)
                {
                    h4 += b.highPriceVolume;
                    l4 += b.lowPriceVolume;
                    if (mid4hAgo == 0.0) mid4hAgo = bm;
                }

                int hr = ZonedDateTime.ofInstant(Instant.ofEpochSecond(b.timestamp), ZoneOffset.UTC).getHour();
                hrSum[hr] += bm;
                hrCnt[hr]++;
            }

            if (midCnt < 16 || loCnt < 10 || hiCnt < 10 || vt24 <= 0.0 || vt7d <= 0.0) continue;

            long vol24h = h24 + l24;
            long minUnits24h = midNow >= 5_000_000.0 ? 12L : 80L;
            if (vol24h < minUnits24h) continue;
            if ((double) vol24h * midNow < (double) minDailyGpVol) continue;
            long minSide24 = Math.min(h24, l24);
            long maxSide24 = Math.max(h24, l24);
            if (maxSide24 <= 0L || (double) minSide24 < 0.18 * (double) maxSide24) continue;

            double vwap24h = pv24 / vt24;
            double vwap7d = pv7d / vt7d;
            double trend7d = (vtPrior > 0.0) ? ((vwap24h - (pvPrior / vtPrior)) / (pvPrior / vtPrior)) : 0.0;

            // Structural downtrend / falling-knife shield
            if (trend7d < -maxWeeklyDrop) continue;
            double ret4h = mid4hAgo > 0.0 ? ((midNow - mid4hAgo) / mid4hAgo) : 0.0;
            double ofi4h = (h4 + l4 > 0L) ? ((double) (h4 - l4) / (double) (h4 + l4 + 1L)) : 0.0;
            if (ret4h < -0.045 && ofi4h < -0.50) continue;

            double midP65 = percentile(mids, midCnt, 0.65);
            if (midNow > midP65 * 1.015) continue; // Never buy peaks

            double lowP20 = percentile(lows, loCnt, 0.20);
            double highP78 = percentile(highs, hiCnt, 0.78);

            double dipVs24h = (vwap24h - midNow) / vwap24h;
            double dipVs7d = (vwap7d - midNow) / vwap7d;
            double bestDip = Math.max(dipVs24h, dipVs7d);

            // UTC hour-of-day daily cycle seasonality (when >= 48h of hourly bars exist)
            double seasonalLift = 0.0;
            int peakUtcHour = (currentUtcHour + 8) % 24;
            if (bars.size() >= 48 && hrCnt[currentUtcHour] >= 2)
            {
                double curHrMean = hrSum[currentUtcHour] / hrCnt[currentUtcHour];
                double bestFutureMean = curHrMean;
                for (int offset = 4; offset <= 18; offset++)
                {
                    int targetHr = (currentUtcHour + offset) % 24;
                    if (hrCnt[targetHr] >= 2)
                    {
                        double targetMean = hrSum[targetHr] / hrCnt[targetHr];
                        if (targetMean > bestFutureMean)
                        {
                            bestFutureMean = targetMean;
                            peakUtcHour = targetHr;
                        }
                    }
                }
                if (curHrMean > 0.0)
                {
                    seasonalLift = Math.max(0.0, Math.min(0.08, (bestFutureMean - curHrMean) / curHrMean));
                }
            }

            // Must be either meaningfully dipped below fair value OR at a real daily UTC trough
            if (bestDip < minDipReq && !(bestDip >= 0.005 && seasonalLift >= 0.015))
            {
                continue;
            }

            // Patient limit buy price (below Flipping Copilot's 5m/30m active undercut war)
            long supportLo = Math.round(0.65 * loNow + 0.35 * lowP20);
            long buyP;
            if (bestDip >= 0.035)
            {
                // Already deeply dipped: bid right at active low support to capture the dip
                buyP = Math.max(1L, Math.min(loNow, Math.max(Math.round(loNow * 0.992), supportLo)));
            }
            else
            {
                // Mild dip: sit patiently slightly below current low
                buyP = Math.max(1L, Math.min(Math.round(loNow * 0.995), Math.max(Math.round(loNow * 0.965), supportLo)));
            }

            // Realistic rebound sell target anchored to 24h/7d fair value & upper range (capped at realistic ROI)
            double fairRef = Math.max(vwap24h, vwap7d);
            double reboundRaw = Math.min(highP78, fairRef * (1.0 + Math.min(0.035, seasonalLift + 0.010)));
            long sellP = Math.max(hiNow, Math.round(reboundRaw));
            // Cap sell price so target net ROI stays realistically achievable within 4-24h
            long maxTargetSell = Math.round(buyP * (1.0 + maxNetRoi + 0.022));
            sellP = Math.min(sellP, maxTargetSell);
            if (sellP <= buyP) continue;

            long unitM = GeMaths.netMargin(buyP, sellP, iid, taxExempt);
            double netRoi = (double) unitM / (double) buyP;
            if (unitM <= 0L || netRoi < minNetRoi || netRoi > maxNetRoi) continue;

            long remLim = Math.max(0L, buyLimit - buyLimUsed.getOrDefault(iid, 0L));
            if (remLim <= 0L) continue;

            long liqCap = Math.max(1L, Math.round(minSide24 * 0.25));
            long qty = Math.min(remLim, Math.min(liqCap, Math.min(maxItemCash / buyP, usableCash / buyP)));
            if (qty <= 0L) continue;

            long expProfit = unitM * qty;
            if (expProfit < effMinProfit) continue;

            int hoursToPeak = (peakUtcHour - currentUtcHour + 24) % 24;
            double estHoldHours = Math.max(4.0, Math.min(18.0, hoursToPeak >= 4 ? (double) hoursToPeak : 8.0));
            int etaMin = (int) Math.round(estHoldHours * 60.0);

            double stabilityFactor = trend7d >= -0.02 ? 1.0 : Math.max(0.65, 1.0 + trend7d * 3.0);
            double conf = Math.max(0.55, Math.min(0.92, (0.72 + Math.min(0.12, bestDip * 2.0) + Math.min(0.08, seasonalLift * 2.0)) * stabilityFactor));
            double crowdMult = crowdTracker != null ? crowdTracker.evMultiplier(iid, nowSec) : 1.0;
            double score = ((double) expProfit * conf * (1.0 + bestDip * 4.0 + seasonalLift * 3.0) / Math.sqrt(estHoldHours)) * crowdMult;

            out.add(new SwingCandidate(
                iid, name, isMembers, buyP, sellP, unitM, netRoi, qty, expProfit,
                dipVs24h, dipVs7d, trend7d, seasonalLift, peakUtcHour, etaMin, conf, score,
                vol24h, Math.round(vwap24h), Math.round(vwap7d)
            ));
        }

        out.sort((a, b) -> Double.compare(b.score, a.score));
        return out;
    }

    private long estimateReboundSellTarget(WikiMarketClient wiki, int itemId, long fallbackHigh, long nowSec)
    {
        Map<Long, PriceBucket> b1Map = wiki.getBuckets1h().get(itemId);
        if (b1Map == null || b1Map.isEmpty())
        {
            return fallbackHigh;
        }
        long cut7d = nowSec - 168L * 3600L;
        double[] highs = new double[b1Map.size()];
        int cnt = 0;
        for (PriceBucket b : b1Map.values())
        {
            if (b != null && b.timestamp >= cut7d && b.avgHighPrice != null && b.avgHighPrice > 0.0)
            {
                highs[cnt++] = b.avgHighPrice;
            }
        }
        if (cnt < 6)
        {
            return fallbackHigh;
        }
        long p75 = Math.round(percentile(highs, cnt, 0.75));
        return Math.max(fallbackHigh, p75);
    }

    private static double percentile(double[] src, int len, double q)
    {
        double[] copy = Arrays.copyOf(src, len);
        Arrays.sort(copy);
        if (len == 1) return copy[0];
        double idx = q * (len - 1);
        int lo = (int) Math.floor(idx);
        int hi = Math.min(len - 1, lo + 1);
        double frac = idx - lo;
        return copy[lo] * (1.0 - frac) + copy[hi] * frac;
    }

    private static Suggestion makeSuggestion(
        String type, int slot, int itemId, String itemName, long price, long qty,
        long expectedProfit, int etaMin, double confidence, String reason,
        boolean isCutLoss, long sellTarget
    )
    {
        Suggestion s = new Suggestion();
        s.type = type;
        s.slot = slot;
        s.itemId = itemId;
        s.itemName = itemName;
        s.price = price;
        s.qty = qty;
        s.expectedProfit = expectedProfit;
        s.etaMin = etaMin;
        s.confidence = Math.round(confidence * 100.0) / 100.0;
        s.reason = reason;
        s.isCutLoss = isCutLoss;
        s.sellTarget = sellTarget;
        s.tier = "Swing";
        return s;
    }
}
