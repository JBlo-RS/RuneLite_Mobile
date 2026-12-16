package com.jblors.rlm.plugins.gecopilot;

import com.jblors.rlm.plugins.gecopilot.GeMaths.BuyLimitResult;
import com.jblors.rlm.plugins.gecopilot.GeMaths.BuyLimitTracker;
import com.jblors.rlm.plugins.gecopilot.MarketModels.AllocationResult;
import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemFeatures;
import com.jblors.rlm.plugins.gecopilot.MarketModels.OpenOffer;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PortfolioState;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PriceTier;
import com.jblors.rlm.plugins.gecopilot.MarketModels.RejectedItem;
import com.jblors.rlm.plugins.gecopilot.MarketModels.Suggestion;
import com.jblors.rlm.plugins.gecopilot.RiskEngine.Assessment;
import com.jblors.rlm.plugins.gecopilot.RiskEngine.ProfileCfg;
import com.jblors.rlm.plugins.gecopilot.RiskEngine.TierCfg;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Full on-device pricing, Bayesian fill-time model, EV scoring, slot-aware capital allocator,
 * and live offer manager (Sections 6.1–6.5 + Flipping Copilot parity modes).
 */
public final class FlipEngine
{
    public static final class PricePair
    {
        public final long buyPrice;
        public final long sellPrice;
        public final long netMarginGp;

        public PricePair(long buyPrice, long sellPrice, long netMarginGp)
        {
            this.buyPrice = buyPrice;
            this.sellPrice = sellPrice;
            this.netMarginGp = netMarginGp;
        }
    }

    private static final class ScoredCandidate
    {
        ItemFeatures feat;
        Assessment assessment;
        long buyPrice;
        long sellPrice;
        long qty;
        long committedGp;
        long netMarginGp;
        long expectedProfit;
        double totalEtaMin;
        double confidence;
        double score;
        double scorePerGp;
        String reason;
    }

    private final RiskEngine riskEngine;
    private final QuantileModel quantileModel;

    public FlipEngine(RiskEngine riskEngine)
    {
        this(riskEngine, QuantileModel.loadDefault());
    }

    public FlipEngine(RiskEngine riskEngine, QuantileModel quantileModel)
    {
        this.riskEngine = riskEngine;
        this.quantileModel = quantileModel != null ? quantileModel : QuantileModel.empty();
    }

    public QuantileModel getQuantileModel()
    {
        return quantileModel;
    }

    public PricePair selectPrices(ItemFeatures feat, TierCfg tierCfg, double undercutFrac)
    {
        AdjustMode inferred = AdjustMode.THIRTY_MIN;
        for (AdjustMode m : AdjustMode.values())
        {
            if (Math.abs(m.undercutMarginFraction - undercutFrac) < 1e-6)
            {
                inferred = m;
                break;
            }
        }
        return selectPrices(feat, tierCfg, inferred);
    }

    public PricePair selectPrices(ItemFeatures feat, TierCfg tierCfg, AdjustMode mode)
    {
        AdjustMode effMode = mode != null ? mode : AdjustMode.THIRTY_MIN;
        long minMargin = Math.max(1L, tierCfg.minMarginGp);

        // Primary path 1: Trained LightGBM Quantile Regression + Risk-Adjusted EV/hr Optimizer
        if (quantileModel.isLoaded() && feat.ewmaLow6h != null && feat.ewmaLow6h > 0
            && feat.ewmaHigh6h != null && feat.ewmaHigh6h > 0)
        {
            QuantileModel.QuantileForecast qf = quantileModel.predict(feat);
            if (qf != null)
            {
                PricePair mlPair = quantileModel.optimizeOfferPair(feat, qf, effMode, minMargin, riskEngine.getTaxExempt());
                if (mlPair != null)
                {
                    return mlPair;
                }
            }
        }

        // Primary path 2 (fallback if model file missing): robust EWMA + IQR quantile forecast
        if (feat.ewmaLow6h != null && feat.ewmaLow6h > 0 && feat.ewmaHigh6h != null && feat.ewmaHigh6h > 0)
        {
            return selectPricesQuantileForecast(feat, tierCfg, effMode, minMargin);
        }

        return selectPricesFallback(feat, tierCfg, effMode, minMargin);
    }

    private PricePair selectPricesQuantileForecast(ItemFeatures feat, TierCfg tierCfg, AdjustMode mode, long minMargin)
    {
        double ewLow = feat.ewmaLow6h;
        double ewHigh = feat.ewmaHigh6h;
        double sigLow = feat.sigmaLow6h > 0.0 ? feat.sigmaLow6h : ewLow * 0.004;
        double sigHigh = feat.sigmaHigh6h > 0.0 ? feat.sigmaHigh6h : ewHigh * 0.004;

        Double obsLow = feat.avg5mLow != null ? feat.avg5mLow : (feat.low != null ? feat.low.doubleValue() : null);
        Double obsHigh = feat.avg5mHigh != null ? feat.avg5mHigh : (feat.high != null ? feat.high.doubleValue() : null);

        long lowAgeSec = (feat.asOf > 0 && feat.lowTime != null && feat.asOf >= feat.lowTime)
            ? (feat.asOf - feat.lowTime) : 0L;
        long highAgeSec = (feat.asOf > 0 && feat.highTime != null && feat.asOf >= feat.highTime)
            ? (feat.asOf - feat.highTime) : 0L;
        double ageLowMin = feat.avg5mLow != null ? 2.5 : (lowAgeSec / 60.0);
        double ageHighMin = feat.avg5mHigh != null ? 2.5 : (highAgeSec / 60.0);

        double devLow = obsLow != null ? (obsLow - ewLow) : 0.0;
        double devHigh = obsHigh != null ? (obsHigh - ewHigh) : 0.0;
        boolean bothUp = devLow > 0.0 && devHigh > 0.0;
        boolean bothDn = devLow < 0.0 && devHigh < 0.0;
        boolean confirmed = bothUp || bothDn;

        double predLow = blendLowObservation(ewLow, sigLow, obsLow, ageLowMin, confirmed, bothDn);
        double predHigh = blendHighObservation(ewHigh, sigHigh, obsHigh, ageHighMin, confirmed, bothUp);

        // Cross-side spread co-movement when high breaks out while low is stale (or both drop)
        double medSpread = (feat.medianSpread24h != null && feat.medianSpread24h > 0.002) ? feat.medianSpread24h : 0.02;
        double impliedLow = predHigh / (1.0 + medSpread);
        if (impliedLow > predLow && (bothUp || (ageLowMin > 15.0 && devHigh > sigHigh)))
        {
            double pull = (ageLowMin > 15.0 && devHigh > sigHigh) ? 0.55 : 0.35;
            predLow = predLow * (1.0 - pull) + impliedLow * pull;
        }
        else if (bothDn && impliedLow < predLow)
        {
            predLow = predLow * 0.70 + impliedLow * 0.30;
        }

        // Damped 6h trend projection
        predLow *= (1.0 + feat.slope6hLow * 0.6);
        predHigh *= (1.0 + feat.slope6hHigh * 0.6);

        // Mode-aware quantiles inside predicted Low & High IQRs:
        // Symmetric buy/sell pricing ensures both legs actually fill within the chosen adjust window
        // and prevents single-trade high spikes from creating fake margins.
        double qBuy = modeBuyQuantile(mode);
        double qSell = modeSellQuantile(mode);
        if (feat.slope6hLow < -0.004 || feat.price1hSlope < -0.008)
        {
            qBuy -= 0.30;
            qSell += 0.25; // sell faster into a falling market
        }

        double rawBuy = predLow + qBuy * sigLow;
        double rawSell = predHigh - qSell * sigHigh;
        long buyPrice = Math.max(1L, (mode.minutes <= 30 && rawBuy < 50_000.0)
            ? (long) Math.ceil(rawBuy) : Math.round(rawBuy));
        long sellPrice = Math.max(buyPrice + 1L, (mode.minutes <= 30 && rawSell < 50_000.0)
            ? (long) Math.floor(rawSell) : Math.round(rawSell));

        // On dense lower-priced order books (5m/30m), nudge into active low/high so both legs fill quickly
        if (mode.minutes <= 30 && buyPrice < 50_000L && obsLow != null && obsLow > buyPrice)
        {
            long maxStep = Math.max(1L, Math.round(sigLow * 0.25));
            long nudge = Math.min(Math.round(obsLow), buyPrice + maxStep);
            long minHealthy = Math.max(minMargin, Math.max(2L, (long) (sellPrice * 0.005)));
            if (nudge > buyPrice && GeMaths.netMargin(nudge, sellPrice, feat.itemId, riskEngine.getTaxExempt()) >= minHealthy)
            {
                buyPrice = nudge;
            }
        }

        // Ensure positive after-tax margin inside the lower half of the Low IQR
        long margin = GeMaths.netMargin(buyPrice, sellPrice, feat.itemId, riskEngine.getTaxExempt());
        long targetNet = Math.max(minMargin, (long) (sellPrice * 0.0025));
        if (margin < targetNet)
        {
            long taxAtSell = GeMaths.geTax(sellPrice, feat.itemId, riskEngine.getTaxExempt());
            long neededBuy = sellPrice - taxAtSell - targetNet;
            long iqrFloor = Math.max(1L, Math.round(predLow - 0.80 * sigLow));
            if (neededBuy >= iqrFloor && neededBuy < buyPrice)
            {
                buyPrice = neededBuy;
                margin = GeMaths.netMargin(buyPrice, sellPrice, feat.itemId, riskEngine.getTaxExempt());
            }
            else if (iqrFloor < buyPrice && GeMaths.netMargin(iqrFloor, sellPrice, feat.itemId, riskEngine.getTaxExempt()) >= minMargin)
            {
                buyPrice = iqrFloor;
                margin = GeMaths.netMargin(buyPrice, sellPrice, feat.itemId, riskEngine.getTaxExempt());
            }
        }

        // Anti-chase ceiling vs max(median1hLow, predLow) so stale 5m trades never clamp breakouts
        double refCeilingBase = feat.median1hLow != null && feat.median1hLow > 0
            ? Math.max(feat.median1hLow, predLow) : predLow;
        double maxAbove = feat.slope6hLow > 0.001 ? 1.020 : 1.015;
        long maxBuyCeiling = Math.max(1L, (long) (refCeilingBase * maxAbove));
        if (buyPrice > maxBuyCeiling)
        {
            buyPrice = maxBuyCeiling;
            margin = GeMaths.netMargin(buyPrice, sellPrice, feat.itemId, riskEngine.getTaxExempt());
        }

        return new PricePair(buyPrice, sellPrice, margin);
    }

    private static double blendLowObservation(double ewma, double sigma, Double obs, double ageMin, boolean confirmed, boolean bothDn)
    {
        if (obs == null)
        {
            return ewma;
        }
        // Single-sided panic dip below EWMA (while high hasn't dropped) is heavily shrunk so bids stay competitive
        boolean oneSidedDip = (obs < ewma) && !bothDn;
        double cap = (confirmed ? 3.5 : (oneSidedDip ? 0.75 : 1.5)) * sigma;
        double shrunk = ewma + Math.max(-cap, Math.min(cap, obs - ewma));
        double fresh = Math.exp(-Math.max(0.0, ageMin) / 20.0);
        double baseW = confirmed ? 0.72 : (oneSidedDip ? 0.12 : 0.40);
        double w = Math.min(baseW, fresh * baseW);
        return ewma * (1.0 - w) + shrunk * w;
    }

    private static double blendHighObservation(double ewma, double sigma, Double obs, double ageMin, boolean confirmed, boolean bothUp)
    {
        if (obs == null)
        {
            return ewma;
        }
        // Single-sided high spike above EWMA (while low hasn't risen) is heavily shrunk so sells
        // don't get stuck above real buyers and fake margins don't trick buy selection.
        boolean oneSidedSpike = (obs > ewma) && !bothUp;
        double cap = (confirmed ? 3.5 : (oneSidedSpike ? 0.85 : 1.5)) * sigma;
        double shrunk = ewma + Math.max(-cap, Math.min(cap, obs - ewma));
        double fresh = Math.exp(-Math.max(0.0, ageMin) / 20.0);
        double baseW = confirmed ? 0.72 : (oneSidedSpike ? 0.16 : 0.42);
        double w = Math.min(baseW, fresh * baseW);
        return ewma * (1.0 - w) + shrunk * w;
    }

    private static double modeBuyQuantile(AdjustMode mode)
    {
        if (mode.minutes <= 5) return 0.25;
        if (mode.minutes <= 30) return 0.05;
        if (mode.minutes <= 120) return -0.25;
        if (mode.minutes <= 480) return -0.55;
        return -0.85;
    }

    private static double modeSellQuantile(AdjustMode mode)
    {
        // Positive values step sell price BELOW predHigh for faster fills; negative values sit higher patiently
        if (mode.minutes <= 5) return 0.20;
        if (mode.minutes <= 30) return 0.05;
        if (mode.minutes <= 120) return -0.15;
        if (mode.minutes <= 480) return -0.35;
        return -0.55;
    }

    private PricePair selectPricesFallback(ItemFeatures feat, TierCfg tierCfg, AdjustMode effMode, long minMargin)
    {
        double fastScale = modeFastScale(effMode);

        Double baseLowF = feat.avg5mLow != null ? feat.avg5mLow : (feat.low != null ? feat.low.doubleValue() : null);
        Double baseHighF = feat.avg5mHigh != null ? feat.avg5mHigh : (feat.high != null ? feat.high.doubleValue() : null);

        if (baseLowF != null && baseHighF != null && baseHighF <= baseLowF
            && feat.low != null && feat.high != null && feat.high > feat.low)
        {
            baseLowF = feat.low.doubleValue();
            baseHighF = feat.high.doubleValue();
        }
        if (baseLowF == null || baseHighF == null)
        {
            return null;
        }

        // 1. Stale-low / stale-high blending toward recent 1h average when 5m has no trade
        long lowAgeSec = (feat.asOf > 0 && feat.lowTime != null && feat.asOf >= feat.lowTime)
            ? (feat.asOf - feat.lowTime) : 0L;
        if (feat.avg5mLow == null && feat.low != null && feat.median1hLow != null && feat.median1hLow > 0 && lowAgeSec > 600L)
        {
            // Never pull buy anchor UP on a falling item (crash-safety guard)
            boolean pullsUp = feat.median1hLow > baseLowF;
            if (!pullsUp || feat.price1hSlope >= -0.003)
            {
                double w = Math.min(0.65, (lowAgeSec - 600.0) / 1800.0) * (0.35 + 0.65 * fastScale);
                double clampedTarget = Math.max(baseLowF * 0.985, Math.min(baseLowF * 1.02, feat.median1hLow));
                double candidateLow = baseLowF * (1.0 - w) + clampedTarget * w;
                if (candidateLow < baseHighF)
                {
                    baseLowF = candidateLow;
                }
            }
        }

        long highAgeSec = (feat.asOf > 0 && feat.highTime != null && feat.asOf >= feat.highTime)
            ? (feat.asOf - feat.highTime) : 0L;
        if (feat.avg5mHigh == null && feat.high != null && feat.median1hHigh != null && feat.median1hHigh > 0 && highAgeSec > 600L)
        {
            boolean pullsDown = feat.median1hHigh < baseHighF;
            if (pullsDown || feat.price1hSlope >= 0.0)
            {
                double wH = Math.min(0.50, (highAgeSec - 600.0) / 1800.0) * (0.35 + 0.65 * fastScale);
                double clampedTargetH = Math.max(baseHighF * 0.985, Math.min(baseHighF * 1.015, feat.median1hHigh));
                double candidateHigh = baseHighF * (1.0 - wH) + clampedTargetH * wH;
                if (candidateHigh > baseLowF)
                {
                    baseHighF = candidateHigh;
                }
            }
        }

        long anchorLow = Math.max(1L, Math.round(baseLowF));
        long anchorHigh = Math.max(anchorLow + 1L, Math.round(baseHighF));

        // 2. Trend-aware drift adjustment on confirmed uptrends (stays conservative on downtrends)
        long anchorNet = GeMaths.netMargin(anchorLow, anchorHigh, feat.itemId, riskEngine.getTaxExempt());
        if (feat.price1hSlope > 0.002 && anchorNet > 4L)
        {
            double upDrift = Math.min(0.012, feat.price1hSlope * 0.35) * fastScale;
            long buyNudge = Math.min((long) (anchorLow * upDrift), (long) (anchorNet * 0.25));
            if (buyNudge > 0L)
            {
                anchorLow += buyNudge;
            }
            if (feat.high != null && feat.high > anchorHigh)
            {
                long highNudge = Math.round(anchorHigh * (1.0 + upDrift * 0.5));
                anchorHigh = Math.min(feat.high, Math.max(anchorHigh, highNudge));
            }
        }

        long rawNet = GeMaths.netMargin(anchorLow, anchorHigh, feat.itemId, riskEngine.getTaxExempt());

        // Anti-chase ceiling vs 1h median low
        long maxBuyCeiling = Long.MAX_VALUE;
        if (feat.median1hLow != null && feat.median1hLow > 0)
        {
            double maxAbove = feat.price1hSlope > 0.002 ? 1.020 : 1.015;
            maxBuyCeiling = Math.max(1L, (long) (feat.median1hLow * maxAbove));
        }

        // 3. Mode-aware GP/hr price optimizer across candidate aggressiveness levels
        double maxAlpha = modeMaxAlpha(effMode);
        if (feat.price1hSlope < -0.005)
        {
            maxAlpha = Math.min(maxAlpha, 0.06);
        }

        double[] grid = new double[]{effMode.undercutMarginFraction, 0.02, 0.06, 0.12, 0.20, 0.30, 0.42};
        long bestBuy = -1L;
        long bestSell = -1L;
        long bestMargin = Long.MIN_VALUE;
        double bestEvPerHr = -1.0;

        for (double alpha : grid)
        {
            if (alpha > maxAlpha + 1e-9)
            {
                continue;
            }
            long totalStep;
            if (rawNet <= 2L)
            {
                totalStep = 0L;
            }
            else
            {
                long scaled = Math.max(tierCfg.stepMinGp, (long) (rawNet * alpha));
                totalStep = Math.min(scaled, Math.max(0L, (rawNet - 1L) / 2L));
            }
            long buyStep = totalStep > 0L ? (long) Math.ceil(totalStep * 0.65) : 0L;
            long sellStep = Math.max(0L, totalStep - buyStep);

            long candBuy = anchorLow + buyStep;
            if (candBuy > maxBuyCeiling)
            {
                candBuy = maxBuyCeiling;
            }
            long candSell = Math.max(candBuy + 1L, anchorHigh - sellStep);
            long candNet = GeMaths.netMargin(candBuy, candSell, feat.itemId, riskEngine.getTaxExempt());

            if (candNet < minMargin)
            {
                continue;
            }
            double[] bf = estimateFillTime(feat, true, 1L, candBuy, null, effMode.sessionWindowMinutes);
            double[] sf = estimateFillTime(feat, false, 1L, candSell, null, effMode.sessionWindowMinutes);
            double hrs = Math.max((bf[0] + sf[0]) / 60.0, 0.10);
            double fillProb = 0.5 * (bf[1] + sf[1]);
            double evPerHr = (candNet / hrs) * fillProb;

            if (evPerHr > bestEvPerHr || (evPerHr == bestEvPerHr && candNet > bestMargin))
            {
                bestEvPerHr = evPerHr;
                bestBuy = candBuy;
                bestSell = candSell;
                bestMargin = candNet;
            }
        }

        long buyPrice;
        long sellPrice;
        long margin;
        if (bestBuy > 0L)
        {
            buyPrice = bestBuy;
            sellPrice = bestSell;
            margin = bestMargin;
        }
        else
        {
            long fallbackStep = rawNet <= 2L ? 0L : Math.min(
                Math.max(tierCfg.stepMinGp, (long) (rawNet * effMode.undercutMarginFraction)),
                Math.max(0L, (rawNet - 1L) / 3L)
            );
            buyPrice = Math.min(anchorLow + fallbackStep, maxBuyCeiling);
            sellPrice = Math.max(buyPrice + 1L, anchorHigh - fallbackStep);
            margin = GeMaths.netMargin(buyPrice, sellPrice, feat.itemId, riskEngine.getTaxExempt());
        }

        if (margin < minMargin)
        {
            long neededSell;
            if (riskEngine.getTaxExempt().contains(feat.itemId))
            {
                neededSell = buyPrice + minMargin;
            }
            else
            {
                long target = buyPrice + minMargin;
                neededSell = target >= 245_000_000L ? target + GeMaths.TAX_CAP_GP : (long) (target / 0.98);
                while (GeMaths.netMargin(buyPrice, neededSell, feat.itemId, riskEngine.getTaxExempt()) < minMargin)
                {
                    neededSell++;
                }
            }
            long ceiling = Math.round(Math.max(baseHighF, feat.high != null ? feat.high.doubleValue() : (double) anchorHigh) * 1.01);
            if (neededSell <= ceiling)
            {
                sellPrice = neededSell;
                margin = GeMaths.netMargin(buyPrice, sellPrice, feat.itemId, riskEngine.getTaxExempt());
            }
        }
        return new PricePair(buyPrice, sellPrice, margin);
    }

    private static double modeFastScale(AdjustMode mode)
    {
        if (mode.minutes <= 5) return 1.0;
        if (mode.minutes <= 30) return 0.85;
        if (mode.minutes <= 120) return 0.50;
        if (mode.minutes <= 480) return 0.25;
        return 0.10;
    }

    private static double modeMaxAlpha(AdjustMode mode)
    {
        if (mode.minutes <= 5) return 0.42;
        if (mode.minutes <= 30) return 0.30;
        if (mode.minutes <= 120) return 0.16;
        if (mode.minutes <= 480) return 0.08;
        return 0.04;
    }

    public Long selectSellPriceForHeld(ItemFeatures feat, TierCfg tierCfg, Long costBasis, boolean cutLoss)
    {
        return selectSellPriceForHeld(feat, tierCfg, costBasis, cutLoss, AdjustMode.THIRTY_MIN, false);
    }

    public Long selectSellPriceForHeld(
        ItemFeatures feat,
        TierCfg tierCfg,
        Long costBasis,
        boolean cutLoss,
        AdjustMode mode,
        boolean sellOnly
    )
    {
        Double baseHigh = feat.avg5mHigh != null ? feat.avg5mHigh : (feat.high != null ? feat.high.doubleValue() : null);
        Double baseLow = feat.avg5mLow != null ? feat.avg5mLow : (feat.low != null ? feat.low.doubleValue() : null);
        if (baseHigh == null && baseLow == null && feat.ewmaHigh6h == null)
        {
            return null;
        }
        if (cutLoss && baseLow != null)
        {
            return Math.max(1L, Math.round(baseLow));
        }

        AdjustMode effMode = sellOnly ? AdjustMode.FIVE_MIN : (mode != null ? mode : AdjustMode.THIRTY_MIN);

        // Use the trained LightGBM quantile model (or EWMA fallback) so sell offers
        // land cleanly inside the real buyer band instead of sitting on single-trade spikes.
        if (quantileModel.isLoaded() && feat.ewmaHigh6h != null && feat.ewmaHigh6h > 0
            && feat.ewmaLow6h != null && feat.ewmaLow6h > 0)
        {
            QuantileModel.QuantileForecast qf = quantileModel.predict(feat);
            if (qf != null)
            {
                double sellRaw;
                if (sellOnly || effMode.minutes <= 5)
                {
                    sellRaw = 0.65 * qf.highP25 + 0.35 * qf.highP50;
                }
                else if (effMode.minutes <= 30)
                {
                    sellRaw = qf.highP50;
                }
                else if (effMode.minutes <= 120)
                {
                    sellRaw = 0.50 * qf.highP50 + 0.50 * qf.highP75;
                }
                else
                {
                    sellRaw = qf.highP75;
                }
                long sellP = Math.max(1L, Math.round(sellRaw));
                if (costBasis != null && !cutLoss && !sellOnly && effMode.minutes > 5)
                {
                    long minM = Math.max(1L, tierCfg.minMarginGp);
                    long capHigh = Math.round(qf.highP75);
                    if (GeMaths.netMargin(costBasis, sellP, feat.itemId, riskEngine.getTaxExempt()) < minM
                        && capHigh > sellP
                        && GeMaths.netMargin(costBasis, capHigh, feat.itemId, riskEngine.getTaxExempt()) >= minM)
                    {
                        sellP = capHigh;
                    }
                }
                return sellP;
            }
        }

        if (feat.ewmaHigh6h != null && feat.ewmaHigh6h > 0 && feat.ewmaLow6h != null && feat.ewmaLow6h > 0)
        {
            PricePair pair = selectPrices(feat, tierCfg, effMode);
            if (pair != null && pair.sellPrice > 0)
            {
                long sellP = pair.sellPrice;
                // Only nudge slightly up toward predHigh if not sellOnly and we're just shy of minMargin
                if (costBasis != null && !cutLoss && !sellOnly && effMode.minutes > 5)
                {
                    long minM = Math.max(1L, tierCfg.minMarginGp);
                    long capHigh = Math.round(feat.ewmaHigh6h + 0.35 * Math.max(feat.sigmaHigh6h, feat.ewmaHigh6h * 0.004));
                    if (GeMaths.netMargin(costBasis, sellP, feat.itemId, riskEngine.getTaxExempt()) < minM
                        && capHigh > sellP
                        && GeMaths.netMargin(costBasis, capHigh, feat.itemId, riskEngine.getTaxExempt()) >= minM)
                    {
                        sellP = capHigh;
                    }
                }
                return sellP;
            }
        }

        long refHigh = Math.round(baseHigh != null ? baseHigh : (feat.ewmaHigh6h != null ? feat.ewmaHigh6h : baseLow));
        long step = tierCfg.stepMinGp;
        if (baseLow != null && baseHigh != null)
        {
            long rawNet = GeMaths.netMargin(Math.round(baseLow), refHigh, feat.itemId, riskEngine.getTaxExempt());
            if (rawNet > 2)
            {
                double frac = effMode.minutes <= 5 ? 0.15 : (effMode.minutes <= 30 ? 0.08 : 0.04);
                step = Math.min(Math.max(tierCfg.stepMinGp, (long) (rawNet * frac)), Math.max(1L, rawNet / 4L));
            }
            else
            {
                step = 0L;
            }
        }
        long sellP = Math.max(1L, refHigh - step);
        if (costBasis != null && !cutLoss && !sellOnly && effMode.minutes > 5)
        {
            long minM = Math.max(1L, tierCfg.minMarginGp);
            if (GeMaths.netMargin(costBasis, sellP, feat.itemId, riskEngine.getTaxExempt()) < minM
                && feat.high != null
                && GeMaths.netMargin(costBasis, feat.high, feat.itemId, riskEngine.getTaxExempt()) >= minM)
            {
                sellP = feat.high;
            }
        }
        return sellP;
    }

    public double[] estimateFillTime(
        ItemFeatures feat,
        boolean isBuy,
        long qty,
        long offerPrice,
        List<Double> playerHistory,
        double sessionWindowMin
    )
    {
        long q = Math.max(1L, qty);
        double sideRate = isBuy ? feat.buySideUnitsPerMin : feat.sellSideUnitsPerMin;
        double refPrice;
        if (isBuy)
        {
            refPrice = feat.avg5mLow != null ? feat.avg5mLow : (feat.low != null ? feat.low.doubleValue() : (double) offerPrice);
            long lowAgeSec = (feat.asOf > 0 && feat.lowTime != null && feat.asOf >= feat.lowTime)
                ? (feat.asOf - feat.lowTime) : 0L;
            if (feat.avg5mLow == null && feat.low != null && feat.median1hLow != null && feat.median1hLow > 0
                && lowAgeSec > 600L && (feat.median1hLow <= refPrice || feat.price1hSlope >= -0.003))
            {
                double wRef = Math.min(0.55, (lowAgeSec - 600.0) / 1800.0);
                refPrice = refPrice * (1.0 - wRef) + feat.median1hLow * wRef;
            }
        }
        else
        {
            refPrice = feat.avg5mHigh != null ? feat.avg5mHigh : (feat.high != null ? feat.high.doubleValue() : (double) offerPrice);
        }
        double relEdge = isBuy
            ? (offerPrice - refPrice) / Math.max(refPrice, 1.0)
            : (refPrice - offerPrice) / Math.max(refPrice, 1.0);

        double comp = Math.max(0.05, Math.min(0.65, 0.25 * Math.exp(relEdge * 40.0)));
        double effRate = Math.max(sideRate * comp, 1e-4);
        double mktEst = Math.max(1.0, Math.min(1440.0, q / effRate));

        double postMin = mktEst;
        if (playerHistory != null && !playerHistory.isEmpty())
        {
            double sum = 0.0;
            int cnt = 0;
            for (Double d : playerHistory)
            {
                if (d != null && d > 0)
                {
                    sum += d;
                    cnt++;
                }
            }
            if (cnt > 0)
            {
                postMin = (3.0 * mktEst + sum) / (3.0 + cnt);
            }
        }
        postMin = Math.max(1.0, Math.min(1440.0, postMin));
        double fillProb = Math.max(0.01, Math.min(0.99, 1.0 - Math.exp(-sessionWindowMin / Math.max(postMin, 0.5))));
        return new double[]{postMin, fillProb};
    }

    public AllocationResult allocate(
        PortfolioState portfolio,
        Map<Integer, ItemFeatures> featuresByItem,
        BuyLimitTracker buyLimits,
        long now,
        Set<Integer> playerBlocklist,
        Set<Integer> skippedItems,
        Map<Integer, Long> costBasisByItem,
        Map<String, List<Double>> playerFillHistory,
        boolean dataStale,
        String staleReason
    )
    {
        AllocationResult out = new AllocationResult();
        out.dataStale = dataStale;
        out.staleReason = staleReason;
        out.generatedAt = now;
        out.mlActive = quantileModel != null && quantileModel.isLoaded();

        boolean effectiveMembers = portfolio.members && !portfolio.f2pOnly;
        int totalSlots = portfolio.members ? 8 : 3;
        AdjustMode mode = AdjustMode.fromMinutes(portfolio.adjustIntervalMinutes);
        Set<Integer> blocked = playerBlocklist != null ? playerBlocklist : Collections.emptySet();
        Set<Integer> skipped = skippedItems != null ? skippedItems : Collections.emptySet();
        Map<Integer, Long> costs = costBasisByItem != null ? costBasisByItem : Collections.emptyMap();
        Map<String, List<Double>> hist = playerFillHistory != null ? playerFillHistory : Collections.emptyMap();

        List<OpenOffer> activeOffers = new ArrayList<>();
        Set<Integer> occupiedSlots = new HashSet<>();
        Set<Integer> activeItemIds = new HashSet<>();
        Set<Integer> openBuyingItemIds = new HashSet<>();
        for (OpenOffer o : portfolio.offers)
        {
            if (o.slot >= 0 && o.slot < totalSlots && !"EMPTY".equalsIgnoreCase(o.state))
            {
                activeOffers.add(o);
                occupiedSlots.add(o.slot);
                activeItemIds.add(o.itemId);
                if ("BUYING".equalsIgnoreCase(o.state))
                {
                    openBuyingItemIds.add(o.itemId);
                }
            }
        }
        List<Integer> freeSlots = new ArrayList<>();
        for (int s = 0; s < totalSlots; s++)
        {
            if (!occupiedSlots.contains(s))
            {
                freeSlots.add(s);
            }
        }

        // Step 1: Sell held inventory / opt-in bank items first
        Map<Integer, Long> held = new HashMap<>();
        for (Map.Entry<Integer, Integer> e : portfolio.inventory.entrySet())
        {
            if (e.getKey() != 995 && e.getValue() > 0)
            {
                held.merge(e.getKey(), e.getValue().longValue(), Long::sum);
            }
        }
        for (Map.Entry<Integer, Integer> e : portfolio.bank.entrySet())
        {
            if (e.getKey() != 995 && e.getValue() > 0)
            {
                held.merge(e.getKey(), e.getValue().longValue(), Long::sum);
            }
        }

        List<Map.Entry<Integer, Long>> heldSorted = new ArrayList<>(held.entrySet());
        heldSorted.sort((a, b) -> {
            ItemFeatures fa = featuresByItem.get(a.getKey());
            ItemFeatures fb = featuresByItem.get(b.getKey());
            long va = (fa != null && fa.high != null) ? fa.high * a.getValue() : 0L;
            long vb = (fb != null && fb.high != null) ? fb.high * b.getValue() : 0L;
            return Long.compare(vb, va);
        });

        ProfileCfg profCfg = riskEngine.getProfileCfg(portfolio.riskProfile);
        for (Map.Entry<Integer, Long> e : heldSorted)
        {
            if (freeSlots.isEmpty())
            {
                break;
            }
            int itemId = e.getKey();
            long qty = e.getValue();
            if (skipped.contains(itemId) || blocked.contains(itemId))
            {
                continue;
            }
            // Wait for open BUY offers on this item to finish (or be cancelled) before suggesting
            // to sell partially collected units, unless Sell-only mode is explicitly active.
            if (!portfolio.sellOnly && openBuyingItemIds.contains(itemId))
            {
                continue;
            }
            ItemFeatures feat = featuresByItem.get(itemId);
            if (feat == null || (!effectiveMembers && feat.members))
            {
                continue;
            }
            long refP = feat.high != null ? feat.high : (feat.low != null ? feat.low : 0L);
            if (refP <= 0)
            {
                continue;
            }
            PriceTier tier = RiskEngine.classifyTier(refP);
            Long costBasis = costs.get(itemId);
            Long sellP = selectSellPriceForHeld(feat, riskEngine.getTierCfg(tier), costBasis, false, mode, portfolio.sellOnly);
            if (sellP == null)
            {
                continue;
            }
            double[] sf = estimateFillTime(feat, false, qty, sellP, hist.get(itemId + ":sell"), mode.sessionWindowMinutes);
            long expProfit = costBasis != null
                ? GeMaths.netMargin(costBasis, sellP, itemId, riskEngine.getTaxExempt()) * qty
                : (feat.low != null ? GeMaths.netMargin(feat.low, sellP, itemId, riskEngine.getTaxExempt()) * qty : 0L);

            boolean isSpike = feat.robustZscore7d > profCfg.maxSpikeZscore;
            Suggestion s = new Suggestion();
            s.type = "sell";
            s.slot = freeSlots.remove(0);
            s.itemId = itemId;
            s.itemName = feat.name;
            s.price = sellP;
            s.qty = qty;
            s.expectedProfit = expProfit;
            s.etaMin = Math.max(1, (int) Math.round(sf[0]));
            s.confidence = Math.min(0.95, Math.max(0.50, sf[1]));
            s.spikeSell = isSpike;
            s.tier = tier.getKey();
            s.reason = isSpike ? "Spike alert: sell held items into elevated price" : "Held item; sell first to realise profit";
            out.suggestions.add(s);
            activeItemIds.add(itemId);
        }

        // Score new buy candidates (unless stale or sell-only)
        List<ScoredCandidate> candidates = new ArrayList<>();
        List<RejectedItem> rejections = new ArrayList<>();
        long usableCash = (long) (portfolio.coins * (1.0 - Math.max(0, Math.min(95, portfolio.cashReservePct)) / 100.0));
        long maxItemCash = (long) (usableCash * profCfg.maxCashPctPerItem);

        if (!dataStale && !portfolio.sellOnly && usableCash > 0 && maxItemCash > 0)
        {
            for (ItemFeatures feat : featuresByItem.values())
            {
                if (skipped.contains(feat.itemId) || activeItemIds.contains(feat.itemId))
                {
                    continue;
                }
                long refP = feat.low != null ? feat.low : (feat.high != null ? feat.high : 0L);
                PriceTier tier = RiskEngine.classifyTier(refP);
                TierCfg tierCfg = riskEngine.getTierCfg(tier);
                PricePair prices = selectPrices(feat, tierCfg, mode);
                Long buyP = prices != null ? Long.valueOf(prices.buyPrice) : feat.low;
                Long sellP = prices != null ? Long.valueOf(prices.sellPrice) : feat.high;

                if (buyP == null || buyP <= 0 || maxItemCash < buyP)
                {
                    continue;
                }

                BuyLimitResult bl = buyLimits.getRemaining(feat.itemId, feat.buyLimit, now, feat.vol4hTotal, feat.vol24hTotal);
                long affordable = maxItemCash / buyP;
                double capFrac = tierCfg.liquidityCap4hFraction > 0 ? tierCfg.liquidityCap4hFraction : profCfg.liquidityCap4hFraction;
                long base4h = feat.vol4hTotal > 0 ? feat.vol4hTotal : (feat.vol24hTotal / 6L);
                long liqCap = Math.max(1L, (long) (base4h * capFrac));
                long qty = Math.min(bl.remaining, Math.min(affordable, liqCap));
                if (qty <= 0)
                {
                    continue;
                }

                Assessment ass = riskEngine.evaluate(feat, portfolio.riskProfile, now, qty, blocked, effectiveMembers, buyP, sellP);
                if (!ass.passed || prices == null)
                {
                    if (!ass.passed)
                    {
                        RejectedItem r = new RejectedItem();
                        r.itemId = feat.itemId;
                        r.itemName = feat.name;
                        r.reason = ass.primaryRejection();
                        r.manipScore = ass.manipScore;
                        r.netRoi = ass.netRoi;
                        r.netMargin = ass.netMarginGp;
                        rejections.add(r);
                    }
                    continue;
                }

                long expProfit = prices.netMarginGp * qty;
                if (portfolio.minPredictedProfitGp > 0 && expProfit < portfolio.minPredictedProfitGp)
                {
                    continue;
                }

                double[] bf = estimateFillTime(feat, true, qty, prices.buyPrice, hist.get(feat.itemId + ":buy"), mode.sessionWindowMinutes);
                double[] sf = estimateFillTime(feat, false, qty, prices.sellPrice, hist.get(feat.itemId + ":sell"), mode.sessionWindowMinutes);

                double timeHrs = (bf[0] + sf[0]) / 60.0;
                double riskPen = Math.max(0.0, Math.min(0.85,
                    0.50 * ass.manipScore + Math.min(0.30, feat.volatility24h * 2.5) + tierCfg.tierRiskPenalty));
                double fillComp = 0.5 * (bf[1] + sf[1]);
                double conf = 0.40 * fillComp + 0.30 * Math.max(0.0, Math.min(1.0, feat.spreadConsistency24h))
                    + 0.30 * Math.max(0.0, 1.0 - ass.manipScore);
                if (bl.unknownLimit) conf *= 0.65;
                if (ass.dumpBuyOpportunity) conf *= 0.80;
                if (ass.flags.contains("alch_floor_driven")) conf *= 0.85;
                conf = Math.max(0.05, Math.min(0.98, conf));

                double score = (expProfit / Math.max(timeHrs, 0.25)) * (1.0 - riskPen) * conf;
                long committed = prices.buyPrice * qty;

                ScoredCandidate c = new ScoredCandidate();
                c.feat = feat;
                c.assessment = ass;
                c.buyPrice = prices.buyPrice;
                c.sellPrice = prices.sellPrice;
                c.qty = qty;
                c.committedGp = committed;
                c.netMarginGp = prices.netMarginGp;
                c.expectedProfit = expProfit;
                c.totalEtaMin = bf[0] + sf[0];
                c.confidence = conf;
                c.score = score;
                c.scorePerGp = score / Math.max(committed, 1L);
                c.reason = buildBuyReason(feat, ass, bl.unknownLimit);
                candidates.add(c);
            }
        }

        // Step 2: Live offer management (reprice / cancel / cut-loss / partial fills / sell-only)
        double bestAltScore = 0.0;
        for (ScoredCandidate c : candidates)
        {
            if (c.score > bestAltScore)
            {
                bestAltScore = c.score;
            }
        }
        evaluateOpenOffers(
            activeOffers, featuresByItem, portfolio, mode, now, effectiveMembers, blocked,
            bestAltScore, freeSlots.size(), costs, hist, out.suggestions
        );

        // Step 3: Slot-and-cash aware knapsack for remaining free slots (respecting reservedSlots & sellOnly)
        int reserved = Math.max(0, Math.min(totalSlots - 1, portfolio.reservedSlots));
        int buySlotBudget = Math.max(0, freeSlots.size() - reserved);
        if (!dataStale && !portfolio.sellOnly && buySlotBudget > 0 && !candidates.isEmpty())
        {
            List<List<ScoredCandidate>> strategies = new ArrayList<>();
            List<ScoredCandidate> byScore = new ArrayList<>(candidates);
            byScore.sort(Comparator.comparingDouble((ScoredCandidate c) -> c.score).reversed());
            strategies.add(byScore);

            List<ScoredCandidate> bySqrt = new ArrayList<>(candidates);
            bySqrt.sort(Comparator.comparingDouble((ScoredCandidate c) -> c.score / Math.sqrt(Math.max(c.committedGp, 1L))).reversed());
            strategies.add(bySqrt);

            List<ScoredCandidate> byRoi = new ArrayList<>(candidates);
            byRoi.sort(Comparator.comparingDouble((ScoredCandidate c) -> c.scorePerGp).reversed());
            strategies.add(byRoi);

            double bestTot = -1.0;
            List<ScoredCandidate> bestPicks = Collections.emptyList();
            List<Long> bestQtys = Collections.emptyList();

            for (List<ScoredCandidate> ordered : strategies)
            {
                long remCash = usableCash;
                int remSlots = buySlotBudget;
                Map<String, Integer> catCounts = new HashMap<>();
                Set<Integer> seen = new HashSet<>(activeItemIds);
                List<ScoredCandidate> picks = new ArrayList<>();
                List<Long> qtys = new ArrayList<>();
                double totScore = 0.0;

                for (ScoredCandidate c : ordered)
                {
                    if (remSlots <= 0 || remCash <= 0) break;
                    if (seen.contains(c.feat.itemId)) continue;
                    if (c.feat.category != null && catCounts.getOrDefault(c.feat.category, 0) >= profCfg.maxItemsPerCategory)
                    {
                        continue;
                    }
                    long capCash = Math.min(remCash, maxItemCash);
                    long finalQty = Math.min(c.qty, capCash / c.buyPrice);
                    if (finalQty <= 0) continue;
                    long finalProfit = c.netMarginGp * finalQty;
                    if (finalProfit <= 0) continue;
                    if (portfolio.minPredictedProfitGp > 0 && finalProfit < portfolio.minPredictedProfitGp) continue;

                    totScore += c.score * ((double) finalQty / (double) Math.max(c.qty, 1L));
                    picks.add(c);
                    qtys.add(finalQty);
                    remCash -= finalQty * c.buyPrice;
                    remSlots--;
                    seen.add(c.feat.itemId);
                    if (c.feat.category != null)
                    {
                        catCounts.merge(c.feat.category, 1, Integer::sum);
                    }
                }
                if (totScore > bestTot)
                {
                    bestTot = totScore;
                    bestPicks = picks;
                    bestQtys = qtys;
                }
            }

            for (int i = 0; i < bestPicks.size(); i++)
            {
                ScoredCandidate c = bestPicks.get(i);
                long finalQty = bestQtys.get(i);
                Suggestion s = new Suggestion();
                s.type = "buy";
                s.slot = freeSlots.remove(0);
                s.itemId = c.feat.itemId;
                s.itemName = c.feat.name;
                s.price = c.buyPrice;
                s.sellTarget = c.sellPrice;
                s.qty = finalQty;
                s.expectedProfit = c.netMarginGp * finalQty;
                s.etaMin = Math.max(1, (int) Math.round(c.totalEtaMin));
                s.confidence = c.confidence;
                s.reason = c.reason;
                s.dumpBuy = c.assessment.dumpBuyOpportunity;
                s.manipScore = c.assessment.manipScore;
                s.tier = c.assessment.tier.getKey();
                s.passedFilters.addAll(c.assessment.passedFilters);
                s.topManipFactors.addAll(c.assessment.topManipFactors);
                out.suggestions.add(s);
            }
        }

        rejections.sort(Comparator.comparingDouble((RejectedItem r) -> r.netRoi).reversed());
        int lim = Math.min(12, rejections.size());
        for (int i = 0; i < lim; i++)
        {
            out.rejectedPreview.add(rejections.get(i));
        }
        return out;
    }

    private void evaluateOpenOffers(
        List<OpenOffer> offers,
        Map<Integer, ItemFeatures> featuresByItem,
        PortfolioState portfolio,
        AdjustMode mode,
        long now,
        boolean effectiveMembers,
        Set<Integer> blocked,
        double bestAltScore,
        int freeSlotsCount,
        Map<Integer, Long> costs,
        Map<String, List<Double>> hist,
        List<Suggestion> out
    )
    {
        for (OpenOffer o : offers)
        {
            String st = o.state.toUpperCase(Locale.ROOT);
            if ("EMPTY".equals(st) || "SOLD".equals(st) || "CANCELLED_BUY".equals(st) || "CANCELLED_SELL".equals(st))
            {
                continue;
            }
            ItemFeatures feat = featuresByItem.get(o.itemId);
            if (feat == null)
            {
                continue;
            }
            long refP = feat.low != null ? feat.low : (feat.high != null ? feat.high : o.price);
            PriceTier tier = RiskEngine.classifyTier(refP);
            TierCfg tierCfg = riskEngine.getTierCfg(tier);
            int remQty = Math.max(0, o.total - o.filled);
            double elapsedMin = Math.max(0.0, (now - o.updatedAt) / 60.0);

            if ("BOUGHT".equals(st) && o.filled > 0)
            {
                long avgBuy = (o.spent > 0) ? (o.spent / o.filled) : o.price;
                Long sellP = selectSellPriceForHeld(feat, tierCfg, avgBuy, false, mode, portfolio.sellOnly);
                if (sellP != null)
                {
                    double[] sf = estimateFillTime(feat, false, o.filled, sellP, hist.get(o.itemId + ":sell"), mode.sessionWindowMinutes);
                    Suggestion s = new Suggestion();
                    s.type = "sell";
                    s.slot = o.slot;
                    s.itemId = o.itemId;
                    s.itemName = feat.name;
                    s.price = sellP;
                    s.qty = o.filled;
                    s.expectedProfit = GeMaths.netMargin(avgBuy, sellP, o.itemId, riskEngine.getTaxExempt()) * o.filled;
                    s.etaMin = Math.max(1, (int) Math.round(sf[0]));
                    s.confidence = Math.min(0.95, Math.max(0.50, sf[1]));
                    s.isCutLoss = s.expectedProfit < 0;
                    s.reason = "Buy offer complete; sell now to realise profit";
                    out.add(s);
                }
                continue;
            }

            if ("BUYING".equals(st))
            {
                PricePair prices = selectPrices(feat, tierCfg, mode);
                if (portfolio.sellOnly)
                {
                    if (o.filled > 0)
                    {
                        long avgBuy = (o.spent > 0) ? (o.spent / o.filled) : o.price;
                        Long sellP = selectSellPriceForHeld(feat, tierCfg, avgBuy, false, mode, true);
                        if (sellP != null)
                        {
                            Suggestion s = new Suggestion();
                            s.type = "sell";
                            s.slot = o.slot;
                            s.itemId = o.itemId;
                            s.itemName = feat.name;
                            s.price = sellP;
                            s.qty = o.filled;
                            s.expectedProfit = GeMaths.netMargin(avgBuy, sellP, o.itemId, riskEngine.getTaxExempt()) * o.filled;
                            s.etaMin = 5;
                            s.confidence = 0.85;
                            s.reason = "Sell-only mode: cancel remaining buy and sell filled items";
                            out.add(s);
                            continue;
                        }
                    }
                    out.add(makeCancel(o, feat, remQty, "Sell-only mode active; cancel open buy offer"));
                    continue;
                }

                Long targetSell = prices != null ? Long.valueOf(prices.sellPrice) : feat.high;
                if (targetSell != null && GeMaths.netMargin(o.price, targetSell, o.itemId, riskEngine.getTaxExempt()) <= 0)
                {
                    out.add(makeCancel(o, feat, remQty, "Margin turned negative after 2% GE tax"));
                    continue;
                }

                Assessment ass = riskEngine.evaluate(
                    feat, portfolio.riskProfile, now, Math.max(remQty, 1), blocked, effectiveMembers, o.price, targetSell
                );
                if (!ass.passed)
                {
                    out.add(makeCancel(o, feat, remQty, "Now fails risk filter: " + ass.primaryRejection()));
                    continue;
                }

                double[] bf = estimateFillTime(feat, true, Math.max(remQty, 1), o.price, hist.get(o.itemId + ":buy"), mode.sessionWindowMinutes);
                // Cap staleness threshold at the player's chosen adjust interval (e.g. 5m -> 5m, 30m -> 30m)
                // so slow high-tier ETA estimates never prevent timely repricing.
                double staleLim = Math.min((double) mode.minutes, Math.max(mode.minStaleMinutes, mode.staleEtaMultiplier * bf[0]));
                if (prices != null && prices.buyPrice != o.price)
                {
                    long newM = GeMaths.netMargin(prices.buyPrice, prices.sellPrice, o.itemId, riskEngine.getTaxExempt());
                    long minMeaningfulMove = Math.max(1L, Math.min((long) (o.price * 0.0015), Math.max(1L, (long) (newM * 0.15))));
                    boolean outbid = elapsedMin >= mode.outbidRepriceAfterMinutes
                        && prices.buyPrice > o.price
                        && newM > 0
                        && (prices.buyPrice - o.price) >= minMeaningfulMove;
                    if ((elapsedMin >= staleLim || outbid) && newM >= Math.max(1L, tierCfg.minMarginGp))
                    {
                        Suggestion s = new Suggestion();
                        s.type = "reprice";
                        s.slot = o.slot;
                        s.itemId = o.itemId;
                        s.itemName = feat.name;
                        s.price = prices.buyPrice;
                        s.sellTarget = prices.sellPrice;
                        s.qty = Math.max(remQty, 1);
                        s.expectedProfit = newM * Math.max(remQty, 1);
                        s.etaMin = Math.max(1, (int) Math.round(bf[0]));
                        s.confidence = 0.82;
                        s.reason = outbid && elapsedMin < staleLim
                            ? String.format("Outbid after %dm; raise buy to %,d gp", (int) elapsedMin, prices.buyPrice)
                            : String.format("Buy stale (%dm); reprice to %,d gp", (int) elapsedMin, prices.buyPrice);
                        out.add(s);
                    }
                }
            }
            else if ("SELLING".equals(st))
            {
                Long costBasis = costs.get(o.itemId);
                double[] sf = estimateFillTime(feat, false, Math.max(remQty, 1), o.price, hist.get(o.itemId + ":sell"), mode.sessionWindowMinutes);
                boolean crashing = feat.price1hSlope < -0.05 && feat.sellVolumeRising;
                if (crashing && feat.low != null)
                {
                    Long exitP = selectSellPriceForHeld(feat, tierCfg, costBasis, true, mode, portfolio.sellOnly);
                    if (exitP != null && exitP < o.price)
                    {
                        long refCost = costBasis != null ? costBasis : o.price;
                        long lossNow = GeMaths.netMargin(refCost, exitP, o.itemId, riskEngine.getTaxExempt());
                        long projP = Math.max(1L, (long) (exitP * (1.0 + feat.price1hSlope)));
                        long projLoss = GeMaths.netMargin(refCost, projP, o.itemId, riskEngine.getTaxExempt());
                        if (projLoss < lossNow)
                        {
                            Suggestion s = new Suggestion();
                            s.type = "reprice";
                            s.slot = o.slot;
                            s.itemId = o.itemId;
                            s.itemName = feat.name;
                            s.price = exitP;
                            s.qty = Math.max(remQty, 1);
                            s.expectedProfit = lossNow * Math.max(remQty, 1);
                            s.etaMin = Math.max(1, (int) Math.round(sf[0] * 0.5));
                            s.confidence = 0.76;
                            s.isCutLoss = true;
                            s.reason = String.format(Locale.US, "Loss-cutting: crashing %.1f%%/1h; exit at %,d gp",
                                feat.price1hSlope * 100.0, exitP);
                            out.add(s);
                            continue;
                        }
                    }
                }

                // Cap sell staleness to the player's chosen adjust interval (or 3m in Sell-only mode)
                double staleLim = portfolio.sellOnly
                    ? 3.0
                    : Math.min((double) mode.minutes, Math.max(mode.minStaleMinutes, mode.staleEtaMultiplier * sf[0]));
                Long targetSell = selectSellPriceForHeld(feat, tierCfg, costBasis, false, mode, portfolio.sellOnly);
                if (targetSell != null && targetSell != o.price)
                {
                    long refCost = costBasis != null ? costBasis : (feat.low != null ? feat.low : targetSell);
                    long unitM = GeMaths.netMargin(refCost, targetSell, o.itemId, riskEngine.getTaxExempt());
                    long minMeaningfulDrop = Math.max(1L, (long) (o.price * 0.0012));
                    boolean undercut = elapsedMin >= (portfolio.sellOnly ? 2.0 : mode.outbidRepriceAfterMinutes)
                        && targetSell < o.price
                        && (o.price - targetSell) >= minMeaningfulDrop;
                    boolean staleDrop = elapsedMin >= staleLim && targetSell < o.price;
                    boolean staleRaise = elapsedMin >= staleLim && targetSell > o.price && (targetSell - o.price) >= minMeaningfulDrop && !portfolio.sellOnly;
                    if (undercut || staleDrop || staleRaise)
                    {
                        Suggestion s = new Suggestion();
                        s.type = "reprice";
                        s.slot = o.slot;
                        s.itemId = o.itemId;
                        s.itemName = feat.name;
                        s.price = targetSell;
                        s.qty = Math.max(remQty, 1);
                        s.expectedProfit = unitM * Math.max(remQty, 1);
                        s.etaMin = Math.max(1, (int) Math.round(sf[0]));
                        s.confidence = 0.84;
                        s.isCutLoss = s.expectedProfit < 0;
                        s.reason = undercut && elapsedMin < staleLim
                            ? String.format("Undercut after %dm; lower sell to %,d gp", (int) elapsedMin, targetSell)
                            : String.format("Sell stale (%dm); reprice to %,d gp", (int) elapsedMin, targetSell);
                        out.add(s);
                    }
                }
            }
        }
    }

    private Suggestion makeCancel(OpenOffer o, ItemFeatures feat, int remQty, String reason)
    {
        Suggestion s = new Suggestion();
        s.type = "cancel";
        s.slot = o.slot;
        s.itemId = o.itemId;
        s.itemName = feat.name;
        s.price = o.price;
        s.qty = remQty > 0 ? remQty : o.total;
        s.expectedProfit = 0L;
        s.etaMin = 1;
        s.confidence = 0.92;
        s.reason = reason;
        return s;
    }

    private String buildBuyReason(ItemFeatures f, Assessment a, boolean unknownLimit)
    {
        StringBuilder sb = new StringBuilder();
        if (a.dumpBuyOpportunity)
        {
            sb.append(String.format(Locale.US, "Dump-buy (%.1f%% 1h)", f.price1hSlope * 100.0));
        }
        else
        {
            sb.append(String.format(Locale.US, "Stable %.1f%% net spread", a.netRoi * 100.0));
        }
        sb.append(", 24h vol ").append(formatVol(f.vol24hTotal));
        sb.append(a.manipScore < 0.25 ? ", low manip" : String.format(Locale.US, ", manip %.2f", a.manipScore));
        if (unknownLimit)
        {
            sb.append(" (unknown limit)");
        }
        return sb.toString();
    }

    private static String formatVol(long v)
    {
        if (v >= 1_000_000L) return String.format(Locale.US, "%.1fM", v / 1_000_000.0);
        if (v >= 1_000L) return String.format(Locale.US, "%.1fk", v / 1_000.0);
        return Long.toString(v);
    }
}
