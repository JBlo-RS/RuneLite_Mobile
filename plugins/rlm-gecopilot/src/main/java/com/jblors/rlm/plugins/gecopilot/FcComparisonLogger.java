package com.jblors.rlm.plugins.gecopilot;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.jblors.rlm.plugins.gecopilot.FlipEngine.PricePair;
import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemFeatures;
import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemMapping;
import com.jblors.rlm.plugins.gecopilot.MarketModels.LatestPrice;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PriceBucket;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.runelite.api.Client;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.util.Text;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Passively logs side-by-side comparisons between external market-clearing price suggestions
 * displayed in the RuneLite chatbox (e.g. Flipping Copilot's chatbox price prompt and chat
 * lines) and GE Copilot's own on-device Alpha v5 prediction + live OSRS Wiki microstructure.
 *
 * Output: ~/.runelite/ge-copilot/fc_comparison_log.jsonl
 */
public final class FcComparisonLogger
{
    private static final Logger log = LoggerFactory.getLogger(FcComparisonLogger.class);
    private static final long DEDUP_WINDOW_SEC = 60L;

    private static final Pattern WIDGET_PRICE_PATTERN = Pattern.compile(
        "(?i)\\bcopilot\\s+price:\\s*([0-9][0-9,]*)\\s*(?:gp\\b)?"
    );

    private static final Pattern CHAT_SUGGESTION_PATTERN = Pattern.compile(
        "(?i)flipping\\s+copilot:\\s*(buy|sell)\\s+([0-9][0-9,]*)\\s+(.+?)\\s+for\\s+([0-9][0-9,]*)\\s*gp\\b"
    );

    public static final class ChatObservation
    {
        public final String side;
        public final long qty;
        public final String itemName;
        public final long price;
        public final String rawText;

        public ChatObservation(String side, long qty, String itemName, long price, String rawText)
        {
            this.side = side;
            this.qty = qty;
            this.itemName = itemName;
            this.price = price;
            this.rawText = rawText;
        }
    }

    public static final class WidgetObservation
    {
        public final int itemId;
        public final String side;
        public final long price;
        public final String rawText;

        public WidgetObservation(int itemId, String side, long price, String rawText)
        {
            this.itemId = itemId;
            this.side = side;
            this.price = price;
            this.rawText = rawText;
        }
    }

    private final File logFile;
    private final Gson gson;
    private final Map<String, Long> recentKeys = new ConcurrentHashMap<>();
    private final AtomicInteger totalLogged = new AtomicInteger(0);
    private final Object writeLock = new Object();

    public FcComparisonLogger(File dataDir, Gson gson)
    {
        this.logFile = new File(dataDir, "fc_comparison_log.jsonl");
        this.gson = gson;
        this.totalLogged.set(countExistingLines(this.logFile));
    }

    public File getLogFile()
    {
        return logFile;
    }

    public int getTotalLogged()
    {
        return totalLogged.get();
    }

    public static long parseChatboxWidgetPrice(String rawText)
    {
        if (rawText == null || rawText.isEmpty())
        {
            return -1L;
        }
        String clean = Text.removeTags(rawText).trim();
        if (clean.startsWith("Set price:") || clean.startsWith("Set qty:") || clean.startsWith("GE Copilot"))
        {
            return -1L;
        }
        Matcher m = WIDGET_PRICE_PATTERN.matcher(clean);
        if (!m.find())
        {
            return -1L;
        }
        return parseLongClean(m.group(1));
    }

    public static ChatObservation parseChatSuggestion(String rawMessage)
    {
        if (rawMessage == null || rawMessage.isEmpty())
        {
            return null;
        }
        String clean = Text.removeTags(rawMessage).trim();
        if (clean.startsWith("GE Copilot:"))
        {
            return null;
        }
        Matcher m = CHAT_SUGGESTION_PATTERN.matcher(clean);
        if (!m.find())
        {
            return null;
        }
        String side = "sell".equalsIgnoreCase(m.group(1)) ? "SELL" : "BUY";
        long qty = parseLongClean(m.group(2));
        String itemName = m.group(3).trim();
        long price = parseLongClean(m.group(4));
        if (qty <= 0L || price <= 0L || itemName.isEmpty())
        {
            return null;
        }
        return new ChatObservation(side, qty, itemName, price, clean);
    }

    public static WidgetObservation scanOpenPricePrompt(Client client, GeChatboxHelper chatboxHelper)
    {
        if (client == null)
        {
            return null;
        }
        Widget titleWidget = client.getWidget(InterfaceID.Chatbox.MES_TEXT);
        Widget parent = client.getWidget(InterfaceID.Chatbox.MES_LAYER);
        if (titleWidget == null || parent == null || parent.isHidden())
        {
            return null;
        }
        String title = titleWidget.getText();
        if (title == null || !title.toLowerCase(Locale.ROOT).contains("price"))
        {
            return null;
        }

        int itemId = GeChatboxHelper.resolveOpenGeItemId(client);
        if (itemId <= 0)
        {
            return null;
        }

        String side = resolveOpenGeSide(client);
        WidgetObservation hit = findInWidgets(parent.getDynamicChildren(), chatboxHelper, itemId, side);
        if (hit != null)
        {
            return hit;
        }
        hit = findInWidgets(parent.getStaticChildren(), chatboxHelper, itemId, side);
        if (hit != null)
        {
            return hit;
        }
        long p = parseChatboxWidgetPrice(title);
        if (p > 0L)
        {
            return new WidgetObservation(itemId, side, p, Text.removeTags(title).trim());
        }
        return null;
    }

    private static WidgetObservation findInWidgets(Widget[] widgets, GeChatboxHelper helper, int itemId, String side)
    {
        if (widgets == null)
        {
            return null;
        }
        for (Widget w : widgets)
        {
            if (w == null || w.isHidden())
            {
                continue;
            }
            if (helper != null && helper.isOwnPromptWidget(w))
            {
                continue;
            }
            String txt = w.getText();
            if (txt != null && !txt.isEmpty())
            {
                long p = parseChatboxWidgetPrice(txt);
                if (p > 0L)
                {
                    return new WidgetObservation(itemId, side, p, Text.removeTags(txt).trim());
                }
            }
        }
        return null;
    }

    private static String resolveOpenGeSide(Client client)
    {
        int openSlot = client.getVarbitValue(VarbitID.GE_SELECTEDSLOT) - 1;
        if (openSlot >= 0 && openSlot < 8)
        {
            GrandExchangeOffer[] offers = client.getGrandExchangeOffers();
            if (offers != null && openSlot < offers.length && offers[openSlot] != null)
            {
                GrandExchangeOfferState st = offers[openSlot].getState();
                if (st != null && st != GrandExchangeOfferState.EMPTY)
                {
                    return st.name().startsWith("SELL") ? "SELL" : "BUY";
                }
            }
        }
        return client.getVarbitValue(VarbitID.GE_NEWOFFER_TYPE) == 1 ? "SELL" : "BUY";
    }

    public boolean shouldRecord(int itemId, String side, long fcPrice, long nowSec)
    {
        if (itemId <= 0 || fcPrice <= 0L || side == null)
        {
            return false;
        }
        String key = itemId + ":" + side + ":" + fcPrice;
        Long prev = recentKeys.get(key);
        if (prev != null && (nowSec - prev) < DEDUP_WINDOW_SEC)
        {
            return false;
        }
        recentKeys.put(key, nowSec);
        if (recentKeys.size() > 512)
        {
            recentKeys.entrySet().removeIf(e -> (nowSec - e.getValue()) > DEDUP_WINDOW_SEC * 4L);
        }
        return true;
    }

    public int recordComparison(
        String source,
        int itemId,
        String side,
        long fcPrice,
        Long fcQty,
        String rawText,
        int adjustMin,
        String riskProfile,
        WikiMarketClient wiki,
        AlphaV5Engine alphaV5,
        FlipEngine flipEngine,
        RiskEngine riskEngine,
        Set<Integer> taxExempt
    )
    {
        long nowSec = Instant.now().getEpochSecond();
        if (!shouldRecord(itemId, side, fcPrice, nowSec))
        {
            return -1;
        }

        try
        {
            JsonObject row = new JsonObject();
            row.addProperty("ts", nowSec);
            row.addProperty("iso", Instant.ofEpochSecond(nowSec).toString());
            row.addProperty("platform", "mobile");
            row.addProperty("source", source);
            row.addProperty("item_id", itemId);
            String itemName = wiki != null ? wiki.getItemName(itemId) : ("Item #" + itemId);
            row.addProperty("item_name", itemName);
            row.addProperty("side", side);
            row.addProperty("fc_price", fcPrice);
            if (fcQty != null && fcQty > 0L)
            {
                row.addProperty("fc_qty", fcQty);
            }
            if (rawText != null)
            {
                row.addProperty("raw_text", rawText);
            }
            row.addProperty("adjust_min", adjustMin);
            row.addProperty("risk_profile", riskProfile != null ? riskProfile : "UNKNOWN");

            Long lastLow = null;
            Long lastHigh = null;
            if (wiki != null)
            {
                ItemMapping map = wiki.getMappings().get(itemId);
                if (map != null)
                {
                    if (map.buyLimit != null) row.addProperty("buy_limit", map.buyLimit);
                    row.addProperty("members", map.members);
                }
                LatestPrice lp = wiki.getLatestPrices().get(itemId);
                if (lp != null)
                {
                    if (lp.low != null)
                    {
                        lastLow = lp.low;
                        row.addProperty("last_low", lp.low);
                    }
                    if (lp.lowTime != null)
                    {
                        row.addProperty("last_low_age_sec", Math.max(0L, nowSec - lp.lowTime));
                    }
                    if (lp.high != null)
                    {
                        lastHigh = lp.high;
                        row.addProperty("last_high", lp.high);
                    }
                    if (lp.highTime != null)
                    {
                        row.addProperty("last_high_age_sec", Math.max(0L, nowSec - lp.highTime));
                    }
                    if (lastLow != null && lastHigh != null)
                    {
                        long spread = lastHigh - lastLow;
                        row.addProperty("spread_gp", spread);
                        double mid = 0.5 * (lastLow + lastHigh);
                        if (mid > 0.0)
                        {
                            row.addProperty("spread_pct", spread / mid);
                        }
                    }
                }

                PriceBucket b5 = latestBucket(wiki.getBuckets5m().get(itemId));
                if (b5 != null)
                {
                    if (b5.avgLowPrice != null) row.addProperty("low_5m", b5.avgLowPrice);
                    if (b5.avgHighPrice != null) row.addProperty("high_5m", b5.avgHighPrice);
                    row.addProperty("vol_low_5m", b5.lowPriceVolume);
                    row.addProperty("vol_high_5m", b5.highPriceVolume);
                }

                Map<Long, PriceBucket> b1Map = wiki.getBuckets1h().get(itemId);
                PriceBucket b1 = latestBucket(b1Map);
                if (b1 != null)
                {
                    if (b1.avgLowPrice != null) row.addProperty("low_1h", b1.avgLowPrice);
                    if (b1.avgHighPrice != null) row.addProperty("high_1h", b1.avgHighPrice);
                    row.addProperty("vol_low_1h", b1.lowPriceVolume);
                    row.addProperty("vol_high_1h", b1.highPriceVolume);
                }
                add24hStats(row, b1Map, nowSec);
            }

            long ourBuy = -1L;
            long ourSell = -1L;
            String ourSource = "none";

            AlphaV5Engine.LivePrediction lp5 = (alphaV5 != null && alphaV5.isReady()) ? alphaV5.getLivePrediction(itemId) : null;
            if (lp5 != null)
            {
                PricePair javaPp = AlphaV5Engine.priceForAdjustMode(lp5, adjustMin, taxExempt);
                ourBuy = javaPp.buyPrice;
                ourSell = javaPp.sellPrice;
                ourSource = "alpha_v5_java";
                row.addProperty("our_pred_drift_15m", lp5.predDrift15m);
                row.addProperty("our_pred_drift_30m", lp5.predDrift30m);
                row.addProperty("our_crash_prob", lp5.crashProb);
                row.addProperty("our_buy_fill_prob", lp5.buyFillProb);
                row.addProperty("our_cond_win_prob", lp5.condWinProb);
                row.addProperty("our_cond_roi", lp5.condRoi);
                row.addProperty("our_ofi_15m", lp5.ofi15m);
                row.addProperty("our_ofi_24h", lp5.ofi24h);
                row.addProperty("our_lo_rate_min", lp5.loRatePerMin);
                row.addProperty("our_hi_rate_min", lp5.hiRatePerMin);
                row.addProperty("our_trade_density_30m", lp5.tradeDensity30m);
                row.addProperty("our_vol_1h", lp5.vol1h);
                row.addProperty("our_lo50", lp5.lo50);
                row.addProperty("our_lo62", lp5.lo62);
                row.addProperty("our_hi45", lp5.hi45);
                row.addProperty("our_hi60", lp5.hi60);
            }
            else if (wiki != null && flipEngine != null && riskEngine != null)
            {
                ItemFeatures feat = wiki.buildItemFeatures(itemId, nowSec, riskEngine);
                if (feat != null)
                {
                    long refP = feat.low != null ? feat.low : (feat.high != null ? feat.high : 0L);
                    RiskEngine.TierCfg tc = riskEngine.getTierCfg(RiskEngine.classifyTier(refP));
                    AdjustMode mode = AdjustMode.fromMinutes(adjustMin);
                    PricePair pp = flipEngine.selectPrices(feat, tc, mode);
                    if (pp != null && pp.buyPrice > 0L)
                    {
                        ourBuy = pp.buyPrice;
                        ourSell = pp.sellPrice;
                        ourSource = "flip_engine";
                    }
                }
            }

            row.addProperty("our_source", ourSource);
            if (ourBuy > 0L) row.addProperty("our_buy", ourBuy);
            if (ourSell > 0L) row.addProperty("our_sell", ourSell);

            long ourSidePrice = "SELL".equals(side) ? ourSell : ourBuy;
            if (ourSidePrice > 0L)
            {
                row.addProperty("our_side_price", ourSidePrice);
                long diffGp = fcPrice - ourSidePrice;
                row.addProperty("fc_minus_our_gp", diffGp);
                row.addProperty("fc_minus_our_pct", (double) diffGp / (double) ourSidePrice);
            }
            if (lastLow != null) row.addProperty("fc_minus_last_low_gp", fcPrice - lastLow);
            if (lastHigh != null) row.addProperty("fc_minus_last_high_gp", fcPrice - lastHigh);
            if (lastLow != null && lastHigh != null && lastHigh > lastLow)
            {
                double spread = (double) (lastHigh - lastLow);
                row.addProperty("fc_spread_pos", (fcPrice - lastLow) / spread);
                if (ourSidePrice > 0L)
                {
                    row.addProperty("our_spread_pos", (ourSidePrice - lastLow) / spread);
                }
            }
            if ("BUY".equals(side) && ourSell > 0L && taxExempt != null)
            {
                row.addProperty("net_margin_if_beat_fc_by_1gp", GeMaths.netMargin(fcPrice + 1L, ourSell, itemId, taxExempt));
            }
            else if ("SELL".equals(side) && ourBuy > 0L && taxExempt != null)
            {
                row.addProperty("net_margin_if_beat_fc_by_1gp", GeMaths.netMargin(ourBuy, Math.max(1L, fcPrice - 1L), itemId, taxExempt));
            }

            appendLine(gson.toJson(row));
            int count = totalLogged.incrementAndGet();
            log.info(
                "FC comparison #{} [{}]: {} {} fc={} ours={} diff={} (src={})",
                count, source, side, itemName, fcPrice, ourSidePrice,
                ourSidePrice > 0L ? (fcPrice - ourSidePrice) : 0L, ourSource
            );
            return count;
        }
        catch (Throwable t)
        {
            log.warn("Failed to record FC comparison for item {}: {}", itemId, t.getMessage());
            return -1;
        }
    }

    private void appendLine(String jsonLine) throws IOException
    {
        synchronized (writeLock)
        {
            File parent = logFile.getParentFile();
            if (parent != null && !parent.exists())
            {
                parent.mkdirs();
            }
            try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(logFile, true), StandardCharsets.UTF_8)))
            {
                bw.write(jsonLine);
                bw.newLine();
            }
        }
    }

    private static PriceBucket latestBucket(Map<Long, PriceBucket> map)
    {
        if (map == null || map.isEmpty()) return null;
        PriceBucket best = null;
        for (PriceBucket b : map.values())
        {
            if (b != null && (best == null || b.timestamp > best.timestamp)) best = b;
        }
        return best;
    }

    private static void add24hStats(JsonObject row, Map<Long, PriceBucket> b1Map, long nowSec)
    {
        if (b1Map == null || b1Map.isEmpty()) return;
        long cutoff = nowSec - 24L * 3600L;
        List<PriceBucket> recent = new ArrayList<>();
        for (PriceBucket b : b1Map.values())
        {
            if (b != null && b.timestamp >= cutoff) recent.add(b);
        }
        if (recent.isEmpty()) return;
        recent.sort(Comparator.comparingLong(b -> b.timestamp));
        long vol24h = 0L;
        double vwapNum = 0.0;
        double vwapDen = 0.0;
        double emaLow = Double.NaN;
        double emaHigh = Double.NaN;
        double alpha = 2.0 / (recent.size() + 1.0);
        for (PriceBucket b : recent)
        {
            vol24h += Math.max(0L, b.lowPriceVolume) + Math.max(0L, b.highPriceVolume);
            if (b.avgLowPrice != null && b.avgLowPrice > 0.0)
            {
                emaLow = Double.isNaN(emaLow) ? b.avgLowPrice : (alpha * b.avgLowPrice + (1.0 - alpha) * emaLow);
                if (b.lowPriceVolume > 0)
                {
                    vwapNum += b.avgLowPrice * b.lowPriceVolume;
                    vwapDen += b.lowPriceVolume;
                }
            }
            if (b.avgHighPrice != null && b.avgHighPrice > 0.0)
            {
                emaHigh = Double.isNaN(emaHigh) ? b.avgHighPrice : (alpha * b.avgHighPrice + (1.0 - alpha) * emaHigh);
                if (b.highPriceVolume > 0)
                {
                    vwapNum += b.avgHighPrice * b.highPriceVolume;
                    vwapDen += b.highPriceVolume;
                }
            }
        }
        row.addProperty("vol_24h", vol24h);
        if (!Double.isNaN(emaLow)) row.addProperty("ema_low_24h", Math.round(emaLow));
        if (!Double.isNaN(emaHigh)) row.addProperty("ema_high_24h", Math.round(emaHigh));
        if (vwapDen > 0.0) row.addProperty("vwap_24h", Math.round(vwapNum / vwapDen));
    }

    private static long parseLongClean(String raw)
    {
        if (raw == null) return -1L;
        try
        {
            return Long.parseLong(raw.replace(",", "").trim());
        }
        catch (NumberFormatException e)
        {
            return -1L;
        }
    }

    private static int countExistingLines(File file)
    {
        if (file == null || !file.isFile()) return 0;
        int lines = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)))
        {
            while (br.readLine() != null) lines++;
        }
        catch (IOException ignored)
        {
        }
        return lines;
    }
}
