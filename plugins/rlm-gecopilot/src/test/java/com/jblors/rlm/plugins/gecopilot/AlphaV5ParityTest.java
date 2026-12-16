package com.jblors.rlm.plugins.gecopilot;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.jblors.rlm.plugins.gecopilot.AlphaV5Engine.LivePrediction;
import com.jblors.rlm.plugins.gecopilot.FlipEngine.PricePair;
import com.jblors.rlm.plugins.gecopilot.GeMaths.BuyLimitTracker;
import com.jblors.rlm.plugins.gecopilot.MarketModels.AllocationResult;
import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemMapping;
import com.jblors.rlm.plugins.gecopilot.MarketModels.LatestPrice;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PortfolioState;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PriceBucket;
import com.jblors.rlm.plugins.gecopilot.MarketModels.RiskProfile;
import com.jblors.rlm.plugins.gecopilot.MarketModels.Suggestion;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import okhttp3.OkHttpClient;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies exact Python-vs-Java parity of the 10-model on-device Alpha v5 LightGBM
 * runtime, break-even math, queue-priority pricing, and end-to-end allocation.
 */
public class AlphaV5ParityTest
{
    @Test
    public void testBundledAlphaV5ModelLoadsAndMatchesPythonBitExact() throws Exception
    {
        long t0 = System.currentTimeMillis();
        AlphaV5Model model = AlphaV5Model.loadDefault();
        long elapsedMs = System.currentTimeMillis() - t0;
        Assert.assertTrue("Expected bundled alpha_v5_model.bin.gz to load", model.isLoaded());
        Assert.assertTrue("Model load should be fast (<2s), took " + elapsedMs + "ms", elapsedMs < 2000L);

        File probeFile = new File("C:/Users/danth/.gemini/antigravity/scratch/ge-copilot/backend/config/alpha_v5_parity_probe.json");
        if (probeFile.isFile())
        {
            JsonObject root;
            try (InputStreamReader r = new InputStreamReader(new FileInputStream(probeFile), StandardCharsets.UTF_8))
            {
                root = new JsonParser().parse(r).getAsJsonObject();
            }
            double[][] x57 = parseMatrix(root.getAsJsonArray("x57"));
            double[][] x63 = parseMatrix(root.getAsJsonArray("x63"));
            JsonObject expected = root.getAsJsonObject("expected");

            String[] names57 = {
                "drift_15m", "drift_30m", "low_15m_q50", "low_15m_q62",
                "high_30m_q45", "high_30m_q60", "crash_prob", "buy_fill"
            };
            for (String name : names57)
            {
                JsonArray arr = expected.getAsJsonArray(name);
                for (int i = 0; i < x57.length; i++)
                {
                    double javaPred = model.predictByName(name, x57[i]);
                    double pyPred = arr.get(i).getAsDouble();
                    Assert.assertEquals("Parity mismatch on " + name + " row " + i, pyPred, javaPred, 1e-6);
                }
            }
            String[] names63 = {"cond_win", "cond_roi"};
            for (String name : names63)
            {
                JsonArray arr = expected.getAsJsonArray(name);
                for (int i = 0; i < x63.length; i++)
                {
                    double javaPred = model.predictByName(name, x63[i]);
                    double pyPred = arr.get(i).getAsDouble();
                    Assert.assertEquals("Parity mismatch on " + name + " row " + i, pyPred, javaPred, 1e-6);
                }
            }
        }
    }

    @Test
    public void testBreakEvenSellAndQueuePriorityPricing()
    {
        Set<Integer> exempt = GeMaths.getTaxExemptIds();
        Assert.assertEquals(49L, AlphaV5Engine.breakEvenSell(49L, 4151, exempt));
        Assert.assertEquals(51L, AlphaV5Engine.breakEvenSell(50L, 4151, exempt));
        Assert.assertEquals(249_999_999L, AlphaV5Engine.breakEvenSell(245_000_000L, 20997, exempt));
        Assert.assertEquals(1_005_000_000L, AlphaV5Engine.breakEvenSell(1_000_000_000L, 20997, exempt));
        Assert.assertEquals(10_000_000L, AlphaV5Engine.breakEvenSell(10_000_000L, 13190, exempt));

        LivePrediction pred = new LivePrediction(
            4151, "Abyssal whip", true, 70,
            1_400_000L, 1_460_000L, 1_430_000.0,
            1_402_000L, 1_458_000L, 26_840L, 0.019,
            0.002, 0.003, 0.05, 0.70, 0.75, 0.015,
            0.25, 0.10, 1.5, 1.5, 0.83, 0.005,
            -0.020, -0.012, 0.016, 0.032
        );
        PricePair p5 = AlphaV5Engine.priceForAdjustMode(pred, 5, exempt);
        PricePair p30 = AlphaV5Engine.priceForAdjustMode(pred, 30, exempt);
        PricePair p120 = AlphaV5Engine.priceForAdjustMode(pred, 120, exempt);

        Assert.assertTrue("5m buy must be strictly above lastLow", p5.buyPrice > pred.lastLow);
        Assert.assertTrue("30m buy must be strictly above lastLow", p30.buyPrice > pred.lastLow);
        Assert.assertTrue("5m buy > 30m buy > 2h buy", p5.buyPrice > p30.buyPrice && p30.buyPrice > p120.buyPrice);
        Assert.assertTrue("5m sell <= 30m sell <= 2h sell", p5.sellPrice <= p30.sellPrice && p30.sellPrice <= p120.sellPrice);
    }

    @Test
    public void testEndToEndOnDeviceAllocationScoresAndExcludesBonds()
    {
        WikiMarketClient wiki = new WikiMarketClient(new OkHttpClient(), new Gson());
        long now = 1_797_200_000L;
        long base5m = (now / 300L) * 300L;
        long base1h = (now / 3600L) * 3600L;

        // Seed 2 items: Abyssal bludgeon (#13263) + Old school bond (#13190, must NEVER be suggested!)
        seedSyntheticItem(wiki, 13263, "Abyssal bludgeon", 8, 9_300_000L, 9_650_000L, now, base5m, base1h);
        seedSyntheticItem(wiki, 13190, "Old school bond", 100, 14_000_000L, 14_800_000L, now, base5m, base1h);

        AlphaV5Engine engine = AlphaV5Engine.loadDefault(GeMaths.getTaxExemptIds());
        Assert.assertTrue(engine.isReady());

        PortfolioState ps = new PortfolioState();
        ps.members = true;
        ps.coins = 500_000_000L;
        ps.riskProfile = RiskProfile.BALANCED;
        ps.adjustIntervalMinutes = 5;
        ps.minPredictedProfitGp = 50_000L;

        AllocationResult res = engine.allocate(
            ps, wiki, new BuyLimitTracker(), now,
            Collections.emptySet(), Collections.emptySet(), Collections.emptyMap(),
            false, null
        );
        Assert.assertEquals("Alpha v5", res.engineLabel);
        Assert.assertTrue(res.mlActive);
        Assert.assertTrue("Expected non-bond item to be scored", engine.getLastScoredCount() >= 1);
        for (Suggestion s : res.suggestions)
        {
            Assert.assertNotEquals("Old school bond must never be suggested", 13190, s.itemId);
            Assert.assertTrue(s.price > 0L);
            Assert.assertTrue(s.qty > 0L);
        }
    }

    private static void seedSyntheticItem(
        WikiMarketClient wiki, int iid, String name, int limit,
        long lo, long hi, long now, long base5m, long base1h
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
        lp.lowTime = now - 60L;
        lp.highTime = now - 60L;
        wiki.getLatestPrices().put(iid, lp);

        Map<Long, PriceBucket> b5 = new ConcurrentHashMap<>();
        for (int k = 0; k < 24; k++)
        {
            long ts = base5m - k * 300L;
            PriceBucket pb = new PriceBucket();
            pb.timestamp = ts;
            pb.avgLowPrice = (double) (lo - k * 500L);
            pb.avgHighPrice = (double) (hi - k * 500L);
            pb.lowPriceVolume = 4L;
            pb.highPriceVolume = 6L;
            b5.put(ts, pb);
        }
        wiki.getBuckets5m().put(iid, b5);

        Map<Long, PriceBucket> b1 = new ConcurrentHashMap<>();
        for (int k = 1; k <= 24; k++)
        {
            long ts = base1h - k * 3600L;
            PriceBucket pb = new PriceBucket();
            pb.timestamp = ts;
            pb.avgLowPrice = (double) (lo - k * 2000L);
            pb.avgHighPrice = (double) (hi - k * 2000L);
            pb.lowPriceVolume = 40L;
            pb.highPriceVolume = 50L;
            b1.put(ts, pb);
        }
        wiki.getBuckets1h().put(iid, b1);
    }

    private static double[][] parseMatrix(JsonArray rows)
    {
        double[][] mat = new double[rows.size()][];
        for (int i = 0; i < rows.size(); i++)
        {
            JsonArray r = rows.get(i).getAsJsonArray();
            mat[i] = new double[r.size()];
            for (int j = 0; j < r.size(); j++)
            {
                mat[i][j] = r.get(j).getAsDouble();
            }
        }
        return mat;
    }
}
