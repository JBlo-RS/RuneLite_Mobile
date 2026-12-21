package com.jblors.rlm.plugins.gecopilot;

import com.jblors.rlm.plugins.gecopilot.FlipEngine.PricePair;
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
 * 100% On-Device Pure-Java Alpha v5 Trend-Envelope + Conditional-Execution Engine.
 *
 * Mirrors backend/ge_copilot/alpha/live_engine.py with exact mathematical parity:
 * - Uniform 72-bar (6h) 5-minute grid + 1h history -> exact 57 strictly causal features
 * - 10-model LightGBM inference (Stage-1 8 models + Stage-2 2 conditional models on 63 features)
 * - Queue-priority competitive pricing (5m & 30m step strictly ahead of last_low; blocks inverted spreads)
 * - Price-tier liquidity gating + Crash-Shield + 3-outcome EV + Tier-1/Tier-2 8-slot allocation
 * - Fast outbid Modify (2m / 1m sharp), runaway-buy Cancel (4m), break-even-guarded Modify sells
 *
 * Zero Python server, zero external runtime — runs in ~15-30ms natively on Android & Desktop.
 */
public final class AlphaV5Engine
{
    public static final int EXCLUDED_BOND_ID = 13190;
    private static final NumberFormat NF = NumberFormat.getIntegerInstance(Locale.US);

    public static final class AlphaPrediction
    {
        public final PricePair pricePair;
        public final double predDrift30m;
        public final double crashProb;
        public final double condWinProb;

        public AlphaPrediction(PricePair pricePair, double predDrift30m, double crashProb, double condWinProb)
        {
            this.pricePair = pricePair;
            this.predDrift30m = predDrift30m;
            this.crashProb = crashProb;
            this.condWinProb = condWinProb;
        }
    }

    public static final class LivePrediction
    {
        public final int itemId;
        public final String itemName;
        public final boolean members;
        public final int buyLimit;
        public final long lastLow;
        public final long lastHigh;
        public final double midNow;
        public final long buyPrice;
        public final long sellPrice;
        public final long unitMargin;
        public final double nominalRoi;
        public final double predDrift15m;
        public final double predDrift30m;
        public final double crashProb;
        public final double buyFillProb;
        public final double condWinProb;
        public final double condRoi;
        public final double ofi15m;
        public final double ofi24h;
        public final double loRatePerMin;
        public final double hiRatePerMin;
        public final double tradeDensity30m;
        public final double vol1h;
        public final double lo50;
        public final double lo62;
        public final double hi45;
        public final double hi60;
        public final double avg30Low;
        public final double avg30High;
        public final double ref1hLow;
        public final double ref1hHigh;
        public final double loAgeMin;

        public LivePrediction(
            int itemId, String itemName, boolean members, int buyLimit,
            long lastLow, long lastHigh, double midNow,
            long buyPrice, long sellPrice, long unitMargin, double nominalRoi,
            double predDrift15m, double predDrift30m, double crashProb, double buyFillProb,
            double condWinProb, double condRoi, double ofi15m, double ofi24h,
            double loRatePerMin, double hiRatePerMin, double tradeDensity30m, double vol1h,
            double lo50, double lo62, double hi45, double hi60
        )
        {
            this(itemId, itemName, members, buyLimit, lastLow, lastHigh, midNow,
                buyPrice, sellPrice, unitMargin, nominalRoi,
                predDrift15m, predDrift30m, crashProb, buyFillProb,
                condWinProb, condRoi, ofi15m, ofi24h,
                loRatePerMin, hiRatePerMin, tradeDensity30m, vol1h,
                lo50, lo62, hi45, hi60,
                (double) lastLow, (double) lastHigh, (double) lastLow, (double) lastHigh, 0.0);
        }

        public LivePrediction(
            int itemId, String itemName, boolean members, int buyLimit,
            long lastLow, long lastHigh, double midNow,
            long buyPrice, long sellPrice, long unitMargin, double nominalRoi,
            double predDrift15m, double predDrift30m, double crashProb, double buyFillProb,
            double condWinProb, double condRoi, double ofi15m, double ofi24h,
            double loRatePerMin, double hiRatePerMin, double tradeDensity30m, double vol1h,
            double lo50, double lo62, double hi45, double hi60,
            double avg30Low, double avg30High, double ref1hLow, double ref1hHigh, double loAgeMin
        )
        {
            this.itemId = itemId;
            this.itemName = itemName;
            this.members = members;
            this.buyLimit = buyLimit;
            this.lastLow = lastLow;
            this.lastHigh = lastHigh;
            this.midNow = midNow;
            this.buyPrice = buyPrice;
            this.sellPrice = sellPrice;
            this.unitMargin = unitMargin;
            this.nominalRoi = nominalRoi;
            this.predDrift15m = predDrift15m;
            this.predDrift30m = predDrift30m;
            this.crashProb = crashProb;
            this.buyFillProb = buyFillProb;
            this.condWinProb = condWinProb;
            this.condRoi = condRoi;
            this.ofi15m = ofi15m;
            this.ofi24h = ofi24h;
            this.loRatePerMin = loRatePerMin;
            this.hiRatePerMin = hiRatePerMin;
            this.tradeDensity30m = tradeDensity30m;
            this.vol1h = vol1h;
            this.lo50 = lo50;
            this.lo62 = lo62;
            this.hi45 = hi45;
            this.hi60 = hi60;
            this.avg30Low = avg30Low;
            this.avg30High = avg30High;
            this.ref1hLow = ref1hLow;
            this.ref1hHigh = ref1hHigh;
            this.loAgeMin = loAgeMin;
        }
    }

    private static final class SnapshotRow
    {
        final int itemId;
        final String itemName;
        final boolean members;
        final int buyLimit;
        final double lastLow;
        final double lastHigh;
        final double midNow;
        final double avg30Low;
        final double avg30High;
        final double ref1hLow;
        final double ref1hHigh;
        final double loAgeMin;
        final double[] features;

        SnapshotRow(int itemId, String itemName, boolean members, int buyLimit,
                    double lastLow, double lastHigh, double midNow,
                    double avg30Low, double avg30High, double ref1hLow, double ref1hHigh,
                    double loAgeMin, double[] features)
        {
            this.itemId = itemId;
            this.itemName = itemName;
            this.members = members;
            this.buyLimit = buyLimit;
            this.lastLow = lastLow;
            this.lastHigh = lastHigh;
            this.midNow = midNow;
            this.avg30Low = avg30Low;
            this.avg30High = avg30High;
            this.ref1hLow = ref1hLow;
            this.ref1hHigh = ref1hHigh;
            this.loAgeMin = loAgeMin;
            this.features = features;
        }
    }

    private static final class RankedCand
    {
        final double evGpHr;
        final LivePrediction pred;
        final long buyPrice;
        final long sellPrice;
        final long unitMargin;
        final long qty;
        final int etaMin;

        RankedCand(double evGpHr, LivePrediction pred, long buyPrice, long sellPrice,
                   long unitMargin, long qty, int etaMin)
        {
            this.evGpHr = evGpHr;
            this.pred = pred;
            this.buyPrice = buyPrice;
            this.sellPrice = sellPrice;
            this.unitMargin = unitMargin;
            this.qty = qty;
            this.etaMin = etaMin;
        }
    }

    private final AlphaV5Model model;
    private final Set<Integer> taxExempt;
    private volatile Map<Integer, LivePrediction> lastPredictions = Collections.emptyMap();
    private volatile long lastScoredSec = 0L;

    public AlphaV5Engine(AlphaV5Model model, Set<Integer> taxExempt)
    {
        this.model = model != null ? model : AlphaV5Model.empty();
        this.taxExempt = taxExempt != null ? taxExempt : GeMaths.getTaxExemptIds();
    }

    public static AlphaV5Engine loadDefault(Set<Integer> taxExempt)
    {
        return new AlphaV5Engine(AlphaV5Model.loadDefault(), taxExempt);
    }

    public boolean isReady()
    {
        return model.isLoaded();
    }

    public AlphaV5Model getModel()
    {
        return model;
    }

    public int getLastScoredCount()
    {
        return lastPredictions.size();
    }

    public LivePrediction getLivePrediction(int itemId)
    {
        return lastPredictions.get(itemId);
    }

    public static long breakEvenSell(long costBasis, int itemId, Set<Integer> taxExempt)
    {
        if (costBasis <= 0L)
        {
            return 1L;
        }
        if (GeMaths.geTax(costBasis, itemId, taxExempt) == 0L)
        {
            return costBasis;
        }
        long est = costBasis + Math.min(GeMaths.TAX_CAP_GP, (long) Math.ceil(costBasis / 0.98) - costBasis);
        while (GeMaths.netMargin(costBasis, est, itemId, taxExempt) < 0L)
        {
            est++;
        }
        while (est > costBasis && GeMaths.netMargin(costBasis, est - 1L, itemId, taxExempt) >= 0L)
        {
            est--;
        }
        return est;
    }

    /**
     * Dip-aware robust sell anchor: recovers clean recent resistance ONLY when live lastHigh
     * printed >0.4% below the recent 30m high and the item isn't crashing/trending down.
     * Prevents a single impatient insta-buy dip from crushing sell prices down to 0 gp break-even.
     */
    public static double effectiveSellHigh(LivePrediction p)
    {
        double hi = (double) p.lastHigh;
        double a30 = p.avg30High > 0.0 ? p.avg30High : hi;
        double r1h = p.ref1hHigh > 0.0 ? p.ref1hHigh : a30;
        if (hi < a30 * 0.996 && p.predDrift30m >= -0.0020 && p.crashProb < 0.25)
        {
            double cleanHi = Math.max(a30, r1h);
            return Math.max(hi, Math.min(cleanHi, 0.12 * hi + 0.88 * cleanHi));
        }
        return hi;
    }

    /**
     * Wide-spread & stale-low robust buy anchor: when the spread is wide (>3.5%) or live
     * lastLow printed >0.4% below recent 30m/1h low support while the item is not crashing,
     * anchors effective buy low using a blend of lastLow, 30m avgLow, and 1h avgLow so a
     * single stale lowball print doesn't trap buyP below the active clearing bid.
     */
    public static double effectiveBuyLow(LivePrediction p)
    {
        double lo = (double) p.lastLow;
        double a30Lo = p.avg30Low > 0.0 ? p.avg30Low : lo;
        double r1hLo = p.ref1hLow > 0.0 ? p.ref1hLow : a30Lo;
        if (p.predDrift30m < -0.0020 || p.crashProb >= 0.25)
        {
            return lo;
        }
        double effHi = effectiveSellHigh(p);
        double spreadPct = (effHi - lo) / Math.max(p.midNow, 1.0);
        double w30 = p.loAgeMin >= 10.0 ? 0.55 : 0.65;
        double cleanLo = w30 * a30Lo + (1.0 - w30) * r1hLo;

        if (spreadPct > 0.035 && cleanLo > lo * 1.001)
        {
            double wClean = clamp(
                0.65 + Math.min(0.20, (spreadPct - 0.035) * 3.0) + Math.min(0.10, p.loAgeMin * 0.005),
                0.65,
                0.90
            );
            double blended = (1.0 - wClean) * lo + wClean * cleanLo;
            return Math.max(lo, Math.min(effHi - 2.0, blended));
        }
        if (lo < a30Lo * 0.996)
        {
            return Math.max(lo, Math.min(effHi - 2.0, 0.45 * lo + 0.55 * cleanLo));
        }
        return lo;
    }

    public static PricePair priceForAdjustMode(LivePrediction p, int adjustMin, Set<Integer> taxExempt)
    {
        double loPatient = Math.min(p.lo50, p.lo62);
        double loFirm = Math.max(p.lo50, p.lo62);
        double hiFast = Math.min(p.hi45, p.hi60);
        double hiWide = Math.max(p.hi45, p.hi60);

        double effHi = effectiveSellHigh(p);
        boolean dipRecoveredHi = effHi > (double) p.lastHigh + 0.5;
        double effSpread = Math.max(0.0, effHi - (double) p.lastLow);

        double effLo = effectiveBuyLow(p);

        // 1. Compute dip-aware SELL target first so BUY can protect after-tax net margin
        double trendBump;
        double hiRel;
        double sellFloorFrac;
        if (adjustMin <= 5)
        {
            trendBump = dipRecoveredHi
                ? Math.min(0.0020, Math.max(0.0, p.predDrift30m * 0.25))
                : Math.min(0.0040, Math.max(0.0, p.predDrift30m * 0.40));
            hiRel = hiFast;
            sellFloorFrac = 0.020;
        }
        else if (adjustMin <= 30)
        {
            trendBump = dipRecoveredHi
                ? Math.min(0.0025, Math.max(0.0, p.predDrift30m * 0.30))
                : Math.min(0.0060, Math.max(0.0, p.predDrift30m * 0.50));
            hiRel = 0.65 * hiFast + 0.35 * hiWide;
            sellFloorFrac = 0.012;
        }
        else
        {
            trendBump = 0.040;
            hiRel = hiWide;
            sellFloorFrac = 0.010;
        }

        double effMid = 0.5 * ((double) p.lastLow + effHi);
        long predHi = Math.round(effMid * (1.0 + hiRel));
        long sellCeil = Math.max(p.lastLow + 2L, Math.round(effHi * (1.0 + trendBump)));
        long sellFloor = Math.max(p.lastLow + 2L, Math.round(effHi - sellFloorFrac * effSpread));
        long sellP = adjustMin <= 30
            ? Math.min(sellCeil, Math.max(sellFloor, predHi))
            : Math.min(sellCeil, Math.max(p.lastLow + 2L, predHi));

        // 2. Compute competitive tax-aware BUY price (anchored on effLo when wide-spread / stale low)
        long candidateAnchor = Math.max(p.lastLow, Math.round(effLo));
        long anchorRawM = GeMaths.netMargin(candidateAnchor + 1L, sellP, p.itemId, taxExempt);
        long anchorLo = anchorRawM > 0L ? candidateAnchor : p.lastLow;
        long rawM = anchorRawM > 0L ? anchorRawM : GeMaths.netMargin(p.lastLow + 1L, sellP, p.itemId, taxExempt);
        double anchorSpread = Math.max(0.0, effHi - (double) anchorLo);

        double driftLift = Math.max(0.0, Math.min(0.07, p.predDrift30m * 6.5));
        double ageLift = Math.min(0.06, Math.max(0.0, (p.loAgeMin - 2.0) * 0.006));

        long buyP;
        if (adjustMin <= 30)
        {
            double marginShare;
            double minSpreadFrac;
            double loRel;
            double maxBuyFrac;
            double maxMarginCap;
            if (adjustMin <= 5)
            {
                marginShare = Math.min(0.52, 0.42 + driftLift * 1.4 + ageLift * 1.2);
                minSpreadFrac = 0.050 + driftLift * 0.5;
                loRel = 0.55 * loPatient + 0.45 * loFirm;
                maxBuyFrac = 0.42;
                maxMarginCap = 0.58;
            }
            else
            {
                marginShare = Math.min(0.48, 0.36 + driftLift * 1.4 + ageLift * 1.2);
                minSpreadFrac = 0.042 + driftLift * 0.5;
                loRel = 0.80 * loPatient + 0.20 * loFirm;
                maxBuyFrac = 0.40;
                maxMarginCap = 0.54;
            }

            long floorBuy;
            if (rawM > 0L)
            {
                long stepByMargin = Math.max(1L, Math.round(rawM * marginShare));
                long stepBySpread = Math.max(1L, Math.round(anchorSpread * minSpreadFrac));
                long step = Math.max(stepByMargin, stepBySpread);
                step = Math.min(step, Math.max(1L, Math.round(rawM * maxMarginCap)));
                floorBuy = anchorLo + step;
                floorBuy = Math.min(floorBuy, anchorLo + Math.max(1L, Math.round(rawM * (maxMarginCap + 0.04))));
            }
            else
            {
                floorBuy = p.lastLow + 1L;
            }

            long predLo = Math.round(p.midNow * (1.0 + loRel));
            long maxBuy = Math.max(floorBuy, Math.round(anchorLo + maxBuyFrac * anchorSpread));
            buyP = Math.min(Math.max(floorBuy, predLo), maxBuy);
            if (rawM > 0L)
            {
                buyP = Math.min(buyP, anchorLo + Math.max(1L, Math.round(rawM * (maxMarginCap + 0.04))));
            }
            else
            {
                buyP = p.lastLow + 1L;
            }
        }
        else
        {
            long predLo = Math.round(p.midNow * (1.0 + loPatient));
            long maxBuy = Math.max(1L, Math.round(anchorLo + 0.25 * anchorSpread));
            buyP = Math.min(Math.max(1L, predLo), maxBuy);
            if (p.predDrift30m >= 0.0035)
            {
                buyP = Math.max(buyP, Math.round(anchorLo * 0.9985));
            }
        }

        sellP = Math.max(buyP + 1L, sellP);
        long m = GeMaths.netMargin(buyP, sellP, p.itemId, taxExempt);
        return new PricePair(buyP, sellP, m);
    }

    private static PricePair v5BaseEntryExit(int itemId, double lastLow, double lastHigh, double midNow,
                                             double loRel, double hiRel, double d30, Set<Integer> taxExempt)
    {
        long buyP = Math.max(1L, Math.round(midNow * (1.0 + loRel)));
        long maxBuy = Math.max(1L, Math.round(lastLow + 0.30 * Math.max(lastHigh - lastLow, 0.0)));
        buyP = Math.min(buyP, maxBuy);
        if (d30 >= 0.0035)
        {
            buyP = Math.max(buyP, Math.round(lastLow * 0.9985));
        }
        long sellP = Math.max(buyP + 1L, Math.round(midNow * (1.0 + hiRel)));
        sellP = Math.min(sellP, Math.max(buyP + 1L, Math.round(lastHigh * 1.025)));
        long m = GeMaths.netMargin(buyP, sellP, itemId, taxExempt);
        return new PricePair(buyP, sellP, m);
    }

    public AlphaPrediction predictItem(int itemId, int adjustMin)
    {
        LivePrediction p = lastPredictions.get(itemId);
        if (p == null)
        {
            return null;
        }
        PricePair pp = priceForAdjustMode(p, adjustMin, taxExempt);
        if (pp.buyPrice <= 0L || pp.sellPrice <= pp.buyPrice)
        {
            return null;
        }
        return new AlphaPrediction(pp, p.predDrift30m, p.crashProb, p.condWinProb);
    }

    public Map<Integer, LivePrediction> rescoreAll(WikiMarketClient wiki, long nowSec, boolean force)
    {
        if (!model.isLoaded() || wiki == null)
        {
            return Collections.emptyMap();
        }
        if (!force && !lastPredictions.isEmpty() && (nowSec - lastScoredSec) < 15L)
        {
            return lastPredictions;
        }

        List<SnapshotRow> rows = buildLiveSnapshots(wiki, nowSec);
        if (rows.isEmpty())
        {
            return lastPredictions;
        }

        Map<Integer, LivePrediction> out = new HashMap<>(rows.size() * 2);
        double[] xS2 = new double[AlphaV5Model.NUM_STAGE2_FEATURES];

        for (SnapshotRow r : rows)
        {
            double[] x = r.features;
            double d15 = model.predict(AlphaV5Model.IDX_DRIFT_15M, x);
            double d30 = model.predict(AlphaV5Model.IDX_DRIFT_30M, x);
            double lo50 = model.predict(AlphaV5Model.IDX_LOW_15M_Q50, x);
            double lo62 = model.predict(AlphaV5Model.IDX_LOW_15M_Q62, x);
            double hi45 = model.predict(AlphaV5Model.IDX_HIGH_30M_Q45, x);
            double hi60 = model.predict(AlphaV5Model.IDX_HIGH_30M_Q60, x);
            double crashP = model.predict(AlphaV5Model.IDX_CRASH_PROB, x);
            double fillP = model.predict(AlphaV5Model.IDX_BUY_FILL, x);

            double loRel = 0.95 * lo50 + 0.05 * lo62;
            PricePair base = v5BaseEntryExit(r.itemId, r.lastLow, r.lastHigh, r.midNow, loRel, hi45, d30, taxExempt);
            double nomRoi = (double) base.netMarginGp / Math.max((double) base.buyPrice, 1.0);

            System.arraycopy(x, 0, xS2, 0, AlphaV5Model.NUM_STAGE1_FEATURES);
            xS2[57] = (base.buyPrice - r.lastLow) / Math.max(r.midNow, 1.0);
            xS2[58] = (base.sellPrice - r.lastHigh) / Math.max(r.midNow, 1.0);
            xS2[59] = nomRoi;
            xS2[60] = d15;
            xS2[61] = d30;
            xS2[62] = crashP;

            double condWin = model.predict(AlphaV5Model.IDX_COND_WIN, xS2);
            double condRoi = model.predict(AlphaV5Model.IDX_COND_ROI, xS2);

            out.put(r.itemId, new LivePrediction(
                r.itemId, r.itemName, r.members, r.buyLimit,
                Math.round(r.lastLow), Math.round(r.lastHigh), r.midNow,
                base.buyPrice, base.sellPrice, base.netMarginGp, nomRoi,
                d15, d30, crashP, fillP, condWin, condRoi,
                x[13], x[17],
                Math.max(0.05, Math.expm1(x[50])),
                Math.max(0.05, Math.expm1(x[51])),
                x[21], x[32],
                lo50, lo62, hi45, hi60,
                r.avg30Low, r.avg30High, r.ref1hLow, r.ref1hHigh, r.loAgeMin
            ));
        }

        lastPredictions = out;
        lastScoredSec = nowSec;
        return out;
    }

    private List<SnapshotRow> buildLiveSnapshots(WikiMarketClient wiki, long nowSec)
    {
        Map<Integer, LatestPrice> latestMap = wiki.getLatestPrices();
        Map<Integer, ItemMapping> mappingsMap = wiki.getMappings();
        Map<Integer, Map<Long, PriceBucket>> b5All = wiki.getBuckets5m();
        Map<Integer, Map<Long, PriceBucket>> b1All = wiki.getBuckets1h();

        // Snapshot sorted lists per item
        Map<Integer, List<PriceBucket>> b5Sorted = new HashMap<>();
        for (Map.Entry<Integer, Map<Long, PriceBucket>> e : b5All.entrySet())
        {
            Map<Long, PriceBucket> m = e.getValue();
            if (m != null && !m.isEmpty())
            {
                List<PriceBucket> list = new ArrayList<>(m.values());
                list.sort(Comparator.comparingLong(p -> p.timestamp));
                b5Sorted.put(e.getKey(), list);
            }
        }
        Map<Integer, List<PriceBucket>> b1Sorted = new HashMap<>();
        for (Map.Entry<Integer, Map<Long, PriceBucket>> e : b1All.entrySet())
        {
            Map<Long, PriceBucket> m = e.getValue();
            if (m != null && !m.isEmpty())
            {
                List<PriceBucket> list = new ArrayList<>(m.values());
                list.sort(Comparator.comparingLong(p -> p.timestamp));
                b1Sorted.put(e.getKey(), list);
            }
        }

        // Pass 1: Cross-market aggregate (mkt_r15, mkt_r30, mkt_ofi15)
        double r15Sum = 0.0, r30Sum = 0.0, ofi15Sum = 0.0;
        int r15Cnt = 0, r30Cnt = 0, ofi15Cnt = 0;
        for (Map.Entry<Integer, List<PriceBucket>> e : b5Sorted.entrySet())
        {
            List<PriceBucket> s5 = e.getValue();
            if (s5.size() < 8) continue;
            LatestPrice lp = latestMap.get(e.getKey());
            if (lp == null || lp.low == null || lp.high == null || lp.low <= 0 || lp.high <= 0) continue;
            double midNow = 0.5 * (lp.low + lp.high);
            if (midNow < 500.0) continue;
            int n = s5.size();
            double m15 = bucketMid(s5.get(n - 3));
            double m30 = bucketMid(s5.get(n - 6));
            if (m15 > 0.0)
            {
                r15Sum += safeRet(midNow, m15, 0.10);
                r15Cnt++;
            }
            if (m30 > 0.0)
            {
                r30Sum += safeRet(midNow, m30, 0.15);
                r30Cnt++;
            }
            long h3 = 0L, l3 = 0L;
            for (int k = n - 3; k < n; k++)
            {
                h3 += s5.get(k).highPriceVolume;
                l3 += s5.get(k).lowPriceVolume;
            }
            if (h3 + l3 > 0L)
            {
                ofi15Sum += (double) (h3 - l3) / (double) (h3 + l3 + 1L);
                ofi15Cnt++;
            }
        }
        double mktR15 = r15Cnt > 0 ? (r15Sum / r15Cnt) : 0.0;
        double mktR30 = r30Cnt > 0 ? (r30Sum / r30Cnt) : 0.0;
        double mktOfi15 = ofi15Cnt > 0 ? (ofi15Sum / ofi15Cnt) : 0.0;

        ZonedDateTime dt = ZonedDateTime.ofInstant(Instant.ofEpochSecond(nowSec), ZoneOffset.UTC);
        double hrAngle = 2.0 * Math.PI * (dt.getHour() + dt.getMinute() / 60.0) / 24.0;
        double dowAngle = 2.0 * Math.PI * (dt.getDayOfWeek().getValue() - 1) / 7.0;
        int nextHr = (dt.getHour() + 1) % 24;

        long cur5mTs = (nowSec / 300L) * 300L;
        List<SnapshotRow> rows = new ArrayList<>();

        for (Map.Entry<Integer, LatestPrice> e : latestMap.entrySet())
        {
            int iid = e.getKey();
            if (iid == EXCLUDED_BOND_ID) continue;
            LatestPrice lp = e.getValue();
            if (lp == null || lp.low == null || lp.high == null || lp.low <= 0L || lp.high <= 0L) continue;
            double loNow = (double) lp.low;
            double hiNow = (double) lp.high;
            double midNow = 0.5 * (loNow + hiNow);
            if (midNow < 500.0) continue;

            long loT = lp.lowTime != null ? lp.lowTime : nowSec;
            long hiT = lp.highTime != null ? lp.highTime : nowSec;
            double loAgeMin = Math.max(0.0, (nowSec - loT) / 60.0);
            double hiAgeMin = Math.max(0.0, (nowSec - hiT) / 60.0);
            if (loAgeMin > 120.0 || hiAgeMin > 120.0) continue;

            List<PriceBucket> s5 = b5Sorted.getOrDefault(iid, Collections.emptyList());
            List<PriceBucket> s1 = b1Sorted.getOrDefault(iid, Collections.emptyList());
            if (s5.size() < 6 && s1.size() < 6) continue;

            ItemMapping mInfo = mappingsMap.get(iid);
            String name = (mInfo != null && mInfo.name != null) ? mInfo.name : ("Item #" + iid);
            boolean isMembers = mInfo == null || mInfo.members;
            int limitVal = (mInfo != null && mInfo.buyLimit != null && mInfo.buyLimit > 0) ? mInfo.buyLimit : 100;

            // Project sparse 5m buckets onto exact uniform 72-bar (6h) 5-minute grid
            Map<Long, PriceBucket> s5Map = new HashMap<>(s5.size() * 2 + 4);
            for (PriceBucket pt : s5)
            {
                s5Map.put((pt.timestamp / 300L) * 300L, pt);
            }
            long gridEnd = s5Map.containsKey(cur5mTs) ? cur5mTs : (cur5mTs - 300L);
            long gridStart = gridEnd - 71L * 300L;

            double cl = 0.0, ch = 0.0;
            long firstRecentTs = Long.MAX_VALUE;
            long lastRecentTs = Long.MIN_VALUE;
            int recentCount = 0;
            for (PriceBucket pt : s5)
            {
                if (pt.timestamp < gridStart)
                {
                    if (pt.avgLowPrice != null && pt.avgLowPrice > 0L) cl = pt.avgLowPrice;
                    if (pt.avgHighPrice != null && pt.avgHighPrice > 0L) ch = pt.avgHighPrice;
                }
                else
                {
                    if (pt.timestamp < firstRecentTs) firstRecentTs = pt.timestamp;
                    if (pt.timestamp > lastRecentTs) lastRecentTs = pt.timestamp;
                    recentCount++;
                }
            }
            long span5mSec = recentCount >= 2 ? (lastRecentTs - firstRecentTs) : 0L;

            final int n5 = 72;
            double[] ffLo = new double[n5];
            double[] ffHi = new double[n5];
            double[] ffMid = new double[n5];
            long[] vLo = new long[n5];
            long[] vHi = new long[n5];
            for (int idx = 0; idx < n5; idx++)
            {
                long gts = gridStart + idx * 300L;
                PriceBucket pt = s5Map.get(gts);
                if (pt != null)
                {
                    if (pt.avgLowPrice != null && pt.avgLowPrice > 0L) cl = pt.avgLowPrice;
                    if (pt.avgHighPrice != null && pt.avgHighPrice > 0L) ch = pt.avgHighPrice;
                    vLo[idx] = pt.lowPriceVolume;
                    vHi[idx] = pt.highPriceVolume;
                }
                ffLo[idx] = cl;
                ffHi[idx] = ch;
                ffMid[idx] = (cl > 0.0 && ch > 0.0) ? (0.5 * (cl + ch)) : (cl > 0.0 ? cl : ch);
            }

            // 1h mids, volumes, and hourly seasonality
            int n1 = s1.size();
            double[] mid1 = new double[n1];
            long[] vhi1 = new long[n1];
            long[] vlo1 = new long[n1];
            double[] hrSum = new double[24];
            int[] hrCnt = new int[24];
            for (int k = 0; k < n1; k++)
            {
                PriceBucket pt = s1.get(k);
                double lp1 = (pt.avgLowPrice != null && pt.avgLowPrice > 0L) ? pt.avgLowPrice : 0.0;
                double hp1 = (pt.avgHighPrice != null && pt.avgHighPrice > 0L) ? pt.avgHighPrice : 0.0;
                double m1 = (lp1 > 0.0 && hp1 > 0.0) ? 0.5 * (lp1 + hp1) : (lp1 > 0.0 ? lp1 : hp1);
                mid1[k] = m1;
                vhi1[k] = pt.highPriceVolume;
                vlo1[k] = pt.lowPriceVolume;
                if (k >= 1 && m1 > 0.0 && mid1[k - 1] > 0.0)
                {
                    int hr = ZonedDateTime.ofInstant(Instant.ofEpochSecond(pt.timestamp), ZoneOffset.UTC).getHour();
                    hrSum[hr] += safeRet(m1, mid1[k - 1], 0.15);
                    hrCnt[hr]++;
                }
            }

            // Group 1: Micro-trends & returns
            double retLo10m = safeRet(loNow, back(ffLo, 2, loNow), 0.25);
            double retLo30m = safeRet(loNow, back(ffLo, 6, loNow), 0.25);
            double retLo1h = safeRet(loNow, back(ffLo, 12, loNow), 0.25);
            double retLo4h = safeRet(loNow, back(ffLo, 48, loNow), 0.25);

            double retHi10m = safeRet(hiNow, back(ffHi, 2, hiNow), 0.25);
            double retHi30m = safeRet(hiNow, back(ffHi, 6, hiNow), 0.25);
            double retHi1h = safeRet(hiNow, back(ffHi, 12, hiNow), 0.25);
            double retHi4h = safeRet(hiNow, back(ffHi, 48, hiNow), 0.25);

            double retMid30m = safeRet(midNow, back(ffMid, 6, midNow), 0.25);
            double m24h = n1 >= 1 ? mid1[Math.max(0, n1 - 24)] : midNow;
            double m7d = n1 >= 1 ? mid1[Math.max(0, n1 - 168)] : midNow;
            double retMid24h = safeRet(midNow, m24h, 0.50);
            double retMid7d = safeRet(midNow, m7d, 0.80);

            double accelLo = clamp(retLo10m - 0.333 * retLo30m, -0.15, 0.15);
            double accelHi = clamp(retHi10m - 0.333 * retHi30m, -0.15, 0.15);

            // Group 2: Order-flow imbalance & volume surges
            long h5 = vHi[n5 - 1], l5 = vLo[n5 - 1];
            long h15 = sumTail(vHi, 3), l15 = sumTail(vLo, 3);
            long h30 = sumTail(vHi, 6), l30 = sumTail(vLo, 6);
            long h1h = sumTail(vHi, 12), l1h = sumTail(vLo, 12);
            long h4h = sumTail(vHi, 48), l4h = sumTail(vLo, 48);
            if (span5mSec < 3L * 3600L && n1 >= 4)
            {
                h4h = Math.max(h4h, sumTail(vhi1, 4));
                l4h = Math.max(l4h, sumTail(vlo1, 4));
                if (recentCount == 0 && n1 >= 1 && s1.get(n1 - 1).timestamp >= nowSec - 7200L)
                {
                    h1h = vhi1[n1 - 1];
                    l1h = vlo1[n1 - 1];
                }
            }
            long h24 = n1 >= 1 ? sumTail(vhi1, 24) : h4h * 6L;
            long l24 = n1 >= 1 ? sumTail(vlo1, 24) : l4h * 6L;

            if ((h4h + l4h) < 4L && (h24 + l24) < 20L) continue;

            double ofi5m = (double) (h5 - l5) / (h5 + l5 + 1.0);
            double ofi15m = (double) (h15 - l15) / (h15 + l15 + 1.0);
            double ofi30m = (double) (h30 - l30) / (h30 + l30 + 1.0);
            double ofi1h = (double) (h1h - l1h) / (h1h + l1h + 1.0);
            double ofi4h = (double) (h4h - l4h) / (h4h + l4h + 1.0);
            double ofi24h = (double) (h24 - l24) / (h24 + l24 + 1.0);

            double ofiSurge15m = ofi15m - ofi4h;
            double hiVolAccel = Math.log((h15 / 3.0 + 0.5) / (h4h / 48.0 + 0.5));
            double loVolAccel = Math.log((l15 / 3.0 + 0.5) / (l4h / 48.0 + 0.5));

            long cutoff30m = nowSec - 2100L;
            int bothCnt = 0;
            int rec30Cnt = 0;
            for (int k = s5.size() - 1; k >= 0 && rec30Cnt < 6; k--)
            {
                PriceBucket p = s5.get(k);
                if (p.timestamp < cutoff30m) break;
                rec30Cnt++;
                if (p.highPriceVolume > 0L && p.lowPriceVolume > 0L) bothCnt++;
            }
            double tradeDensity30m;
            if (rec30Cnt > 0)
            {
                tradeDensity30m = bothCnt / 6.0;
            }
            else if (s5.isEmpty() && n1 >= 1 && s1.get(n1 - 1).timestamp >= nowSec - 7200L)
            {
                tradeDensity30m = (h1h > 0L && l1h > 0L) ? 0.5 : 0.0;
            }
            else
            {
                tradeDensity30m = 0.0;
            }

            // Group 3: Spread geometry, range position & VWAP
            double spreadNow = clamp((hiNow - loNow) / midNow, -0.10, 0.40);
            double avg30Lo = avgBucketPrice(s5, 6, true, loNow);
            double avg30Hi = avgBucketPrice(s5, 6, false, hiNow);
            double spread30m = clamp((avg30Hi - avg30Lo) / midNow, -0.10, 0.40);

            double avg6Lo = avgBucketPrice(s5, 72, true, avg30Lo);
            double avg6Hi = avgBucketPrice(s5, 72, false, avg30Hi);
            double spread6h = clamp((avg6Hi - avg6Lo) / midNow, -0.10, 0.40);

            double spreadRatio = clamp(spreadNow / Math.max(spread6h, 0.002), -3.0, 6.0);
            long netMNow = GeMaths.netMargin(Math.round(loNow), Math.round(hiNow), iid, taxExempt);
            double netSpreadNow = clamp(netMNow / Math.max(loNow, 1.0), -0.15, 0.35);

            double pos6h = rangePosition(ffMid, 0, n5, midNow, 0.002);
            double pos24h = rangePosition(mid1, Math.max(0, n1 - 24), n1, midNow, 0.004);
            double pos7d = rangePosition(mid1, Math.max(0, n1 - 168), n1, midNow, 0.006);

            double pv6 = 0.0, vt6 = 0.0;
            int s5Start6h = Math.max(0, s5.size() - 72);
            for (int k = s5Start6h; k < s5.size(); k++)
            {
                PriceBucket p = s5.get(k);
                if (p.avgLowPrice != null && p.avgLowPrice > 0L && p.lowPriceVolume > 0L)
                {
                    pv6 += p.avgLowPrice * (double) p.lowPriceVolume;
                    vt6 += p.lowPriceVolume;
                }
                if (p.avgHighPrice != null && p.avgHighPrice > 0L && p.highPriceVolume > 0L)
                {
                    pv6 += p.avgHighPrice * (double) p.highPriceVolume;
                    vt6 += p.highPriceVolume;
                }
            }
            double vwap6h = vt6 > 0.0 ? (pv6 / vt6) : midNow;
            double distVwap6h = clamp((midNow - vwap6h) / midNow, -0.25, 0.25);

            double pv24 = 0.0, vt24 = 0.0;
            for (int k = Math.max(0, n1 - 24); k < n1; k++)
            {
                if (mid1[k] > 0.0)
                {
                    long vk = Math.max(1L, vhi1[k] + vlo1[k]);
                    pv24 += mid1[k] * vk;
                    vt24 += vk;
                }
            }
            double vwap24h = vt24 > 0.0 ? (pv24 / vt24) : midNow;
            double distVwap24h = clamp((midNow - vwap24h) / midNow, -0.25, 0.25);

            // Group 4: Realized volatility, freshness & reversal
            double vol1h = realizedVol(ffMid, 12);
            double vol6h = realizedVol(ffMid, 72);
            double volExp = clamp(vol1h / (vol6h + 0.0005), 0.0, 6.0);
            double reclaim = Math.max(0.0, -retLo4h) * Math.max(0.0, ofi15m) * (retLo10m > 0.0 ? 1.0 : 0.0);

            // Group 5: Cyclicality & market regime
            double itemHrSeas = hrCnt[nextHr] >= 3 ? (hrSum[nextHr] / hrCnt[nextHr]) : 0.0;
            double relStr30m = clamp(retMid30m - mktR30, -0.25, 0.25);

            // Group 6: Scale & liquidity
            double gpVol1h = Math.max(1.0, (h1h + l1h) * midNow);
            double gpVol24h = Math.max(1.0, (h24 + l24) * midNow);

            // Group 7: Breakout step counts, volume heat & VWAP skew
            int loUps = 0, hiUps = 0;
            int startK = Math.max(1, n5 - 6);
            for (int k = startK; k < n5; k++)
            {
                if (ffLo[k] > 0.0 && ffLo[k - 1] > 0.0)
                {
                    if (ffLo[k] > ffLo[k - 1]) loUps++;
                    else if (ffLo[k] < ffLo[k - 1]) loUps--;
                }
                if (ffHi[k] > 0.0 && ffHi[k - 1] > 0.0)
                {
                    if (ffHi[k] > ffHi[k - 1]) hiUps++;
                    else if (ffHi[k] < ffHi[k - 1]) hiUps--;
                }
            }
            double denomK = Math.max(1.0, (double) (n5 - startK));
            double lowStepUp = loUps / denomK;
            double highStepUp = hiUps / denomK;
            double avg1hVol = (h24 + l24) / 24.0;
            double volHeat = Math.log((h1h + l1h + 1.0) / (avg1hVol + 1.0));
            double spreadSkew = clamp(((hiNow - vwap6h) - (vwap6h - loNow)) / midNow, -0.25, 0.25);
            double buyPressureImpact = clamp(ofi15m * Math.min(0.10, vol1h) * 20.0, -2.0, 2.0);

            double[] vec = new double[]{
                retLo10m, retLo30m, retLo1h, retLo4h,
                retHi10m, retHi30m, retHi1h, retHi4h,
                retMid24h, retMid7d, accelLo, accelHi,
                ofi5m, ofi15m, ofi30m, ofi1h, ofi4h, ofi24h,
                ofiSurge15m, clamp(hiVolAccel, -4.0, 4.0), clamp(loVolAccel, -4.0, 4.0),
                tradeDensity30m,
                spreadNow, spread30m, spread6h, spreadRatio, netSpreadNow,
                clamp(pos6h, -0.5, 1.5), clamp(pos24h, -0.5, 1.5), clamp(pos7d, -0.5, 1.5),
                distVwap6h, distVwap24h,
                Math.min(0.25, vol1h), Math.min(0.25, vol6h), volExp,
                Math.log1p(loAgeMin), Math.log1p(hiAgeMin), Math.min(0.25, reclaim),
                Math.sin(hrAngle), Math.cos(hrAngle), Math.sin(dowAngle), Math.cos(dowAngle),
                clamp(itemHrSeas, -0.10, 0.10), clamp(mktR15, -0.10, 0.10),
                clamp(mktOfi15, -1.0, 1.0), relStr30m,
                Math.log(Math.max(midNow, 1.0)), Math.log(gpVol1h), Math.log(gpVol24h),
                Math.log(Math.max((double) limitVal, 1.0)), Math.log1p(l4h / 240.0), Math.log1p(h4h / 240.0),
                lowStepUp, highStepUp, clamp(volHeat, -4.0, 4.0), spreadSkew, buyPressureImpact
            };

            double ref1hLo = avg30Lo;
            double ref1hHi = avg30Hi;
            if (n1 >= 1)
            {
                PriceBucket last1h = s1.get(n1 - 1);
                if (last1h.avgLowPrice != null && last1h.avgLowPrice > 0.0) ref1hLo = last1h.avgLowPrice;
                if (last1h.avgHighPrice != null && last1h.avgHighPrice > 0.0) ref1hHi = last1h.avgHighPrice;
            }

            rows.add(new SnapshotRow(iid, name, isMembers, limitVal, loNow, hiNow, midNow,
                avg30Lo, avg30Hi, ref1hLo, ref1hHi, loAgeMin, vec));
        }
        return rows;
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
        String staleReason
    )
    {
        return allocate(req, wiki, buyLimits, nowSec, playerBlocklist, skippedItems, costBasisByItem, dataStale, staleReason, null);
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
        Map<Integer, LivePrediction> preds = rescoreAll(wiki, nowSec, false);
        Map<Integer, LatestPrice> latestSnap = wiki != null ? wiki.getLatestPrices() : Collections.emptyMap();

        boolean members = req.members;
        boolean effectiveMembers = members && !req.f2pOnly;
        int totalSlots = members ? 8 : 3;
        long coins = req.coins;
        RiskProfile rp = req.riskProfile != null ? req.riskProfile : RiskProfile.BALANCED;
        int adjustMin = req.adjustIntervalMinutes > 0 ? req.adjustIntervalMinutes : 30;
        boolean sellOnly = req.sellOnly;
        long minProfitGp = Math.max(0L, req.minPredictedProfitGp);
        int reservedSlots = Math.max(0, Math.min(totalSlots - 1, req.reservedSlots));
        int cashReservePct = Math.max(0, Math.min(90, req.cashReservePct));

        Set<Integer> blocked = new HashSet<>();
        if (playerBlocklist != null) blocked.addAll(playerBlocklist);
        blocked.add(EXCLUDED_BOND_ID);
        Set<Integer> skipped = skippedItems != null ? skippedItems : Collections.emptySet();
        Map<Integer, Long> costs = costBasisByItem != null ? costBasisByItem : Collections.emptyMap();

        // Build 4h buy limit usage map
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

        double maxCrash, minCw, crashMult, maxSlotPct, minDrift;
        if (rp == RiskProfile.SAFE)
        {
            maxCrash = 0.12; minCw = 0.58; crashMult = 1.45; maxSlotPct = 0.25; minDrift = 0.0001;
        }
        else if (rp == RiskProfile.AGGRESSIVE)
        {
            maxCrash = 0.20; minCw = 0.48; crashMult = 0.90; maxSlotPct = 0.38; minDrift = -0.0005;
        }
        else
        {
            maxCrash = 0.15; minCw = 0.53; crashMult = 1.15; maxSlotPct = 0.30; minDrift = -0.0002;
        }

        double modifyAfterMin = adjustMin <= 5 ? 4.0 : (adjustMin <= 30 ? 10.0 : 25.0);
        double buyOutbidMin = adjustMin <= 5 ? 2.0 : (adjustMin <= 30 ? 6.0 : 15.0);
        double buyStaleMin = adjustMin <= 5 ? 6.0 : (adjustMin <= 30 ? 15.0 : 40.0);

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

        // 1. Evaluate open GE offers
        for (OpenOffer o : activeOffers)
        {
            int slot = o.slot;
            int iid = o.itemId;
            String st = o.state.toUpperCase(Locale.ROOT);
            long price = o.price;
            int total = o.total;
            int filled = o.filled;
            long spent = o.spent;
            long remQty = Math.max(1L, total - filled);
            double elapsedMin = Math.max(0.0, (nowSec - o.updatedAt) / 60.0);

            LivePrediction pred = preds.get(iid);
            LatestPrice lp = latestSnap.get(iid);
            String itemName = pred != null ? pred.itemName : (wiki != null ? wiki.getItemName(iid) : ("Item #" + iid));
            long curLow = pred != null ? pred.lastLow : (lp != null && lp.low != null ? lp.low : price);
            long curHigh = pred != null ? pred.lastHigh : (lp != null && lp.high != null ? lp.high : price);
            PricePair modePair = pred != null ? priceForAdjustMode(pred, adjustMin, taxExempt) : new PricePair(curLow, curHigh, 0L);
            long modeBuy = modePair.buyPrice;
            long modeSell = modePair.sellPrice;

            if ("BOUGHT".equals(st) && filled > 0)
            {
                long avgBuy = spent > 0L ? (spent / filled) : price;
                long beSell = breakEvenSell(avgBuy, iid, taxExempt);
                long sellTarget = Math.max(beSell, pred != null ? modeSell : curHigh);
                if (sellOnly) sellTarget = Math.max(1L, curHigh - 1L);
                long expP = GeMaths.netMargin(avgBuy, sellTarget, iid, taxExempt) * filled;
                Suggestion s = makeSuggestion("sell", slot, iid, itemName, sellTarget, filled, expP, 12,
                    pred != null ? pred.condWinProb : 0.78,
                    String.format(Locale.US, "Buy complete · sell into Alpha v5 target (30m trend %+.2f%%)",
                        pred != null ? pred.predDrift30m * 100.0 : 0.0),
                    expP < 0L, sellTarget,
                    pred != null ? pred.predDrift30m : 0.0,
                    pred != null ? pred.crashProb : 0.0);
                suggestions.add(s);
                continue;
            }

            if ("BUYING".equals(st))
            {
                if (sellOnly)
                {
                    if (filled > 0)
                    {
                        long avgBuy = spent > 0L ? (spent / filled) : price;
                        long sellP = Math.max(1L, curHigh - 1L);
                        suggestions.add(makeSuggestion("sell", slot, iid, itemName, sellP, filled,
                            GeMaths.netMargin(avgBuy, sellP, iid, taxExempt) * filled, 5, 0.85,
                            "Sell-only mode: cancel open buy and sell filled items", false, sellP, 0.0, 0.0));
                    }
                    else
                    {
                        suggestions.add(makeSuggestion("cancel", slot, iid, itemName, price, remQty,
                            0L, 1, 0.95, "Sell-only mode active: abort open buy offer", false, 0L, 0.0, 0.0));
                    }
                    continue;
                }

                if (pred != null)
                {
                    if (pred.crashProb >= 0.30 || GeMaths.netMargin(price, modeSell, iid, taxExempt) <= 0L)
                    {
                        suggestions.add(makeSuggestion("cancel", slot, iid, itemName, price, remQty, 0L, 1, 0.90,
                            String.format(Locale.US, "Alpha v5 Crash-Shield (%.0f%% crash risk / negative margin)", pred.crashProb * 100.0),
                            false, 0L, pred.predDrift30m, pred.crashProb));
                        continue;
                    }

                    long targetBuy = modeBuy;
                    long minMove = Math.max(1L, (long) (price * 0.0008));
                    boolean sharpOutbid = adjustMin <= 5 && elapsedMin >= 1.0 && curLow > (long) (price * 1.0025);
                    boolean activelyOutbid = (elapsedMin >= buyOutbidMin || sharpOutbid)
                        && (curLow > price || targetBuy > price + minMove)
                        && targetBuy >= price + minMove;
                    boolean staleBuy = elapsedMin >= buyStaleMin && Math.abs(targetBuy - price) >= minMove;
                    long newM = GeMaths.netMargin(targetBuy, modeSell, iid, taxExempt);
                    if ((activelyOutbid || staleBuy) && newM > 0L && pred.crashProb <= maxCrash * 1.25)
                    {
                        if (crowdTracker != null && activelyOutbid && filled == 0)
                        {
                            crowdTracker.recordOutbid(iid, nowSec);
                        }
                        suggestions.add(makeSuggestion("reprice", slot, iid, itemName, targetBuy, remQty,
                            newM * remQty, 10, pred.condWinProb,
                            String.format(Locale.US, "Outbid — modify buy -> %s gp (30m trend %+.2f%%, %.0f%% crash)",
                                NF.format(targetBuy), pred.predDrift30m * 100.0, pred.crashProb * 100.0),
                            false, modeSell, pred.predDrift30m, pred.crashProb));
                    }
                    else if (elapsedMin >= modifyAfterMin
                        && curLow > price + Math.max(1L, (long) (price * 0.003))
                        && (newM <= 0L || pred.crashProb > maxCrash * 1.25))
                    {
                        if (crowdTracker != null && filled == 0)
                        {
                            crowdTracker.recordOutbid(iid, nowSec);
                        }
                        suggestions.add(makeSuggestion("cancel", slot, iid, itemName, price, remQty, 0L, 1, 0.88,
                            "Market ran away (low " + NF.format(curLow) + " gp > bid) — abort to free slot",
                            false, 0L, pred.predDrift30m, pred.crashProb));
                    }
                }
                continue;
            }

            if ("SELLING".equals(st))
            {
                Long knownCostObj = costs.get(iid);
                boolean hasKnownCost = knownCostObj != null && knownCostObj > 0L;
                long costBasis = hasKnownCost ? knownCostObj : curLow;
                long beSell = hasKnownCost ? breakEvenSell(knownCostObj, iid, taxExempt) : 1L;
                long crashRef = hasKnownCost ? beSell : price;
                double d15 = pred != null ? pred.predDrift15m : 0.0;
                double crP = pred != null ? pred.crashProb : 0.10;
                double d30 = pred != null ? pred.predDrift30m : 0.0;
                long marketAsk = Math.max(1L, curHigh - 1L);
                long robustAsk = Math.max(1L, Math.round(pred != null ? effectiveSellHigh(pred) : (double) curHigh) - 1L);
                double breakEvenAfterMin = adjustMin <= 5 ? 18.0 : (adjustMin <= 30 ? 35.0 : 60.0);
                long minProfitSell = hasKnownCost
                    ? (beSell + Math.max(1L, Math.round(costBasis * 0.0020)))
                    : 1L;

                if (sellOnly && elapsedMin >= 3.0 && marketAsk < price)
                {
                    long nm = GeMaths.netMargin(costBasis, marketAsk, iid, taxExempt);
                    suggestions.add(makeSuggestion("reprice", slot, iid, itemName, marketAsk, remQty,
                        nm * remQty, 5, 0.85,
                        "Sell-only: modify sell -> " + NF.format(marketAsk) + " gp",
                        hasKnownCost && nm < 0L, 0L, d30, crP));
                    continue;
                }

                if ((crP >= 0.38 && d15 < -0.0035 && curHigh < crashRef * 0.992)
                    || (elapsedMin >= 45.0 && d15 < -0.0015 && curHigh < crashRef * 0.990))
                {
                    if (marketAsk < price)
                    {
                        long nm = GeMaths.netMargin(costBasis, marketAsk, iid, taxExempt);
                        suggestions.add(makeSuggestion("reprice", slot, iid, itemName, marketAsk, remQty,
                            nm * remQty, 8, 0.80,
                            String.format(Locale.US, "Crash-Shield cut (%.0f%% risk, 15m %+.2f%%): modify -> %s gp",
                                crP * 100.0, d15 * 100.0, NF.format(marketAsk)),
                            true, 0L, d30, crP));
                    }
                    continue;
                }

                if (elapsedMin <= 15.0 && d15 > 0.0040 && curHigh > (long) (price * 1.005))
                {
                    long nm = GeMaths.netMargin(costBasis, curHigh, iid, taxExempt);
                    suggestions.add(makeSuggestion("reprice", slot, iid, itemName, curHigh, remQty,
                        nm * remQty, 12, 0.80,
                        String.format(Locale.US, "Rally trailing UP (15m %+.2f%%): modify -> %s gp",
                            d15 * 100.0, NF.format(curHigh)),
                        false, 0L, d30, crP));
                    continue;
                }

                if (elapsedMin >= modifyAfterMin)
                {
                    long floorSell = hasKnownCost
                        ? (elapsedMin >= breakEvenAfterMin ? beSell : minProfitSell)
                        : 1L;
                    long target = hasKnownCost ? Math.max(floorSell, robustAsk) : robustAsk;
                    long minDrop = Math.max(1L, (long) (price * 0.0012));
                    if (target <= price - minDrop)
                    {
                        long nm = GeMaths.netMargin(costBasis, target, iid, taxExempt);
                        String reason;
                        if (!hasKnownCost)
                        {
                            reason = "Modify sell -> " + NF.format(target) + " gp (track active market ask)";
                        }
                        else if (elapsedMin < breakEvenAfterMin && target == minProfitSell)
                        {
                            reason = "Profit-guarded modify -> " + NF.format(target) + " gp (holds +0.2% min profit)";
                        }
                        else if (target == beSell)
                        {
                            reason = "Stale sell -> break-even " + NF.format(target) + " gp (free slot without loss)";
                        }
                        else
                        {
                            reason = "Modify sell -> " + NF.format(target) + " gp (track robust market ask)";
                        }
                        suggestions.add(makeSuggestion("reprice", slot, iid, itemName, target, remQty,
                            nm * remQty, 10, 0.84, reason, false, 0L, d30, crP));
                    }
                }
            }
        }

        // 2. Held inventory + opt-in bank sells (with partial-buy sell guard)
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
        List<Map.Entry<Integer, Long>> heldSorted = new ArrayList<>(held.entrySet());
        heldSorted.sort((a, b) -> {
            LivePrediction pa = preds.get(a.getKey());
            LivePrediction pb = preds.get(b.getKey());
            long va = pa != null ? pa.lastHigh * a.getValue() : 0L;
            long vb = pb != null ? pb.lastHigh * b.getValue() : 0L;
            return Long.compare(vb, va);
        });
        for (Map.Entry<Integer, Long> e : heldSorted)
        {
            if (freeSlots.isEmpty()) break;
            int iid = e.getKey();
            long qty = e.getValue();
            if (blocked.contains(iid) || skipped.contains(iid)) continue;
            if (!sellOnly && openBuyingIds.contains(iid)) continue;
            LivePrediction pred = preds.get(iid);
            if (pred == null) continue;
            if (!effectiveMembers && pred.members) continue;

            Long costObj = costs.get(iid);
            long modeSellHeld = priceForAdjustMode(pred, adjustMin, taxExempt).sellPrice;
            long sellP;
            if (sellOnly)
            {
                sellP = Math.max(1L, pred.lastHigh - 1L);
            }
            else if (costObj != null && costObj > 0L)
            {
                long beSell = breakEvenSell(costObj, iid, taxExempt);
                sellP = Math.max(beSell, modeSellHeld);
                if (pred.crashProb >= 0.38 && pred.predDrift15m < -0.003)
                {
                    sellP = Math.max(1L, pred.lastHigh - 1L);
                }
            }
            else
            {
                sellP = modeSellHeld;
            }
            long refCost = (costObj != null && costObj > 0L) ? costObj : pred.lastLow;
            long expP = GeMaths.netMargin(refCost, sellP, iid, taxExempt) * qty;
            int slot = freeSlots.remove(0);
            suggestions.add(makeSuggestion("sell", slot, iid, pred.itemName, sellP, qty, expP, 12,
                pred.condWinProb,
                String.format(Locale.US, "Sell held items · Alpha v5 target (30m trend %+.2f%%)", pred.predDrift30m * 100.0),
                expP < 0L, sellP, pred.predDrift30m, pred.crashProb));
            activeItemIds.add(iid);
        }

        // 3. New Alpha v5 Queue-Priority BUY suggestions (Tier-1 + Tier-2 slot filler + Anti-Crowd ranking)
        int buySlotBudget = Math.max(0, freeSlots.size() - reservedSlots);
        long usableCash = (long) (coins * (1.0 - cashReservePct / 100.0));
        long maxItemCash = (long) (usableCash * maxSlotPct);

        if (!dataStale && !sellOnly && buySlotBudget > 0 && usableCash > 50_000L)
        {
            long effMinProfit = minProfitGp > 0L
                ? minProfitGp
                : Math.min(50_000L, Math.max(5_000L, (long) (usableCash * 0.00005)));

            List<RankedCand> rankedT1 = new ArrayList<>();
            List<RankedCand> rankedT2 = new ArrayList<>();

            for (LivePrediction p : preds.values())
            {
                int iid = p.itemId;
                if (activeItemIds.contains(iid) || blocked.contains(iid) || skipped.contains(iid)) continue;
                if (!effectiveMembers && p.members) continue;
                if (adjustMin <= 30 && p.lastHigh <= p.lastLow) continue;

                PricePair pp = priceForAdjustMode(p, adjustMin, taxExempt);
                long bp = pp.buyPrice;
                long sp = pp.sellPrice;
                long unitM = pp.netMarginGp;
                double nomRoi = (double) unitM / Math.max((double) bp, 1.0);
                if (unitM <= 0L || nomRoi < 0.0018 || nomRoi > 0.15) continue;

                double minRate = Math.min(p.loRatePerMin, p.hiRatePerMin);
                if (bp < 5_000_000L)
                {
                    if (p.tradeDensity30m < 0.20 && minRate < 0.25) continue;
                }
                else if (bp < 25_000_000L)
                {
                    if (p.tradeDensity30m < 0.15 && minRate < 0.12) continue;
                }
                else
                {
                    if (minRate < 0.08) continue;
                }

                long remLim = Math.max(0L, p.buyLimit - buyLimUsed.getOrDefault(iid, 0L));
                if (remLim <= 0L) continue;

                long liqCap = Math.max(1L, Math.round(minRate * 55.0 * 0.55));
                if (p.buyLimit <= 15)
                {
                    liqCap = Math.min(p.buyLimit, Math.max(2L, liqCap));
                }

                long qty = Math.min(remLim, Math.min(liqCap, Math.min(maxItemCash / bp, usableCash / bp)));
                if (qty <= 0L) continue;
                long expProfit = unitM * qty;
                if (expProfit < effMinProfit) continue;

                double estBuyMin = Math.max(5.0, qty / Math.max(p.loRatePerMin * 0.35, 0.05));
                double estSellMin = Math.max(5.0, qty / Math.max(p.hiRatePerMin * 0.35, 0.05));
                double estCycleHr = Math.max(0.15, Math.min(1.5, (estBuyMin + estSellMin) / 60.0));
                int etaMin = Math.max(5, (int) Math.round(estCycleHr * 60.0));

                double crashLoss = GeMaths.geTax(bp, iid, taxExempt) + bp * Math.max(0.012, p.vol1h * 1.8);
                double evUnit = p.condWinProb * unitM - crashMult * p.crashProb * crashLoss;
                double crowdMult = crowdTracker != null ? crowdTracker.evMultiplier(iid, nowSec) : 1.0;
                boolean heavilyCrowded = crowdTracker != null && crowdTracker.isHeavilyCrowded(iid, nowSec);

                if (!heavilyCrowded
                    && p.predDrift30m >= minDrift
                    && p.predDrift15m >= -0.0012
                    && p.crashProb <= maxCrash
                    && p.buyFillProb >= 0.30
                    && p.condWinProb >= minCw
                    && p.condRoi >= 0.0
                    && evUnit > 0.0)
                {
                    double evGpHr = ((p.buyFillProb * evUnit * qty) / estCycleHr) * crowdMult;
                    rankedT1.add(new RankedCand(evGpHr, p, bp, sp, unitM, qty, etaMin));
                    continue;
                }

                if (p.predDrift30m >= minDrift - 0.0010
                    && p.predDrift15m >= -0.0020
                    && p.crashProb <= maxCrash * 1.25
                    && p.buyFillProb >= 0.25
                    && p.condWinProb >= Math.max(0.42, minCw - 0.08))
                {
                    double evSoft = p.condWinProb * unitM - (crashMult * 0.75) * p.crashProb * crashLoss;
                    if (evSoft > 0.0)
                    {
                        double evGpHr = ((p.buyFillProb * evSoft * qty) / estCycleHr) * crowdMult;
                        rankedT2.add(new RankedCand(evGpHr, p, bp, sp, unitM, qty, etaMin));
                    }
                }
            }

            rankedT1.sort((a, b) -> Double.compare(b.evGpHr, a.evGpHr));
            rankedT2.sort((a, b) -> Double.compare(b.evGpHr, a.evGpHr));
            List<RankedCand> ranked = new ArrayList<>(rankedT1.size() + rankedT2.size());
            ranked.addAll(rankedT1);
            ranked.addAll(rankedT2);

            long remCash = usableCash;
            for (RankedCand c : ranked)
            {
                if (buySlotBudget <= 0 || remCash <= 0L) break;
                long qty = Math.min(c.qty, remCash / c.buyPrice);
                if (qty <= 0L) continue;
                long expProfit = c.unitMargin * qty;
                if (expProfit < effMinProfit) continue;
                int slot = freeSlots.remove(0);
                remCash -= qty * c.buyPrice;
                buySlotBudget--;

                LivePrediction p = c.pred;
                String crowdNote = (crowdTracker != null && crowdTracker.getDecayedCrowdScore(p.itemId, nowSec) >= 1.5)
                    ? " · contested"
                    : "";
                Suggestion s = makeSuggestion("buy", slot, p.itemId, p.itemName, c.buyPrice, qty, expProfit,
                    c.etaMin, p.condWinProb,
                    String.format(Locale.US, "Alpha v5 · 30m trend %+.2f%% · %.0f%% win · %.0f%% crash%s",
                        p.predDrift30m * 100.0, p.condWinProb * 100.0, p.crashProb * 100.0, crowdNote),
                    false, c.sellPrice, p.predDrift30m, p.crashProb);
                s.manipScore = p.crashProb;
                s.passedFilters.add(String.format(Locale.US, "30m Trend: %+.2f%%", p.predDrift30m * 100.0));
                s.passedFilters.add(String.format(Locale.US, "15m OFI: %+.2f | 24h OFI: %+.2f", p.ofi15m, p.ofi24h));
                s.passedFilters.add(String.format(Locale.US, "Post-Buy Win Prob: %.1f%%", p.condWinProb * 100.0));
                s.passedFilters.add(String.format(Locale.US, "Crash-Shield Risk: %.1f%%", p.crashProb * 100.0));
                if (crowdTracker != null)
                {
                    s.passedFilters.add("Anti-Crowd: " + crowdTracker.statusSummary(p.itemId, nowSec));
                }
                s.passedFilters.add("Est. Sell Target: " + NF.format(c.sellPrice) + " gp");
                suggestions.add(s);
            }
        }

        AllocationResult res = new AllocationResult();
        res.suggestions = suggestions;
        res.dataStale = dataStale;
        res.staleReason = staleReason;
        res.generatedAt = nowSec;
        res.mlActive = true;
        res.engineLabel = "Alpha v5";
        return res;
    }

    private static Suggestion makeSuggestion(
        String type, int slot, int itemId, String itemName, long price, long qty, long expectedProfit,
        int etaMin, double confidence, String reason, boolean isCutLoss, long sellTarget,
        double predDrift30m, double crashProb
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
        s.predDrift30m = predDrift30m;
        s.crashProb = crashProb;
        return s;
    }

    private static double bucketMid(PriceBucket pt)
    {
        double lo = (pt.avgLowPrice != null && pt.avgLowPrice > 0L) ? pt.avgLowPrice : 0.0;
        double hi = (pt.avgHighPrice != null && pt.avgHighPrice > 0L) ? pt.avgHighPrice : 0.0;
        return (lo > 0.0 && hi > 0.0) ? 0.5 * (lo + hi) : (lo > 0.0 ? lo : hi);
    }

    private static double back(double[] arr, int steps, double fallback)
    {
        int idx = arr.length - 1 - steps;
        if (idx >= 0 && arr[idx] > 0.0) return arr[idx];
        for (double v : arr)
        {
            if (v > 0.0) return v;
        }
        return fallback;
    }

    private static long sumTail(long[] arr, int count)
    {
        long s = 0L;
        int start = Math.max(0, arr.length - count);
        for (int i = start; i < arr.length; i++) s += arr[i];
        return s;
    }

    private static double avgBucketPrice(List<PriceBucket> list, int tailCount, boolean low, double fallback)
    {
        double sum = 0.0;
        int cnt = 0;
        int start = Math.max(0, list.size() - tailCount);
        for (int i = start; i < list.size(); i++)
        {
            Double val = low ? list.get(i).avgLowPrice : list.get(i).avgHighPrice;
            if (val != null && val > 0.0)
            {
                sum += val;
                cnt++;
            }
        }
        return cnt > 0 ? (sum / cnt) : fallback;
    }

    private static double rangePosition(double[] arr, int start, int end, double midNow, double minSpanFrac)
    {
        double mn = Double.POSITIVE_INFINITY;
        double mx = Double.NEGATIVE_INFINITY;
        for (int i = start; i < end; i++)
        {
            if (arr[i] > 0.0)
            {
                if (arr[i] < mn) mn = arr[i];
                if (arr[i] > mx) mx = arr[i];
            }
        }
        if (mn == Double.POSITIVE_INFINITY) return 0.5;
        return (midNow - mn) / Math.max(mx - mn, midNow * minSpanFrac);
    }

    private static double realizedVol(double[] arr, int win)
    {
        int start = Math.max(0, arr.length - (win + 1));
        int len = arr.length - start;
        if (len < 2) return 0.004;
        double sq = 0.0;
        for (int j = start + 1; j < arr.length; j++)
        {
            if (arr[j - 1] > 0.0)
            {
                double rk = (arr[j] - arr[j - 1]) / arr[j - 1];
                sq += rk * rk;
            }
        }
        return Math.sqrt(sq / (len - 1));
    }

    private static double safeRet(double a, double b, double clip)
    {
        if (b <= 0.0 || a <= 0.0) return 0.0;
        return clamp((a - b) / b, -clip, clip);
    }

    private static double clamp(double v, double lo, double hi)
    {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
