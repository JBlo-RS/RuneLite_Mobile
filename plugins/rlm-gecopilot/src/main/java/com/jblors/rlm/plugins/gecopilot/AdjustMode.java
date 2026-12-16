package com.jblors.rlm.plugins.gecopilot;

/**
 * Offer adjustment frequency presets matching Flipping Copilot (5m / 30m / 2h / 8h / 24h).
 */
public enum AdjustMode
{
    FIVE_MIN(5, "5m", 15.0, 5.0, 1.25, 3.0, 0.08),
    THIRTY_MIN(30, "30m", 60.0, 10.0, 1.75, 10.0, 0.05),
    TWO_HOURS(120, "2h", 180.0, 30.0, 2.0, 30.0, 0.03),
    EIGHT_HOURS(480, "8h", 480.0, 90.0, 2.0, 90.0, 0.02),
    TWENTY_FOUR_HOURS(1440, "24h", 1440.0, 240.0, 2.5, 240.0, 0.01);

    public final int minutes;
    public final String label;
    public final double sessionWindowMinutes;
    public final double minStaleMinutes;
    public final double staleEtaMultiplier;
    public final double outbidRepriceAfterMinutes;
    public final double undercutMarginFraction;

    AdjustMode(
        int minutes,
        String label,
        double sessionWindowMinutes,
        double minStaleMinutes,
        double staleEtaMultiplier,
        double outbidRepriceAfterMinutes,
        double undercutMarginFraction
    )
    {
        this.minutes = minutes;
        this.label = label;
        this.sessionWindowMinutes = sessionWindowMinutes;
        this.minStaleMinutes = minStaleMinutes;
        this.staleEtaMultiplier = staleEtaMultiplier;
        this.outbidRepriceAfterMinutes = outbidRepriceAfterMinutes;
        this.undercutMarginFraction = undercutMarginFraction;
    }

    public static AdjustMode fromMinutes(int minutes)
    {
        AdjustMode best = THIRTY_MIN;
        int bestDiff = Integer.MAX_VALUE;
        for (AdjustMode m : values())
        {
            int d = Math.abs(m.minutes - minutes);
            if (d < bestDiff)
            {
                bestDiff = d;
                best = m;
            }
        }
        return best;
    }
}
