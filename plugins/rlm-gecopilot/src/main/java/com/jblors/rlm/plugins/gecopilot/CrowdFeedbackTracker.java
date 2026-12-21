package com.jblors.rlm.plugins.gecopilot;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Online anti-crowd & fill-feedback tracker persisted per account.
 *
 * Tracks items where the player's buy offers repeatedly get outbid, cancelled unfilled,
 * or stall far longer than expected (classic signs of heavy competition from Flipping Copilot
 * or merch bots), and smoothly penalizes their expected GP/hr ranking with a 6-hour decay
 * half-life so GE Copilot automatically rotates into less-contested items instead of chasing
 * margins to zero.
 */
public final class CrowdFeedbackTracker
{
    public static final double CROWD_HALF_LIFE_SEC = 6.0 * 3600.0;
    public static final double CLEAN_HALF_LIFE_SEC = 12.0 * 3600.0;
    public static final double MAX_CROWD_SCORE = 6.0;
    public static final double MAX_CLEAN_SCORE = 5.0;
    public static final double HEAVILY_CROWDED_THRESHOLD = 3.0;
    private static final long OUTBID_DEDUPE_SEC = 90L;

    public static final class CrowdRecord
    {
        public double crowdScore;
        public double cleanFillScore;
        public int totalOutbids;
        public int totalCleanFills;
        public long lastEventEpochSec;

        public CrowdRecord()
        {
        }

        public CrowdRecord(double crowdScore, double cleanFillScore, int totalOutbids, int totalCleanFills, long lastEventEpochSec)
        {
            this.crowdScore = crowdScore;
            this.cleanFillScore = cleanFillScore;
            this.totalOutbids = totalOutbids;
            this.totalCleanFills = totalCleanFills;
            this.lastEventEpochSec = lastEventEpochSec;
        }
    }

    private final Map<Integer, CrowdRecord> records = new ConcurrentHashMap<>();
    private final Map<Integer, Long> lastOutbidRecordedSec = new ConcurrentHashMap<>();

    public synchronized void loadRecords(Map<Integer, CrowdRecord> saved)
    {
        records.clear();
        lastOutbidRecordedSec.clear();
        if (saved == null)
        {
            return;
        }
        for (Map.Entry<Integer, CrowdRecord> e : saved.entrySet())
        {
            if (e.getKey() != null && e.getKey() > 0 && e.getValue() != null)
            {
                CrowdRecord r = e.getValue();
                records.put(e.getKey(), new CrowdRecord(
                    Math.max(0.0, Math.min(MAX_CROWD_SCORE, r.crowdScore)),
                    Math.max(0.0, Math.min(MAX_CLEAN_SCORE, r.cleanFillScore)),
                    Math.max(0, r.totalOutbids),
                    Math.max(0, r.totalCleanFills),
                    r.lastEventEpochSec
                ));
            }
        }
    }

    public synchronized Map<Integer, CrowdRecord> exportActiveRecords(long nowSec)
    {
        Map<Integer, CrowdRecord> out = new HashMap<>();
        for (Map.Entry<Integer, CrowdRecord> e : records.entrySet())
        {
            CrowdRecord r = e.getValue();
            double cScore = decayValue(r.crowdScore, r.lastEventEpochSec, nowSec, CROWD_HALF_LIFE_SEC);
            double cleanScore = decayValue(r.cleanFillScore, r.lastEventEpochSec, nowSec, CLEAN_HALF_LIFE_SEC);
            if (cScore >= 0.05 || cleanScore >= 0.05)
            {
                out.put(e.getKey(), new CrowdRecord(cScore, cleanScore, r.totalOutbids, r.totalCleanFills, nowSec));
            }
        }
        return out;
    }

    /**
     * Records that a buy offer on this item was outbid / needed repricing before filling.
     * Deduped over a 90s window per item so repeated 15s rescore ticks don't double-count.
     */
    public synchronized void recordOutbid(int itemId, long nowSec)
    {
        if (itemId <= 0)
        {
            return;
        }
        Long prev = lastOutbidRecordedSec.get(itemId);
        if (prev != null && (nowSec - prev) >= 0L && (nowSec - prev) < OUTBID_DEDUPE_SEC)
        {
            return;
        }
        lastOutbidRecordedSec.put(itemId, nowSec);
        CrowdRecord r = decayedCopy(itemId, nowSec);
        r.crowdScore = Math.min(MAX_CROWD_SCORE, r.crowdScore + 1.0);
        r.totalOutbids++;
        r.lastEventEpochSec = nowSec;
        records.put(itemId, r);
    }

    /**
     * Records that an open buy offer was cancelled with zero or minimal fill (market ran away / wall of bots).
     */
    public synchronized void recordUnfilledCancel(int itemId, long nowSec)
    {
        if (itemId <= 0)
        {
            return;
        }
        CrowdRecord r = decayedCopy(itemId, nowSec);
        r.crowdScore = Math.min(MAX_CROWD_SCORE, r.crowdScore + 1.35);
        r.totalOutbids++;
        r.lastEventEpochSec = nowSec;
        records.put(itemId, r);
    }

    /**
     * Records a completed buy fill duration. Fast fills relieve crowd penalty and add a modest
     * reliability boost; very sluggish fills add mild crowd friction.
     */
    public synchronized void recordBuyFill(int itemId, double fillMinutes, int expectedEtaMin, long nowSec)
    {
        if (itemId <= 0)
        {
            return;
        }
        CrowdRecord r = decayedCopy(itemId, nowSec);
        double fastLimit = Math.max(8.0, expectedEtaMin * 0.85);
        double slowLimit = Math.max(25.0, expectedEtaMin * 2.0);
        if (fillMinutes <= fastLimit)
        {
            r.crowdScore = Math.max(0.0, r.crowdScore - 0.80);
            r.cleanFillScore = Math.min(MAX_CLEAN_SCORE, r.cleanFillScore + 1.0);
            r.totalCleanFills++;
        }
        else if (fillMinutes >= slowLimit)
        {
            r.crowdScore = Math.min(MAX_CROWD_SCORE, r.crowdScore + 0.45);
        }
        r.lastEventEpochSec = nowSec;
        records.put(itemId, r);
    }

    /**
     * Mild penalty when the user explicitly taps Skip on an item.
     */
    public synchronized void recordSkip(int itemId, long nowSec)
    {
        if (itemId <= 0)
        {
            return;
        }
        CrowdRecord r = decayedCopy(itemId, nowSec);
        r.crowdScore = Math.min(MAX_CROWD_SCORE, r.crowdScore + 0.35);
        r.lastEventEpochSec = nowSec;
        records.put(itemId, r);
    }

    public synchronized double getDecayedCrowdScore(int itemId, long nowSec)
    {
        CrowdRecord r = records.get(itemId);
        if (r == null)
        {
            return 0.0;
        }
        return decayValue(r.crowdScore, r.lastEventEpochSec, nowSec, CROWD_HALF_LIFE_SEC);
    }

    public synchronized double getDecayedCleanScore(int itemId, long nowSec)
    {
        CrowdRecord r = records.get(itemId);
        if (r == null)
        {
            return 0.0;
        }
        return decayValue(r.cleanFillScore, r.lastEventEpochSec, nowSec, CLEAN_HALF_LIFE_SEC);
    }

    public synchronized boolean isHeavilyCrowded(int itemId, long nowSec)
    {
        return getDecayedCrowdScore(itemId, nowSec) >= HEAVILY_CROWDED_THRESHOLD;
    }

    /**
     * Smooth multiplier applied to candidate EV/hr:
     * - 0.0 score -> 1.00x (up to 1.12x with repeated clean fills)
     * - 1.0 score (1 outbid) -> ~0.66x
     * - 2.0 score (2 outbids) -> ~0.43x
     * - 3.0 score (heavily crowded) -> ~0.28x
     * - 4.5+ score -> floored at 0.15x
     */
    public synchronized double evMultiplier(int itemId, long nowSec)
    {
        CrowdRecord r = records.get(itemId);
        if (r == null)
        {
            return 1.0;
        }
        double cScore = decayValue(r.crowdScore, r.lastEventEpochSec, nowSec, CROWD_HALF_LIFE_SEC);
        double cleanScore = decayValue(r.cleanFillScore, r.lastEventEpochSec, nowSec, CLEAN_HALF_LIFE_SEC);
        double penalty = Math.max(0.15, Math.exp(-0.42 * cScore));
        double bonus = cScore < 0.5 ? (1.0 + Math.min(0.12, cleanScore * 0.04)) : 1.0;
        return penalty * bonus;
    }

    public synchronized String statusSummary(int itemId, long nowSec)
    {
        double cScore = getDecayedCrowdScore(itemId, nowSec);
        double mult = evMultiplier(itemId, nowSec);
        String label;
        if (cScore >= HEAVILY_CROWDED_THRESHOLD)
        {
            label = "Crowded";
        }
        else if (cScore >= 1.5)
        {
            label = "Contested";
        }
        else if (cScore >= 0.5)
        {
            label = "Mild friction";
        }
        else if (mult > 1.02)
        {
            label = "Clean fills";
        }
        else
        {
            label = "Clear";
        }
        return String.format(Locale.US, "%s (%.2fx)", label, mult);
    }

    public synchronized int trackedCount()
    {
        return records.size();
    }

    private CrowdRecord decayedCopy(int itemId, long nowSec)
    {
        CrowdRecord existing = records.get(itemId);
        if (existing == null)
        {
            return new CrowdRecord(0.0, 0.0, 0, 0, nowSec);
        }
        double c = decayValue(existing.crowdScore, existing.lastEventEpochSec, nowSec, CROWD_HALF_LIFE_SEC);
        double cl = decayValue(existing.cleanFillScore, existing.lastEventEpochSec, nowSec, CLEAN_HALF_LIFE_SEC);
        return new CrowdRecord(c, cl, existing.totalOutbids, existing.totalCleanFills, nowSec);
    }

    private static double decayValue(double value, long lastSec, long nowSec, double halfLifeSec)
    {
        if (value <= 0.0)
        {
            return 0.0;
        }
        long dt = nowSec - lastSec;
        if (dt <= 0L)
        {
            return value;
        }
        return value * Math.pow(0.5, dt / halfLifeSec);
    }
}
