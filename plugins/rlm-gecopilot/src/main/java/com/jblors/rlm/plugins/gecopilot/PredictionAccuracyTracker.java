package com.jblors.rlm.plugins.gecopilot;

import com.jblors.rlm.plugins.gecopilot.MarketModels.LatestPrice;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PriceBucket;
import com.jblors.rlm.plugins.gecopilot.MarketModels.Suggestion;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Empirically tracks GE Copilot's suggested buy/sell prices against actual OSRS Wiki 5-minute
 * trades occurring 15-30 minutes later and appends results to ~/.runelite/ge-copilot/prediction_accuracy.csv.
 *
 * Uses strictly public OSRS Wiki market data; never interacts with third-party plugins.
 */
public final class PredictionAccuracyTracker
{
    private static final Logger log = LoggerFactory.getLogger(PredictionAccuracyTracker.class);

    private static final long DEDUPE_WINDOW_SEC = 600L;     // 10 min per item
    private static final long EVAL_MIN_AGE_SEC = 900L;      // 15 min minimum observation window
    private static final long EVAL_MAX_AGE_SEC = 2400L;     // 40 min expiry
    private static final int MAX_PENDING = 200;

    private static final String CSV_HEADER =
        "suggested_at,evaluated_at,item_id,item_name,type,adjust_min,suggested_buy,suggested_sell,"
            + "expected_unit_margin,min_realized_low,max_realized_high,buy_hit,sell_hit,realized_unit_margin";

    private static final class PendingRecord
    {
        final long suggestedAt;
        final int itemId;
        final String itemName;
        final String type;
        final int adjustMin;
        final long suggestedBuy;
        final long suggestedSell;
        final long expectedUnitMargin;

        PendingRecord(
            long suggestedAt,
            int itemId,
            String itemName,
            String type,
            int adjustMin,
            long suggestedBuy,
            long suggestedSell,
            long expectedUnitMargin
        )
        {
            this.suggestedAt = suggestedAt;
            this.itemId = itemId;
            this.itemName = itemName;
            this.type = type;
            this.adjustMin = adjustMin;
            this.suggestedBuy = suggestedBuy;
            this.suggestedSell = suggestedSell;
            this.expectedUnitMargin = expectedUnitMargin;
        }
    }

    private final File csvFile;
    private final Set<Integer> taxExempt;
    private final List<PendingRecord> pending = new ArrayList<>();
    private final Map<Integer, Long> lastRecordedByItem = new ConcurrentHashMap<>();

    private volatile int evaluatedCount = 0;
    private volatile int buyHitCount = 0;
    private volatile int sellHitCount = 0;

    public PredictionAccuracyTracker(File dataDir, Set<Integer> taxExempt)
    {
        this.csvFile = new File(dataDir, "prediction_accuracy.csv");
        this.taxExempt = taxExempt;
    }

    public synchronized void recordSuggestions(List<Suggestion> suggestions, int adjustMin, long now)
    {
        if (suggestions == null || suggestions.isEmpty())
        {
            return;
        }
        for (Suggestion s : suggestions)
        {
            if (s == null || s.itemId <= 0 || s.price <= 0)
            {
                continue;
            }
            if (!"buy".equalsIgnoreCase(s.type) && !"sell".equalsIgnoreCase(s.type))
            {
                continue;
            }
            Long prevTs = lastRecordedByItem.get(s.itemId);
            if (prevTs != null && (now - prevTs) < DEDUPE_WINDOW_SEC)
            {
                continue;
            }
            long buyP = "buy".equalsIgnoreCase(s.type) ? s.price : 0L;
            long sellP = "buy".equalsIgnoreCase(s.type) ? s.sellTarget : s.price;
            long unitMargin = (buyP > 0 && sellP > buyP)
                ? GeMaths.netMargin(buyP, sellP, s.itemId, taxExempt)
                : (s.qty > 0 ? s.expectedProfit / s.qty : 0L);

            pending.add(new PendingRecord(
                now,
                s.itemId,
                s.itemName != null ? s.itemName : ("Item #" + s.itemId),
                s.type.toLowerCase(),
                adjustMin,
                buyP,
                sellP,
                unitMargin
            ));
            lastRecordedByItem.put(s.itemId, now);

            while (pending.size() > MAX_PENDING)
            {
                pending.remove(0);
            }
        }
    }

    public synchronized int evaluateMature(WikiMarketClient wikiClient, long now)
    {
        if (wikiClient == null || pending.isEmpty())
        {
            return 0;
        }
        List<String> csvLines = new ArrayList<>();
        Iterator<PendingRecord> it = pending.iterator();
        while (it.hasNext())
        {
            PendingRecord rec = it.next();
            long age = now - rec.suggestedAt;
            if (age < EVAL_MIN_AGE_SEC)
            {
                continue;
            }

            List<PriceBucket> future5m = wikiClient.getRecent5mBuckets(rec.itemId, rec.suggestedAt);
            Long minLow = null;
            Long maxHigh = null;
            for (PriceBucket b : future5m)
            {
                if (b.avgLowPrice != null && b.avgLowPrice > 0.0)
                {
                    long lp = Math.round(b.avgLowPrice);
                    if (minLow == null || lp < minLow) minLow = lp;
                }
                if (b.avgHighPrice != null && b.avgHighPrice > 0.0)
                {
                    long hp = Math.round(b.avgHighPrice);
                    if (maxHigh == null || hp > maxHigh) maxHigh = hp;
                }
            }

            // Include /latest price if it traded after suggestedAt
            LatestPrice latest = wikiClient.getLatestPrices().get(rec.itemId);
            if (latest != null)
            {
                if (latest.low != null && latest.low > 0L && latest.lowTime != null && latest.lowTime > rec.suggestedAt)
                {
                    if (minLow == null || latest.low < minLow) minLow = latest.low;
                }
                if (latest.high != null && latest.high > 0L && latest.highTime != null && latest.highTime > rec.suggestedAt)
                {
                    if (maxHigh == null || latest.high > maxHigh) maxHigh = latest.high;
                }
            }

            // If we don't yet have observations on the needed side(s) and haven't hit expiry, wait a bit longer
            boolean hasNeededData = ("buy".equals(rec.type) && minLow != null && maxHigh != null)
                || ("sell".equals(rec.type) && maxHigh != null);
            if (!hasNeededData && age < EVAL_MAX_AGE_SEC)
            {
                continue;
            }

            it.remove();
            if (minLow == null && maxHigh == null)
            {
                continue;
            }

            boolean buyHit = rec.suggestedBuy > 0L && minLow != null && rec.suggestedBuy >= minLow;
            boolean sellHit = rec.suggestedSell > 0L && maxHigh != null && rec.suggestedSell <= maxHigh;
            long realizedMargin = 0L;
            if ("buy".equals(rec.type) && buyHit)
            {
                long exitP = sellHit ? rec.suggestedSell : (maxHigh != null ? maxHigh : rec.suggestedBuy);
                realizedMargin = GeMaths.netMargin(rec.suggestedBuy, exitP, rec.itemId, taxExempt);
            }

            evaluatedCount++;
            if (buyHit) buyHitCount++;
            if (sellHit) sellHitCount++;

            String safeName = rec.itemName.replace(",", " ").replace("\"", "");
            csvLines.add(
                rec.suggestedAt + ","
                    + now + ","
                    + rec.itemId + ","
                    + safeName + ","
                    + rec.type + ","
                    + rec.adjustMin + ","
                    + rec.suggestedBuy + ","
                    + rec.suggestedSell + ","
                    + rec.expectedUnitMargin + ","
                    + (minLow != null ? minLow : "") + ","
                    + (maxHigh != null ? maxHigh : "") + ","
                    + (buyHit ? 1 : 0) + ","
                    + (sellHit ? 1 : 0) + ","
                    + realizedMargin
            );
        }

        if (!csvLines.isEmpty())
        {
            appendLines(csvLines);
        }
        return csvLines.size();
    }

    public int getEvaluatedCount()
    {
        return evaluatedCount;
    }

    public int getBuyHitCount()
    {
        return buyHitCount;
    }

    public int getSellHitCount()
    {
        return sellHitCount;
    }

    public File getCsvFile()
    {
        return csvFile;
    }

    private void appendLines(List<String> lines)
    {
        try
        {
            File parent = csvFile.getParentFile();
            if (parent != null && !parent.exists())
            {
                parent.mkdirs();
            }
            boolean writeHeader = !csvFile.exists() || csvFile.length() == 0L;
            try (BufferedWriter bw = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(csvFile, true), StandardCharsets.UTF_8)))
            {
                if (writeHeader)
                {
                    bw.write(CSV_HEADER);
                    bw.newLine();
                }
                for (String line : lines)
                {
                    bw.write(line);
                    bw.newLine();
                }
            }
        }
        catch (Throwable t)
        {
            log.debug("Could not write prediction_accuracy.csv: {}", t.getMessage());
        }
    }
}
