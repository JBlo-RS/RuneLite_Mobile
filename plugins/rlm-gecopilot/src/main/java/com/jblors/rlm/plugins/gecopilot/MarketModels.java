package com.jblors.rlm.plugins.gecopilot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Core data models for on-device GE Copilot market analysis and flipping suggestions.
 */
public final class MarketModels
{
    private MarketModels()
    {
    }

    public enum RiskProfile
    {
        SAFE("safe", "Low"),
        BALANCED("balanced", "Med"),
        AGGRESSIVE("aggressive", "High");

        private final String key;
        private final String shortLabel;

        RiskProfile(String key, String shortLabel)
        {
            this.key = key;
            this.shortLabel = shortLabel;
        }

        public String getKey() { return key; }
        public String getShortLabel() { return shortLabel; }
    }

    public enum PriceTier
    {
        PENNY("penny"),
        LOW("low"),
        MID("mid"),
        HIGH("high"),
        MEGA("mega");

        private final String key;

        PriceTier(String key) { this.key = key; }
        public String getKey() { return key; }
    }

    public static final class ItemMapping
    {
        public int id;
        public String name;
        public boolean members;
        public Integer buyLimit;
        public Long highAlch;
        public Long value;
    }

    public static final class LatestPrice
    {
        public Long high;
        public Long highTime;
        public Long low;
        public Long lowTime;
    }

    public static final class PriceBucket
    {
        public long timestamp;
        public Double avgHighPrice;
        public long highPriceVolume;
        public Double avgLowPrice;
        public long lowPriceVolume;
    }

    public static final class ItemFeatures
    {
        public int itemId;
        public String name;
        public boolean members;
        public Integer buyLimit;
        public Long highAlch;
        public String category;

        public Long high;
        public Long highTime;
        public Long low;
        public Long lowTime;

        public Double avg5mHigh;
        public Double avg5mLow;
        public Double median1hHigh;
        public Double median1hLow;

        // Robust multi-hour EWMA + IQR forecast statistics (matches quantile low/high bands)
        public Double ewmaLow6h;
        public Double ewmaHigh6h;
        public double sigmaLow6h;
        public double sigmaHigh6h;
        public double slope6hLow;
        public double slope6hHigh;
        public Double medianSpread24h;
        public double ret24h;
        public double volImbalance1h;
        public double vwap24hDev;
        public double ema24hDev;
        public double bollingerZ24h;
        public Double ema30mLow;
        public Double ema30mHigh;

        public long vol24hHigh;
        public long vol24hLow;
        public long vol24hTotal;
        public long vol24hGp;
        public long vol4hTotal;
        public double buySellRatio24h = 1.0;

        public double spreadConsistency24h;
        public Double grossSpreadConsistency24h;
        public double spreadPctCurrent;
        public Double spreadPct30dMedian;

        public double robustZscore7d;
        public double robustZscore30d;
        public double price1hSlope;
        public boolean sellVolumeRising;

        public Double vol30dDailyMedian;
        public double tradeSparsity24h;
        public int historicalPumpCount;
        public double volatility24h;

        public double buySideUnitsPerMin;
        public double sellSideUnitsPerMin;
        public long asOf;
    }

    public static final class OpenOffer
    {
        public final int slot;
        public final int itemId;
        public final String state;
        public final long price;
        public final int total;
        public final int filled;
        public final long spent;
        public final long updatedAt;

        public OpenOffer(int slot, int itemId, String state, long price, int total, int filled, long spent, long updatedAt)
        {
            this.slot = slot;
            this.itemId = itemId;
            this.state = state;
            this.price = price;
            this.total = total;
            this.filled = filled;
            this.spent = spent;
            this.updatedAt = updatedAt;
        }
    }

    public static final class PortfolioState
    {
        public boolean members = true;
        public long coins = 0L;
        public List<OpenOffer> offers = new ArrayList<>();
        public Map<Integer, Integer> inventory = new LinkedHashMap<>();
        public Map<Integer, Integer> bank = new LinkedHashMap<>();
        public RiskProfile riskProfile = RiskProfile.BALANCED;
        public int cashReservePct = 5;
        public int adjustIntervalMinutes = 30;
        public boolean sellOnly = false;
        public long minPredictedProfitGp = 0L;
        public int reservedSlots = 0;
        public boolean f2pOnly = false;
    }

    public static final class Suggestion
    {
        public String type; // buy, sell, cancel, reprice
        public int slot;
        public int itemId;
        public String itemName;
        public long price;
        public long qty;
        public long expectedProfit;
        public int etaMin;
        public double confidence;
        public String reason;
        public boolean isCutLoss;
        public boolean dumpBuy;
        public boolean spikeSell;
        public long sellTarget;
        public double manipScore;
        public double predDrift30m;
        public double crashProb;
        public String tier;
        public List<String> passedFilters = new ArrayList<>();
        public List<String> topManipFactors = new ArrayList<>();
    }

    public static final class RejectedItem
    {
        public int itemId;
        public String itemName;
        public String reason;
        public double manipScore;
        public double netRoi;
        public long netMargin;
    }

    public static final class AllocationResult
    {
        public List<Suggestion> suggestions = new ArrayList<>();
        public List<RejectedItem> rejectedPreview = new ArrayList<>();
        public boolean dataStale;
        public String staleReason;
        public long generatedAt;
        public boolean mlActive;
        public String engineLabel;
    }

    public static final class CompletedFlip
    {
        public int itemId;
        public String itemName;
        public long quantity;
        public Long buyPrice;
        public long sellPrice;
        public long taxGp;
        public Long profitGp;
        public boolean unknownCostBasis;
        public Long boughtAt;
        public long soldAt;
    }
}
