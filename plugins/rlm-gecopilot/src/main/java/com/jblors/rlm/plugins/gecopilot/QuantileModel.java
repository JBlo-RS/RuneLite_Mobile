package com.jblors.rlm.plugins.gecopilot;

import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemFeatures;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.runelite.client.RuneLite;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pure-Java LightGBM Quantile Regression inference engine (zero external ML runtime needed).
 *
 * Loads 6 trained gradient-boosted quantile ensembles (low_p25, low_p50, low_p75,
 * high_p25, high_p50, high_p75) exported from Python LightGBM:
 *  - First checks ~/.runelite/ge-copilot/quantile_model.json (allows hot retraining without rebuild)
 *  - Falls back to bundled classpath resource quantile_model.json inside the plugin JAR
 *
 * All tree nodes are flattened into primitive arrays for zero-allocation, sub-millisecond inference.
 */
public final class QuantileModel
{
    private static final Logger log = LoggerFactory.getLogger(QuantileModel.class);
    public static final int NUM_FEATURES = 24;

    public static final class QuantileForecast
    {
        public final double lowP25;
        public final double lowP50;
        public final double lowP75;
        public final double highP25;
        public final double highP50;
        public final double highP75;

        public QuantileForecast(
            double lowP25, double lowP50, double lowP75,
            double highP25, double highP50, double highP75
        )
        {
            this.lowP25 = lowP25;
            this.lowP50 = lowP50;
            this.lowP75 = lowP75;
            this.highP25 = highP25;
            this.highP50 = highP50;
            this.highP75 = highP75;
        }
    }

    /** Flattened LightGBM decision tree for fast primitive-array evaluation. */
    private static final class FlatTree
    {
        final int[] feature;   // -1 for leaf
        final double[] thresh; // split threshold or leaf value
        final int[] left;
        final int[] right;

        FlatTree(int[] feature, double[] thresh, int[] left, int[] right)
        {
            this.feature = feature;
            this.thresh = thresh;
            this.left = left;
            this.right = right;
        }

        double eval(double[] x)
        {
            int idx = 0;
            while (feature[idx] >= 0)
            {
                int fi = feature[idx];
                double val = (fi < x.length) ? x[fi] : 0.0;
                idx = (val <= thresh[idx]) ? left[idx] : right[idx];
            }
            return thresh[idx];
        }
    }

    private final boolean loaded;
    private final long trainedAt;
    private final int trainRows;
    private final FlatTree[] lowP25Trees;
    private final FlatTree[] lowP50Trees;
    private final FlatTree[] lowP75Trees;
    private final FlatTree[] highP25Trees;
    private final FlatTree[] highP50Trees;
    private final FlatTree[] highP75Trees;

    private QuantileModel(
        boolean loaded,
        long trainedAt,
        int trainRows,
        FlatTree[] lowP25Trees,
        FlatTree[] lowP50Trees,
        FlatTree[] lowP75Trees,
        FlatTree[] highP25Trees,
        FlatTree[] highP50Trees,
        FlatTree[] highP75Trees
    )
    {
        this.loaded = loaded;
        this.trainedAt = trainedAt;
        this.trainRows = trainRows;
        this.lowP25Trees = lowP25Trees;
        this.lowP50Trees = lowP50Trees;
        this.lowP75Trees = lowP75Trees;
        this.highP25Trees = highP25Trees;
        this.highP50Trees = highP50Trees;
        this.highP75Trees = highP75Trees;
    }

    public static QuantileModel loadDefault()
    {
        // 1. Check user override in ~/.runelite/ge-copilot/quantile_model.json
        try
        {
            File userFile = new File(new File(RuneLite.RUNELITE_DIR, "ge-copilot"), "quantile_model.json");
            if (userFile.isFile() && userFile.length() > 100)
            {
                try (InputStream is = new FileInputStream(userFile))
                {
                    QuantileModel m = loadFromStream(is);
                    if (m.isLoaded())
                    {
                        log.info("Loaded user-trained LightGBM quantile model ({} rows) from {}", m.trainRows, userFile);
                        return m;
                    }
                }
            }
        }
        catch (Throwable ignored)
        {
        }

        // 2. Load bundled quantile_model.json from plugin resources
        try (InputStream is = QuantileModel.class.getResourceAsStream("quantile_model.json"))
        {
            if (is != null)
            {
                QuantileModel m = loadFromStream(is);
                if (m.isLoaded())
                {
                    log.info("Loaded bundled LightGBM quantile model ({} rows)", m.trainRows);
                    return m;
                }
            }
        }
        catch (Throwable t)
        {
            log.warn("Could not load quantile_model.json, falling back to EWMA: {}", t.getMessage());
        }
        return empty();
    }

    public static QuantileModel empty()
    {
        return new QuantileModel(false, 0L, 0, null, null, null, null, null, null);
    }

    public static QuantileModel loadFromStream(InputStream is)
    {
        try (InputStreamReader r = new InputStreamReader(is, StandardCharsets.UTF_8))
        {
            JsonObject root = new JsonParser().parse(r).getAsJsonObject();
            JsonObject models = root.getAsJsonObject("models");
            if (models == null)
            {
                return empty();
            }
            long trained = root.has("trained_at") ? root.get("trained_at").getAsLong() : 0L;
            int rows = root.has("train_rows") ? root.get("train_rows").getAsInt() : 0;
            FlatTree[] l25 = parseEnsemble(models.getAsJsonArray("low_p25"));
            FlatTree[] l50 = parseEnsemble(models.getAsJsonArray("low_p50"));
            FlatTree[] l75 = parseEnsemble(models.getAsJsonArray("low_p75"));
            FlatTree[] h25 = parseEnsemble(models.getAsJsonArray("high_p25"));
            FlatTree[] h50 = parseEnsemble(models.getAsJsonArray("high_p50"));
            FlatTree[] h75 = parseEnsemble(models.getAsJsonArray("high_p75"));
            if (l25.length == 0 || l50.length == 0 || l75.length == 0
                || h25.length == 0 || h50.length == 0 || h75.length == 0)
            {
                return empty();
            }
            return new QuantileModel(true, trained, rows, l25, l50, l75, h25, h50, h75);
        }
        catch (Throwable t)
        {
            log.warn("Failed parsing quantile_model.json: {}", t.getMessage());
            return empty();
        }
    }

    public boolean isLoaded()
    {
        return loaded;
    }

    public long getTrainedAt()
    {
        return trainedAt;
    }

    public int getTrainRows()
    {
        return trainRows;
    }

    /**
     * Predicts (lowP25, lowP50, lowP75, highP25, highP50, highP75) in GP for the next 30m window.
     * Returns null if required EWMA features are not yet populated or model is unavailable.
     */
    public QuantileForecast predict(ItemFeatures f)
    {
        if (!loaded || f == null || f.ewmaLow6h == null || f.ewmaHigh6h == null
            || f.ewmaLow6h <= 0.0 || f.ewmaHigh6h <= 0.0)
        {
            return null;
        }
        double ewLow = f.ewmaLow6h;
        double ewHigh = f.ewmaHigh6h;
        double mid = 0.5 * (ewLow + ewHigh);
        if (mid <= 0.0)
        {
            return null;
        }

        double obsLow = f.avg5mLow != null ? f.avg5mLow : (f.low != null ? f.low.doubleValue() : ewLow);
        double obsHigh = f.avg5mHigh != null ? f.avg5mHigh : (f.high != null ? f.high.doubleValue() : ewHigh);

        long lowAgeSec = (f.asOf > 0 && f.lowTime != null && f.asOf >= f.lowTime) ? (f.asOf - f.lowTime) : 0L;
        long highAgeSec = (f.asOf > 0 && f.highTime != null && f.asOf >= f.highTime) ? (f.asOf - f.highTime) : 0L;
        double lowAgeMin = f.avg5mLow != null ? 2.5 : (lowAgeSec / 60.0);
        double highAgeMin = f.avg5mHigh != null ? 2.5 : (highAgeSec / 60.0);

        double sigLow = f.sigmaLow6h > 0.0 ? f.sigmaLow6h : ewLow * 0.004;
        double sigHigh = f.sigmaHigh6h > 0.0 ? f.sigmaHigh6h : ewHigh * 0.004;
        double medSpread = (f.medianSpread24h != null && f.medianSpread24h > 0.001) ? f.medianSpread24h : 0.02;

        long volTot = Math.max(1L, f.vol24hTotal);
        double gpVol24 = Math.max(1.0, volTot * mid);
        double bsRatio = (f.vol24hHigh + 1.0) / (f.vol24hLow + 1.0);
        double spreadEwma = (ewHigh - ewLow) / mid;
        double spreadCurr = (obsHigh - obsLow) / mid;
        double spreadRatio = clamp(spreadCurr / Math.max(medSpread, 0.001), -5.0, 10.0);

        double ema30Low = f.ema30mLow != null ? f.ema30mLow : obsLow;
        double ema30High = f.ema30mHigh != null ? f.ema30mHigh : obsHigh;

        double[] x = new double[NUM_FEATURES];
        x[0] = Math.log(Math.max(mid, 1.0));
        x[1] = Math.log((double) volTot);
        x[2] = Math.log(gpVol24);
        x[3] = Math.log(clamp(bsRatio, 0.05, 20.0));
        x[4] = clamp(spreadEwma, -0.2, 0.5);
        x[5] = clamp(spreadCurr, -0.2, 0.5);
        x[6] = spreadRatio;
        x[7] = clamp((obsLow - ewLow) / mid, -0.25, 0.25);
        x[8] = clamp((obsHigh - ewHigh) / mid, -0.25, 0.25);
        x[9] = Math.log(1.0 + clamp(lowAgeMin, 0.0, 240.0));
        x[10] = Math.log(1.0 + clamp(highAgeMin, 0.0, 240.0));
        x[11] = Math.min(0.25, sigLow / mid);
        x[12] = Math.min(0.25, sigHigh / mid);
        x[13] = clamp(f.price1hSlope, -0.25, 0.25);
        x[14] = clamp(f.slope6hLow, -0.05, 0.05);
        x[15] = clamp(f.slope6hHigh, -0.05, 0.05);
        x[16] = clamp(f.ret24h, -0.5, 0.5);
        x[17] = f.volImbalance1h;
        x[18] = clamp(f.vwap24hDev, -0.25, 0.25);
        x[19] = clamp(f.ema24hDev, -0.25, 0.25);
        x[20] = clamp(f.bollingerZ24h, -4.0, 4.0);
        x[21] = clamp((ema30Low - ewLow) / mid, -0.25, 0.25);
        x[22] = clamp((ema30High - ewHigh) / mid, -0.25, 0.25);
        x[23] = clamp((ema30High - ema30Low) / mid, -0.2, 0.5);

        double[] lows = new double[]{
            mid * (1.0 + evalEnsemble(lowP25Trees, x)),
            mid * (1.0 + evalEnsemble(lowP50Trees, x)),
            mid * (1.0 + evalEnsemble(lowP75Trees, x))
        };
        double[] highs = new double[]{
            mid * (1.0 + evalEnsemble(highP25Trees, x)),
            mid * (1.0 + evalEnsemble(highP50Trees, x)),
            mid * (1.0 + evalEnsemble(highP75Trees, x))
        };
        Arrays.sort(lows);
        Arrays.sort(highs);

        // Enforce non-negative prices
        for (int i = 0; i < 3; i++)
        {
            lows[i] = Math.max(1.0, lows[i]);
            highs[i] = Math.max(1.0, highs[i]);
        }
        return new QuantileForecast(lows[0], lows[1], lows[2], highs[0], highs[1], highs[2]);
    }

    /**
     * Grid-searches candidate (buy, sell) prices over the ML-predicted Low/High quantiles
     * to maximize expected after-tax GP/hr within the player's AdjustMode window.
     */
    public FlipEngine.PricePair optimizeOfferPair(
        ItemFeatures feat,
        QuantileForecast qf,
        AdjustMode mode,
        long minMargin,
        Set<Integer> taxExempt
    )
    {
        if (qf == null)
        {
            return null;
        }
        double windowMin = mode != null ? mode.sessionWindowMinutes : 60.0;
        double iqrL = Math.max(qf.lowP75 - qf.lowP25, Math.max(qf.lowP50 * 0.002, 1.0));
        double iqrH = Math.max(qf.highP75 - qf.highP25, Math.max(qf.highP50 * 0.002, 1.0));

        // Candidate grid adapts to adjust mode urgency (5m explores up to p75+0.25*IQR; 24h explores down to p25-0.4*IQR)
        double[] buyRaw;
        double[] sellRaw;
        if (mode != null && mode.minutes <= 5)
        {
            buyRaw = new double[]{
                qf.lowP50, 0.5 * (qf.lowP50 + qf.lowP75), qf.lowP75, qf.lowP75 + 0.25 * iqrL,
                0.5 * (qf.lowP25 + qf.lowP50), qf.lowP25
            };
            sellRaw = new double[]{
                qf.highP25 - 0.20 * iqrH, qf.highP25, 0.5 * (qf.highP25 + qf.highP50), qf.highP50,
                0.5 * (qf.highP50 + qf.highP75), qf.highP75
            };
        }
        else if (mode != null && mode.minutes >= 480)
        {
            buyRaw = new double[]{
                qf.lowP25 - 0.45 * iqrL, qf.lowP25 - 0.20 * iqrL, qf.lowP25, 0.5 * (qf.lowP25 + qf.lowP50), qf.lowP50
            };
            sellRaw = new double[]{
                qf.highP50, 0.5 * (qf.highP50 + qf.highP75), qf.highP75, qf.highP75 + 0.25 * iqrH, qf.highP75 + 0.45 * iqrH
            };
        }
        else
        {
            buyRaw = new double[]{
                qf.lowP25 - 0.15 * iqrL, qf.lowP25, 0.5 * (qf.lowP25 + qf.lowP50), qf.lowP50,
                0.5 * (qf.lowP50 + qf.lowP75), qf.lowP75
            };
            sellRaw = new double[]{
                qf.highP25, 0.5 * (qf.highP25 + qf.highP50), qf.highP50,
                0.5 * (qf.highP50 + qf.highP75), qf.highP75, qf.highP75 + 0.15 * iqrH
            };
        }

        // Deduplicate rounded candidates
        Set<Long> buySet = new LinkedHashSet<>();
        boolean fastMode = mode != null && mode.minutes <= 30;
        for (double v : buyRaw)
        {
            long p = Math.max(1L, (fastMode && v < 50_000.0) ? (long) Math.ceil(v) : Math.round(v));
            buySet.add(p);
        }
        Set<Long> sellSet = new LinkedHashSet<>();
        for (double v : sellRaw)
        {
            long p = Math.max(2L, (fastMode && v < 50_000.0) ? (long) Math.floor(v) : Math.round(v));
            sellSet.add(p);
        }

        double lowRate = Math.max(1e-4, feat.buySideUnitsPerMin);
        double highRate = Math.max(1e-4, feat.sellSideUnitsPerMin);
        double downsideWeight = (mode != null && mode.minutes <= 5) ? 0.35
            : ((mode != null && mode.minutes <= 30) ? 0.55 : 1.0);

        long bestBuy = -1L;
        long bestSell = -1L;
        long bestMargin = Long.MIN_VALUE;
        double bestEvHr = -1.0;

        for (long b : buySet)
        {
            double pHitB = cdfHitProb(b, qf.lowP25, qf.lowP50, qf.lowP75, true);
            double etaB = Math.max(1.0, 1.0 / Math.max(lowRate * pHitB * 0.35, 1e-4));
            double probB = 1.0 - Math.exp(-windowMin / etaB);
            long downsideExit = Math.max(b + 1L, Math.round(0.65 * qf.highP25 + 0.35 * qf.highP50));
            long downsideUnit = GeMaths.netMargin(b, downsideExit, feat.itemId, taxExempt);

            for (long s : sellSet)
            {
                if (s <= b)
                {
                    continue;
                }
                long m = GeMaths.netMargin(b, s, feat.itemId, taxExempt);
                if (m < minMargin)
                {
                    continue;
                }
                double pHitS = cdfHitProb(s, qf.highP25, qf.highP50, qf.highP75, false);
                double etaS = Math.max(1.0, 1.0 / Math.max(highRate * pHitS * 0.35, 1e-4));
                double probS = 1.0 - Math.exp(-windowMin / etaS);
                // Mode-calibrated risk-adjusted EV: tighter 5m/30m spreads fill faster while filtering negative-EV traps
                double evUnit = probS * m + downsideWeight * (1.0 - probS) * downsideUnit;
                if (evUnit <= 0.0)
                {
                    continue;
                }
                double hrs = Math.max((etaB + etaS) / 60.0, 0.08);
                double evHr = (evUnit / hrs) * (probB * probS);

                if (evHr > bestEvHr || (evHr == bestEvHr && m > bestMargin))
                {
                    bestEvHr = evHr;
                    bestBuy = b;
                    bestSell = s;
                    bestMargin = m;
                }
            }
        }

        if (bestBuy > 0L)
        {
            return new FlipEngine.PricePair(bestBuy, bestSell, bestMargin);
        }
        // No positive risk-adjusted EV pair exists inside the ML quantiles -> return negative/zero margin
        // so RiskEngine cleanly filters out volatile negative-EV traps.
        long fbBuy = Math.max(1L, Math.round(qf.lowP50));
        long fbSell = Math.max(fbBuy + 1L, Math.round(qf.highP25));
        long fbMargin = GeMaths.netMargin(fbBuy, fbSell, feat.itemId, taxExempt);
        return new FlipEngine.PricePair(fbBuy, fbSell, Math.min(0L, fbMargin));
    }

    public static double cdfHitProb(double price, double p25, double p50, double p75, boolean isBuy)
    {
        double q25 = Math.min(p25, p50);
        double q75 = Math.max(p75, p50);
        double iqr = Math.max(q75 - q25, Math.max(Math.abs(p50) * 0.002, 1.0));
        double f;
        if (price <= q25 - iqr)
        {
            f = 0.05;
        }
        else if (price <= q25)
        {
            f = 0.05 + 0.20 * ((price - (q25 - iqr)) / iqr);
        }
        else if (price <= p50)
        {
            f = 0.25 + 0.25 * ((price - q25) / Math.max(p50 - q25, 1e-6));
        }
        else if (price <= q75)
        {
            f = 0.50 + 0.25 * ((price - p50) / Math.max(q75 - p50, 1e-6));
        }
        else if (price <= q75 + iqr)
        {
            f = 0.75 + 0.20 * ((price - q75) / iqr);
        }
        else
        {
            f = 0.95;
        }
        return clamp(isBuy ? f : (1.0 - f), 0.05, 0.95);
    }

    private static double evalEnsemble(FlatTree[] trees, double[] x)
    {
        double sum = 0.0;
        for (FlatTree t : trees)
        {
            sum += t.eval(x);
        }
        return sum;
    }

    private static FlatTree[] parseEnsemble(JsonArray arr)
    {
        if (arr == null || arr.size() == 0)
        {
            return new FlatTree[0];
        }
        FlatTree[] out = new FlatTree[arr.size()];
        for (int i = 0; i < arr.size(); i++)
        {
            out[i] = flattenTree(arr.get(i).getAsJsonObject());
        }
        return out;
    }

    private static FlatTree flattenTree(JsonObject root)
    {
        List<Integer> feats = new ArrayList<>();
        List<Double> thrs = new ArrayList<>();
        List<Integer> lefts = new ArrayList<>();
        List<Integer> rights = new ArrayList<>();
        addNode(root, feats, thrs, lefts, rights);

        int n = feats.size();
        int[] f = new int[n];
        double[] t = new double[n];
        int[] l = new int[n];
        int[] r = new int[n];
        for (int i = 0; i < n; i++)
        {
            f[i] = feats.get(i);
            t[i] = thrs.get(i);
            l[i] = lefts.get(i);
            r[i] = rights.get(i);
        }
        return new FlatTree(f, t, l, r);
    }

    private static int addNode(
        JsonObject node,
        List<Integer> feats,
        List<Double> thrs,
        List<Integer> lefts,
        List<Integer> rights
    )
    {
        int idx = feats.size();
        if (node.has("v"))
        {
            feats.add(-1);
            thrs.add(node.get("v").getAsDouble());
            lefts.add(-1);
            rights.add(-1);
            return idx;
        }
        feats.add(node.get("f").getAsInt());
        thrs.add(node.get("t").getAsDouble());
        lefts.add(-1);
        rights.add(-1);
        int lIdx = addNode(node.getAsJsonObject("l"), feats, thrs, lefts, rights);
        int rIdx = addNode(node.getAsJsonObject("r"), feats, thrs, lefts, rights);
        lefts.set(idx, lIdx);
        rights.set(idx, rIdx);
        return idx;
    }

    private static double clamp(double v, double lo, double hi)
    {
        return Math.max(lo, Math.min(hi, v));
    }
}
