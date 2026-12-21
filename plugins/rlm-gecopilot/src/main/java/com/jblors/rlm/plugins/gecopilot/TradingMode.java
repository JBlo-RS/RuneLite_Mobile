package com.jblors.rlm.plugins.gecopilot;

/**
 * Top-level trading strategy modes for GE Copilot.
 *
 * - FLIP: Active Alpha v5 short-term flipping (5m-24h) with Anti-Crowd feedback.
 * - SWING: Overnight / daily-cycle swing trading (4h-24h) across all tradeable items using 7d hourly history.
 * - ARBITRAGE: Cross-item GE arbitrage (GE Armour/Item Set Pack & Unpack + Bob Barter Potion Decanting).
 */
public enum TradingMode
{
    FLIP("Flip", "Alpha v5"),
    SWING("Swing", "Swing 4-24h"),
    ARBITRAGE("Arb", "Arbitrage");

    public final String shortLabel;
    public final String engineLabel;

    TradingMode(String shortLabel, String engineLabel)
    {
        this.shortLabel = shortLabel;
        this.engineLabel = engineLabel;
    }

    @Override
    public String toString()
    {
        return shortLabel;
    }
}
