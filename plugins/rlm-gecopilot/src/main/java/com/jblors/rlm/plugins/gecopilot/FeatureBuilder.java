package com.jblors.rlm.plugins.gecopilot;

import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemFeatures;
import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemMapping;
import com.jblors.rlm.plugins.gecopilot.MarketModels.LatestPrice;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PriceBucket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Computes rolling 24h/7d/30d market features per item from Wiki API snapshots.
 */
public final class FeatureBuilder
{
    private FeatureBuilder()
    {
    }

    public static ItemFeatures compute(
        ItemMapping mapping,
        LatestPrice latest,
        List<PriceBucket> buckets5m,
        List<PriceBucket> buckets1h,
        long now,
        Set<Integer> taxExempt,
        String category
    )
    {
        ItemFeatures feat = new ItemFeatures();
        feat.itemId = mapping.id;
        feat.name = mapping.name != null ? mapping.name : ("Item #" + mapping.id);
        feat.members = mapping.members;
        feat.buyLimit = mapping.buyLimit;
        feat.highAlch = mapping.highAlch;
        feat.category = category;
        feat.asOf = now;

        if (latest != null)
        {
            feat.high = latest.high;
            feat.highTime = latest.highTime;
            feat.low = latest.low;
            feat.lowTime = latest.lowTime;
        }

        List<PriceBucket> b5 = buckets5m != null ? new ArrayList<>(buckets5m) : Collections.emptyList();
        List<PriceBucket> b1 = buckets1h != null ? new ArrayList<>(buckets1h) : Collections.emptyList();
        if (b5.size() > 1)
        {
            b5.sort(Comparator.comparingLong(x -> x.timestamp));
        }
        if (b1.size() > 1)
        {
            b1.sort(Comparator.comparingLong(x -> x.timestamp));
        }

        long cutoff1h = now - 3600L;
        long cutoff4h = now - 4L * 3600L;
        long cutoff24h = now - 24L * 3600L;
        long cutoff7d = now - 7L * 86400L;
        long cutoff30d = now - 30L * 86400L;

        List<PriceBucket> b5_24h = new ArrayList<>();
        List<PriceBucket> b5_4h = new ArrayList<>();
        List<PriceBucket> b5_1h = new ArrayList<>();
        for (PriceBucket b : b5)
        {
            if (b.timestamp >= cutoff24h)
            {
                b5_24h.add(b);
                if (b.timestamp >= cutoff4h)
                {
                    b5_4h.add(b);
                    if (b.timestamp >= cutoff1h)
                    {
                        b5_1h.add(b);
                    }
                }
            }
        }

        List<PriceBucket> b1_24h = new ArrayList<>();
        List<PriceBucket> b1_7d = new ArrayList<>();
        List<PriceBucket> b1_30d = new ArrayList<>();
        for (PriceBucket b : b1)
        {
            if (b.timestamp >= cutoff30d)
            {
                b1_30d.add(b);
                if (b.timestamp >= cutoff7d)
                {
                    b1_7d.add(b);
                    if (b.timestamp >= cutoff24h)
                    {
                        b1_24h.add(b);
                    }
                }
            }
        }

        // Recent 5m averages & 1h medians
        if (!b5_1h.isEmpty())
        {
            List<Double> highs1h = new ArrayList<>();
            List<Double> lows1h = new ArrayList<>();
            for (PriceBucket b : b5_1h)
            {
                if (b.avgHighPrice != null)
                {
                    highs1h.add(b.avgHighPrice);
                    feat.avg5mHigh = b.avgHighPrice;
                }
                if (b.avgLowPrice != null)
                {
                    lows1h.add(b.avgLowPrice);
                    feat.avg5mLow = b.avgLowPrice;
                }
            }
            if (!highs1h.isEmpty())
            {
                feat.median1hHigh = median(highs1h);
            }
            if (!lows1h.isEmpty())
            {
                feat.median1hLow = median(lows1h);
            }

            // Live 5-minute 30m EMA for low & high (recency * sqrt(vol) weighted over last 12 5m candles)
            int start5 = Math.max(0, b5_1h.size() - 12);
            double wL = 0.0;
            double pL = 0.0;
            double wH = 0.0;
            double pH = 0.0;
            for (int i = start5; i < b5_1h.size(); i++)
            {
                PriceBucket b5c = b5_1h.get(i);
                double ageM = Math.max(1.0, (now - b5c.timestamp) / 60.0);
                double rw = Math.exp(-ageM / 20.0);
                if (b5c.avgLowPrice != null && b5c.avgLowPrice > 0.0)
                {
                    double vl = Math.sqrt(Math.max(1.0, (double) b5c.lowPriceVolume));
                    wL += rw * vl;
                    pL += rw * vl * b5c.avgLowPrice;
                }
                if (b5c.avgHighPrice != null && b5c.avgHighPrice > 0.0)
                {
                    double vh = Math.sqrt(Math.max(1.0, (double) b5c.highPriceVolume));
                    wH += rw * vh;
                    pH += rw * vh * b5c.avgHighPrice;
                }
            }
            if (wL > 0.0)
            {
                feat.ema30mLow = pL / wL;
            }
            if (wH > 0.0)
            {
                feat.ema30mHigh = pH / wH;
            }
        }
        // Fallback 1h anchors from latest hourly buckets when 5m window has no trade on one side
        if ((feat.median1hLow == null || feat.median1hHigh == null) && !b1_24h.isEmpty())
        {
            for (int i = b1_24h.size() - 1; i >= Math.max(0, b1_24h.size() - 2); i--)
            {
                PriceBucket b = b1_24h.get(i);
                if (feat.median1hLow == null && b.avgLowPrice != null)
                {
                    feat.median1hLow = b.avgLowPrice;
                }
                if (feat.median1hHigh == null && b.avgHighPrice != null)
                {
                    feat.median1hHigh = b.avgHighPrice;
                }
            }
        }

        // Robust 6h EWMA, IQR half-width (sigma), 6h trend slopes, and 24h median spread
        if (!b1_24h.isEmpty())
        {
            double[] lowStats = computeSideEwma6h(b1_24h, now, false);
            if (lowStats != null)
            {
                feat.ewmaLow6h = lowStats[0];
                feat.sigmaLow6h = lowStats[1];
                feat.slope6hLow = lowStats[2];
            }
            double[] highStats = computeSideEwma6h(b1_24h, now, true);
            if (highStats != null)
            {
                feat.ewmaHigh6h = highStats[0];
                feat.sigmaHigh6h = highStats[1];
                feat.slope6hHigh = highStats[2];
            }
            List<Double> spreads24 = new ArrayList<>();
            for (PriceBucket b : b1_24h)
            {
                if (b.avgHighPrice != null && b.avgLowPrice != null && b.avgLowPrice > 0 && b.avgHighPrice > b.avgLowPrice)
                {
                    spreads24.add((b.avgHighPrice - b.avgLowPrice) / b.avgLowPrice);
                }
            }
            if (!spreads24.isEmpty())
            {
                feat.medianSpread24h = median(spreads24);
            }
            // 24h return and latest-hour buy/sell volume imbalance (ML features 16 & 17)
            PriceBucket firstB = b1_24h.get(0);
            Double firstMid = bucketMid(firstB);
            if (firstMid != null && firstMid > 0.0 && feat.ewmaLow6h != null && feat.ewmaHigh6h != null)
            {
                double curMid = 0.5 * (feat.ewmaLow6h + feat.ewmaHigh6h);
                feat.ret24h = Math.max(-0.5, Math.min(0.5, (curMid - firstMid) / firstMid));
            }
            PriceBucket lastB = b1_24h.get(b1_24h.size() - 1);
            double imb = (lastB.highPriceVolume + 1.0) / (lastB.lowPriceVolume + 1.0);
            feat.volImbalance1h = Math.log(Math.max(0.05, Math.min(20.0, imb)));

            // 24h SMA, EMA, Bollinger Z-score, and VWAP (ML features 18, 19, 20)
            if (feat.ewmaLow6h != null && feat.ewmaHigh6h != null)
            {
                double curMid = 0.5 * (feat.ewmaLow6h + feat.ewmaHigh6h);
                if (curMid > 0.0)
                {
                    List<Double> mids24Ind = new ArrayList<>(b1_24h.size());
                    double pvSum = 0.0;
                    double vSum = 0.0;
                    double ema24 = -1.0;
                    double alpha24 = 2.0 / (Math.max(b1_24h.size(), 6) + 1.0);
                    for (PriceBucket b : b1_24h)
                    {
                        Double mb = bucketMid(b);
                        if (mb != null && mb > 0.0)
                        {
                            mids24Ind.add(mb);
                            ema24 = ema24 < 0.0 ? mb : (alpha24 * mb + (1.0 - alpha24) * ema24);
                            double vb = Math.max(1.0, (double) (b.highPriceVolume + b.lowPriceVolume));
                            pvSum += mb * vb;
                            vSum += vb;
                        }
                    }
                    double sma24 = curMid;
                    if (!mids24Ind.isEmpty())
                    {
                        double sumM = 0.0;
                        for (double m : mids24Ind)
                        {
                            sumM += m;
                        }
                        sma24 = sumM / mids24Ind.size();
                    }
                    double std24 = curMid * 0.005;
                    if (mids24Ind.size() >= 2)
                    {
                        double varM = 0.0;
                        for (double m : mids24Ind)
                        {
                            double d = m - sma24;
                            varM += d * d;
                        }
                        std24 = Math.sqrt(Math.max(0.0, varM / mids24Ind.size()));
                    }
                    double vwap24 = vSum > 0.0 ? (pvSum / vSum) : sma24;
                    if (ema24 <= 0.0)
                    {
                        ema24 = sma24;
                    }
                    feat.vwap24hDev = Math.max(-0.25, Math.min(0.25, (curMid - vwap24) / curMid));
                    feat.ema24hDev = Math.max(-0.25, Math.min(0.25, (curMid - ema24) / curMid));
                    feat.bollingerZ24h = Math.max(-4.0, Math.min(4.0, (curMid - sma24) / Math.max(std24, curMid * 0.004)));
                }
            }
        }

        // 24h volumes (prefer 1h buckets, fallback to 5m)
        List<PriceBucket> volSrc = !b1_24h.isEmpty() ? b1_24h : b5_24h;
        long volHigh24h = 0L;
        long volLow24h = 0L;
        for (PriceBucket b : volSrc)
        {
            volHigh24h += b.highPriceVolume;
            volLow24h += b.lowPriceVolume;
        }
        feat.vol24hHigh = volHigh24h;
        feat.vol24hLow = volLow24h;
        feat.vol24hTotal = volHigh24h + volLow24h;

        // 4h volume (only use 5m sum when >= 3h of 5m buckets exist; otherwise use 1h buckets)
        if (b5_4h.size() >= 36)
        {
            long sum4h = 0L;
            for (PriceBucket b : b5_4h)
            {
                sum4h += b.highPriceVolume + b.lowPriceVolume;
            }
            feat.vol4hTotal = sum4h;
        }
        else if (!b1_24h.isEmpty())
        {
            long sum4h = 0L;
            int cnt4h = 0;
            for (PriceBucket b : b1_24h)
            {
                if (b.timestamp >= cutoff4h)
                {
                    sum4h += b.highPriceVolume + b.lowPriceVolume;
                    cnt4h++;
                }
            }
            feat.vol4hTotal = cnt4h > 0 ? sum4h : (feat.vol24hTotal / 6L);
        }
        else
        {
            feat.vol4hTotal = feat.vol24hTotal / 6L;
        }

        // Reference price & 24h GP volume
        Double refPrice = null;
        if (feat.high != null && feat.low != null)
        {
            refPrice = (feat.high + feat.low) / 2.0;
        }
        else if (feat.high != null)
        {
            refPrice = feat.high.doubleValue();
        }
        else if (feat.low != null)
        {
            refPrice = feat.low.doubleValue();
        }
        else if (feat.avg5mHigh != null && feat.avg5mLow != null)
        {
            refPrice = (feat.avg5mHigh + feat.avg5mLow) / 2.0;
        }
        if (refPrice != null)
        {
            feat.vol24hGp = Math.round(feat.vol24hTotal * refPrice);
        }

        // Buy/sell ratio over 24h
        if (volLow24h > 0 && volHigh24h > 0)
        {
            feat.buySellRatio24h = (double) volHigh24h / (double) volLow24h;
        }
        else if (volHigh24h == 0 && volLow24h == 0)
        {
            feat.buySellRatio24h = 0.0;
        }
        else if (volLow24h == 0)
        {
            feat.buySellRatio24h = Double.POSITIVE_INFINITY;
        }
        else
        {
            feat.buySellRatio24h = 0.0;
        }

        // Spread consistency across 24 x 1h buckets (net & gross)
        if (!b1_24h.isEmpty())
        {
            int posNet = 0;
            int posGross = 0;
            for (PriceBucket b : b1_24h)
            {
                if (b.avgHighPrice != null && b.avgLowPrice != null)
                {
                    long sp = Math.round(b.avgHighPrice);
                    long bp = Math.round(b.avgLowPrice);
                    if (sp > bp)
                    {
                        posGross++;
                    }
                    if (GeMaths.netMargin(bp, sp, mapping.id, taxExempt) > 0)
                    {
                        posNet++;
                    }
                }
            }
            feat.spreadConsistency24h = (double) posNet / (double) b1_24h.size();
            feat.grossSpreadConsistency24h = (double) posGross / (double) b1_24h.size();
        }
        else
        {
            feat.spreadConsistency24h = 0.0;
            feat.grossSpreadConsistency24h = 0.0;
        }

        if (feat.high != null && feat.low != null && feat.low > 0)
        {
            feat.spreadPctCurrent = (double) (feat.high - feat.low) / (double) feat.low;
        }

        // 30d median spread & daily volume median
        if (!b1_30d.isEmpty())
        {
            List<Double> spreads30d = new ArrayList<>();
            Map<Long, Long> dailyVols = new HashMap<>();
            for (PriceBucket b : b1_30d)
            {
                if (b.avgHighPrice != null && b.avgLowPrice != null && b.avgLowPrice > 0)
                {
                    spreads30d.add((b.avgHighPrice - b.avgLowPrice) / b.avgLowPrice);
                }
                long dayKey = b.timestamp / 86400L;
                dailyVols.merge(dayKey, b.highPriceVolume + b.lowPriceVolume, Long::sum);
            }
            if (!spreads30d.isEmpty())
            {
                feat.spreadPct30dMedian = median(spreads30d);
            }
            if (!dailyVols.isEmpty())
            {
                List<Double> dv = new ArrayList<>();
                for (Long v : dailyVols.values())
                {
                    dv.add(v.doubleValue());
                }
                feat.vol30dDailyMedian = median(dv);
            }
        }

        // Robust z-scores vs 7d and 30d
        List<Double> highs7d = new ArrayList<>();
        List<Double> mids7d = new ArrayList<>();
        for (PriceBucket b : b1_7d)
        {
            if (b.avgHighPrice != null)
            {
                highs7d.add(b.avgHighPrice);
            }
            Double mid = bucketMid(b);
            if (mid != null)
            {
                mids7d.add(mid);
            }
        }
        List<Double> mids30d = new ArrayList<>();
        for (PriceBucket b : b1_30d)
        {
            Double mid = bucketMid(b);
            if (mid != null)
            {
                mids30d.add(mid);
            }
        }

        Double evalHigh = feat.high != null ? Double.valueOf(feat.high.doubleValue()) : refPrice;
        if (evalHigh != null && (!highs7d.isEmpty() || !mids7d.isEmpty()))
        {
            feat.robustZscore7d = robustZScore(evalHigh, !highs7d.isEmpty() ? highs7d : mids7d);
        }
        if (refPrice != null && !mids30d.isEmpty())
        {
            feat.robustZscore30d = robustZScore(refPrice, mids30d);
        }

        // 1h slope & rising sell volume (crash check)
        if (b1_24h.size() >= 2)
        {
            PriceBucket prev = b1_24h.get(b1_24h.size() - 2);
            PriceBucket curr = b1_24h.get(b1_24h.size() - 1);
            Double p0 = prev.avgLowPrice != null ? prev.avgLowPrice : prev.avgHighPrice;
            Double p1 = curr.avgLowPrice != null ? curr.avgLowPrice : curr.avgHighPrice;
            if (p0 != null && p1 != null && p0 > 0)
            {
                feat.price1hSlope = (p1 - p0) / p0;
                feat.sellVolumeRising = curr.lowPriceVolume > Math.max(prev.lowPriceVolume * 1.25, 1.0);
            }
        }

        // Sparsity
        if (!b5_24h.isEmpty())
        {
            int nonzero = 0;
            for (PriceBucket b : b5_24h)
            {
                if (b.highPriceVolume + b.lowPriceVolume > 0)
                {
                    nonzero++;
                }
            }
            feat.tradeSparsity24h = 1.0 - ((double) nonzero / (double) b5_24h.size());
        }
        else
        {
            feat.tradeSparsity24h = feat.vol24hTotal > 0 ? 0.0 : 1.0;
        }

        // 24h volatility
        List<Double> mids24h = new ArrayList<>();
        for (PriceBucket b : b1_24h)
        {
            Double m = bucketMid(b);
            if (m != null)
            {
                mids24h.add(m);
            }
        }
        if (mids24h.size() >= 2)
        {
            double mean = 0.0;
            for (double v : mids24h)
            {
                mean += v;
            }
            mean /= mids24h.size();
            if (mean > 0)
            {
                double var = 0.0;
                for (double v : mids24h)
                {
                    double d = v - mean;
                    var += d * d;
                }
                feat.volatility24h = Math.sqrt(var / mids24h.size()) / mean;
            }
        }

        // Per-minute side rates for fill-time model
        if (b5_4h.size() >= 12)
        {
            double mins = b5_4h.size() * 5.0;
            long sumLow = 0L;
            long sumHigh = 0L;
            for (PriceBucket b : b5_4h)
            {
                sumLow += b.lowPriceVolume;
                sumHigh += b.highPriceVolume;
            }
            feat.buySideUnitsPerMin = sumLow / mins;
            feat.sellSideUnitsPerMin = sumHigh / mins;
        }
        else
        {
            feat.buySideUnitsPerMin = feat.vol24hLow / 1440.0;
            feat.sellSideUnitsPerMin = feat.vol24hHigh / 1440.0;
        }

        return feat;
    }

    private static double[] computeSideEwma6h(List<PriceBucket> b1_24h, long now, boolean highSide)
    {
        List<PriceBucket> valid = new ArrayList<>();
        for (PriceBucket b : b1_24h)
        {
            Double p = highSide ? b.avgHighPrice : b.avgLowPrice;
            if (p != null && p > 0)
            {
                valid.add(b);
            }
        }
        if (valid.isEmpty())
        {
            return null;
        }
        int start = Math.max(0, valid.size() - 6);
        List<PriceBucket> recent = valid.subList(start, valid.size());
        List<Double> vals = new ArrayList<>(recent.size());
        for (PriceBucket b : recent)
        {
            vals.add(highSide ? b.avgHighPrice : b.avgLowPrice);
        }
        double med = median(vals);
        List<Double> devs = new ArrayList<>(vals.size());
        for (double v : vals)
        {
            devs.add(Math.abs(v - med));
        }
        double mad = median(devs);
        double sigma = Math.max(mad * 1.4826, med * 0.004);

        double wSum = 0.0;
        double pSum = 0.0;
        for (PriceBucket b : recent)
        {
            double p = highSide ? b.avgHighPrice : b.avgLowPrice;
            long vol = Math.max(1L, highSide ? b.highPriceVolume : b.lowPriceVolume);
            double ageH = Math.max(0.5, (now - b.timestamp) / 3600.0);
            double rw = Math.exp(-ageH / 1.5) * Math.sqrt((double) vol);
            double pw = Math.max(med - 2.0 * sigma, Math.min(med + 2.0 * sigma, p));
            wSum += rw;
            pSum += rw * pw;
        }
        double ewma = wSum > 0.0 ? (pSum / wSum) : med;

        double slope = 0.0;
        if (recent.size() >= 4)
        {
            int half = recent.size() / 2;
            double oldSum = 0.0;
            for (int i = 0; i < half; i++)
            {
                oldSum += vals.get(i);
            }
            double newSum = 0.0;
            for (int i = half; i < vals.size(); i++)
            {
                newSum += vals.get(i);
            }
            double oldMean = oldSum / half;
            double newMean = newSum / (vals.size() - half);
            if (oldMean > 0.0)
            {
                double rawSlope = ((newMean - oldMean) / oldMean) / Math.max(1.0, (double) half);
                slope = Math.max(-0.015, Math.min(0.015, rawSlope));
            }
        }
        return new double[]{ewma, sigma, slope};
    }

    private static Double bucketMid(PriceBucket b)
    {
        if (b.avgHighPrice != null && b.avgLowPrice != null)
        {
            return (b.avgHighPrice + b.avgLowPrice) / 2.0;
        }
        return b.avgHighPrice != null ? b.avgHighPrice : b.avgLowPrice;
    }

    static double median(List<Double> values)
    {
        double[] arr = new double[values.size()];
        for (int i = 0; i < values.size(); i++)
        {
            arr[i] = values.get(i);
        }
        Arrays.sort(arr);
        int mid = arr.length / 2;
        if (arr.length % 2 == 0)
        {
            return (arr[mid - 1] + arr[mid]) / 2.0;
        }
        return arr[mid];
    }

    static double robustZScore(double value, List<Double> series)
    {
        if (series.isEmpty())
        {
            return 0.0;
        }
        double med = median(series);
        List<Double> absDevs = new ArrayList<>(series.size());
        for (double v : series)
        {
            absDevs.add(Math.abs(v - med));
        }
        double mad = median(absDevs);
        double scaledMad = 1.4826 * mad;
        if (scaledMad <= 1e-9)
        {
            double floor = Math.max(Math.abs(med) * 0.02, 1.0);
            return (value - med) / floor;
        }
        return (value - med) / scaledMad;
    }
}
