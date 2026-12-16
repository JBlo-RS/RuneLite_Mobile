package com.jblors.rlm.plugins.gecopilot;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import net.runelite.client.RuneLite;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pure-Java binary loader & zero-allocation inference runtime for the 10-model
 * Alpha v5 LightGBM ensemble (1,370 trees, 41,492 leaves, ~576 KB gzipped).
 *
 * Runs 100% on-device on both Android (RuneLite Mobile) and Desktop with zero
 * Python server or external ML runtime required.
 */
public final class AlphaV5Model
{
    private static final Logger log = LoggerFactory.getLogger(AlphaV5Model.class);

    public static final int NUM_STAGE1_FEATURES = 57;
    public static final int NUM_STAGE2_FEATURES = 63;

    public static final int IDX_DRIFT_15M = 0;
    public static final int IDX_DRIFT_30M = 1;
    public static final int IDX_LOW_15M_Q50 = 2;
    public static final int IDX_LOW_15M_Q62 = 3;
    public static final int IDX_HIGH_30M_Q45 = 4;
    public static final int IDX_HIGH_30M_Q60 = 5;
    public static final int IDX_CRASH_PROB = 6;
    public static final int IDX_BUY_FILL = 7;
    public static final int IDX_COND_WIN = 8;
    public static final int IDX_COND_ROI = 9;
    public static final int MODEL_COUNT = 10;

    private static final class FlatTree
    {
        final short[] feature;  // -1 for leaf
        final double[] value;   // split threshold or leaf value
        final short[] left;
        final short[] right;

        FlatTree(short[] feature, double[] value, short[] left, short[] right)
        {
            this.feature = feature;
            this.value = value;
            this.left = left;
            this.right = right;
        }

        double eval(double[] x)
        {
            int idx = 0;
            while (true)
            {
                int fi = feature[idx];
                if (fi < 0)
                {
                    return value[idx];
                }
                double xv = (fi < x.length) ? x[fi] : 0.0;
                idx = (xv <= value[idx]) ? left[idx] : right[idx];
            }
        }
    }

    private static final class Ensemble
    {
        final String name;
        final boolean isBinary;
        final int numFeatures;
        final FlatTree[] trees;

        Ensemble(String name, boolean isBinary, int numFeatures, FlatTree[] trees)
        {
            this.name = name;
            this.isBinary = isBinary;
            this.numFeatures = numFeatures;
            this.trees = trees;
        }

        double predict(double[] x)
        {
            double sum = 0.0;
            for (FlatTree t : trees)
            {
                sum += t.eval(x);
            }
            if (isBinary)
            {
                double clamped = Math.max(-60.0, Math.min(60.0, sum));
                return 1.0 / (1.0 + Math.exp(-clamped));
            }
            return sum;
        }
    }

    private final boolean loaded;
    private final long trainedAt;
    private final Ensemble[] ensembles;
    private final Map<String, Ensemble> byName;

    private AlphaV5Model(boolean loaded, long trainedAt, Ensemble[] ensembles)
    {
        this.loaded = loaded;
        this.trainedAt = trainedAt;
        this.ensembles = ensembles;
        this.byName = new HashMap<>();
        if (ensembles != null)
        {
            for (Ensemble e : ensembles)
            {
                if (e != null)
                {
                    byName.put(e.name, e);
                }
            }
        }
    }

    public static AlphaV5Model empty()
    {
        return new AlphaV5Model(false, 0L, new Ensemble[0]);
    }

    public boolean isLoaded()
    {
        return loaded && ensembles.length == MODEL_COUNT;
    }

    public long getTrainedAt()
    {
        return trainedAt;
    }

    public double predict(int modelIdx, double[] features)
    {
        return ensembles[modelIdx].predict(features);
    }

    public double predictByName(String name, double[] features)
    {
        Ensemble e = byName.get(name);
        if (e == null)
        {
            throw new IllegalArgumentException("Unknown Alpha v5 model: " + name);
        }
        return e.predict(features);
    }

    public static AlphaV5Model loadDefault()
    {
        // 1. Check user override file in ~/.runelite/ge-copilot/alpha_v5_model.bin.gz
        try
        {
            File overrideFile = new File(new File(RuneLite.RUNELITE_DIR, "ge-copilot"), "alpha_v5_model.bin.gz");
            if (overrideFile.isFile() && overrideFile.length() > 1000L)
            {
                try (InputStream fis = new FileInputStream(overrideFile))
                {
                    AlphaV5Model m = loadFromGzipStream(fis);
                    if (m.isLoaded())
                    {
                        log.info("Loaded Alpha v5 model from override file ({} bytes)", overrideFile.length());
                        return m;
                    }
                }
            }
        }
        catch (Throwable t)
        {
            log.debug("Alpha v5 override load skipped: {}", t.getMessage());
        }

        // 2. Bundled classpath resource inside plugin JAR
        try (InputStream res = AlphaV5Model.class.getResourceAsStream("alpha_v5_model.bin.gz"))
        {
            if (res != null)
            {
                AlphaV5Model m = loadFromGzipStream(res);
                if (m.isLoaded())
                {
                    log.info("Loaded bundled Alpha v5 on-device model (trainedAt={})", m.getTrainedAt());
                    return m;
                }
            }
        }
        catch (Throwable t)
        {
            log.warn("Failed to load bundled Alpha v5 model: {}", t.getMessage());
        }

        return empty();
    }

    public static AlphaV5Model loadFromGzipStream(InputStream rawIn) throws IOException
    {
        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(new GZIPInputStream(rawIn), 32768)))
        {
            byte[] magic = new byte[4];
            dis.readFully(magic);
            if (magic[0] != 'A' || magic[1] != 'V' || magic[2] != '5' || magic[3] != 'M')
            {
                throw new IOException("Invalid Alpha v5 model header");
            }
            int version = dis.readInt();
            if (version != 1)
            {
                throw new IOException("Unsupported Alpha v5 model version: " + version);
            }
            long trainedAt = dis.readLong();
            int numModels = dis.readInt();
            if (numModels != MODEL_COUNT)
            {
                throw new IOException("Expected " + MODEL_COUNT + " Alpha v5 models, got " + numModels);
            }

            Ensemble[] out = new Ensemble[numModels];
            for (int m = 0; m < numModels; m++)
            {
                int nameLen = dis.readUnsignedShort();
                boolean isBin = dis.readUnsignedByte() == 1;
                int numFeatures = dis.readInt();
                int numTrees = dis.readInt();
                byte[] nameBytes = new byte[nameLen];
                dis.readFully(nameBytes);
                String name = new String(nameBytes, StandardCharsets.UTF_8);

                FlatTree[] trees = new FlatTree[numTrees];
                for (int t = 0; t < numTrees; t++)
                {
                    int numNodes = dis.readInt();
                    short[] feat = new short[numNodes];
                    double[] val = new double[numNodes];
                    short[] left = new short[numNodes];
                    short[] right = new short[numNodes];
                    for (int n = 0; n < numNodes; n++)
                    {
                        feat[n] = dis.readShort();
                        val[n] = dis.readDouble();
                        left[n] = dis.readShort();
                        right[n] = dis.readShort();
                    }
                    trees[t] = new FlatTree(feat, val, left, right);
                }
                out[m] = new Ensemble(name, isBin, numFeatures, trees);
            }
            return new AlphaV5Model(true, trainedAt, out);
        }
    }
}
