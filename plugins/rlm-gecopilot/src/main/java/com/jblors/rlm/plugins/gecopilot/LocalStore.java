package com.jblors.rlm.plugins.gecopilot;

import com.google.gson.Gson;
import com.jblors.rlm.plugins.gecopilot.CrowdFeedbackTracker.CrowdRecord;
import com.jblors.rlm.plugins.gecopilot.FifoProfitTracker.BuyLot;
import com.jblors.rlm.plugins.gecopilot.GeMaths.BuyEvent;
import com.jblors.rlm.plugins.gecopilot.MarketModels.CompletedFlip;
import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemMapping;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PriceBucket;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pure-Java JSON persistence under ~/.runelite/ge-copilot/ (works identically on Android ARM64 & desktop).
 */
public final class LocalStore
{
    private static final Logger log = LoggerFactory.getLogger(LocalStore.class);

    public static final class AccountData
    {
        public long sessionStartEpochSec = 0L;
        public List<BuyEvent> buyLimitEvents = new ArrayList<>();
        public List<BuyLot> openLots = new ArrayList<>();
        public List<CompletedFlip> completedFlips = new ArrayList<>();
        public Set<Integer> blocklist = new HashSet<>();
        public Map<Integer, Long> skips = new HashMap<>(); // itemId -> expiresAtEpochSec
        public Map<String, List<Double>> fillHistory = new HashMap<>(); // "itemId:buy|sell" -> minutes
        public Map<Integer, CrowdRecord> crowdFeedback = new HashMap<>(); // itemId -> decayed anti-crowd feedback
    }

    public static final class MappingCache
    {
        public long savedAt;
        public List<ItemMapping> items = new ArrayList<>();
    }

    public static final class HourlyCache
    {
        public long savedAt;
        public Map<Integer, List<PriceBucket>> buckets = new HashMap<>();
    }

    public static final class FiveMinCache
    {
        public long savedAt;
        public Map<Integer, List<PriceBucket>> buckets = new HashMap<>();
    }

    private final File rootDir;
    private final Gson gson;

    public LocalStore(File rootDir, Gson gson)
    {
        this.rootDir = rootDir;
        this.gson = gson;
        if (!rootDir.exists())
        {
            rootDir.mkdirs();
        }
    }

    public static String hashAccount(long accountHash, String fallbackName)
    {
        String raw = accountHash != -1L
            ? ("ge-copilot-rlm:" + accountHash)
            : ("ge-copilot-rlm-name:" + (fallbackName == null ? "anon" : fallbackName.trim().toLowerCase()));
        try
        {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16 && i < d.length; i++)
            {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        }
        catch (Exception e)
        {
            return "default";
        }
    }

    public AccountData loadAccount(String accountKey)
    {
        File f = new File(rootDir, "account_" + accountKey + ".json");
        if (!f.exists())
        {
            return new AccountData();
        }
        try (Reader r = new FileReader(f, StandardCharsets.UTF_8))
        {
            AccountData data = gson.fromJson(r, AccountData.class);
            return data != null ? data : new AccountData();
        }
        catch (Exception e)
        {
            log.warn("Could not read account state {}: {}", f.getName(), e.getMessage());
            return new AccountData();
        }
    }

    public void saveAccount(String accountKey, AccountData data)
    {
        File f = new File(rootDir, "account_" + accountKey + ".json");
        writeAtomic(f, data);
    }

    public MappingCache loadMappingCache()
    {
        File f = new File(rootDir, "mapping_cache.json");
        if (!f.exists())
        {
            return null;
        }
        try (Reader r = new FileReader(f, StandardCharsets.UTF_8))
        {
            return gson.fromJson(r, MappingCache.class);
        }
        catch (Exception e)
        {
            return null;
        }
    }

    public void saveMappingCache(Map<Integer, ItemMapping> mappings, long now)
    {
        MappingCache c = new MappingCache();
        c.savedAt = now;
        c.items = new ArrayList<>(mappings.values());
        writeAtomic(new File(rootDir, "mapping_cache.json"), c);
    }

    public HourlyCache loadHourlyCache()
    {
        File gz = new File(rootDir, "hourly_cache.json.gz");
        if (gz.exists())
        {
            try (Reader r = new InputStreamReader(new GZIPInputStream(new BufferedInputStream(new FileInputStream(gz))), StandardCharsets.UTF_8))
            {
                HourlyCache loaded = gson.fromJson(r, HourlyCache.class);
                if (loaded != null)
                {
                    return loaded;
                }
            }
            catch (Exception e)
            {
                log.debug("Could not read hourly_cache.json.gz: {}", e.getMessage());
            }
        }
        File f = new File(rootDir, "hourly_cache.json");
        if (!f.exists())
        {
            return null;
        }
        try (Reader r = new FileReader(f, StandardCharsets.UTF_8))
        {
            return gson.fromJson(r, HourlyCache.class);
        }
        catch (Exception e)
        {
            return null;
        }
    }

    public void saveHourlyCache(Map<Integer, List<PriceBucket>> buckets, long now)
    {
        HourlyCache c = new HourlyCache();
        c.savedAt = now;
        c.buckets = buckets;
        writeAtomicGzip(new File(rootDir, "hourly_cache.json.gz"), c);
    }

    public FiveMinCache loadFiveMinCache()
    {
        File gz = new File(rootDir, "fivemin_cache.json.gz");
        if (!gz.exists())
        {
            return null;
        }
        try (Reader r = new InputStreamReader(new GZIPInputStream(new BufferedInputStream(new FileInputStream(gz))), StandardCharsets.UTF_8))
        {
            return gson.fromJson(r, FiveMinCache.class);
        }
        catch (Exception e)
        {
            log.debug("Could not read fivemin_cache.json.gz: {}", e.getMessage());
            return null;
        }
    }

    public void saveFiveMinCache(Map<Integer, List<PriceBucket>> buckets, long now)
    {
        FiveMinCache c = new FiveMinCache();
        c.savedAt = now;
        c.buckets = buckets;
        writeAtomicGzip(new File(rootDir, "fivemin_cache.json.gz"), c);
    }

    private void writeAtomic(File target, Object obj)
    {
        File tmp = new File(rootDir, target.getName() + ".tmp");
        try (Writer w = new FileWriter(tmp, StandardCharsets.UTF_8))
        {
            gson.toJson(obj, w);
        }
        catch (Exception e)
        {
            log.warn("Failed saving {}: {}", target.getName(), e.getMessage());
            return;
        }
        if (target.exists())
        {
            target.delete();
        }
        tmp.renameTo(target);
    }

    private void writeAtomicGzip(File target, Object obj)
    {
        File tmp = new File(rootDir, target.getName() + ".tmp");
        try (Writer w = new OutputStreamWriter(new GZIPOutputStream(new BufferedOutputStream(new FileOutputStream(tmp))), StandardCharsets.UTF_8))
        {
            gson.toJson(obj, w);
        }
        catch (Exception e)
        {
            log.warn("Failed saving {}: {}", target.getName(), e.getMessage());
            return;
        }
        if (target.exists())
        {
            target.delete();
        }
        tmp.renameTo(target);
    }
}
