package com.jblors.rlm.plugins.gecopilot;

import com.google.gson.Gson;
import com.jblors.rlm.plugins.gecopilot.AlphaV5Engine.LivePrediction;
import com.jblors.rlm.plugins.gecopilot.ArbitrageEngine.ArbKind;
import com.jblors.rlm.plugins.gecopilot.ArbitrageEngine.ArbOpportunity;
import com.jblors.rlm.plugins.gecopilot.FlipEngine.PricePair;
import com.jblors.rlm.plugins.gecopilot.GeMaths.BuyLimitTracker;
import com.jblors.rlm.plugins.gecopilot.LocalStore.AccountData;
import com.jblors.rlm.plugins.gecopilot.LocalStore.FiveMinCache;
import com.jblors.rlm.plugins.gecopilot.LocalStore.HourlyCache;
import com.jblors.rlm.plugins.gecopilot.MarketModels.AllocationResult;
import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemMapping;
import com.jblors.rlm.plugins.gecopilot.MarketModels.LatestPrice;
import com.jblors.rlm.plugins.gecopilot.MarketModels.OpenOffer;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PortfolioState;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PriceBucket;
import com.jblors.rlm.plugins.gecopilot.MarketModels.RiskProfile;
import com.jblors.rlm.plugins.gecopilot.MarketModels.Suggestion;
import com.jblors.rlm.plugins.gecopilot.SwingEngine.SwingCandidate;
import java.io.File;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import okhttp3.OkHttpClient;
import org.junit.Assert;
import org.junit.Test;

/**
 * Unit test suite covering:
 * - Upgrade 1: Anti-Crowd feedback decay/persistence/ranking, 6h 5m cache persistence, wide-spread buy anchoring
 * - Upgrade 2: Cross-Item Arbitrage (Bob Barter potion decanting + GE Item Set Pack/Unpack after 2% tax)
 * - Upgrade 3: Overnight / Daily-Cycle Swing Mode (4h-24h dip detection, UTC seasonality, downtrend rejection)
 */
public class AntiCrowdArbSwingTest
{
    private static final long NOW = 1_797_200_000L;

    @Test
    public void testCrowdFeedbackDecayDedupeAndPersistence() throws Exception
    {
        CrowdFeedbackTracker tracker = new CrowdFeedbackTracker();
        Assert.assertEquals(1.0, tracker.evMultiplier(4151, NOW), 1e-6);

        // Deduped within 90s so 15s ticks don't double-count the same outbid
        tracker.recordOutbid(4151, NOW);
        tracker.recordOutbid(4151, NOW + 30L);
        Assert.assertEquals(1.0, tracker.getDecayedCrowdScore(4151, NOW + 30L), 0.05);

        // Second outbid after 90s increases crowd score and lowers EV multiplier
        tracker.recordOutbid(4151, NOW + 120L);
        double scoreAfter2 = tracker.getDecayedCrowdScore(4151, NOW + 120L);
        Assert.assertTrue("Expected score ~2.0, got " + scoreAfter2, scoreAfter2 >= 1.9);
        Assert.assertTrue("Expected strong penalty (<0.50x)", tracker.evMultiplier(4151, NOW + 120L) < 0.50);

        // Unfilled cancel pushes into heavily crowded (>=3.0)
        tracker.recordUnfilledCancel(4151, NOW + 180L);
        Assert.assertTrue(tracker.isHeavilyCrowded(4151, NOW + 180L));

        // 6-hour half-life decay halves crowd score
        double scoreAfter6h = tracker.getDecayedCrowdScore(4151, NOW + 180L + (long) CrowdFeedbackTracker.CROWD_HALF_LIFE_SEC);
        Assert.assertEquals(tracker.getDecayedCrowdScore(4151, NOW + 180L) * 0.5, scoreAfter6h, 0.02);

        // Clean fast fills reward a different item with a slight EV boost (>1.0x)
        tracker.recordBuyFill(11802, 3.0, 30, NOW);
        tracker.recordBuyFill(11802, 4.0, 30, NOW + 300L);
        Assert.assertTrue("Expected clean-fill boost > 1.0x", tracker.evMultiplier(11802, NOW + 300L) > 1.02);

        // Round-trip persistence through LocalStore
        File tmpDir = Files.createTempDirectory("gecopilot-crowd-test").toFile();
        LocalStore store = new LocalStore(tmpDir, new Gson());
        AccountData ad = new AccountData();
        ad.crowdFeedback = tracker.exportActiveRecords(NOW + 300L);
        store.saveAccount("testacct", ad);

        AccountData reloaded = store.loadAccount("testacct");
        CrowdFeedbackTracker restored = new CrowdFeedbackTracker();
        restored.loadRecords(reloaded.crowdFeedback);
        Assert.assertTrue(restored.isHeavilyCrowded(4151, NOW + 300L));
        Assert.assertTrue(restored.evMultiplier(11802, NOW + 300L) > 1.02);
    }

    @Test
    public void testWideSpreadBuyAnchorAndCrashSafety()
    {
        Set<Integer> exempt = GeMaths.getTaxExemptIds();

        // Wide spread (>6%) caused by a single stale lowball print (9.4M vs 9.9M 30m/1h support, 10.45M high)
        LivePrediction wide = new LivePrediction(
            13263, "Abyssal bludgeon", true, 8,
            9_400_000L, 10_450_000L, 9_925_000.0,
            9_450_000L, 10_400_000L, 700_000L, 0.07,
            0.001, 0.002, 0.05, 0.70, 0.75, 0.02,
            0.15, 0.05, 0.8, 0.8, 0.7, 0.006,
            -0.015, -0.008, 0.015, 0.028,
            9_900_000.0, 10_440_000.0, 9_880_000.0, 10_430_000.0, 14.0
        );

        double effLo = AlphaV5Engine.effectiveBuyLow(wide);
        Assert.assertTrue("Wide-spread effLo should lift well above stale 9.4M print, got " + effLo, effLo >= 9_750_000.0);

        PricePair pp = AlphaV5Engine.priceForAdjustMode(wide, 5, exempt);
        Assert.assertTrue("5m buy should anchor near active 9.8M+ support, got " + pp.buyPrice, pp.buyPrice >= 9_800_000L);
        Assert.assertTrue("Must maintain positive after-tax margin, got " + pp.netMarginGp, pp.netMarginGp > 0L);

        // Crash safety: if crashProb >= 0.25, must NOT chase old 9.9M support up
        LivePrediction crashing = new LivePrediction(
            13263, "Abyssal bludgeon", true, 8,
            9_400_000L, 10_450_000L, 9_925_000.0,
            9_450_000L, 10_400_000L, 700_000L, 0.07,
            -0.010, -0.015, 0.35, 0.70, 0.50, 0.01,
            -0.40, -0.20, 0.8, 0.8, 0.7, 0.020,
            -0.015, -0.008, 0.015, 0.028,
            9_900_000.0, 10_440_000.0, 9_880_000.0, 10_430_000.0, 14.0
        );
        Assert.assertEquals(9_400_000.0, AlphaV5Engine.effectiveBuyLow(crashing), 1e-3);
    }

    @Test
    public void testSixHour5mAndSevenDay1hCacheRoundTrip() throws Exception
    {
        File tmpDir = Files.createTempDirectory("gecopilot-cache-test").toFile();
        LocalStore store = new LocalStore(tmpDir, new Gson());
        WikiMarketClient wiki = new WikiMarketClient(new OkHttpClient(), new Gson());

        long base5m = (NOW / 300L) * 300L;
        long base1h = (NOW / 3600L) * 3600L;

        Map<Long, PriceBucket> b5 = new ConcurrentHashMap<>();
        for (int k = 0; k < 72; k++)
        {
            PriceBucket pb = new PriceBucket();
            pb.timestamp = base5m - k * 300L;
            pb.avgLowPrice = 1_500_000.0;
            pb.avgHighPrice = 1_530_000.0;
            pb.lowPriceVolume = 5L;
            pb.highPriceVolume = 5L;
            b5.put(pb.timestamp, pb);
        }
        wiki.getBuckets5m().put(4151, b5);

        Map<Long, PriceBucket> b1 = new ConcurrentHashMap<>();
        for (int h = 0; h < 168; h++)
        {
            PriceBucket pb = new PriceBucket();
            pb.timestamp = base1h - h * 3600L;
            pb.avgLowPrice = 1_500_000.0;
            pb.avgHighPrice = 1_530_000.0;
            pb.lowPriceVolume = 60L;
            pb.highPriceVolume = 60L;
            b1.put(pb.timestamp, pb);
        }
        wiki.getBuckets1h().put(4151, b1);

        store.saveFiveMinCache(wiki.export5mCache(NOW), NOW);
        store.saveHourlyCache(wiki.exportHourlyCache(NOW), NOW);

        WikiMarketClient freshWiki = new WikiMarketClient(new OkHttpClient(), new Gson());
        FiveMinCache fmc = store.loadFiveMinCache();
        HourlyCache hc = store.loadHourlyCache();
        Assert.assertNotNull(fmc);
        Assert.assertNotNull(hc);
        freshWiki.loadCached5m(fmc.buckets);
        freshWiki.loadCachedHourly(hc.buckets);

        Assert.assertTrue("Expected >= 70 5m bars restored, got " + freshWiki.get5mCoverageCount(4151, NOW),
            freshWiki.get5mCoverageCount(4151, NOW) >= 70);
        Assert.assertTrue("Expected >= 165 1h bars restored, got " + freshWiki.get1hCoverageCount(4151, NOW),
            freshWiki.get1hCoverageCount(4151, NOW) >= 165);
    }

    @Test
    public void testAntiCrowdDeprioritizesContestedItemInAlphaV5()
    {
        WikiMarketClient wiki = new WikiMarketClient(new OkHttpClient(), new Gson());
        long base5m = (NOW / 300L) * 300L;
        long base1h = (NOW / 3600L) * 3600L;

        // Seed two identically liquid, healthy-spread items so AlphaV5Model scores both identically
        seedAlphaItem(wiki, 4151, "Abyssal whip", 70, 1_500_000L, 1_575_000L, base5m, base1h);
        seedAlphaItem(wiki, 11802, "Armadyl godsword", 8, 1_500_000L, 1_575_000L, base5m, base1h);
        // Match buyLimit so both have identical EV/hr prior to Anti-Crowd feedback
        wiki.getMappings().get(11802).buyLimit = 70;

        CrowdFeedbackTracker crowd = new CrowdFeedbackTracker();
        // Heavily penalize item 4151 (3 outbids + unfilled cancel)
        crowd.recordOutbid(4151, NOW - 600L);
        crowd.recordOutbid(4151, NOW - 400L);
        crowd.recordOutbid(4151, NOW - 200L);
        crowd.recordUnfilledCancel(4151, NOW - 60L);

        AlphaV5Engine engine = AlphaV5Engine.loadDefault(GeMaths.getTaxExemptIds());
        PortfolioState ps = new PortfolioState();
        ps.members = true;
        ps.coins = 500_000_000L;
        ps.riskProfile = RiskProfile.AGGRESSIVE;
        ps.adjustIntervalMinutes = 30;

        AllocationResult res = engine.allocate(
            ps, wiki, new BuyLimitTracker(), NOW,
            Collections.emptySet(), Collections.emptySet(), Collections.emptyMap(),
            false, null, crowd
        );

        Assert.assertTrue("Expected at least 1 buy suggestion", !res.suggestions.isEmpty());
        Assert.assertEquals("Uncrowded item (11802) must rank ahead of heavily crowded item (4151)",
            11802, res.suggestions.get(0).itemId);
        Assert.assertTrue("Expected Anti-Crowd note in passedFilters",
            res.suggestions.get(0).passedFilters.stream().anyMatch(s -> s.startsWith("Anti-Crowd:")));
    }

    @Test
    public void testArbitrageEnginePotionDecantingAndItemSets()
    {
        // Verify non-potion charged items are excluded from Bob Barter decanting
        Assert.assertTrue(ArbitrageEngine.isDecantablePotionBaseName("Super combat potion"));
        Assert.assertTrue(ArbitrageEngine.isDecantablePotionBaseName("Saradomin brew"));
        Assert.assertFalse(ArbitrageEngine.isDecantablePotionBaseName("Amulet of glory"));
        Assert.assertFalse(ArbitrageEngine.isDecantablePotionBaseName("Waterskin"));
        Assert.assertFalse(ArbitrageEngine.isDecantablePotionBaseName("Super restore mix"));

        WikiMarketClient wiki = new WikiMarketClient(new OkHttpClient(), new Gson());

        // 1. Profitable Bob Barter decanting: 4 x Super combat potion(3) @ 10,000 -> 3 x Super combat potion(4) @ 15,000
        // Cost = 40,000; Gross rev = 45,000; 2% tax = 3 * 300 = 900; Net profit = 4,100 per batch (~10.25% ROI)
        seedArbItem(wiki, 12697, "Super combat potion(3)", true, 2000, 9_950L, 10_050L, 4000L, 4000L);
        seedArbItem(wiki, 12695, "Super combat potion(4)", true, 2000, 14_950L, 15_050L, 6000L, 6000L);
        // Non-potion glory(3)/(4) with huge fake gap must NEVER appear
        seedArbItem(wiki, 1708, "Amulet of glory(3)", true, 10000, 5_000L, 5_100L, 2000L, 2000L);
        seedArbItem(wiki, 1712, "Amulet of glory(4)", true, 10000, 15_000L, 15_100L, 2000L, 2000L);

        // 2. Profitable GE Set UNPACK: Dharok's armour set @ 2,300,000 -> 4 pieces totaling 2,520,000
        // Tax across 4 pieces (630k each -> 12.6k * 4 = 50,400); Net proceeds ~ 2,469,600; Profit ~ +165k/set!
        seedArbItem(wiki, 12877, "Dharok's armour set", true, 8, 2_295_000L, 2_305_000L, 20L, 20L);
        seedArbItem(wiki, 4716, "Dharok's helm", true, 15, 625_000L, 635_000L, 40L, 40L);
        seedArbItem(wiki, 4720, "Dharok's platebody", true, 15, 625_000L, 635_000L, 40L, 40L);
        seedArbItem(wiki, 4722, "Dharok's platelegs", true, 15, 625_000L, 635_000L, 40L, 40L);
        seedArbItem(wiki, 4718, "Dharok's greataxe", true, 15, 625_000L, 635_000L, 40L, 40L);

        // 3. Profitable F2P GE Set PACK: Rune armour set (lg) pieces total 160,000 -> Set sells @ 176,000
        // Tax on 176,000 = 3,520 -> Net proceeds ~172,480 -> Profit ~12k/set
        seedArbItem(wiki, 13024, "Rune armour set (lg)", false, 70, 175_000L, 177_000L, 60L, 60L);
        seedArbItem(wiki, 1163, "Rune full helm", false, 70, 20_000L, 20_200L, 100L, 100L);
        seedArbItem(wiki, 1127, "Rune platebody", false, 70, 60_000L, 60_200L, 100L, 100L);
        seedArbItem(wiki, 1079, "Rune platelegs", false, 70, 40_000L, 40_200L, 100L, 100L);
        seedArbItem(wiki, 1201, "Rune kiteshield", false, 70, 40_000L, 40_200L, 100L, 100L);

        ArbitrageEngine arb = new ArbitrageEngine(GeMaths.getTaxExemptIds());
        List<ArbOpportunity> opps = arb.scanOpportunities(
            wiki, new BuyLimitTracker(), NOW, true, RiskProfile.BALANCED,
            50_000_000L, 10_000L, Collections.emptySet(), Collections.emptySet(),
            Collections.emptySet(), Collections.emptyMap(), null
        );

        boolean foundDecant = false;
        boolean foundUnpack = false;
        boolean foundPack = false;
        for (ArbOpportunity o : opps)
        {
            Assert.assertNotEquals("Amulet of glory must never be suggested for Bob Barter decanting", 1708, o.primaryBuyItemId);
            if (o.kind == ArbKind.POTION_DECANT && o.primaryBuyItemId == 12697)
            {
                foundDecant = true;
                Assert.assertEquals("3->4 decant qty must be multiple of 4", 0L, o.primaryBuyQty % 4L);
                Assert.assertTrue(o.totalTaxGp > 0L);
                Assert.assertTrue(o.totalExpectedProfit >= 10_000L);
            }
            if (o.kind == ArbKind.SET_UNPACK && o.primaryBuyItemId == 12877)
            {
                foundUnpack = true;
                Assert.assertTrue(o.totalTaxGp > 0L);
                Assert.assertTrue(o.totalExpectedProfit >= 100_000L);
            }
            if (o.kind == ArbKind.SET_PACK && o.label.contains("Rune armour set (lg)"))
            {
                foundPack = true;
                Assert.assertTrue(o.totalTaxGp > 0L);
            }
        }
        Assert.assertTrue("Expected Bob Barter potion decanting opportunity", foundDecant);
        Assert.assertTrue("Expected Dharok's GE Set UNPACK opportunity", foundUnpack);
        Assert.assertTrue("Expected Rune GE Set PACK opportunity", foundPack);

        // Verify F2P-only mode excludes Members sets & Bob Barter decanting, keeping only F2P Rune set
        PortfolioState f2p = new PortfolioState();
        f2p.members = true;
        f2p.f2pOnly = true;
        f2p.coins = 20_000_000L;
        f2p.minPredictedProfitGp = 10_000L;
        AllocationResult f2pRes = arb.allocate(
            f2p, wiki, new BuyLimitTracker(), NOW,
            Collections.emptySet(), Collections.emptySet(), Collections.emptyMap(),
            false, null, null
        );
        Assert.assertEquals("Arbitrage", f2pRes.engineLabel);
        for (Suggestion s : f2pRes.suggestions)
        {
            Assert.assertNotEquals("Members potion must not appear in F2P mode", 12697, s.itemId);
            Assert.assertNotEquals("Members Barrows set must not appear in F2P mode", 12877, s.itemId);
        }
    }

    @Test
    public void testArbitrageSellsBoxedSetAndMatchesInProgressPackQuantity()
    {
        WikiMarketClient wiki = new WikiMarketClient(new OkHttpClient(), new Gson());

        // Virtus armour set PACK profitable: pieces = 4M + 28M + 18.2M = 50.2M; Set sells @ 52.5M (tax 1.05M -> net 51.45M -> +1.25M/set)
        seedArbItem(wiki, 31148, "Virtus armour set", true, 8, 51_800_000L, 52_500_000L, 20L, 20L);
        seedArbItem(wiki, 26241, "Virtus mask", true, 8, 3_950_000L, 4_050_000L, 30L, 30L);
        seedArbItem(wiki, 26243, "Virtus robe top", true, 8, 27_900_000L, 28_100_000L, 30L, 30L);
        seedArbItem(wiki, 26245, "Virtus robe bottom", true, 8, 18_150_000L, 18_250_000L, 30L, 30L);

        ArbitrageEngine arb = new ArbitrageEngine(GeMaths.getTaxExemptIds());

        // Scenario from live play:
        // - Holds 1 boxed Virtus armour set in inventory (sellOnly = false)
        // - Open BUY offers: 1/2 Virtus mask (1 remaining), 1/2 Virtus robe top (1 remaining)
        // - 2 free slots so we see BOTH the boxed set SELL and the missing bottom BUY
        PortfolioState ps = new PortfolioState();
        ps.members = true;
        ps.coins = 600_000_000L;
        ps.sellOnly = false;
        ps.riskProfile = RiskProfile.AGGRESSIVE;
        ps.inventory.put(31148, 1); // boxed Virtus armour set
        ps.offers.add(new OpenOffer(4, 26241, "BUYING", 4_000_000L, 2, 1, 4_000_000L, NOW - 120L));
        ps.offers.add(new OpenOffer(5, 26243, "BUYING", 28_000_000L, 2, 1, 28_000_000L, NOW - 120L));

        AllocationResult res = arb.allocate(
            ps, wiki, new BuyLimitTracker(), NOW,
            Collections.emptySet(), Collections.emptySet(), Collections.emptyMap(),
            false, null, null
        );

        // 1. First suggestion MUST be selling the boxed Virtus armour set in inventory!
        Assert.assertFalse("Expected suggestions", res.suggestions.isEmpty());
        Suggestion first = res.suggestions.get(0);
        Assert.assertEquals("sell", first.type);
        Assert.assertEquals(31148, first.itemId);
        Assert.assertEquals(1L, first.qty);
        Assert.assertTrue("Expected competitive Virtus set sell price >= 52M, got " + first.price, first.price >= 52_000_000L);
        Assert.assertTrue("Expected positive estimated profit for boxed set, got " + first.expectedProfit, first.expectedProfit > 0L);

        // 2. Buy suggestion for missing Virtus robe bottom MUST match the 1 remaining mask/top (qty = 1, NOT 5!)
        Suggestion buyBottom = res.suggestions.stream()
            .filter(s -> "buy".equals(s.type) && s.itemId == 26245)
            .findFirst()
            .orElse(null);
        Assert.assertNotNull("Expected buy suggestion for missing Virtus robe bottom", buyBottom);
        Assert.assertEquals("Missing piece qty must match 1 incoming mask/top", 1L, buyBottom.qty);
    }

    @Test
    public void testArbitrageUnpackGuidesClerkThenPricesEachPiece()
    {
        WikiMarketClient wiki = new WikiMarketClient(new OkHttpClient(), new Gson());

        // Oathplate UNPACK profitable: Set @ 220M, pieces = 75M + 85M + 72M = 232M (after 2% tax = 227.36M -> +7.36M profit!)
        seedArbItem(wiki, 30760, "Oathplate armour set", true, 8, 219_500_000L, 220_500_000L, 10L, 10L);
        seedArbItem(wiki, 30750, "Oathplate helm", true, 8, 74_500_000L, 75_500_000L, 15L, 15L);
        seedArbItem(wiki, 30753, "Oathplate chest", true, 8, 84_500_000L, 85_500_000L, 15L, 15L);
        seedArbItem(wiki, 30756, "Oathplate legs", true, 8, 71_500_000L, 72_500_000L, 15L, 15L);

        ArbitrageEngine arb = new ArbitrageEngine(GeMaths.getTaxExemptIds());

        // Step 1: Set just BOUGHT in slot 0 -> MUST say "unpack", NOT "sell" back for 0 profit!
        PortfolioState psBought = new PortfolioState();
        psBought.members = true;
        psBought.coins = 100_000_000L;
        psBought.offers.add(new OpenOffer(0, 30760, "BOUGHT", 220_000_000L, 1, 1, 220_000_000L, NOW - 60L));

        AllocationResult resBought = arb.allocate(
            psBought, wiki, new BuyLimitTracker(), NOW,
            Collections.emptySet(), Collections.emptySet(), Collections.emptyMap(),
            false, null, null
        );
        Assert.assertFalse(resBought.suggestions.isEmpty());
        Assert.assertEquals("Bought unpack-set must suggest unpack, not sell", "unpack", resBought.suggestions.get(0).type);
        Assert.assertEquals(30760, resBought.suggestions.get(0).itemId);
        Assert.assertTrue("Unpack profit should be positive", resBought.suggestions.get(0).expectedProfit > 5_000_000L);
        Assert.assertTrue("Why drawer should list Oathplate helm sell price",
            resBought.suggestions.get(0).passedFilters.stream().anyMatch(s -> s.contains("Oathplate helm")));

        // Step 2: Collected boxed set in inventory -> still says "unpack"!
        PortfolioState psHeldSet = new PortfolioState();
        psHeldSet.members = true;
        psHeldSet.coins = 100_000_000L;
        psHeldSet.inventory.put(30760, 1);
        AllocationResult resHeldSet = arb.allocate(
            psHeldSet, wiki, new BuyLimitTracker(), NOW,
            Collections.emptySet(), Collections.emptySet(), Collections.singletonMap(30760, 220_000_000L),
            false, null, null
        );
        Assert.assertEquals("Held unpack-set must suggest unpack", "unpack", resHeldSet.suggestions.get(0).type);

        // Step 3: Player unpacked at GE Clerk -> holds helm, chest, legs in inventory -> MUST suggest selling ALL 3 pieces!
        PortfolioState psUnpacked = new PortfolioState();
        psUnpacked.members = true;
        psUnpacked.coins = 100_000_000L;
        psUnpacked.inventory.put(30750, 1);
        psUnpacked.inventory.put(30753, 1);
        psUnpacked.inventory.put(30756, 1);
        AllocationResult resUnpacked = arb.allocate(
            psUnpacked, wiki, new BuyLimitTracker(), NOW,
            Collections.emptySet(), Collections.emptySet(), Collections.emptyMap(),
            false, null, null
        );
        long sellPiecesCount = resUnpacked.suggestions.stream()
            .filter(s -> "sell".equals(s.type) && (s.itemId == 30750 || s.itemId == 30753 || s.itemId == 30756))
            .count();
        Assert.assertEquals("After unpacking, all 3 individual Oathplate pieces must get sell suggestions", 3L, sellPiecesCount);
    }

    @Test
    public void testSwingEngineFindsHealthyDipAndRejectsDowntrendAndPeak()
    {
        WikiMarketClient wiki = new WikiMarketClient(new OkHttpClient(), new Gson());
        long base1h = (NOW / 3600L) * 3600L;

        // 1. Healthy mean-reverting item trading 4.5% below its stable 7d/24h average (~100k avg, dipped to 95.5k)
        // Daily cycle: dips around current UTC hour, rebounds ~+3% 8 hours later
        seedSwingItem(wiki, 22486, "Scythe supply (dip)", 500, 94_500L, 96_500L, 100_000.0, 0.0, 0.03, base1h);

        // 2. Structural downtrend / falling knife (dropping -15% over 7 days) -> MUST be rejected!
        seedSwingItem(wiki, 99101, "Crashing item", 500, 82_000L, 84_000L, 100_000.0, -0.15, 0.0, base1h);

        // 3. Item sitting at its 7d peak (106k vs 100k avg) -> MUST be rejected!
        seedSwingItem(wiki, 99102, "Peaked item", 500, 105_500L, 107_000L, 100_000.0, 0.0, 0.0, base1h);

        SwingEngine swing = new SwingEngine(GeMaths.getTaxExemptIds());
        List<SwingCandidate> cands = swing.scanCandidates(
            wiki, new BuyLimitTracker(), NOW, true, RiskProfile.BALANCED,
            50_000_000L, 20_000L, Collections.emptySet(), Collections.emptySet(),
            Collections.emptySet(), null
        );

        Assert.assertFalse("Expected healthy dipped swing candidate", cands.isEmpty());
        Assert.assertEquals("Expected dipped item 22486 as top swing", 22486, cands.get(0).itemId);
        Assert.assertTrue("Expected >= 3% net after-tax swing ROI", cands.get(0).netRoi >= 0.03);
        Assert.assertTrue("Swing buy should sit at or below current low (patient limit bid)", cands.get(0).buyPrice <= 94_500L);
        for (SwingCandidate c : cands)
        {
            Assert.assertNotEquals("Structural downtrend must be rejected", 99101, c.itemId);
            Assert.assertNotEquals("Item at 7d peak must be rejected", 99102, c.itemId);
        }

        // Verify patient swing open-offer management: a 10-minute-old BUYING offer must NOT trigger reprice/cancel spam
        PortfolioState ps = new PortfolioState();
        ps.members = true;
        ps.coins = 50_000_000L;
        ps.offers.add(new OpenOffer(0, 22486, "BUYING", 94_000L, 100, 0, 0L, NOW - 600L));
        AllocationResult res = swing.allocate(
            ps, wiki, new BuyLimitTracker(), NOW,
            Collections.emptySet(), Collections.emptySet(), Collections.emptyMap(),
            false, null, null
        );
        Assert.assertEquals("Swing 4-24h", res.engineLabel);
        boolean spammedSlot0 = res.suggestions.stream().anyMatch(s -> s.slot == 0);
        Assert.assertFalse("Swing mode must not spam 10m outbid reprices on patient bids", spammedSlot0);
    }

    private static void seedAlphaItem(
        WikiMarketClient wiki, int iid, String name, int limit,
        long lo, long hi, long base5m, long base1h
    )
    {
        ItemMapping m = new ItemMapping();
        m.id = iid;
        m.name = name;
        m.members = true;
        m.buyLimit = limit;
        wiki.getMappings().put(iid, m);

        LatestPrice lp = new LatestPrice();
        lp.low = lo;
        lp.high = hi;
        lp.lowTime = NOW - 60L;
        lp.highTime = NOW - 60L;
        wiki.getLatestPrices().put(iid, lp);

        Map<Long, PriceBucket> b5 = new ConcurrentHashMap<>();
        for (int k = 0; k < 72; k++)
        {
            long ts = base5m - k * 300L;
            PriceBucket pb = new PriceBucket();
            pb.timestamp = ts;
            pb.avgLowPrice = (double) (lo - k * 200L);
            pb.avgHighPrice = (double) (hi - k * 200L);
            pb.lowPriceVolume = 4L;
            pb.highPriceVolume = 6L;
            b5.put(ts, pb);
        }
        wiki.getBuckets5m().put(iid, b5);

        Map<Long, PriceBucket> b1 = new ConcurrentHashMap<>();
        for (int k = 1; k <= 48; k++)
        {
            long ts = base1h - k * 3600L;
            PriceBucket pb = new PriceBucket();
            pb.timestamp = ts;
            pb.avgLowPrice = (double) (lo - k * 1000L);
            pb.avgHighPrice = (double) (hi - k * 1000L);
            pb.lowPriceVolume = 40L;
            pb.highPriceVolume = 50L;
            b1.put(ts, pb);
        }
        wiki.getBuckets1h().put(iid, b1);
    }

    private static void seedArbItem(
        WikiMarketClient wiki, int iid, String name, boolean members, int limit,
        long lo, long hi, long vol1hLow, long vol1hHigh
    )
    {
        ItemMapping m = new ItemMapping();
        m.id = iid;
        m.name = name;
        m.members = members;
        m.buyLimit = limit;
        wiki.getMappings().put(iid, m);

        LatestPrice lp = new LatestPrice();
        lp.low = lo;
        lp.high = hi;
        lp.lowTime = NOW - 120L;
        lp.highTime = NOW - 120L;
        wiki.getLatestPrices().put(iid, lp);

        Map<Long, PriceBucket> b5 = new ConcurrentHashMap<>();
        PriceBucket pb = new PriceBucket();
        pb.timestamp = (NOW / 300L) * 300L - 300L;
        pb.avgLowPrice = (double) lo;
        pb.avgHighPrice = (double) hi;
        pb.lowPriceVolume = vol1hLow;
        pb.highPriceVolume = vol1hHigh;
        b5.put(pb.timestamp, pb);
        wiki.getBuckets5m().put(iid, b5);
    }

    private static void seedSwingItem(
        WikiMarketClient wiki, int iid, String name, int limit,
        long loNow, long hiNow, double baseAvg, double weeklyDrift, double dailyAmp, long base1h
    )
    {
        ItemMapping m = new ItemMapping();
        m.id = iid;
        m.name = name;
        m.members = true;
        m.buyLimit = limit;
        wiki.getMappings().put(iid, m);

        LatestPrice lp = new LatestPrice();
        lp.low = loNow;
        lp.high = hiNow;
        lp.lowTime = NOW - 300L;
        lp.highTime = NOW - 300L;
        wiki.getLatestPrices().put(iid, lp);

        Map<Long, PriceBucket> b1 = new ConcurrentHashMap<>();
        for (int h = 1; h <= 144; h++)
        {
            long ts = base1h - h * 3600L;
            // Progress from 0 (oldest, 144h ago) to 1 (newest, 1h ago)
            double progress = (144.0 - h) / 144.0;
            // Smooth sinusoidal daily cycle with trough at h % 24 == 0 and peak ~8-12h offset
            double phase = -Math.cos(2.0 * Math.PI * (h % 24) / 24.0);
            double mid = baseAvg * (1.0 + weeklyDrift * progress + dailyAmp * phase);
            PriceBucket pb = new PriceBucket();
            pb.timestamp = ts;
            pb.avgLowPrice = mid * 0.990;
            pb.avgHighPrice = mid * 1.012;
            pb.lowPriceVolume = 30L;
            pb.highPriceVolume = 30L;
            b1.put(ts, pb);
        }
        wiki.getBuckets1h().put(iid, b1);
    }
}
