package com.jblors.rlm.plugins.gecopilot;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemFeatures;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PriceTier;
import com.jblors.rlm.plugins.gecopilot.MarketModels.RiskProfile;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Risk engine implementing all Section 5.1 hard filters, Section 5.2 manipulation score,
 * Section 5.3 price tiers, and Section 5.4 risk profiles loaded from risk_config.json.
 */
public final class RiskEngine
{
    public static final class TierCfg
    {
        public long min24hUnits;
        public long minTradesPerSide;
        public double maxRoi;
        public long min24hGpVolume;
        public long minMarginGp;
        public long stepMinGp;
        public double tierRiskPenalty;
        public double liquidityCap4hFraction;
    }

    public static final class ProfileCfg
    {
        public double maxCashPctPerItem;
        public boolean allowDumpBuy;
        public Set<String> allowTiers = new HashSet<>();
        public int maxItemsPerCategory;
        public double maxManipScore;
        public double maxRoiCap;
        public double minSpreadConsistency;
        public double maxSpikeZscore;
        public double crash1hSlopeThreshold;
        public double minBuySellRatio;
        public double maxBuySellRatio;
        public double liquidityScaleFactor;
        public double liquidityCap4hFraction;
    }

    public static final class Assessment
    {
        public int itemId;
        public String itemName;
        public boolean passed;
        public PriceTier tier;
        public Long buyPrice;
        public Long sellPrice;
        public long netMarginGp;
        public double netRoi;
        public double manipScore;
        public List<String> topManipFactors = new ArrayList<>();
        public List<String> rejectionReasons = new ArrayList<>();
        public List<String> passedFilters = new ArrayList<>();
        public List<String> flags = new ArrayList<>();
        public boolean dumpBuyOpportunity;
        public boolean spikeSellAlert;

        public String primaryRejection()
        {
            return rejectionReasons.isEmpty() ? null : rejectionReasons.get(0);
        }
    }

    private final Map<PriceTier, TierCfg> tiers = new EnumMap<>(PriceTier.class);
    private final Map<RiskProfile, ProfileCfg> profiles = new EnumMap<>(RiskProfile.class);
    private final Set<Integer> globalBlocklist = new HashSet<>();
    private final Map<Integer, String> itemCategories = new HashMap<>();
    private final Set<Integer> taxExempt;

    private long defaultMaxAgeSec = 1800L;
    private long highValueThreshold = 50_000_000L;
    private long highValueMaxAgeSec = 3600L;
    private int liquidityQtyMult = 4;
    private double alchFloorTol = 0.02;

    private double wVol = 0.22;
    private double wPrice = 0.22;
    private double wSpread = 0.16;
    private double wSparsity = 0.16;
    private double wHist = 0.12;
    private double wLowPrice = 0.12;

    public RiskEngine()
    {
        this.taxExempt = GeMaths.getTaxExemptIds();
        loadRiskConfig();
        loadCategories();
    }

    private void loadRiskConfig()
    {
        try (InputStream is = RiskEngine.class.getResourceAsStream("risk_config.json"))
        {
            if (is == null)
            {
                throw new IllegalStateException("Missing bundled risk_config.json");
            }
            JsonObject root = new JsonParser().parse(new InputStreamReader(is, StandardCharsets.UTF_8)).getAsJsonObject();

            JsonObject tiersObj = root.getAsJsonObject("price_tiers");
            for (PriceTier t : PriceTier.values())
            {
                JsonObject o = tiersObj.getAsJsonObject(t.getKey());
                TierCfg cfg = new TierCfg();
                cfg.min24hUnits = o.get("min_24h_units").getAsLong();
                cfg.minTradesPerSide = o.get("min_trades_per_side").getAsLong();
                cfg.maxRoi = o.get("max_roi").getAsDouble();
                cfg.min24hGpVolume = o.get("min_24h_gp_volume").getAsLong();
                cfg.minMarginGp = o.get("min_margin_gp").getAsLong();
                cfg.stepMinGp = o.get("step_min_gp").getAsLong();
                cfg.tierRiskPenalty = o.get("tier_risk_penalty").getAsDouble();
                cfg.liquidityCap4hFraction = o.has("liquidity_cap_4h_fraction")
                    ? o.get("liquidity_cap_4h_fraction").getAsDouble()
                    : -1.0;
                tiers.put(t, cfg);
            }

            JsonObject profsObj = root.getAsJsonObject("profiles");
            for (RiskProfile p : RiskProfile.values())
            {
                JsonObject o = profsObj.getAsJsonObject(p.getKey());
                ProfileCfg cfg = new ProfileCfg();
                cfg.maxCashPctPerItem = o.get("max_cash_pct_per_item").getAsDouble();
                cfg.allowDumpBuy = o.get("allow_dump_buy").getAsBoolean();
                for (JsonElement el : o.getAsJsonArray("allow_high_tiers"))
                {
                    cfg.allowTiers.add(el.getAsString());
                }
                cfg.maxItemsPerCategory = o.get("max_items_per_category").getAsInt();
                cfg.maxManipScore = o.get("max_manip_score").getAsDouble();
                cfg.maxRoiCap = o.get("max_roi_cap").getAsDouble();
                cfg.minSpreadConsistency = o.get("min_spread_consistency").getAsDouble();
                cfg.maxSpikeZscore = o.get("max_spike_zscore").getAsDouble();
                cfg.crash1hSlopeThreshold = o.get("crash_1h_slope_threshold").getAsDouble();
                cfg.minBuySellRatio = o.get("min_buy_sell_ratio").getAsDouble();
                cfg.maxBuySellRatio = o.get("max_buy_sell_ratio").getAsDouble();
                cfg.liquidityScaleFactor = o.get("liquidity_scale_factor").getAsDouble();
                cfg.liquidityCap4hFraction = o.get("liquidity_cap_4h_fraction").getAsDouble();
                profiles.put(p, cfg);
            }

            JsonObject fresh = root.getAsJsonObject("freshness");
            defaultMaxAgeSec = fresh.get("default_max_age_seconds").getAsLong();
            highValueThreshold = fresh.get("high_value_price_threshold").getAsLong();
            highValueMaxAgeSec = fresh.get("high_value_max_age_seconds").getAsLong();
            liquidityQtyMult = root.get("liquidity_qty_multiplier").getAsInt();
            alchFloorTol = root.get("alch_floor_tolerance_pct").getAsDouble();

            JsonObject mw = root.getAsJsonObject("manip_weights");
            wVol = mw.get("volume_anomaly").getAsDouble();
            wPrice = mw.get("price_anomaly").getAsDouble();
            wSpread = mw.get("spread_anomaly").getAsDouble();
            wSparsity = mw.get("trade_sparsity").getAsDouble();
            wHist = mw.get("historical_clustering").getAsDouble();
            wLowPrice = mw.get("low_price_huge_margin").getAsDouble();

            JsonArray gb = root.getAsJsonArray("global_blocklist");
            if (gb != null)
            {
                for (JsonElement el : gb)
                {
                    globalBlocklist.add(el.getAsInt());
                }
            }
        }
        catch (Exception e)
        {
            throw new IllegalStateException("Failed loading risk_config.json", e);
        }
    }

    private void loadCategories()
    {
        try (InputStream is = RiskEngine.class.getResourceAsStream("item_categories.json"))
        {
            if (is == null)
            {
                return;
            }
            JsonObject root = new JsonParser().parse(new InputStreamReader(is, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject cats = root.getAsJsonObject("categories");
            for (Map.Entry<String, JsonElement> entry : cats.entrySet())
            {
                for (JsonElement idEl : entry.getValue().getAsJsonArray())
                {
                    itemCategories.put(idEl.getAsInt(), entry.getKey());
                }
            }
        }
        catch (Exception ignored)
        {
        }
    }

    public String getCategory(int itemId)
    {
        return itemCategories.get(itemId);
    }

    public Set<Integer> getTaxExempt()
    {
        return taxExempt;
    }

    public TierCfg getTierCfg(PriceTier tier)
    {
        return tiers.get(tier);
    }

    public ProfileCfg getProfileCfg(RiskProfile profile)
    {
        return profiles.get(profile);
    }

    public static PriceTier classifyTier(long price)
    {
        if (price < 1_000L) return PriceTier.PENNY;
        if (price < 100_000L) return PriceTier.LOW;
        if (price < 10_000_000L) return PriceTier.MID;
        if (price <= 250_000_000L) return PriceTier.HIGH;
        return PriceTier.MEGA;
    }

    private static double clamp01(double v)
    {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static final class Factor
    {
        final String label;
        final double contrib;

        Factor(String label, double contrib)
        {
            this.label = label;
            this.contrib = contrib;
        }
    }

    public Assessment evaluate(
        ItemFeatures feat,
        RiskProfile profile,
        long now,
        long suggestedQty,
        Set<Integer> playerBlocklist,
        boolean membersWorld,
        Long buyOverride,
        Long sellOverride
    )
    {
        ProfileCfg profCfg = profiles.get(profile);
        Assessment res = new Assessment();
        res.itemId = feat.itemId;
        res.itemName = feat.name;

        Long buyP = buyOverride != null ? buyOverride : feat.low;
        Long sellP = sellOverride != null ? sellOverride : feat.high;
        res.buyPrice = buyP;
        res.sellPrice = sellP;

        long refPrice = buyP != null ? buyP : (sellP != null ? sellP : 0L);
        PriceTier tier = classifyTier(refPrice);
        TierCfg tierCfg = tiers.get(tier);
        res.tier = tier;

        // World eligibility
        if (!membersWorld && feat.members)
        {
            res.rejectionReasons.add("members-only item excluded on F2P");
        }
        else
        {
            res.passedFilters.add("world_eligibility");
        }

        // 1. Blocklist (never bypassed)
        if (globalBlocklist.contains(feat.itemId) || (playerBlocklist != null && playerBlocklist.contains(feat.itemId)))
        {
            res.rejectionReasons.add("item is on blocklist");
        }
        else
        {
            res.passedFilters.add("blocklist");
        }

        // 2. Fresh prices (never bypassed)
        long maxAge = refPrice > highValueThreshold ? highValueMaxAgeSec : defaultMaxAgeSec;
        if (buyP == null || sellP == null || feat.highTime == null || feat.lowTime == null)
        {
            res.rejectionReasons.add("missing latest high/low price or timestamp");
        }
        else
        {
            long worstAge = Math.max(now - feat.highTime, now - feat.lowTime);
            if (worstAge > maxAge)
            {
                res.rejectionReasons.add(String.format("stale price data (%dm old > %dm limit)", worstAge / 60L, maxAge / 60L));
            }
            else
            {
                res.passedFilters.add("fresh_prices");
            }
        }

        // 3. Positive after tax (never bypassed)
        long marginGp = 0L;
        double roi = 0.0;
        if (buyP != null && sellP != null && buyP > 0)
        {
            marginGp = GeMaths.netMargin(buyP, sellP, feat.itemId, taxExempt);
            roi = GeMaths.netRoi(buyP, sellP, feat.itemId, taxExempt);
        }
        res.netMarginGp = marginGp;
        res.netRoi = roi;

        long minMargin = Math.max(1L, tierCfg.minMarginGp);
        if (marginGp < minMargin)
        {
            res.rejectionReasons.add(String.format("net margin after tax %,d gp < min %,d gp", marginGp, minMargin));
        }
        else
        {
            res.passedFilters.add("positive_after_tax");
        }

        // Tier eligibility
        if (!profCfg.allowTiers.contains(tier.getKey()))
        {
            res.rejectionReasons.add("price tier '" + tier.getKey() + "' disallowed in " + profile.getShortLabel() + " risk");
        }
        else
        {
            res.passedFilters.add("tier_eligibility");
        }

        // 4. Minimum liquidity
        double scale = profCfg.liquidityScaleFactor;
        long minUnits = Math.max(Math.round(tierCfg.min24hUnits * scale), liquidityQtyMult * Math.max(suggestedQty, 1L));
        long minSide = Math.round(tierCfg.minTradesPerSide * scale);
        if (feat.vol24hTotal < minUnits)
        {
            res.rejectionReasons.add(String.format("24h volume %,d < tier min %,d", feat.vol24hTotal, minUnits));
        }
        else if (feat.vol24hHigh < minSide || feat.vol24hLow < minSide)
        {
            res.rejectionReasons.add(String.format("24h trades/side (%,d / %,d) < min %,d", feat.vol24hHigh, feat.vol24hLow, minSide));
        }
        else
        {
            res.passedFilters.add("minimum_liquidity");
        }

        // 5. GP volume floor
        long minGpVol = Math.round(tierCfg.min24hGpVolume * scale);
        if (feat.vol24hGp < minGpVol)
        {
            res.rejectionReasons.add(String.format("24h GP vol %,d < floor %,d", feat.vol24hGp, minGpVol));
        }
        else
        {
            res.passedFilters.add("volume_gp_floor");
        }

        // 6. Sane spread
        double maxRoi = (tier == PriceTier.HIGH || tier == PriceTier.MEGA)
            ? tierCfg.maxRoi
            : Math.min(profCfg.maxRoiCap, tierCfg.maxRoi);
        if (roi > maxRoi)
        {
            res.rejectionReasons.add(String.format(Locale.US, "net ROI %.1f%% > cap %.1f%%", roi * 100.0, maxRoi * 100.0));
        }
        else
        {
            res.passedFilters.add("sane_spread");
        }

        // 7. Spread consistency (gross consistency on High/Mega + live net margin > tax)
        double effConsist = ((tier == PriceTier.HIGH || tier == PriceTier.MEGA) && feat.grossSpreadConsistency24h != null)
            ? feat.grossSpreadConsistency24h
            : feat.spreadConsistency24h;
        if (effConsist < profCfg.minSpreadConsistency)
        {
            res.rejectionReasons.add(String.format(Locale.US, "spread consistency %.0f%% < min %.0f%%",
                effConsist * 100.0, profCfg.minSpreadConsistency * 100.0));
        }
        else
        {
            res.passedFilters.add("spread_consistency");
        }

        // 8. No active spike
        if (feat.robustZscore7d > profCfg.maxSpikeZscore)
        {
            res.spikeSellAlert = true;
            res.flags.add("spike_sell_opportunity");
            res.rejectionReasons.add(String.format(Locale.US, "active price spike (z=%.2f > %.1f)", feat.robustZscore7d, profCfg.maxSpikeZscore));
        }
        else
        {
            res.passedFilters.add("no_active_spike");
        }

        // 9. No crash in progress (unless dump-buy in Aggressive)
        boolean crashing = feat.price1hSlope < profCfg.crash1hSlopeThreshold && feat.sellVolumeRising;
        if (crashing)
        {
            if (profCfg.allowDumpBuy)
            {
                res.dumpBuyOpportunity = true;
                res.flags.add("dump_buy_opportunity");
                res.passedFilters.add("dump_buy_mode_allowed");
            }
            else
            {
                res.rejectionReasons.add(String.format(Locale.US, "crash in progress (1h slope %.1f%%)", feat.price1hSlope * 100.0));
            }
        }
        else
        {
            res.passedFilters.add("no_crash_in_progress");
        }

        // 10. One-sided volume
        if (res.dumpBuyOpportunity)
        {
            if (feat.buySellRatio24h > profCfg.maxBuySellRatio)
            {
                res.rejectionReasons.add(String.format(Locale.US, "one-sided buy vol ratio %.2f", feat.buySellRatio24h));
            }
            else
            {
                res.passedFilters.add("one_sided_volume_dump_mode");
            }
        }
        else if (feat.buySellRatio24h < profCfg.minBuySellRatio || feat.buySellRatio24h > profCfg.maxBuySellRatio)
        {
            res.rejectionReasons.add(String.format(Locale.US, "one-sided 24h vol ratio %.2f", feat.buySellRatio24h));
        }
        else
        {
            res.passedFilters.add("one_sided_volume");
        }

        // 11. High-alch floor (flag only)
        if (feat.highAlch != null && buyP != null && feat.highAlch > 0)
        {
            double diffPct = Math.abs((double) (buyP - feat.highAlch)) / (double) feat.highAlch;
            if (diffPct <= alchFloorTol && roi < 0.02)
            {
                res.flags.add("alch_floor_driven");
            }
        }

        // Section 5.2 Manipulation score (0-1)
        List<Factor> factors = new ArrayList<>();

        double volScore = 0.0;
        if (feat.vol30dDailyMedian != null && feat.vol30dDailyMedian > 0)
        {
            double r = feat.vol24hTotal / feat.vol30dDailyMedian;
            if (r >= 10.0) volScore = 1.0;
            else if (r >= 3.0) volScore = clamp01((r - 3.0) / 7.0);
            else if (r <= 0.15) volScore = 1.0;
            else if (r < 0.5) volScore = clamp01((0.5 - r) / 0.35);
        }
        factors.add(new Factor("volume_anomaly", volScore * wVol));

        double maxZ = Math.max(Math.abs(feat.robustZscore7d), Math.abs(feat.robustZscore30d));
        factors.add(new Factor("price_anomaly", clamp01((maxZ - 1.5) / 3.5) * wPrice));

        double spreadScore = 0.0;
        if (feat.spreadPct30dMedian != null && feat.spreadPct30dMedian > 0)
        {
            double sr = feat.spreadPctCurrent / feat.spreadPct30dMedian;
            if (sr > 1.5) spreadScore = clamp01((sr - 1.5) / 2.5);
        }
        else if (feat.spreadPctCurrent > 0.15)
        {
            spreadScore = clamp01((feat.spreadPctCurrent - 0.10) / 0.20);
        }
        factors.add(new Factor("spread_anomaly", spreadScore * wSpread));

        double sp = clamp01(feat.tradeSparsity24h);
        double spScore = tier == PriceTier.HIGH ? clamp01((sp - 0.50) / 0.50)
            : (tier == PriceTier.MEGA ? clamp01((sp - 0.80) / 0.20) : sp);
        factors.add(new Factor("trade_sparsity", spScore * wSparsity));

        factors.add(new Factor("historical_clustering", clamp01(feat.historicalPumpCount * 0.5) * wHist));

        double lowPriceBait = 0.0;
        long refLow = feat.low != null ? feat.low : 0L;
        if (refLow > 0 && refLow < 10_000L && roi > 0.08)
        {
            lowPriceBait = clamp01((roi - 0.08) / 0.17);
        }
        factors.add(new Factor("low_price_huge_margin", lowPriceBait * wLowPrice));

        double totalManip = 0.0;
        for (Factor f : factors)
        {
            totalManip += f.contrib;
        }
        res.manipScore = clamp01(totalManip);
        factors.sort(Comparator.comparingDouble((Factor f) -> f.contrib).reversed());
        for (int i = 0; i < Math.min(2, factors.size()); i++)
        {
            res.topManipFactors.add(factors.get(i).label);
        }

        if (res.manipScore > profCfg.maxManipScore)
        {
            res.rejectionReasons.add(String.format(Locale.US, "manipulation score %.2f > %.2f (%s)",
                res.manipScore, profCfg.maxManipScore, String.join(", ", res.topManipFactors)));
        }
        else
        {
            res.passedFilters.add("manipulation_score");
        }

        res.passed = res.rejectionReasons.isEmpty();
        return res;
    }
}
