package com.jblors.rlm.plugins.gecopilot;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemMapping;
import com.jblors.rlm.plugins.gecopilot.MarketModels.LatestPrice;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PriceBucket;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * On-device OSRS Wiki Real-time Prices API v2 client using RuneLite's injected OkHttpClient.
 *
 * Fast mobile startup:
 * - Phase 1 (< 2s): fetches /mapping (cached 24h), /latest, /5m, and latest /1h so suggestions
 *   appear immediately without blocking on 30 sequential requests.
 * - Phase 2 (progressive background): backfills the remaining 23 hourly buckets with live
 *   progress updates and per-request timeouts, then caches compactly on disk.
 */
public final class WikiMarketClient
{
    private static final Logger log = LoggerFactory.getLogger(WikiMarketClient.class);

    public static final String BASE_URL = "https://prices.runescape.wiki/api/v2/osrs";
    public static final String TIMESERIES_URL = "https://prices.runescape.wiki/api/v1/osrs/timeseries";
    public static final String USER_AGENT = "RuneLite Mobile GE Copilot plugin (github.com/JBlo-RS/RuneLite_Mobile)";

    private static final class CachedSeries
    {
        final long fetchedAt;
        final List<PriceBucket> points;

        CachedSeries(long fetchedAt, List<PriceBucket> points)
        {
            this.fetchedAt = fetchedAt;
            this.points = points;
        }
    }

    private final OkHttpClient httpClient;
    private final Gson gson;

    private final Map<Integer, ItemMapping> mappings = new ConcurrentHashMap<>();
    private final Map<Integer, LatestPrice> latestPrices = new ConcurrentHashMap<>();
    private final Map<Integer, Map<Long, PriceBucket>> buckets5m = new ConcurrentHashMap<>();
    private final Map<Integer, Map<Long, PriceBucket>> buckets1h = new ConcurrentHashMap<>();
    private final Map<String, CachedSeries> timeseriesCache = new ConcurrentHashMap<>();

    private volatile long lastMappingEpochSec = 0L;
    private volatile long lastLatestEpochSec = 0L;
    private volatile long last5mEpochSec = 0L;
    private volatile long last1hEpochSec = 0L;
    private volatile String lastError = null;
    private volatile boolean initialBackfillDone = false;

    public WikiMarketClient(OkHttpClient baseHttpClient, Gson gson)
    {
        // Derive a timeout-hardened client sharing RuneLite's connection pool so a single slow
        // mobile request can never hang the sync thread forever.
        this.httpClient = baseHttpClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build();
        this.gson = gson;
    }

    public Map<Integer, ItemMapping> getMappings()
    {
        return mappings;
    }

    public Map<Integer, LatestPrice> getLatestPrices()
    {
        return latestPrices;
    }

    public Map<Integer, Map<Long, PriceBucket>> getBuckets5m()
    {
        return buckets5m;
    }

    public Map<Integer, Map<Long, PriceBucket>> getBuckets1h()
    {
        return buckets1h;
    }

    public long getLastLatestEpochSec()
    {
        return lastLatestEpochSec;
    }

    public String getLastError()
    {
        return lastError;
    }

    public boolean isBackfillDone()
    {
        return initialBackfillDone;
    }

    public boolean isDataStale(long now)
    {
        return lastLatestEpochSec == 0L || (now - lastLatestEpochSec) > 1800L;
    }

    public String getItemName(int itemId)
    {
        ItemMapping m = mappings.get(itemId);
        return (m != null && m.name != null) ? m.name : ("Item #" + itemId);
    }

    public int findItemIdByName(String itemName)
    {
        if (itemName == null || itemName.trim().isEmpty())
        {
            return -1;
        }
        String needle = itemName.trim();
        for (ItemMapping m : mappings.values())
        {
            if (m != null && m.name != null && m.name.equalsIgnoreCase(needle))
            {
                return m.id;
            }
        }
        return -1;
    }

    public void loadCachedMappings(List<ItemMapping> cached, long savedAt)
    {
        if (cached == null || cached.isEmpty())
        {
            return;
        }
        for (ItemMapping m : cached)
        {
            mappings.put(m.id, m);
        }
        lastMappingEpochSec = savedAt;
    }

    public void loadCachedHourly(Map<Integer, List<PriceBucket>> cached)
    {
        if (cached == null || cached.isEmpty())
        {
            return;
        }
        for (Map.Entry<Integer, List<PriceBucket>> e : cached.entrySet())
        {
            Map<Long, PriceBucket> map = buckets1h.computeIfAbsent(e.getKey(), k -> new ConcurrentHashMap<>());
            for (PriceBucket b : e.getValue())
            {
                if (b != null && b.timestamp > 0L)
                {
                    map.put(b.timestamp, b);
                }
            }
        }
    }

    public void loadCached5m(Map<Integer, List<PriceBucket>> cached)
    {
        if (cached == null || cached.isEmpty())
        {
            return;
        }
        for (Map.Entry<Integer, List<PriceBucket>> e : cached.entrySet())
        {
            Map<Long, PriceBucket> map = buckets5m.computeIfAbsent(e.getKey(), k -> new ConcurrentHashMap<>());
            for (PriceBucket b : e.getValue())
            {
                if (b != null && b.timestamp > 0L)
                {
                    map.put(b.timestamp, b);
                }
            }
        }
    }

    /**
     * Compact cache export: keeps the last 7 days (168h) of non-empty hourly buckets for
     * Alpha v5 7d features and Overnight/Daily-Cycle Swing Mode (gzipped on disk).
     */
    public Map<Integer, List<PriceBucket>> exportHourlyCache(long now)
    {
        long cutoff = now - 168L * 3600L;
        Map<Integer, List<PriceBucket>> out = new HashMap<>();
        for (Map.Entry<Integer, Map<Long, PriceBucket>> e : buckets1h.entrySet())
        {
            List<PriceBucket> kept = new ArrayList<>();
            for (PriceBucket b : e.getValue().values())
            {
                if (b.timestamp >= cutoff && (b.highPriceVolume + b.lowPriceVolume) > 0)
                {
                    kept.add(b);
                }
            }
            if (!kept.isEmpty())
            {
                out.put(e.getKey(), kept);
            }
        }
        return out;
    }

    /**
     * Compact 5-minute cache export: keeps the last 6.5h (78 bars) of non-empty 5m buckets so
     * Alpha v5 starts with its full 72-bar (6h) grid warm instead of cold-start blind.
     */
    public Map<Integer, List<PriceBucket>> export5mCache(long now)
    {
        long cutoff = now - 78L * 300L;
        Map<Integer, List<PriceBucket>> out = new HashMap<>();
        for (Map.Entry<Integer, Map<Long, PriceBucket>> e : buckets5m.entrySet())
        {
            List<PriceBucket> kept = new ArrayList<>();
            for (PriceBucket b : e.getValue().values())
            {
                if (b.timestamp >= cutoff && (b.highPriceVolume + b.lowPriceVolume) > 0)
                {
                    kept.add(b);
                }
            }
            if (!kept.isEmpty())
            {
                out.put(e.getKey(), kept);
            }
        }
        return out;
    }

    public int get5mCoverageCount(int itemId, long now)
    {
        Map<Long, PriceBucket> m = buckets5m.get(itemId);
        if (m == null || m.isEmpty())
        {
            return 0;
        }
        long cutoff = now - 72L * 300L;
        int cnt = 0;
        for (Long ts : m.keySet())
        {
            if (ts != null && ts >= cutoff)
            {
                cnt++;
            }
        }
        return cnt;
    }

    public int get1hCoverageCount(int itemId, long now)
    {
        Map<Long, PriceBucket> m = buckets1h.get(itemId);
        if (m == null || m.isEmpty())
        {
            return 0;
        }
        long cutoff = now - 168L * 3600L;
        int cnt = 0;
        for (Long ts : m.keySet())
        {
            if (ts != null && ts >= cutoff)
            {
                cnt++;
            }
        }
        return cnt;
    }

    private String fetchRaw(String path) throws IOException
    {
        Request req = new Request.Builder()
            .url(BASE_URL + path)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build();
        try (Response resp = httpClient.newCall(req).execute(); ResponseBody body = resp.body())
        {
            if (!resp.isSuccessful() || body == null)
            {
                throw new IOException("Wiki HTTP " + resp.code() + " on " + path);
            }
            return body.string();
        }
    }

    public void refreshMappingIfNeeded(long now) throws IOException
    {
        if (!mappings.isEmpty() && (now - lastMappingEpochSec) < 86400L)
        {
            return;
        }
        String raw = fetchRaw("/mapping");
        JsonArray arr = new JsonParser().parse(raw).getAsJsonArray();
        for (JsonElement el : arr)
        {
            if (!el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            ItemMapping m = new ItemMapping();
            m.id = o.get("id").getAsInt();
            m.name = o.has("name") && !o.get("name").isJsonNull() ? o.get("name").getAsString() : ("#" + m.id);
            m.members = !o.has("members") || o.get("members").isJsonNull() || o.get("members").getAsBoolean();
            m.buyLimit = (o.has("limit") && !o.get("limit").isJsonNull()) ? o.get("limit").getAsInt() : null;
            m.highAlch = (o.has("highalch") && !o.get("highalch").isJsonNull()) ? o.get("highalch").getAsLong() : null;
            m.value = (o.has("value") && !o.get("value").isJsonNull()) ? o.get("value").getAsLong() : null;
            mappings.put(m.id, m);
        }
        lastMappingEpochSec = now;
        lastError = null;
    }

    public void refreshLatest(long now) throws IOException
    {
        String raw = fetchRaw("/latest");
        JsonObject root = new JsonParser().parse(raw).getAsJsonObject();
        JsonObject data = root.getAsJsonObject("data");
        if (data == null)
        {
            throw new IOException("Missing 'data' in /latest");
        }
        for (Map.Entry<String, JsonElement> e : data.entrySet())
        {
            if (!e.getValue().isJsonObject()) continue;
            int itemId = Integer.parseInt(e.getKey());
            JsonObject o = e.getValue().getAsJsonObject();
            LatestPrice lp = new LatestPrice();
            lp.high = getLongOrNull(o, "high");
            lp.highTime = getLongOrNull(o, "highTime");
            lp.low = getLongOrNull(o, "low");
            lp.lowTime = getLongOrNull(o, "lowTime");
            latestPrices.put(itemId, lp);
        }
        lastLatestEpochSec = now;
        lastError = null;
    }

    public void refresh5mIfNeeded(long now) throws IOException
    {
        // Detect sleep / backgrounded app gap (>30m) so backfill refills missing 5m & 1h bars
        if (last5mEpochSec > 0 && (now - last5mEpochSec) > 1800L)
        {
            initialBackfillDone = false;
        }
        if (last5mEpochSec > 0 && (now - last5mEpochSec) < 55L)
        {
            return;
        }
        fetchBucket("/5m", buckets5m, now);
        last5mEpochSec = now;
        pruneBuckets(buckets5m, now - 12L * 3600L);
    }

    /**
     * Quick initial sync (/mapping, /latest, /5m, latest /1h) so the UI unlocks in ~2 seconds.
     */
    public boolean syncFast(long now, Consumer<String> progress)
    {
        try
        {
            if (mappings.isEmpty())
            {
                if (progress != null) progress.accept("Loading item list...");
                refreshMappingIfNeeded(now);
            }
            if (progress != null) progress.accept("Loading live prices...");
            refreshLatest(now);
            refresh5mIfNeeded(now);
            if (last1hEpochSec == 0L || (now - last1hEpochSec) >= 3600L)
            {
                fetchBucket("/1h", buckets1h, now);
                last1hEpochSec = now;
            }
            lastError = null;
            return true;
        }
        catch (Throwable ex)
        {
            lastError = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            log.warn("GE Copilot fast sync failed: {}", lastError);
            return false;
        }
    }

    /**
     * Progressive history backfill:
     * - Phase A1: last 12 completed 5m snapshots (1h) so immediate features unlock fast.
     * - Phase B1: missing 24h hourly snapshots so daily baseline & swing mode unlock quickly.
     * - Phase A2: remaining 5m snapshots up to 72 bars (6h) so Alpha v5's 72-bar grid is 100% warm.
     * - Phase B2: remaining hourly snapshots up to 168h (7 days) for Swing Mode & 7d Alpha v5 features.
     */
    public void backfill24hIfNeeded(long now, Consumer<String> progress, Runnable onBatchReady)
    {
        backfillHistoryIfNeeded(now, progress, onBatchReady, null);
    }

    public void backfillHistoryIfNeeded(long now, Consumer<String> progress, Runnable onBatchReady, Runnable onPhaseSaved)
    {
        if (initialBackfillDone)
        {
            return;
        }
        // Phase A1: backfill last 12 completed 5m bulk snapshots (1h of 5m history)
        long current5m = (now / 300L) * 300L;
        Map<Long, PriceBucket> canary5 = buckets5m.get(560);
        List<Long> missing5Fast = new ArrayList<>();
        List<Long> missing5Deep = new ArrayList<>();
        for (int k = 1; k <= 72; k++)
        {
            long ts = current5m - k * 300L;
            if (canary5 == null || !canary5.containsKey(ts))
            {
                if (k <= 12)
                {
                    missing5Fast.add(ts);
                }
                else
                {
                    missing5Deep.add(ts);
                }
            }
        }
        int done5 = 0;
        for (long ts : missing5Fast)
        {
            if (Thread.currentThread().isInterrupted()) return;
            done5++;
            if (progress != null)
            {
                progress.accept("Loading 5m history (" + done5 + "/" + missing5Fast.size() + ")...");
            }
            try
            {
                fetchBucket("/5m?timestamp=" + ts, buckets5m, ts);
            }
            catch (Throwable ex)
            {
                log.debug("Skipped 5m ts={}: {}", ts, ex.getMessage());
            }
        }
        if (onBatchReady != null && !missing5Fast.isEmpty())
        {
            onBatchReady.run();
        }

        // Phase B1: backfill missing 24h hourly snapshots
        long currentHour = (now / 3600L) * 3600L;
        List<Long> missing1hFast = new ArrayList<>();
        List<Long> missing1hDeep = new ArrayList<>();
        Map<Long, PriceBucket> canary = buckets1h.get(560);
        for (int h = 1; h <= 168; h++)
        {
            long ts = currentHour - h * 3600L;
            if (canary == null || !canary.containsKey(ts))
            {
                if (h <= 24)
                {
                    missing1hFast.add(ts);
                }
                else
                {
                    missing1hDeep.add(ts);
                }
            }
        }
        int total1hFast = missing1hFast.size();
        int done1h = 0;
        for (long ts : missing1hFast)
        {
            if (Thread.currentThread().isInterrupted()) return;
            done1h++;
            if (progress != null)
            {
                progress.accept("Loading 24h history (" + done1h + "/" + total1hFast + ")...");
            }
            try
            {
                fetchBucket("/1h?timestamp=" + ts, buckets1h, ts);
            }
            catch (Throwable ex)
            {
                log.debug("Skipped 1h ts={}: {}", ts, ex.getMessage());
            }
            if (onBatchReady != null && (done1h == 6 || done1h == 12))
            {
                onBatchReady.run();
            }
        }
        if (onBatchReady != null && !missing1hFast.isEmpty())
        {
            onBatchReady.run();
        }
        if (onPhaseSaved != null && (!missing5Fast.isEmpty() || !missing1hFast.isEmpty()))
        {
            onPhaseSaved.run();
        }

        // Phase A2: complete full 6h (72-bar) 5m history so Alpha v5 has zero cold-start blind spot
        int done5Deep = 0;
        for (long ts : missing5Deep)
        {
            if (Thread.currentThread().isInterrupted()) return;
            done5Deep++;
            if (progress != null && (done5Deep == 1 || done5Deep % 6 == 0 || done5Deep == missing5Deep.size()))
            {
                progress.accept("Warming 6h 5m bars (" + done5Deep + "/" + missing5Deep.size() + ")...");
            }
            try
            {
                fetchBucket("/5m?timestamp=" + ts, buckets5m, ts);
            }
            catch (Throwable ex)
            {
                log.debug("Skipped deep 5m ts={}: {}", ts, ex.getMessage());
            }
            if (onBatchReady != null && (done5Deep % 20 == 0))
            {
                onBatchReady.run();
            }
        }
        if (onBatchReady != null && !missing5Deep.isEmpty())
        {
            onBatchReady.run();
        }
        if (onPhaseSaved != null && !missing5Deep.isEmpty())
        {
            onPhaseSaved.run();
        }

        // Phase B2: extend hourly history up to 7 days (168h) for Swing Mode & 7d Alpha v5 features
        int done1hDeep = 0;
        for (long ts : missing1hDeep)
        {
            if (Thread.currentThread().isInterrupted()) return;
            done1hDeep++;
            if (progress != null && (done1hDeep == 1 || done1hDeep % 12 == 0 || done1hDeep == missing1hDeep.size()))
            {
                progress.accept("Loading 7d history (" + done1hDeep + "/" + missing1hDeep.size() + ")...");
            }
            try
            {
                fetchBucket("/1h?timestamp=" + ts, buckets1h, ts);
            }
            catch (Throwable ex)
            {
                log.debug("Skipped deep 1h ts={}: {}", ts, ex.getMessage());
            }
            if (onBatchReady != null && (done1hDeep % 48 == 0))
            {
                onBatchReady.run();
            }
        }
        initialBackfillDone = true;
        last1hEpochSec = now;
        pruneBuckets(buckets5m, now - 12L * 3600L);
        pruneBuckets(buckets1h, now - 8L * 86400L);
    }

    public Map<Integer, MarketModels.ItemFeatures> buildAllFeatures(long now, RiskEngine riskEngine)
    {
        Map<Integer, MarketModels.ItemFeatures> out = new LinkedHashMap<>(mappings.size());
        for (ItemMapping m : mappings.values())
        {
            LatestPrice lp = latestPrices.get(m.id);
            if (lp == null)
            {
                continue;
            }
            Map<Long, PriceBucket> b5Map = buckets5m.get(m.id);
            Map<Long, PriceBucket> b1Map = buckets1h.get(m.id);
            List<PriceBucket> b5 = b5Map != null ? new ArrayList<>(b5Map.values()) : null;
            List<PriceBucket> b1 = b1Map != null ? new ArrayList<>(b1Map.values()) : null;
            out.put(
                m.id,
                FeatureBuilder.compute(m, lp, b5, b1, now, riskEngine.getTaxExempt(), riskEngine.getCategory(m.id))
            );
        }
        return out;
    }

    public MarketModels.ItemFeatures buildItemFeatures(int itemId, long now, RiskEngine riskEngine)
    {
        ItemMapping m = mappings.get(itemId);
        LatestPrice lp = latestPrices.get(itemId);
        if (m == null && lp == null)
        {
            return null;
        }
        if (m == null)
        {
            m = new ItemMapping();
            m.id = itemId;
            m.name = "Item #" + itemId;
            m.members = true;
        }
        Map<Long, PriceBucket> b5Map = buckets5m.get(itemId);
        Map<Long, PriceBucket> b1Map = buckets1h.get(itemId);
        List<PriceBucket> b5 = b5Map != null ? new ArrayList<>(b5Map.values()) : null;
        List<PriceBucket> b1 = b1Map != null ? new ArrayList<>(b1Map.values()) : null;
        return FeatureBuilder.compute(m, lp, b5, b1, now, riskEngine.getTaxExempt(), riskEngine.getCategory(itemId));
    }

    public List<PriceBucket> fetchTimeseries(int itemId, String timestep, boolean forceRefresh) throws IOException
    {
        String ts = ("5m".equals(timestep) || "1h".equals(timestep) || "6h".equals(timestep) || "24h".equals(timestep))
            ? timestep : "5m";
        String key = itemId + ":" + ts;
        long now = System.currentTimeMillis() / 1000L;
        if (!forceRefresh)
        {
            CachedSeries cached = timeseriesCache.get(key);
            if (cached != null && (now - cached.fetchedAt) < 60L)
            {
                return cached.points;
            }
        }
        String url = TIMESERIES_URL + "?timestep=" + ts + "&id=" + itemId;
        String raw = fetchAbsoluteUrl(url);
        JsonObject root = new JsonParser().parse(raw).getAsJsonObject();
        JsonArray data = root.has("data") && root.get("data").isJsonArray() ? root.getAsJsonArray("data") : new JsonArray();
        List<PriceBucket> out = new ArrayList<>(data.size());
        for (JsonElement el : data)
        {
            if (!el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            PriceBucket b = new PriceBucket();
            b.timestamp = getLongOrZero(o, "timestamp");
            b.avgHighPrice = getDoubleOrNull(o, "avgHighPrice");
            b.highPriceVolume = getLongOrZero(o, "highPriceVolume");
            b.avgLowPrice = getDoubleOrNull(o, "avgLowPrice");
            b.lowPriceVolume = getLongOrZero(o, "lowPriceVolume");
            if (b.timestamp > 0L)
            {
                out.add(b);
            }
        }
        out.sort((a, b) -> Long.compare(a.timestamp, b.timestamp));
        timeseriesCache.put(key, new CachedSeries(now, out));
        return out;
    }

    /**
     * Enriches in-memory 5-minute candles for active offers and top candidate items by fetching
     * the 60s-cached Wiki /timeseries?timestep=5m endpoint, ensuring 30-minute EMAs are fresh.
     */
    public int enrich5mSeries(Collection<Integer> itemIds)
    {
        if (itemIds == null || itemIds.isEmpty())
        {
            return 0;
        }
        int enriched = 0;
        for (Integer itemId : itemIds)
        {
            if (itemId == null || itemId <= 0)
            {
                continue;
            }
            try
            {
                List<PriceBucket> pts = fetchTimeseries(itemId, "5m", false);
                if (pts != null && !pts.isEmpty())
                {
                    Map<Long, PriceBucket> map = buckets5m.computeIfAbsent(itemId, k -> new ConcurrentHashMap<>());
                    int start = Math.max(0, pts.size() - 24);
                    for (int i = start; i < pts.size(); i++)
                    {
                        PriceBucket b = pts.get(i);
                        if (b.timestamp > 0L)
                        {
                            map.put(b.timestamp, b);
                        }
                    }
                    enriched++;
                }
            }
            catch (Throwable ex)
            {
                log.debug("5m enrich skipped for item {}: {}", itemId, ex.getMessage());
            }
        }
        return enriched;
    }

    /**
     * Returns in-memory 5m buckets strictly after sinceEpochSec for real-fill accuracy evaluation.
     */
    public List<PriceBucket> getRecent5mBuckets(int itemId, long sinceEpochSec)
    {
        Map<Long, PriceBucket> map = buckets5m.get(itemId);
        List<PriceBucket> out = new ArrayList<>();
        if (map == null || map.isEmpty())
        {
            return out;
        }
        for (PriceBucket b : map.values())
        {
            if (b.timestamp > sinceEpochSec)
            {
                out.add(b);
            }
        }
        out.sort((a, b) -> Long.compare(a.timestamp, b.timestamp));
        return out;
    }

    private String fetchAbsoluteUrl(String url) throws IOException
    {
        Request req = new Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build();
        try (Response resp = httpClient.newCall(req).execute())
        {
            if (!resp.isSuccessful())
            {
                throw new IOException("HTTP " + resp.code());
            }
            ResponseBody body = resp.body();
            return body != null ? body.string() : "{}";
        }
    }

    private void fetchBucket(String path, Map<Integer, Map<Long, PriceBucket>> target, long fallbackTs) throws IOException
    {
        String raw = fetchRaw(path);
        JsonObject root = new JsonParser().parse(raw).getAsJsonObject();
        long ts = root.has("timestamp") && !root.get("timestamp").isJsonNull()
            ? root.get("timestamp").getAsLong()
            : fallbackTs;
        JsonObject data = root.getAsJsonObject("data");
        if (data == null)
        {
            return;
        }
        for (Map.Entry<String, JsonElement> e : data.entrySet())
        {
            if (!e.getValue().isJsonObject()) continue;
            int itemId = Integer.parseInt(e.getKey());
            JsonObject o = e.getValue().getAsJsonObject();
            PriceBucket b = new PriceBucket();
            b.timestamp = ts;
            b.avgHighPrice = getDoubleOrNull(o, "avgHighPrice");
            b.highPriceVolume = getLongOrZero(o, "highPriceVolume");
            b.avgLowPrice = getDoubleOrNull(o, "avgLowPrice");
            b.lowPriceVolume = getLongOrZero(o, "lowPriceVolume");
            target.computeIfAbsent(itemId, k -> new ConcurrentHashMap<>()).put(ts, b);
        }
    }

    private static void pruneBuckets(Map<Integer, Map<Long, PriceBucket>> target, long cutoff)
    {
        for (Map<Long, PriceBucket> m : target.values())
        {
            m.keySet().removeIf(ts -> ts < cutoff);
        }
    }

    private static Long getLongOrNull(JsonObject o, String key)
    {
        return (o.has(key) && !o.get(key).isJsonNull()) ? o.get(key).getAsLong() : null;
    }

    private static long getLongOrZero(JsonObject o, String key)
    {
        return (o.has(key) && !o.get(key).isJsonNull()) ? o.get(key).getAsLong() : 0L;
    }

    private static Double getDoubleOrNull(JsonObject o, String key)
    {
        return (o.has(key) && !o.get(key).isJsonNull()) ? o.get(key).getAsDouble() : null;
    }
}
