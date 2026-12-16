package com.jblors.rlm.plugins.gecopilot;

import com.jblors.rlm.plugins.gecopilot.GeMaths.BuyLimitTracker;
import com.jblors.rlm.plugins.gecopilot.MarketModels.AllocationResult;
import com.jblors.rlm.plugins.gecopilot.MarketModels.CompletedFlip;
import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemFeatures;
import com.jblors.rlm.plugins.gecopilot.MarketModels.OpenOffer;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PortfolioState;
import com.jblors.rlm.plugins.gecopilot.MarketModels.RiskProfile;
import com.jblors.rlm.plugins.gecopilot.MarketModels.Suggestion;
import com.jblors.rlm.plugins.gecopilot.RiskEngine.Assessment;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Assert;
import org.junit.Test;

/**
 * Full unit test suite for standalone on-device RuneLite Mobile GE Copilot plugin.
 */
public class GeCopilotEngineTest
{
    private static final long NOW = 1_765_212_000L;

    private static ItemFeatures healthyItem(int id, String name, long low, long high, long volSide, int limit, boolean members)
    {
        ItemFeatures f = new ItemFeatures();
        f.itemId = id;
        f.name = name;
        f.members = members;
        f.buyLimit = limit;
        f.highAlch = Math.max(1L, low / 2L);
        f.high = high;
        f.highTime = NOW - 60L;
        f.low = low;
        f.lowTime = NOW - 60L;
        f.avg5mHigh = (double) high;
        f.avg5mLow = (double) low;
        f.median1hHigh = (double) high;
        f.median1hLow = (double) low;
        f.vol24hHigh = volSide;
        f.vol24hLow = volSide;
        f.vol24hTotal = volSide * 2L;
        f.vol24hGp = f.vol24hTotal * ((low + high) / 2L);
        f.vol4hTotal = Math.max(10L, f.vol24hTotal / 6L);
        f.buySellRatio24h = 1.0;
        f.spreadConsistency24h = 0.90;
        f.grossSpreadConsistency24h = 0.95;
        f.spreadPctCurrent = (double) (high - low) / (double) low;
        f.spreadPct30dMedian = f.spreadPctCurrent;
        f.robustZscore7d = 0.3;
        f.robustZscore30d = 0.2;
        f.price1hSlope = 0.0;
        f.sellVolumeRising = false;
        f.vol30dDailyMedian = (double) f.vol24hTotal;
        f.tradeSparsity24h = 0.05;
        f.buySideUnitsPerMin = volSide / 1440.0;
        f.sellSideUnitsPerMin = volSide / 1440.0;
        f.asOf = NOW;
        return f;
    }

    @Test
    public void testGeTaxRoundingCapAndExempt()
    {
        Assert.assertEquals(0L, GeMaths.geTax(49L, 4151));
        Assert.assertEquals(1L, GeMaths.geTax(50L, 4151));
        Assert.assertEquals(1L, GeMaths.geTax(99L, 4151));
        Assert.assertEquals(2L, GeMaths.geTax(100L, 4151));
        Assert.assertEquals(5_000_000L, GeMaths.geTax(250_000_000L, 4151));
        Assert.assertEquals(5_000_000L, GeMaths.geTax(500_000_000L, 4151));
        Assert.assertEquals(0L, GeMaths.geTax(15_000_000L, 13190)); // Old school bond exempt
    }

    @Test
    public void testBuyLimitExact4hWindow()
    {
        BuyLimitTracker t = new BuyLimitTracker();
        t.recordBuy(560, 25_000L, NOW);
        Assert.assertEquals(0L, t.getRemaining(560, 25_000, NOW + GeMaths.FOUR_HOURS_SECONDS - 1L, 0, 0).remaining);
        Assert.assertEquals(25_000L, t.getRemaining(560, 25_000, NOW + GeMaths.FOUR_HOURS_SECONDS, 0, 0).remaining);
    }

    @Test
    public void testRiskEngineRejectsBondsPumpsStaleAndDumpsInSafe()
    {
        RiskEngine engine = new RiskEngine();

        // Old school bond (#13190) globally blocklisted (10% conversion fee)
        ItemFeatures bond = healthyItem(13190, "Old school bond", 11_500_000L, 11_650_000L, 4000L, 100, true);
        Assert.assertFalse(engine.evaluate(bond, RiskProfile.AGGRESSIVE, NOW, 1, null, true, null, null).passed);

        // Synthetic 3x pump on thin volume rejected
        ItemFeatures pump = healthyItem(99001, "Pump helm", 3_900_000L, 4_500_000L, 6L, 50, true);
        pump.robustZscore7d = 9.0;
        pump.tradeSparsity24h = 0.95;
        Assert.assertFalse(engine.evaluate(pump, RiskProfile.AGGRESSIVE, NOW, 1, null, true, null, null).passed);

        // Stale 2h old data rejected even in Aggressive
        ItemFeatures stale = healthyItem(4151, "Abyssal whip", 1_500_000L, 1_580_000L, 1500L, 70, true);
        stale.highTime = NOW - 7200L;
        stale.lowTime = NOW - 7200L;
        Assert.assertFalse(engine.evaluate(stale, RiskProfile.AGGRESSIVE, NOW, 1, null, true, null, null).passed);

        // Synthetic -40% dump rejected in Safe, flagged dump-buy in Aggressive
        ItemFeatures dump = healthyItem(4151, "Abyssal whip", 900_000L, 960_000L, 2000L, 70, true);
        dump.price1hSlope = -0.40;
        dump.sellVolumeRising = true;
        dump.vol24hLow = 8000L;
        dump.vol24hHigh = 1200L;
        dump.buySellRatio24h = 1200.0 / 8000.0;
        Assert.assertFalse(engine.evaluate(dump, RiskProfile.SAFE, NOW, 1, null, true, null, null).passed);
        Assessment agg = engine.evaluate(dump, RiskProfile.AGGRESSIVE, NOW, 1, null, true, null, null);
        Assert.assertTrue(agg.passed);
        Assert.assertTrue(agg.dumpBuyOpportunity);
    }

    @Test
    public void test1bAllocationDeploysHighGearAndRespectsModes()
    {
        RiskEngine risk = new RiskEngine();
        FlipEngine engine = new FlipEngine(risk);

        Map<Integer, ItemFeatures> mkt = new HashMap<>();
        mkt.put(26374, healthyItem(26374, "Zaryte crossbow", 301_875_000L, 307_811_000L, 145L, 8, true));
        mkt.put(26382, healthyItem(26382, "Torva full helm", 164_558_000L, 168_870_000L, 80L, 8, true));
        mkt.put(12825, healthyItem(12825, "Arcane spirit shield", 102_838_000L, 105_944_000L, 40L, 8, true));
        mkt.put(560, healthyItem(560, "Death rune", 200L, 212L, 600_000L, 25_000, false));
        // Item with null low price (common in live Wiki /latest) must never cause NPE
        ItemFeatures nullLow = healthyItem(99998, "Null low item", 1000L, 1200L, 10L, 50, true);
        nullLow.low = null;
        nullLow.avg5mLow = null;
        mkt.put(99998, nullLow);

        PortfolioState p = new PortfolioState();
        p.coins = 1_000_000_000L;
        p.members = true;
        p.riskProfile = RiskProfile.BALANCED;
        p.minPredictedProfitGp = 200_000L;
        p.reservedSlots = 2;

        AllocationResult res = engine.allocate(p, mkt, new BuyLimitTracker(), NOW, null, null, null, null, false, null);
        long committed = 0L;
        for (Suggestion s : res.suggestions)
        {
            Assert.assertTrue(s.expectedProfit >= 200_000L);
            committed += s.price * s.qty;
        }
        Assert.assertTrue(res.suggestions.size() <= 6);
        Assert.assertTrue("Expected >300M deployed on 1B stack, got " + committed, committed >= 300_000_000L);

        // Sell-only mode stops all buys and cancels open buy offers
        p.sellOnly = true;
        p.offers = Collections.singletonList(new OpenOffer(0, 560, "BUYING", 201L, 10_000, 0, 0L, NOW - 60L));
        AllocationResult sellOnlyRes = engine.allocate(p, mkt, new BuyLimitTracker(), NOW, null, null, null, null, false, null);
        for (Suggestion s : sellOnlyRes.suggestions)
        {
            Assert.assertNotEquals("buy", s.type);
        }
        Assert.assertTrue(sellOnlyRes.suggestions.stream().anyMatch(s -> "cancel".equals(s.type)));
    }

    @Test
    public void testFifoTrackerPartialFillsAndUnknownBasis()
    {
        FifoProfitTracker fifo = new FifoProfitTracker(GeMaths.getTaxExemptIds());
        fifo.recordBuy(560, 100L, 200L, NOW - 600L);
        fifo.recordBuy(560, 100L, 210L, NOW - 300L);

        List<CompletedFlip> f1 = fifo.recordSell(560, "Death rune", 150L, 220L, NOW);
        Assert.assertEquals(2, f1.size());
        Assert.assertEquals(Long.valueOf(1600L), f1.get(0).profitGp);
        Assert.assertEquals(Long.valueOf(300L), f1.get(1).profitGp);

        List<CompletedFlip> f2 = fifo.recordSell(560, "Death rune", 80L, 220L, NOW + 60L);
        Assert.assertEquals(2, f2.size());
        Assert.assertTrue(f2.get(1).unknownCostBasis);
        Assert.assertNull(f2.get(1).profitGp);
    }

    @Test
    public void testZeroAutomationComplianceAndMobileNaming()
    {
        Assert.assertTrue(RlmName.PREFIX.startsWith("<html><font color="));
        Assert.assertEquals("1.036M", GeCopilotPanel.formatCompactGp(1_036_000L));
        Assert.assertEquals("-179.9K", GeCopilotPanel.formatCompactGp(-179_900L));

        for (Method m : GeCopilotPlugin.class.getDeclaredMethods())
        {
            for (Class<?> param : m.getParameterTypes())
            {
                String n = param.getSimpleName();
                Assert.assertNotEquals("MenuEntryAdded", n);
                Assert.assertNotEquals("MenuOptionClicked", n);
                Assert.assertNotEquals("MouseEvent", n);
                Assert.assertNotEquals("KeyEvent", n);
            }
        }
    }

    @Test
    public void testAbortSwapAndCollectableStateLogic()
    {
        AllocationResult res = new AllocationResult();
        Suggestion cancelS = new Suggestion();
        cancelS.type = "cancel";
        cancelS.slot = 1;
        Suggestion repriceS = new Suggestion();
        repriceS.type = "reprice";
        repriceS.slot = 2;
        Suggestion sellPartialS = new Suggestion();
        sellPartialS.type = "sell";
        sellPartialS.slot = 3;
        res.suggestions.add(cancelS);
        res.suggestions.add(repriceS);
        res.suggestions.add(sellPartialS);

        OpenOffer buyingSlot1 = new OpenOffer(1, 560, "BUYING", 200L, 1000, 0, 0L, NOW);
        OpenOffer sellingSlot2 = new OpenOffer(2, 4151, "SELLING", 1_500_000L, 1, 0, 0L, NOW);
        OpenOffer buyingSlot3 = new OpenOffer(3, 560, "BUYING", 200L, 1000, 400, 80_000L, NOW);
        OpenOffer boughtSlot3 = new OpenOffer(3, 560, "BOUGHT", 200L, 1000, 1000, 200_000L, NOW);
        OpenOffer healthySlot4 = new OpenOffer(4, 560, "BUYING", 200L, 1000, 0, 0L, NOW);

        Assert.assertTrue(GeCopilotPlugin.shouldSwapAbortForSlot(1, res, buyingSlot1));
        Assert.assertFalse(GeCopilotPlugin.shouldSwapModifyForSlot(1, res, buyingSlot1));

        // Reprice uses GE "Modify offer" instead of "Abort offer"
        Assert.assertTrue(GeCopilotPlugin.shouldSwapModifyForSlot(2, res, sellingSlot2));
        Assert.assertFalse(GeCopilotPlugin.shouldSwapAbortForSlot(2, res, sellingSlot2));
        repriceS.isCutLoss = true;
        Assert.assertTrue(GeCopilotPlugin.shouldSwapModifyForSlot(2, res, sellingSlot2));
        Assert.assertFalse(GeCopilotPlugin.shouldSwapAbortForSlot(2, res, sellingSlot2));

        Assert.assertTrue(GeCopilotPlugin.shouldSwapAbortForSlot(3, res, buyingSlot3));
        Assert.assertFalse(GeCopilotPlugin.shouldSwapAbortForSlot(3, res, boughtSlot3));
        Assert.assertFalse(GeCopilotPlugin.shouldSwapAbortForSlot(4, res, healthySlot4));
        Assert.assertFalse(GeCopilotPlugin.shouldSwapModifyForSlot(4, res, healthySlot4));

        Assert.assertTrue(GeCopilotOverlay.isOfferCollectableState("BOUGHT"));
        Assert.assertTrue(GeCopilotOverlay.isOfferCollectableState("SOLD"));
        Assert.assertTrue(GeCopilotOverlay.isOfferCollectableState("CANCELLED_BUY"));
        Assert.assertTrue(GeCopilotOverlay.isOfferCollectableState("CANCELLED_SELL"));
        Assert.assertFalse(GeCopilotOverlay.isOfferCollectableState("BUYING"));
        Assert.assertFalse(GeCopilotOverlay.isOfferCollectableState("SELLING"));
        Assert.assertFalse(GeCopilotOverlay.isOfferCollectableState("EMPTY"));
    }

    @Test
    public void testStaleLowTrendAndModePricingOptimizer()
    {
        RiskEngine risk = new RiskEngine();
        FlipEngine engine = new FlipEngine(risk);
        RiskEngine.TierCfg highTier = risk.getTierCfg(MarketModels.PriceTier.HIGH);
        RiskEngine.TierCfg megaTier = risk.getTierCfg(MarketModels.PriceTier.MEGA);

        // Saturated heart scenario: 25m-old stale low dip while 1h low & trend rose
        ItemFeatures heart = healthyItem(27641, "Saturated heart", 67_647_372L, 69_753_603L, 275L, 8, true);
        heart.avg5mLow = null;
        heart.lowTime = NOW - 1500L; // 25m stale
        heart.median1hLow = 68_320_455.0;
        heart.price1hSlope = 0.005; // +0.5%/hr uptrend

        FlipEngine.PricePair p30m = engine.selectPrices(heart, highTier, AdjustMode.THIRTY_MIN);
        FlipEngine.PricePair p24h = engine.selectPrices(heart, highTier, AdjustMode.TWENTY_FOUR_HOURS);
        Assert.assertNotNull(p30m);
        Assert.assertNotNull(p24h);
        // 30m should blend stale low + uptrend toward ~68.0M+ instead of anchoring at stale 67.68M
        Assert.assertTrue("Expected 30m buy >= 67.95M, got " + p30m.buyPrice, p30m.buyPrice >= 67_950_000L);
        Assert.assertTrue("Expected 30m net margin > 0, got " + p30m.netMarginGp, p30m.netMarginGp > 0L);
        // 24h passive mode stays more patient than 30m mode
        Assert.assertTrue("Expected 24h buy < 30m buy (" + p24h.buyPrice + " vs " + p30m.buyPrice + ")", p24h.buyPrice < p30m.buyPrice);

        // Crash-safety guard: falling item must NOT pull stale low UP toward pre-crash 1h low
        ItemFeatures falling = healthyItem(27641, "Falling heart", 67_000_000L, 69_200_000L, 275L, 8, true);
        falling.avg5mLow = null;
        falling.lowTime = NOW - 1500L;
        falling.median1hLow = 68_300_000.0;
        falling.price1hSlope = -0.020; // -2%/hr downtrend
        FlipEngine.PricePair pFall = engine.selectPrices(falling, highTier, AdjustMode.THIRTY_MIN);
        Assert.assertNotNull(pFall);
        Assert.assertTrue("Falling item must not chase pre-crash 1h low, got " + pFall.buyPrice, pFall.buyPrice < 67_200_000L);

        // Flat fresh Mega gear still preserves >= 80% of net margin
        ItemFeatures ely = healthyItem(12817, "Elysian spirit shield", 365_732_401L, 371_300_000L, 65L, 8, true);
        FlipEngine.PricePair pEly = engine.selectPrices(ely, megaTier, AdjustMode.THIRTY_MIN);
        Assert.assertNotNull(pEly);
        Assert.assertTrue("Expected Elysian net margin >= 450k, got " + pEly.netMarginGp, pEly.netMarginGp >= 450_000L);

        // Quantile forecast outlier resistance (Mystic smoke staff 1-trade panic dump must not drag buy to 1.86M)
        ItemFeatures staff = healthyItem(12000, "Mystic smoke staff", 1_855_869L, 2_000_000L, 340L, 8, true);
        staff.avg5mLow = 1_855_869.0;
        staff.avg5mHigh = 2_000_000.0;
        staff.ewmaLow6h = 1_935_000.0;
        staff.ewmaHigh6h = 1_990_000.0;
        staff.ema30mLow = 1_932_000.0;
        staff.ema30mHigh = 1_990_000.0;
        staff.sigmaLow6h = 8_000.0;
        staff.sigmaHigh6h = 8_000.0;
        staff.medianSpread24h = 0.028;
        FlipEngine.PricePair pStaff = engine.selectPrices(staff, risk.getTierCfg(MarketModels.PriceTier.MID), AdjustMode.THIRTY_MIN);
        Assert.assertNotNull(pStaff);
        Assert.assertTrue("Expected outlier-shrunk Mystic smoke staff buy >= 1.91M, got " + pStaff.buyPrice, pStaff.buyPrice >= 1_910_000L);
        Assert.assertTrue("Expected positive net margin, got " + pStaff.netMarginGp, pStaff.netMarginGp > 0L);
    }

    @Test
    public void testLightGbmQuantileModelLoadsPredictsAndOptimizesEv()
    {
        QuantileModel model = QuantileModel.loadDefault();
        Assert.assertTrue("Expected bundled quantile_model.json to load", model.isLoaded());
        Assert.assertTrue("Expected >= 10,000 training rows", model.getTrainRows() >= 10_000);

        ItemFeatures f = healthyItem(21006, "Kodai wand", 46_900_000L, 48_800_000L, 240L, 8, true);
        f.ewmaLow6h = 47_000_000.0;
        f.ewmaHigh6h = 48_700_000.0;
        f.sigmaLow6h = 300_000.0;
        f.sigmaHigh6h = 300_000.0;
        f.medianSpread24h = 0.036;

        QuantileModel.QuantileForecast qf = model.predict(f);
        Assert.assertNotNull(qf);
        Assert.assertTrue(qf.lowP25 <= qf.lowP50 && qf.lowP50 <= qf.lowP75);
        Assert.assertTrue(qf.highP25 <= qf.highP50 && qf.highP50 <= qf.highP75);
        Assert.assertTrue("Expected lowP50 near 47M, got " + qf.lowP50, qf.lowP50 > 44_000_000.0 && qf.lowP50 < 50_000_000.0);

        FlipEngine.PricePair pair = model.optimizeOfferPair(f, qf, AdjustMode.THIRTY_MIN, 1L, GeMaths.getTaxExemptIds());
        Assert.assertNotNull(pair);
        Assert.assertTrue("Expected positive net margin on healthy Kodai wand, got " + pair.netMarginGp, pair.netMarginGp > 0L);

        // 5m mode should stay at least as tight as 24h mode on buy price
        FlipEngine.PricePair pair5m = model.optimizeOfferPair(f, qf, AdjustMode.FIVE_MIN, 1L, GeMaths.getTaxExemptIds());
        FlipEngine.PricePair pair24h = model.optimizeOfferPair(f, qf, AdjustMode.TWENTY_FOUR_HOURS, 1L, GeMaths.getTaxExemptIds());
        Assert.assertNotNull(pair5m);
        Assert.assertNotNull(pair24h);
        Assert.assertTrue("Expected 5m buy >= 24h buy", pair5m.buyPrice >= pair24h.buyPrice);
    }

    @Test
    public void testPartialBuyCollectDoesNotSellUntilCompleteOrSellOnly()
    {
        RiskEngine risk = new RiskEngine();
        FlipEngine engine = new FlipEngine(risk);
        ItemFeatures whip = healthyItem(4151, "Abyssal whip", 1_500_000L, 1_600_000L, 4_000L, 70, true);
        Map<Integer, ItemFeatures> feats = Collections.singletonMap(4151, whip);

        // Player placed buy for 4 whips, collected 1 partway through (still 1/4 BUYING in slot 0)
        PortfolioState pNormal = new PortfolioState();
        pNormal.members = true;
        pNormal.coins = 50_000_000L;
        pNormal.sellOnly = false;
        pNormal.offers.add(new OpenOffer(0, 4151, "BUYING", 1_500_000L, 4, 1, 1_500_000L, NOW - 60L));
        pNormal.inventory.put(4151, 1);

        AllocationResult resNormal = engine.allocate(
            pNormal, feats, new BuyLimitTracker(), NOW, null, null, null, null, false, null
        );
        boolean suggestedSellNormal = resNormal.suggestions.stream()
            .anyMatch(s -> "sell".equals(s.type) && s.itemId == 4151);
        Assert.assertFalse("Must NOT sell partial collected units while BUYING offer is still open", suggestedSellNormal);

        // Once Sell-only mode is enabled, held units SHOULD be suggested to sell
        pNormal.sellOnly = true;
        AllocationResult resSellOnly = engine.allocate(
            pNormal, feats, new BuyLimitTracker(), NOW, null, null, null, null, false, null
        );
        boolean suggestedSellOnly = resSellOnly.suggestions.stream()
            .anyMatch(s -> "sell".equals(s.type) && s.itemId == 4151 && s.qty == 1);
        Assert.assertTrue("Sell-only mode should sell held units immediately", suggestedSellOnly);

        // Once the buy offer completes (BOUGHT) or is cancelled (CANCELLED_BUY), normal mode SHOULD sell
        pNormal.sellOnly = false;
        pNormal.offers.clear();
        pNormal.offers.add(new OpenOffer(0, 4151, "CANCELLED_BUY", 1_500_000L, 4, 1, 1_500_000L, NOW - 10L));
        AllocationResult resCancelled = engine.allocate(
            pNormal, feats, new BuyLimitTracker(), NOW, null, null, null, null, false, null
        );
        boolean suggestedAfterCancel = resCancelled.suggestions.stream()
            .anyMatch(s -> "sell".equals(s.type) && s.itemId == 4151 && s.qty == 1);
        Assert.assertTrue("Should suggest selling held units once buy offer is cancelled/completed", suggestedAfterCancel);
    }
}
