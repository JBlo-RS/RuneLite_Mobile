package com.jblors.rlm.plugins.gecopilot;

import com.jblors.rlm.plugins.gecopilot.GeMaths.BuyLimitTracker;
import com.jblors.rlm.plugins.gecopilot.MarketModels.AllocationResult;
import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemMapping;
import com.jblors.rlm.plugins.gecopilot.MarketModels.LatestPrice;
import com.jblors.rlm.plugins.gecopilot.MarketModels.OpenOffer;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PortfolioState;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PriceBucket;
import com.jblors.rlm.plugins.gecopilot.MarketModels.RiskProfile;
import com.jblors.rlm.plugins.gecopilot.MarketModels.Suggestion;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java Cross-Item Grand Exchange Arbitrage Engine.
 *
 * Scans two zero-skill, instant-conversion OSRS arbitrage markets that Flipping Copilot's
 * single-item flipper ignores:
 * 1. Bob Barter Potion Decanting ((1)/(2)/(3) <-> (4) dose gaps), dynamically discovered from /mapping.
 * 2. GE Armour & Item Set Packing / Unpacking (buy pieces -> box at GE clerk, or buy set -> unpack),
 *    resolved by exact canonical OSRS item names from /mapping so item IDs can never drift.
 *
 * Every margin is computed strictly after OSRS's 2% GE tax (floored, 5M cap, respecting tax_exempt.json)
 * with per-leg freshness, volume liquidity, and 4h buy-limit checks.
 */
public final class ArbitrageEngine
{
    private static final NumberFormat NF = NumberFormat.getIntegerInstance(Locale.US);
    private static final Pattern POTION_DOSE_PATTERN = Pattern.compile("^(.+)\\(([1-4])\\)$");
    private static final long VIAL_BUFFER_GP = 10L;

    private static final String[] POTION_INCLUDE_KEYWORDS = {
        "potion", "brew", "restore", "antifire", "antidote", "anti-venom", "antipoison",
        "stamina", "super combat", "bastion", "battlemage", "divine ", "sanfew",
        "zamorak", "saradomin", "guthix balance", "menaphite", "forgotten", "goading",
        "prayer regeneration", "extended ", "ranging", "magic", "defence", "attack",
        "strength", "combat", "agility", "fishing", "hunter", "energy", "compost",
        "serum 207", "relicym"
    };

    private static final String[] POTION_EXCLUDE_KEYWORDS = {
        "mix", "waterskin", "glory", "ring", "necklace", "bracelet", "amulet", "pendant",
        "rod", "burning", "digsite", "passage", "wealth", "teleport", "crystal", "blighted",
        "guthix rest", "sack", "basket", "cider", "keg", "charge", "slate", "ogre"
    };

    public static final class SetRecipe
    {
        public final String setName;
        public final List<String> componentNames;

        public SetRecipe(String setName, String... componentNames)
        {
            this.setName = setName;
            this.componentNames = Collections.unmodifiableList(Arrays.asList(componentNames));
        }
    }

    /**
     * Canonical OSRS Grand Exchange Item Sets resolved dynamically against /mapping by exact name.
     */
    public static final List<SetRecipe> ITEM_SET_RECIPES = Collections.unmodifiableList(Arrays.asList(
        // Barrows sets
        new SetRecipe("Dharok's armour set", "Dharok's helm", "Dharok's platebody", "Dharok's platelegs", "Dharok's greataxe"),
        new SetRecipe("Ahrim's armour set", "Ahrim's hood", "Ahrim's robetop", "Ahrim's robeskirt", "Ahrim's staff"),
        new SetRecipe("Karil's armour set", "Karil's coif", "Karil's leathertop", "Karil's leatherskirt", "Karil's crossbow"),
        new SetRecipe("Guthan's armour set", "Guthan's helm", "Guthan's platebody", "Guthan's chainskirt", "Guthan's warspear"),
        new SetRecipe("Verac's armour set", "Verac's helm", "Verac's brassard", "Verac's plateskirt", "Verac's flail"),
        new SetRecipe("Torag's armour set", "Torag's helm", "Torag's platebody", "Torag's platelegs", "Torag's hammers"),

        // High-tier PvM / Raid armour sets
        new SetRecipe("Justiciar armour set", "Justiciar faceguard", "Justiciar chestguard", "Justiciar legguards"),
        new SetRecipe("Inquisitor's armour set", "Inquisitor's great helm", "Inquisitor's hauberk", "Inquisitor's plateskirt"),
        new SetRecipe("Ancestral robes set", "Ancestral hat", "Ancestral robe top", "Ancestral robe bottom"),
        new SetRecipe("Virtus armour set", "Virtus mask", "Virtus robe top", "Virtus robe bottom"),
        new SetRecipe("Obsidian armour set", "Obsidian helmet", "Obsidian platebody", "Obsidian platelegs"),
        new SetRecipe("Dagon'hai robes set", "Dagon'hai hat", "Dagon'hai robe top", "Dagon'hai robe bottom"),
        new SetRecipe("Sunfire fanatic armour set", "Sunfire fanatic helm", "Sunfire fanatic cuirass", "Sunfire fanatic chausses"),
        new SetRecipe("Oathplate armour set", "Oathplate helm", "Oathplate chest", "Oathplate legs"),

        // Utility & mid-tier / F2P armour sets
        new SetRecipe("Dwarf cannon set", "Cannon base", "Cannon stand", "Cannon barrels", "Cannon furnace"),
        new SetRecipe("Dragon armour set (lg)", "Dragon full helm", "Dragon platebody", "Dragon platelegs", "Dragon kiteshield"),
        new SetRecipe("Rune armour set (lg)", "Rune full helm", "Rune platebody", "Rune platelegs", "Rune kiteshield"),
        new SetRecipe("Rune armour set (sk)", "Rune full helm", "Rune platebody", "Rune plateskirt", "Rune kiteshield"),
        new SetRecipe("Adamant armour set (lg)", "Adamant full helm", "Adamant platebody", "Adamant platelegs", "Adamant kiteshield"),
        new SetRecipe("Mithril armour set (lg)", "Mithril full helm", "Mithril platebody", "Mithril platelegs", "Mithril kiteshield"),
        new SetRecipe("Gilded armour set (lg)", "Gilded full helm", "Gilded platebody", "Gilded platelegs", "Gilded kiteshield"),
        new SetRecipe("Gilded armour set (sk)", "Gilded full helm", "Gilded platebody", "Gilded plateskirt", "Gilded kiteshield"),
        new SetRecipe("Saradomin armour set (lg)", "Saradomin full helm", "Saradomin platebody", "Saradomin platelegs", "Saradomin kiteshield"),
        new SetRecipe("Zamorak armour set (lg)", "Zamorak full helm", "Zamorak platebody", "Zamorak platelegs", "Zamorak kiteshield"),
        new SetRecipe("Guthix armour set (lg)", "Guthix full helm", "Guthix platebody", "Guthix platelegs", "Guthix kiteshield"),
        new SetRecipe("Green dragonhide set", "Green d'hide body", "Green d'hide chaps", "Green d'hide vambraces"),
        new SetRecipe("Blue dragonhide set", "Blue d'hide body", "Blue d'hide chaps", "Blue d'hide vambraces"),
        new SetRecipe("Red dragonhide set", "Red d'hide body", "Red d'hide chaps", "Red d'hide vambraces"),
        new SetRecipe("Black dragonhide set", "Black d'hide body", "Black d'hide chaps", "Black d'hide vambraces"),
        new SetRecipe("Mystic set (blue)", "Mystic hat", "Mystic robe top", "Mystic robe bottom", "Mystic gloves", "Mystic boots"),
        new SetRecipe("Mystic set (light)", "Mystic hat (light)", "Mystic robe top (light)", "Mystic robe bottom (light)", "Mystic gloves (light)", "Mystic boots (light)"),
        new SetRecipe("Mystic set (dark)", "Mystic hat (dark)", "Mystic robe top (dark)", "Mystic robe bottom (dark)", "Mystic gloves (dark)", "Mystic boots (dark)"),
        new SetRecipe("Mystic set (dusk)", "Mystic hat (dusk)", "Mystic robe top (dusk)", "Mystic robe bottom (dusk)", "Mystic gloves (dusk)", "Mystic boots (dusk)")
    ));

    public enum ArbKind
    {
        POTION_DECANT,
        SET_UNPACK,
        SET_PACK
    }

    public static final class ArbOpportunity
    {
        public final ArbKind kind;
        public final String label;
        public final int primaryBuyItemId;
        public final String primaryBuyName;
        public final long primaryBuyPrice;
        public final long primaryBuyQty;
        public final long totalCapitalRequired;
        public final long totalExpectedProfit;
        public final long totalTaxGp;
        public final double netRoi;
        public final double scoreGpHr;
        public final int etaMin;
        public final double confidence;
        public final long referenceSellTarget;
        public final String reason;
        public final List<String> steps;

        public ArbOpportunity(
            ArbKind kind, String label, int primaryBuyItemId, String primaryBuyName,
            long primaryBuyPrice, long primaryBuyQty, long totalCapitalRequired,
            long totalExpectedProfit, long totalTaxGp, double netRoi, double scoreGpHr,
            int etaMin, double confidence, long referenceSellTarget, String reason, List<String> steps
        )
        {
            this.kind = kind;
            this.label = label;
            this.primaryBuyItemId = primaryBuyItemId;
            this.primaryBuyName = primaryBuyName;
            this.primaryBuyPrice = primaryBuyPrice;
            this.primaryBuyQty = primaryBuyQty;
            this.totalCapitalRequired = totalCapitalRequired;
            this.totalExpectedProfit = totalExpectedProfit;
            this.totalTaxGp = totalTaxGp;
            this.netRoi = netRoi;
            this.scoreGpHr = scoreGpHr;
            this.etaMin = etaMin;
            this.confidence = confidence;
            this.referenceSellTarget = referenceSellTarget;
            this.reason = reason;
            this.steps = steps;
        }
    }

    private static final class LegQuote
    {
        final ItemMapping mapping;
        final long buyPrice;
        final long sellPrice;
        final long lowVol1h;
        final long highVol1h;
        final long lowVol24h;
        final long highVol24h;
        final double ageMin;

        LegQuote(ItemMapping mapping, long buyPrice, long sellPrice,
                 long lowVol1h, long highVol1h, long lowVol24h, long highVol24h, double ageMin)
        {
            this.mapping = mapping;
            this.buyPrice = buyPrice;
            this.sellPrice = sellPrice;
            this.lowVol1h = lowVol1h;
            this.highVol1h = highVol1h;
            this.lowVol24h = lowVol24h;
            this.highVol24h = highVol24h;
            this.ageMin = ageMin;
        }

        long buyFlowPerHour()
        {
            return lowVol1h > 0L ? lowVol1h : Math.max(0L, lowVol24h / 24L);
        }

        long sellFlowPerHour()
        {
            return highVol1h > 0L ? highVol1h : Math.max(0L, highVol24h / 24L);
        }
    }

    private final Set<Integer> taxExempt;

    public ArbitrageEngine(Set<Integer> taxExempt)
    {
        this.taxExempt = taxExempt != null ? taxExempt : GeMaths.getTaxExemptIds();
    }

    public static boolean isDecantablePotionBaseName(String baseName)
    {
        if (baseName == null)
        {
            return false;
        }
        String lower = baseName.trim().toLowerCase(Locale.ROOT);
        if (lower.isEmpty())
        {
            return false;
        }
        for (String ex : POTION_EXCLUDE_KEYWORDS)
        {
            if (lower.contains(ex))
            {
                return false;
            }
        }
        for (String inc : POTION_INCLUDE_KEYWORDS)
        {
            if (lower.contains(inc))
            {
                return true;
            }
        }
        return false;
    }

    public AllocationResult allocate(
        PortfolioState req,
        WikiMarketClient wiki,
        BuyLimitTracker buyLimits,
        long nowSec,
        Set<Integer> playerBlocklist,
        Set<Integer> skippedItems,
        Map<Integer, Long> costBasisByItem,
        boolean dataStale,
        String staleReason,
        CrowdFeedbackTracker crowdTracker
    )
    {
        boolean members = req.members;
        boolean effectiveMembers = members && !req.f2pOnly;
        int totalSlots = members ? 8 : 3;
        long coins = req.coins;
        RiskProfile rp = req.riskProfile != null ? req.riskProfile : RiskProfile.BALANCED;
        boolean sellOnly = req.sellOnly;
        long minProfitGp = Math.max(0L, req.minPredictedProfitGp);
        int reservedSlots = Math.max(0, Math.min(totalSlots - 1, req.reservedSlots));
        int cashReservePct = Math.max(0, Math.min(90, req.cashReservePct));

        Set<Integer> blocked = new HashSet<>();
        if (playerBlocklist != null) blocked.addAll(playerBlocklist);
        blocked.add(AlphaV5Engine.EXCLUDED_BOND_ID);
        Set<Integer> skipped = skippedItems != null ? skippedItems : Collections.emptySet();
        Map<Integer, Long> costs = costBasisByItem != null ? costBasisByItem : Collections.emptyMap();

        Set<Integer> occupiedSlots = new HashSet<>();
        Set<Integer> activeItemIds = new HashSet<>();
        Set<Integer> openBuyingIds = new HashSet<>();
        Map<Integer, Long> openBuyingRemaining = new HashMap<>();
        List<OpenOffer> activeOffers = new ArrayList<>();
        if (req.offers != null)
        {
            for (OpenOffer o : req.offers)
            {
                if (o == null) continue;
                String st = o.state != null ? o.state.toUpperCase(Locale.ROOT) : "EMPTY";
                if (o.slot >= 0 && o.slot < totalSlots && !"EMPTY".equals(st) && o.itemId > 0)
                {
                    occupiedSlots.add(o.slot);
                    activeItemIds.add(o.itemId);
                    activeOffers.add(o);
                    if ("BUYING".equals(st))
                    {
                        openBuyingIds.add(o.itemId);
                        long rem = Math.max(0L, (long) o.total - o.filled);
                        if (rem > 0L)
                        {
                            openBuyingRemaining.merge(o.itemId, rem, Long::sum);
                        }
                    }
                }
            }
        }

        List<Integer> freeSlots = new ArrayList<>();
        for (int s = 0; s < totalSlots; s++)
        {
            if (!occupiedSlots.contains(s)) freeSlots.add(s);
        }

        List<Suggestion> suggestions = new ArrayList<>();
        Map<Integer, LatestPrice> latestMap = wiki != null ? wiki.getLatestPrices() : Collections.emptyMap();
        Map<Integer, ItemMapping> mappings = wiki != null ? wiki.getMappings() : Collections.emptyMap();

        // Build case-insensitive name index and resolved set metadata for smart held-item selling
        Map<String, ItemMapping> byLowerName = new HashMap<>(mappings.size() * 2 + 4);
        for (ItemMapping m : mappings.values())
        {
            if (m != null && m.name != null && m.id > 0)
            {
                byLowerName.put(m.name.trim().toLowerCase(Locale.ROOT), m);
            }
        }

        // Resolve all GE Item Sets up front with live net proceeds for boxed Set vs unpacked Pieces
        Map<Integer, List<ItemMapping>> resolvedSetComponents = new HashMap<>();
        Map<Integer, ItemMapping> setById = new HashMap<>();
        Map<Integer, Boolean> unpackBeatsPackBySetId = new HashMap<>();
        Map<Integer, Long> piecesNetRevBySetId = new HashMap<>();
        Map<Integer, Long> setNetRevBySetId = new HashMap<>();
        for (SetRecipe recipe : ITEM_SET_RECIPES)
        {
            ItemMapping setMap = byLowerName.get(recipe.setName.toLowerCase(Locale.ROOT));
            if (setMap == null) continue;
            List<ItemMapping> comps = new ArrayList<>(recipe.componentNames.size());
            boolean ok = true;
            for (String cname : recipe.componentNames)
            {
                ItemMapping cm = byLowerName.get(cname.toLowerCase(Locale.ROOT));
                if (cm == null)
                {
                    ok = false;
                    break;
                }
                comps.add(cm);
            }
            if (!ok || comps.isEmpty()) continue;
            resolvedSetComponents.put(setMap.id, comps);
            setById.put(setMap.id, setMap);

            LegQuote sq = wiki != null ? buildLegQuote(wiki, setMap, nowSec, 240.0) : null;
            if (sq != null)
            {
                long sNet = sq.sellPrice - GeMaths.geTax(sq.sellPrice, setMap.id, taxExempt);
                long pNet = 0L;
                boolean allCompQ = true;
                for (ItemMapping cm : comps)
                {
                    LegQuote cq = buildLegQuote(wiki, cm, nowSec, 240.0);
                    if (cq == null)
                    {
                        allCompQ = false;
                        break;
                    }
                    pNet += (cq.sellPrice - GeMaths.geTax(cq.sellPrice, cm.id, taxExempt));
                }
                if (allCompQ)
                {
                    setNetRevBySetId.put(setMap.id, sNet);
                    piecesNetRevBySetId.put(setMap.id, pNet);
                    unpackBeatsPackBySetId.put(setMap.id, pNet > sNet);
                }
            }
        }

        // 1. Manage open GE offers (patient arbitrage timers)
        for (OpenOffer o : activeOffers)
        {
            int slot = o.slot;
            int iid = o.itemId;
            String st = o.state.toUpperCase(Locale.ROOT);
            long remQty = Math.max(1L, o.total - o.filled);
            double elapsedMin = Math.max(0.0, (nowSec - o.updatedAt) / 60.0);
            LatestPrice lp = latestMap.get(iid);
            String name = wiki != null ? wiki.getItemName(iid) : ("Item #" + iid);
            long curLow = (lp != null && lp.low != null && lp.low > 0L) ? lp.low : o.price;
            long curHigh = (lp != null && lp.high != null && lp.high > 0L) ? lp.high : o.price;

            if ("BOUGHT".equals(st) && o.filled > 0)
            {
                long avgBuy = o.spent > 0L ? (o.spent / o.filled) : o.price;
                // If this BOUGHT item is a boxed GE Set where unpacking into pieces pays more than selling boxed,
                // tell the player to collect & unpack at GE Clerk instead of selling the set back for 0 profit!
                if (!sellOnly && Boolean.TRUE.equals(unpackBeatsPackBySetId.get(iid)) && resolvedSetComponents.containsKey(iid))
                {
                    suggestions.add(buildUnpackSuggestion(
                        wiki, setById.get(iid), resolvedSetComponents.get(iid), o.filled, avgBuy, nowSec
                    ));
                    continue;
                }
                // If this BOUGHT item is a raw (1)/(2)/(3) potion that profits from Bob Barter decanting to (4)
                ItemMapping boughtMap = mappings.get(iid);
                if (!sellOnly && boughtMap != null && isProfitableRawPotionToDecant(wiki, boughtMap, byLowerName, nowSec))
                {
                    Suggestion decantS = buildDecantSuggestion(wiki, boughtMap, byLowerName, o.filled, avgBuy, nowSec);
                    if (decantS != null)
                    {
                        suggestions.add(decantS);
                        continue;
                    }
                }
                // Skip individual sell prompt for a BOUGHT Pack piece if we're assembling a Pack set
                boolean isPackPiece = false;
                if (!sellOnly)
                {
                    for (Map.Entry<Integer, List<ItemMapping>> se : resolvedSetComponents.entrySet())
                    {
                        if (Boolean.TRUE.equals(unpackBeatsPackBySetId.get(se.getKey()))) continue;
                        for (ItemMapping cm : se.getValue())
                        {
                            if (cm.id == iid)
                            {
                                isPackPiece = true;
                                break;
                            }
                        }
                        if (isPackPiece) break;
                    }
                }
                if (isPackPiece)
                {
                    continue;
                }

                long beSell = AlphaV5Engine.breakEvenSell(avgBuy, iid, taxExempt);
                long targetSell = sellOnly ? Math.max(1L, curHigh - 1L) : Math.max(beSell, curHigh);
                long expP = GeMaths.netMargin(avgBuy, targetSell, iid, taxExempt) * o.filled;
                Suggestion s = new Suggestion();
                s.type = "sell";
                s.slot = slot;
                s.itemId = iid;
                s.itemName = name;
                s.price = targetSell;
                s.qty = o.filled;
                s.expectedProfit = expP;
                s.etaMin = 15;
                s.confidence = 0.82;
                s.reason = "Buy complete · sell @ " + NF.format(targetSell) + " gp";
                s.sellTarget = targetSell;
                s.tier = "Arb";
                suggestions.add(s);
            }
            else if ("BUYING".equals(st) && sellOnly)
            {
                Suggestion s = new Suggestion();
                s.type = o.filled > 0 ? "sell" : "cancel";
                s.slot = slot;
                s.itemId = iid;
                s.itemName = name;
                s.price = o.filled > 0 ? Math.max(1L, curHigh - 1L) : o.price;
                s.qty = o.filled > 0 ? o.filled : remQty;
                s.etaMin = 5;
                s.confidence = 0.90;
                s.reason = "Sell-only mode: abort open arb buy";
                s.tier = "Arb";
                suggestions.add(s);
            }
            else if ("BUYING".equals(st) && elapsedMin >= 10.0 && curLow > (long) (o.price * 1.005))
            {
                if (crowdTracker != null && o.filled == 0)
                {
                    crowdTracker.recordOutbid(iid, nowSec);
                }
                long newBuy = curLow + Math.max(1L, (curHigh - curLow) / 10L);
                if (newBuy < curHigh)
                {
                    Suggestion s = new Suggestion();
                    s.type = "reprice";
                    s.slot = slot;
                    s.itemId = iid;
                    s.itemName = name;
                    s.price = newBuy;
                    s.qty = remQty;
                    s.etaMin = 15;
                    s.confidence = 0.78;
                    s.reason = "Arb leg outbid · modify buy -> " + NF.format(newBuy) + " gp";
                    s.tier = "Arb";
                    suggestions.add(s);
                }
            }
            else if ("SELLING".equals(st) && elapsedMin >= 15.0)
            {
                Long knownCost = costs.get(iid);
                long marketAsk = Math.max(1L, curHigh - 1L);
                long floor = (knownCost != null && knownCost > 0L && !sellOnly)
                    ? AlphaV5Engine.breakEvenSell(knownCost, iid, taxExempt)
                    : 1L;
                long target = Math.max(floor, marketAsk);
                if (target <= o.price - Math.max(1L, (long) (o.price * 0.002)))
                {
                    Suggestion s = new Suggestion();
                    s.type = "reprice";
                    s.slot = slot;
                    s.itemId = iid;
                    s.itemName = name;
                    s.price = target;
                    s.qty = remQty;
                    s.etaMin = 15;
                    s.confidence = 0.80;
                    s.reason = "Arb sell stale · modify -> " + NF.format(target) + " gp";
                    s.tier = "Arb";
                    suggestions.add(s);
                }
            }
        }

        // 2. Gather held inventory (+ opt-in bank) items
        Map<Integer, Long> held = new LinkedHashMap<>();
        if (req.inventory != null)
        {
            for (Map.Entry<Integer, Integer> e : req.inventory.entrySet())
            {
                if (e.getKey() != 995 && e.getValue() != null && e.getValue() > 0)
                {
                    held.merge(e.getKey(), (long) e.getValue(), Long::sum);
                }
            }
        }
        if (req.bank != null)
        {
            for (Map.Entry<Integer, Integer> e : req.bank.entrySet())
            {
                if (e.getKey() != 995 && e.getValue() != null && e.getValue() > 0)
                {
                    held.merge(e.getKey(), (long) e.getValue(), Long::sum);
                }
            }
        }

        // Protect ONLY components of a set where PACK beats UNPACK (so unpacked pieces from an Unpack play
        // are NEVER blocked from selling!). Also emit a "Pack" instruction if all pieces of a Pack set are held.
        Set<Integer> packComponentsInProgress = new HashSet<>();
        if (!sellOnly)
        {
            for (Map.Entry<Integer, List<ItemMapping>> se : resolvedSetComponents.entrySet())
            {
                int setId = se.getKey();
                List<ItemMapping> comps = se.getValue();
                boolean unpackBetter = Boolean.TRUE.equals(unpackBeatsPackBySetId.get(setId));
                if (unpackBetter)
                {
                    // Unpack beats Pack: if player holds individual pieces, let Step 2 sell every piece immediately!
                    continue;
                }

                int buyingOtherPieces = 0;
                int heldPieces = 0;
                long minHeldAllPieces = Long.MAX_VALUE;
                for (ItemMapping cm : comps)
                {
                    if (openBuyingIds.contains(cm.id)) buyingOtherPieces++;
                    long hq = held.getOrDefault(cm.id, 0L);
                    if (hq > 0L) heldPieces++;
                    if (hq < minHeldAllPieces) minHeldAllPieces = hq;
                }

                if (minHeldAllPieces > 0L && minHeldAllPieces < Long.MAX_VALUE)
                {
                    // Player holds EVERY piece needed to box this Pack set right now!
                    long estCost = estimateBoxedSetCostBasis(comps, costs, latestMap, 0L);
                    long setNet = setNetRevBySetId.getOrDefault(setId, 0L);
                    long expP = estCost > 0L && setNet > 0L ? (setNet - estCost) * minHeldAllPieces : 0L;
                    ItemMapping setMap = setById.get(setId);
                    Suggestion packS = new Suggestion();
                    packS.type = "pack";
                    packS.slot = -1;
                    packS.itemId = setId;
                    packS.itemName = setMap != null ? setMap.name : ("Set #" + setId);
                    packS.price = setNet > 0L ? setNet : 0L;
                    packS.qty = minHeldAllPieces;
                    packS.expectedProfit = expP;
                    packS.etaMin = 2;
                    packS.confidence = 0.95;
                    packS.reason = "All " + comps.size() + " pieces ready · right-click GE Clerk -> Sets to pack, then sell";
                    packS.tier = "Pack";
                    for (ItemMapping cm : comps)
                    {
                        packS.passedFilters.add("[READY x" + held.getOrDefault(cm.id, 0L) + "] " + cm.name);
                    }
                    suggestions.add(packS);
                }

                if (buyingOtherPieces > 0 || heldPieces >= 2)
                {
                    for (ItemMapping cm : comps)
                    {
                        packComponentsInProgress.add(cm.id);
                    }
                }
            }
        }

        // Handle held items:
        // - Boxed Set where UNPACK beats PACK -> suggest "Unpack at GE Clerk" (with every piece's sell price!)
        // - Raw (1)/(2)/(3) potion where Decant beats selling raw -> suggest "Decant at Bob Barter"
        // - Everything else (boxed Pack set like Virtus, unpacked pieces like Oathplate helm/chest/legs,
        //   decanted (4) potions) -> suggest immediate SELL with exact live price!
        List<Map.Entry<Integer, Long>> heldSorted = new ArrayList<>(held.entrySet());
        heldSorted.sort((a, b) -> {
            boolean aSet = resolvedSetComponents.containsKey(a.getKey());
            boolean bSet = resolvedSetComponents.containsKey(b.getKey());
            if (aSet != bSet) return aSet ? -1 : 1;
            LatestPrice la = latestMap.get(a.getKey());
            LatestPrice lb = latestMap.get(b.getKey());
            long va = (la != null && la.high != null) ? la.high * a.getValue() : 0L;
            long vb = (lb != null && lb.high != null) ? lb.high * b.getValue() : 0L;
            return Long.compare(vb, va);
        });

        for (Map.Entry<Integer, Long> e : heldSorted)
        {
            int iid = e.getKey();
            long qty = e.getValue();
            if (blocked.contains(iid) || skipped.contains(iid)) continue;
            if (!sellOnly && openBuyingIds.contains(iid)) continue;
            if (!sellOnly && packComponentsInProgress.contains(iid)) continue;

            LatestPrice lp = latestMap.get(iid);
            if (lp == null || lp.high == null || lp.high <= 0L) continue;
            ItemMapping m = mappings.get(iid);
            if (!effectiveMembers && m != null && m.members) continue;

            // Boxed Set held in inventory where UNPACK pays more than selling boxed -> Unpack instruction!
            if (!sellOnly && resolvedSetComponents.containsKey(iid) && Boolean.TRUE.equals(unpackBeatsPackBySetId.get(iid)))
            {
                Long knownCost = costs.get(iid);
                long buyCost = (knownCost != null && knownCost > 0L) ? knownCost : (lp.low != null ? lp.low : lp.high);
                suggestions.add(buildUnpackSuggestion(
                    wiki, setById.get(iid), resolvedSetComponents.get(iid), qty, buyCost, nowSec
                ));
                activeItemIds.add(iid);
                continue;
            }

            // Raw (1)/(2)/(3) dose potions in inventory where Bob Barter decanting to (4) pays more -> Decant instruction!
            if (!sellOnly && m != null && m.name != null && isProfitableRawPotionToDecant(wiki, m, byLowerName, nowSec))
            {
                Long knownCost = costs.get(iid);
                long buyCost = (knownCost != null && knownCost > 0L) ? knownCost : (lp.low != null ? lp.low : lp.high);
                Suggestion decantS = buildDecantSuggestion(wiki, m, byLowerName, qty, buyCost, nowSec);
                if (decantS != null)
                {
                    suggestions.add(decantS);
                    activeItemIds.add(iid);
                }
                continue;
            }

            if (freeSlots.isEmpty()) continue;

            LegQuote sellQuote = (wiki != null && m != null) ? buildLegQuote(wiki, m, nowSec, 240.0) : null;
            long marketSell = sellQuote != null ? sellQuote.sellPrice : Math.max(1L, lp.high - 1L);

            Long costObj = costs.get(iid);
            long refCost;
            boolean isBoxedSet = resolvedSetComponents.containsKey(iid);
            if (costObj != null && costObj > 0L)
            {
                refCost = costObj;
            }
            else if (isBoxedSet)
            {
                refCost = estimateBoxedSetCostBasis(resolvedSetComponents.get(iid), costs, latestMap, lp.low != null ? lp.low : marketSell);
            }
            else
            {
                refCost = (lp.low != null && lp.low > 0L) ? lp.low : marketSell;
            }

            long sellP;
            if (sellOnly)
            {
                sellP = Math.max(1L, lp.high - 1L);
            }
            else if (costObj != null && costObj > 0L)
            {
                long beSell = AlphaV5Engine.breakEvenSell(costObj, iid, taxExempt);
                sellP = Math.max(beSell, marketSell);
            }
            else
            {
                sellP = marketSell;
            }

            long unitTax = GeMaths.geTax(sellP, iid, taxExempt);
            long expP = GeMaths.netMargin(refCost, sellP, iid, taxExempt) * qty;
            int slot = freeSlots.remove(0);
            String itemName = (m != null && m.name != null) ? m.name : ("Item #" + iid);

            Suggestion s = new Suggestion();
            s.type = "sell";
            s.slot = slot;
            s.itemId = iid;
            s.itemName = itemName;
            s.price = sellP;
            s.qty = qty;
            s.expectedProfit = expP;
            s.etaMin = isBoxedSet ? 25 : 15;
            s.confidence = 0.85;
            if (sellOnly)
            {
                s.reason = "Sell-only: liquidate held item";
            }
            else if (isBoxedSet)
            {
                s.reason = "Boxed GE Set ready · sell @ " + NF.format(sellP) + " gp (2% tax " + NF.format(unitTax * qty) + ")";
            }
            else
            {
                s.reason = "Sell held item · live Arb ask " + NF.format(sellP) + " gp";
            }
            s.sellTarget = sellP;
            s.tier = isBoxedSet ? "Pack" : "Arb";
            s.passedFilters.add("Suggested Sell: " + NF.format(sellP) + " gp x " + NF.format(qty));
            s.passedFilters.add("Est. 2% GE Tax: " + NF.format(unitTax * qty) + " gp");
            s.passedFilters.add("Est. Cost Basis: " + NF.format(refCost) + " gp/ea");
            suggestions.add(s);
            activeItemIds.add(iid);
        }

        // 3. Scan live Cross-Item Arbitrage opportunities
        int buySlotBudget = Math.max(0, freeSlots.size() - reservedSlots);
        long usableCash = (long) (coins * (1.0 - cashReservePct / 100.0));
        if (!dataStale && !sellOnly && buySlotBudget > 0 && usableCash >= 50_000L && wiki != null)
        {
            List<ArbOpportunity> opps = scanOpportunities(
                wiki, buyLimits, nowSec, effectiveMembers, rp, usableCash, minProfitGp,
                blocked, skipped, activeItemIds, held, openBuyingRemaining, crowdTracker
            );

            long remCash = usableCash;
            Set<Integer> suggestedBuyIds = new HashSet<>(activeItemIds);
            for (ArbOpportunity opp : opps)
            {
                if (buySlotBudget <= 0 || remCash < opp.primaryBuyPrice) break;
                if (suggestedBuyIds.contains(opp.primaryBuyItemId)) continue;
                if (opp.primaryBuyPrice * opp.primaryBuyQty > remCash)
                {
                    continue;
                }

                int slot = freeSlots.remove(0);
                buySlotBudget--;
                remCash = Math.max(0L, remCash - opp.primaryBuyPrice * opp.primaryBuyQty);
                suggestedBuyIds.add(opp.primaryBuyItemId);

                Suggestion s = new Suggestion();
                s.type = "buy";
                s.slot = slot;
                s.itemId = opp.primaryBuyItemId;
                s.itemName = opp.primaryBuyName;
                s.price = opp.primaryBuyPrice;
                s.qty = opp.primaryBuyQty;
                s.expectedProfit = opp.totalExpectedProfit;
                s.etaMin = opp.etaMin;
                s.confidence = Math.round(opp.confidence * 100.0) / 100.0;
                s.reason = opp.reason;
                s.sellTarget = opp.referenceSellTarget;
                s.tier = opp.kind == ArbKind.POTION_DECANT ? "Decant"
                    : (opp.kind == ArbKind.SET_UNPACK ? "Unpack" : "Pack");
                s.passedFilters.addAll(opp.steps);
                suggestions.add(s);
            }
        }

        AllocationResult res = new AllocationResult();
        res.suggestions = suggestions;
        res.dataStale = dataStale;
        res.staleReason = staleReason;
        res.generatedAt = nowSec;
        res.mlActive = false;
        res.engineLabel = TradingMode.ARBITRAGE.engineLabel;
        return res;
    }

    public List<ArbOpportunity> scanOpportunities(
        WikiMarketClient wiki,
        BuyLimitTracker buyLimits,
        long nowSec,
        boolean effectiveMembers,
        RiskProfile rp,
        long usableCash,
        long minProfitGp,
        Set<Integer> blocked,
        Set<Integer> skipped,
        Set<Integer> activeItemIds,
        Map<Integer, Long> heldItems,
        CrowdFeedbackTracker crowdTracker
    )
    {
        return scanOpportunities(
            wiki, buyLimits, nowSec, effectiveMembers, rp, usableCash, minProfitGp,
            blocked, skipped, activeItemIds, heldItems, Collections.emptyMap(), crowdTracker
        );
    }

    public List<ArbOpportunity> scanOpportunities(
        WikiMarketClient wiki,
        BuyLimitTracker buyLimits,
        long nowSec,
        boolean effectiveMembers,
        RiskProfile rp,
        long usableCash,
        long minProfitGp,
        Set<Integer> blocked,
        Set<Integer> skipped,
        Set<Integer> activeItemIds,
        Map<Integer, Long> heldItems,
        Map<Integer, Long> openBuyingRemaining,
        CrowdFeedbackTracker crowdTracker
    )
    {
        Map<Integer, ItemMapping> mappings = wiki.getMappings();
        Map<Integer, LatestPrice> latestMap = wiki.getLatestPrices();
        if (mappings == null || mappings.isEmpty() || latestMap == null || latestMap.isEmpty())
        {
            return Collections.emptyList();
        }

        double maxSlotPct = rp == RiskProfile.SAFE ? 0.25 : (rp == RiskProfile.AGGRESSIVE ? 0.45 : 0.35);
        long maxItemCash = Math.max(50_000L, (long) (usableCash * maxSlotPct));
        long effMinProfit = minProfitGp > 0L
            ? minProfitGp
            : Math.min(50_000L, Math.max(8_000L, (long) (usableCash * 0.0001)));
        double minRoi = rp == RiskProfile.SAFE ? 0.012 : 0.006;

        Map<Integer, Long> buyLimUsed = new HashMap<>();
        if (buyLimits != null)
        {
            for (GeMaths.BuyEvent ev : buyLimits.exportActiveEvents(nowSec))
            {
                if (ev != null && ev.itemId > 0 && ev.quantity > 0L)
                {
                    buyLimUsed.merge(ev.itemId, ev.quantity, Long::sum);
                }
            }
        }

        // Exact case-insensitive name index over /mapping
        Map<String, ItemMapping> byLowerName = new HashMap<>(mappings.size() * 2);
        for (ItemMapping m : mappings.values())
        {
            if (m != null && m.name != null && m.id > 0)
            {
                byLowerName.put(m.name.trim().toLowerCase(Locale.ROOT), m);
            }
        }

        List<ArbOpportunity> out = new ArrayList<>();

        // A. Bob Barter Potion Decanting (Members only)
        if (effectiveMembers)
        {
            scanPotionDecanting(
                wiki, mappings, nowSec, maxItemCash, effMinProfit, minRoi,
                buyLimUsed, blocked, skipped, activeItemIds, crowdTracker, out
            );
        }

        // B. GE Armour & Item Sets (Pack & Unpack, Members & F2P)
        scanItemSets(
            wiki, byLowerName, nowSec, effectiveMembers, maxItemCash, effMinProfit, minRoi,
            buyLimUsed, blocked, skipped, activeItemIds, heldItems, openBuyingRemaining, crowdTracker, out
        );

        out.sort((a, b) -> Double.compare(b.scoreGpHr, a.scoreGpHr));
        return out;
    }

    private void scanPotionDecanting(
        WikiMarketClient wiki,
        Map<Integer, ItemMapping> mappings,
        long nowSec,
        long maxItemCash,
        long effMinProfit,
        double minRoi,
        Map<Integer, Long> buyLimUsed,
        Set<Integer> blocked,
        Set<Integer> skipped,
        Set<Integer> activeItemIds,
        CrowdFeedbackTracker crowdTracker,
        List<ArbOpportunity> out
    )
    {
        // Group all valid decantable potions by base name -> dose (1..4) -> ItemMapping
        Map<String, Map<Integer, ItemMapping>> potionGroups = new HashMap<>();
        for (ItemMapping m : mappings.values())
        {
            if (m == null || m.name == null || m.id <= 0) continue;
            Matcher matcher = POTION_DOSE_PATTERN.matcher(m.name.trim());
            if (!matcher.matches()) continue;
            String base = matcher.group(1).trim();
            int dose = Integer.parseInt(matcher.group(2));
            if (!isDecantablePotionBaseName(base)) continue;
            potionGroups.computeIfAbsent(base, k -> new HashMap<>()).put(dose, m);
        }

        int[][] pairs = {{3, 4}, {2, 4}, {1, 4}, {4, 3}};
        for (Map.Entry<String, Map<Integer, ItemMapping>> entry : potionGroups.entrySet())
        {
            String base = entry.getKey();
            Map<Integer, ItemMapping> doses = entry.getValue();
            if (!doses.containsKey(4)) continue;

            for (int[] pair : pairs)
            {
                int dIn = pair[0];
                int dOut = pair[1];
                ItemMapping inMap = doses.get(dIn);
                ItemMapping outMap = doses.get(dOut);
                if (inMap == null || outMap == null) continue;
                if (blocked.contains(inMap.id) || blocked.contains(outMap.id)
                    || skipped.contains(inMap.id) || activeItemIds.contains(inMap.id))
                {
                    continue;
                }

                LegQuote inQ = buildLegQuote(wiki, inMap, nowSec, 90.0);
                LegQuote outQ = buildLegQuote(wiki, outMap, nowSec, 90.0);
                if (inQ == null || outQ == null) continue;

                long inFlow = inQ.buyFlowPerHour();
                long outFlow = outQ.sellFlowPerHour();
                if (inFlow < 25L || outFlow < 40L) continue;

                int g = gcd(dIn, dOut);
                long inPerBatch = dOut / g;
                long outPerBatch = dIn / g;

                long batchCost = inPerBatch * inQ.buyPrice;
                long unitOutTax = GeMaths.geTax(outQ.sellPrice, outMap.id, taxExempt);
                long batchNetRev = outPerBatch * (outQ.sellPrice - unitOutTax);
                long extraVials = Math.max(0L, outPerBatch - inPerBatch);
                long vialCost = extraVials * VIAL_BUFFER_GP;
                long batchProfit = batchNetRev - batchCost - vialCost;
                if (batchProfit <= 0L || batchCost <= 0L) continue;

                double roi = (double) batchProfit / (double) batchCost;
                if (roi < minRoi || roi > 0.25) continue;

                int buyLim = (inMap.buyLimit != null && inMap.buyLimit > 0) ? inMap.buyLimit : 2000;
                long remLim = Math.max(0L, buyLim - buyLimUsed.getOrDefault(inMap.id, 0L));
                long maxByLimit = remLim / inPerBatch;
                long maxByCash = maxItemCash / batchCost;
                long maxByInLiq = Math.max(1L, (long) (inFlow * 0.40)) / inPerBatch;
                long maxByOutLiq = Math.max(1L, (long) (outFlow * 0.40)) / outPerBatch;
                long batches = Math.min(Math.min(maxByLimit, maxByCash), Math.min(maxByInLiq, maxByOutLiq));
                if (batches <= 0L) continue;

                long inQty = batches * inPerBatch;
                long outQty = batches * outPerBatch;
                long totalCost = batches * batchCost;
                long totalProfit = batches * batchProfit;
                long totalTax = outQty * unitOutTax;
                if (totalProfit < effMinProfit) continue;

                double estBuyHr = Math.max(0.15, inQty / Math.max(10.0, inFlow * 0.55));
                double estSellHr = Math.max(0.10, outQty / Math.max(10.0, outFlow * 0.65));
                double cycleHr = Math.min(3.0, estBuyHr + estSellHr + 0.05);
                int etaMin = Math.max(8, (int) Math.round(cycleHr * 60.0));

                double crowdMult = crowdTracker != null ? crowdTracker.evMultiplier(inMap.id, nowSec) : 1.0;
                double freshnessConf = Math.max(0.65, 0.92 - 0.002 * Math.max(inQ.ageMin, outQ.ageMin));
                double scoreGpHr = (totalProfit / cycleHr) * freshnessConf * crowdMult;

                String reason = String.format(
                    Locale.US,
                    "Bob Barter decant (%d)->(%d) · %s -> %s (+%.1f%% net)",
                    dIn, dOut, NF.format(inQty), NF.format(outQty), roi * 100.0
                );

                List<String> steps = new ArrayList<>();
                steps.add("Mode: Bob Barter Potion Decanting (GE SW corner)");
                steps.add("1. Buy " + NF.format(inQty) + " x " + inMap.name + " @ " + NF.format(inQ.buyPrice) + " gp (" + NF.format(totalCost) + " gp)");
                steps.add("2. Decant noted potions at Bob Barter -> " + NF.format(outQty) + " x " + outMap.name);
                steps.add("3. Sell " + NF.format(outQty) + " x " + outMap.name + " @ " + NF.format(outQ.sellPrice) + " gp");
                steps.add("2% GE Tax: " + NF.format(totalTax) + " gp | Net Profit: +" + NF.format(totalProfit) + " gp (" + String.format(Locale.US, "%.2f%%", roi * 100.0) + ")");
                steps.add("Liquidity: " + NF.format(inFlow) + "/hr buy flow | " + NF.format(outFlow) + "/hr sell flow");
                if (crowdTracker != null)
                {
                    steps.add("Anti-Crowd: " + crowdTracker.statusSummary(inMap.id, nowSec));
                }

                out.add(new ArbOpportunity(
                    ArbKind.POTION_DECANT,
                    base + " (" + dIn + "->" + dOut + ")",
                    inMap.id, inMap.name, inQ.buyPrice, inQty, totalCost,
                    totalProfit, totalTax, roi, scoreGpHr, etaMin, freshnessConf,
                    outQ.sellPrice, reason, steps
                ));
            }
        }
    }

    private void scanItemSets(
        WikiMarketClient wiki,
        Map<String, ItemMapping> byLowerName,
        long nowSec,
        boolean effectiveMembers,
        long maxItemCash,
        long effMinProfit,
        double minRoi,
        Map<Integer, Long> buyLimUsed,
        Set<Integer> blocked,
        Set<Integer> skipped,
        Set<Integer> activeItemIds,
        Map<Integer, Long> heldItems,
        Map<Integer, Long> openBuyingRemaining,
        CrowdFeedbackTracker crowdTracker,
        List<ArbOpportunity> out
    )
    {
        for (SetRecipe recipe : ITEM_SET_RECIPES)
        {
            ItemMapping setMap = byLowerName.get(recipe.setName.toLowerCase(Locale.ROOT));
            if (setMap == null) continue;
            if (!effectiveMembers && setMap.members) continue;
            if (blocked.contains(setMap.id) || skipped.contains(setMap.id)) continue;

            List<ItemMapping> comps = new ArrayList<>(recipe.componentNames.size());
            boolean allResolved = true;
            for (String cname : recipe.componentNames)
            {
                ItemMapping cm = byLowerName.get(cname.toLowerCase(Locale.ROOT));
                if (cm == null || (!effectiveMembers && cm.members) || blocked.contains(cm.id))
                {
                    allResolved = false;
                    break;
                }
                comps.add(cm);
            }
            if (!allResolved || comps.isEmpty()) continue;

            LegQuote setQ = buildLegQuote(wiki, setMap, nowSec, 120.0);
            if (setQ == null) continue;

            List<LegQuote> compQs = new ArrayList<>(comps.size());
            boolean quotesOk = true;
            for (ItemMapping cm : comps)
            {
                LegQuote cq = buildLegQuote(wiki, cm, nowSec, 120.0);
                if (cq == null)
                {
                    quotesOk = false;
                    break;
                }
                compQs.add(cq);
            }
            if (!quotesOk) continue;

            // Direction 1: UNPACK (Buy boxed Set -> Unpack at GE clerk -> Sell individual pieces)
            if (!activeItemIds.contains(setMap.id))
            {
                evaluateSetUnpack(
                    setMap, setQ, compQs, nowSec, maxItemCash, effMinProfit, minRoi,
                    buyLimUsed, crowdTracker, out
                );
            }

            // Direction 2: PACK (Buy individual pieces -> Box at GE clerk -> Sell boxed Set)
            evaluateSetPack(
                setMap, setQ, compQs, nowSec, maxItemCash, effMinProfit, minRoi,
                buyLimUsed, skipped, activeItemIds, heldItems, openBuyingRemaining, crowdTracker, out
            );
        }
    }

    private void evaluateSetUnpack(
        ItemMapping setMap,
        LegQuote setQ,
        List<LegQuote> compQs,
        long nowSec,
        long maxItemCash,
        long effMinProfit,
        double minRoi,
        Map<Integer, Long> buyLimUsed,
        CrowdFeedbackTracker crowdTracker,
        List<ArbOpportunity> out
    )
    {
        long setBuyFlow = setQ.buyFlowPerHour();
        long minCompSellFlow = Long.MAX_VALUE;
        long piecesNetProceeds = 0L;
        long piecesTax = 0L;
        double maxAge = setQ.ageMin;

        for (LegQuote cq : compQs)
        {
            long f = cq.sellFlowPerHour();
            if (f < minCompSellFlow) minCompSellFlow = f;
            long tax = GeMaths.geTax(cq.sellPrice, cq.mapping.id, taxExempt);
            piecesTax += tax;
            piecesNetProceeds += (cq.sellPrice - tax);
            maxAge = Math.max(maxAge, cq.ageMin);
        }

        if (setBuyFlow < 1L || minCompSellFlow < 2L) return;
        long unitCost = setQ.buyPrice;
        long unitProfit = piecesNetProceeds - unitCost;
        if (unitProfit <= 0L || unitCost <= 0L) return;

        double roi = (double) unitProfit / (double) unitCost;
        if (roi < minRoi || roi > 0.20) return;

        int setLim = (setMap.buyLimit != null && setMap.buyLimit > 0) ? setMap.buyLimit : 8;
        long remLim = Math.max(0L, setLim - buyLimUsed.getOrDefault(setMap.id, 0L));
        long maxByCash = maxItemCash / unitCost;
        long maxByLiq = Math.max(1L, Math.min(setBuyFlow, minCompSellFlow) / 2L);
        long qty = Math.min(Math.min(remLim, maxByCash), maxByLiq);
        if (unitCost >= 20_000_000L)
        {
            qty = Math.min(qty, 2L);
        }
        if (qty <= 0L) return;

        long totalCost = unitCost * qty;
        long totalProfit = unitProfit * qty;
        long totalTax = piecesTax * qty;
        if (totalProfit < effMinProfit) return;

        double buyHr = Math.max(0.25, qty / Math.max(0.5, setBuyFlow * 0.45));
        double sellHr = Math.max(0.20, qty / Math.max(0.5, minCompSellFlow * 0.55));
        double cycleHr = Math.min(4.0, buyHr + sellHr + 0.05);
        int etaMin = Math.max(12, (int) Math.round(cycleHr * 60.0));

        double crowdMult = crowdTracker != null ? crowdTracker.evMultiplier(setMap.id, nowSec) : 1.0;
        double conf = Math.max(0.65, 0.90 - 0.0018 * maxAge);
        double scoreGpHr = (totalProfit / cycleHr) * conf * crowdMult;

        String reason = String.format(
            Locale.US,
            "GE Set UNPACK -> sell %d pieces (+%s/set, +%.1f%% net)",
            compQs.size(), GeCopilotPanel.formatCompactGp(unitProfit), roi * 100.0
        );

        List<String> steps = new ArrayList<>();
        steps.add("Mode: GE Item Set Unpack (right-click GE clerk -> Sets)");
        steps.add("1. Buy " + qty + " x " + setMap.name + " @ " + NF.format(unitCost) + " gp");
        steps.add("2. Unpack at GE Clerk into " + compQs.size() + " pieces:");
        for (LegQuote cq : compQs)
        {
            long tx = GeMaths.geTax(cq.sellPrice, cq.mapping.id, taxExempt);
            steps.add("   Sell " + cq.mapping.name + " @ " + NF.format(cq.sellPrice) + " gp (tax " + NF.format(tx) + ")");
        }
        steps.add("Total 2% Tax: " + NF.format(totalTax) + " gp | Net Profit: +" + NF.format(totalProfit) + " gp (" + String.format(Locale.US, "%.2f%%", roi * 100.0) + ")");
        steps.add("Liquidity: Set " + setBuyFlow + "/hr | Slowest piece " + minCompSellFlow + "/hr");
        if (crowdTracker != null)
        {
            steps.add("Anti-Crowd: " + crowdTracker.statusSummary(setMap.id, nowSec));
        }

        out.add(new ArbOpportunity(
            ArbKind.SET_UNPACK,
            "Unpack " + setMap.name,
            setMap.id, setMap.name, unitCost, qty, totalCost,
            totalProfit, totalTax, roi, scoreGpHr, etaMin, conf,
            piecesNetProceeds, reason, steps
        ));
    }

    private void evaluateSetPack(
        ItemMapping setMap,
        LegQuote setQ,
        List<LegQuote> compQs,
        long nowSec,
        long maxItemCash,
        long effMinProfit,
        double minRoi,
        Map<Integer, Long> buyLimUsed,
        Set<Integer> skipped,
        Set<Integer> activeItemIds,
        Map<Integer, Long> heldItems,
        Map<Integer, Long> openBuyingRemaining,
        CrowdFeedbackTracker crowdTracker,
        List<ArbOpportunity> out
    )
    {
        long setSellFlow = setQ.sellFlowPerHour();
        if (setSellFlow < 1L) return;

        long totalCompCost = 0L;
        long minCompBuyFlow = Long.MAX_VALUE;
        long maxByLim = Long.MAX_VALUE;
        double maxAge = setQ.ageMin;

        // Track exact in-progress piece counts: held in inventory + remaining units in open BUYING offers
        Map<Integer, Long> haveOrIncomingById = new HashMap<>(compQs.size() * 2);
        long inProgressTargetSets = 0L;
        int ownedCount = 0;

        for (LegQuote cq : compQs)
        {
            totalCompCost += cq.buyPrice;
            long f = cq.buyFlowPerHour();
            if (f < minCompBuyFlow) minCompBuyFlow = f;
            maxAge = Math.max(maxAge, cq.ageMin);

            int cLim = (cq.mapping.buyLimit != null && cq.mapping.buyLimit > 0) ? cq.mapping.buyLimit : 8;
            long rem = Math.max(0L, cLim - buyLimUsed.getOrDefault(cq.mapping.id, 0L));
            if (rem < maxByLim) maxByLim = rem;

            long heldQty = heldItems != null ? heldItems.getOrDefault(cq.mapping.id, 0L) : 0L;
            long buyingRem = openBuyingRemaining != null ? openBuyingRemaining.getOrDefault(cq.mapping.id, 0L) : 0L;
            long haveOrIncoming = heldQty + buyingRem;
            haveOrIncomingById.put(cq.mapping.id, haveOrIncoming);
            if (haveOrIncoming > inProgressTargetSets)
            {
                inProgressTargetSets = haveOrIncoming;
            }
            if (haveOrIncoming > 0L || activeItemIds.contains(cq.mapping.id))
            {
                ownedCount++;
            }
        }

        // Pick the first component still short of the target set count (never duplicate an active open offer)
        LegQuote firstMissing = null;
        long neededForMissing = 0L;
        for (LegQuote cq : compQs)
        {
            if (activeItemIds.contains(cq.mapping.id) || skipped.contains(cq.mapping.id))
            {
                continue;
            }
            long have = haveOrIncomingById.getOrDefault(cq.mapping.id, 0L);
            if (inProgressTargetSets > 0L)
            {
                if (have < inProgressTargetSets)
                {
                    firstMissing = cq;
                    neededForMissing = inProgressTargetSets - have;
                    break;
                }
            }
            else if (have == 0L)
            {
                firstMissing = cq;
                break;
            }
        }

        if (firstMissing == null || minCompBuyFlow < 2L || totalCompCost <= 0L) return;

        long setTax = GeMaths.geTax(setQ.sellPrice, setMap.id, taxExempt);
        long setNetRev = setQ.sellPrice - setTax;
        long unitProfit = setNetRev - totalCompCost;
        if (unitProfit <= 0L) return;

        double roi = (double) unitProfit / (double) totalCompCost;
        boolean finishingInProgress = inProgressTargetSets > 0L && neededForMissing > 0L;
        if (!finishingInProgress && (roi < minRoi || roi > 0.20)) return;
        if (finishingInProgress && roi > 0.25) return;

        long qty;
        if (finishingInProgress)
        {
            int missingLim = (firstMissing.mapping.buyLimit != null && firstMissing.mapping.buyLimit > 0)
                ? firstMissing.mapping.buyLimit : 8;
            long missingRemLim = Math.max(0L, missingLim - buyLimUsed.getOrDefault(firstMissing.mapping.id, 0L));
            long maxByMissingCash = maxItemCash / Math.max(1L, firstMissing.buyPrice);
            qty = Math.min(neededForMissing, Math.min(missingRemLim, maxByMissingCash));
        }
        else
        {
            long maxByCash = maxItemCash / totalCompCost;
            long maxByLiq = Math.max(1L, Math.min(setSellFlow, minCompBuyFlow) / 2L);
            qty = Math.min(Math.min(maxByLim, maxByCash), maxByLiq);
            if (totalCompCost >= 20_000_000L)
            {
                qty = Math.min(qty, 2L);
            }
        }
        if (qty <= 0L) return;

        long totalCost = totalCompCost * qty;
        long totalProfit = unitProfit * qty;
        long totalTax = setTax * qty;
        if (!finishingInProgress && totalProfit < effMinProfit) return;

        double buyHr = Math.max(0.25, qty / Math.max(0.5, minCompBuyFlow * 0.50));
        double sellHr = Math.max(0.25, qty / Math.max(0.5, setSellFlow * 0.45));
        double cycleHr = Math.min(4.5, buyHr + sellHr + 0.08);
        int etaMin = Math.max(15, (int) Math.round(cycleHr * 60.0));

        double crowdMult = crowdTracker != null ? crowdTracker.evMultiplier(firstMissing.mapping.id, nowSec) : 1.0;
        double conf = Math.max(0.62, 0.88 - 0.0018 * maxAge);
        // Strongly prioritize finishing a set the player has already started buying
        double finishBoost = finishingInProgress ? 2.50 : 1.0;
        double scoreGpHr = (totalProfit / cycleHr) * conf * crowdMult * finishBoost;

        String reason = String.format(
            Locale.US,
            "GE Set PACK (%d/%d) -> box %s (+%s/set, +%.1f%% net)",
            Math.min(compQs.size(), ownedCount + 1), compQs.size(), setMap.name,
            GeCopilotPanel.formatCompactGp(unitProfit), roi * 100.0
        );

        List<String> steps = new ArrayList<>();
        steps.add("Mode: GE Item Set Pack -> " + setMap.name + (finishingInProgress ? " (finishing " + qty + " in-progress set)" : ""));
        steps.add("1. Buy all " + compQs.size() + " pieces (x" + qty + " each, total " + NF.format(totalCost) + " gp):");
        for (LegQuote cq : compQs)
        {
            long have = haveOrIncomingById.getOrDefault(cq.mapping.id, 0L);
            boolean ok = have >= qty || activeItemIds.contains(cq.mapping.id);
            steps.add((ok ? "   [OK x" + have + "] " : "   [BUY x" + qty + "] ") + cq.mapping.name + " @ " + NF.format(cq.buyPrice) + " gp");
        }
        steps.add("2. Box into " + setMap.name + " at GE Clerk (Sets)");
        steps.add("3. Sell " + qty + " x " + setMap.name + " @ " + NF.format(setQ.sellPrice) + " gp (2% tax " + NF.format(totalTax) + " gp)");
        steps.add("Net Profit: +" + NF.format(totalProfit) + " gp (" + String.format(Locale.US, "%.2f%%", roi * 100.0) + ")");
        steps.add("Liquidity: Pieces " + minCompBuyFlow + "/hr | Set sell " + setSellFlow + "/hr");

        out.add(new ArbOpportunity(
            ArbKind.SET_PACK,
            "Pack " + setMap.name,
            firstMissing.mapping.id, firstMissing.mapping.name, firstMissing.buyPrice, qty,
            firstMissing.buyPrice * qty,
            totalProfit, totalTax, roi, scoreGpHr, etaMin, conf,
            setQ.sellPrice, reason, steps
        ));
    }

    private long estimateBoxedSetCostBasis(
        List<ItemMapping> comps,
        Map<Integer, Long> knownCosts,
        Map<Integer, LatestPrice> latestMap,
        long fallback
    )
    {
        if (comps == null || comps.isEmpty())
        {
            return fallback;
        }
        long sum = 0L;
        for (ItemMapping cm : comps)
        {
            Long c = knownCosts.get(cm.id);
            if (c != null && c > 0L)
            {
                sum += c;
                continue;
            }
            LatestPrice lp = latestMap.get(cm.id);
            if (lp != null && lp.low != null && lp.low > 0L)
            {
                sum += lp.low;
            }
            else if (lp != null && lp.high != null && lp.high > 0L)
            {
                sum += lp.high;
            }
            else
            {
                return fallback;
            }
        }
        return sum > 0L ? sum : fallback;
    }

    private boolean isProfitableRawPotionToDecant(
        WikiMarketClient wiki,
        ItemMapping heldItem,
        Map<String, ItemMapping> byLowerName,
        long nowSec
    )
    {
        if (wiki == null || heldItem == null || heldItem.name == null)
        {
            return false;
        }
        Matcher matcher = POTION_DOSE_PATTERN.matcher(heldItem.name.trim());
        if (!matcher.matches())
        {
            return false;
        }
        String base = matcher.group(1).trim();
        int dose = Integer.parseInt(matcher.group(2));
        if (dose >= 4 || !isDecantablePotionBaseName(base))
        {
            return false;
        }
        ItemMapping fourDose = byLowerName.get((base + "(4)").toLowerCase(Locale.ROOT));
        if (fourDose == null)
        {
            return false;
        }
        LegQuote inQ = buildLegQuote(wiki, heldItem, nowSec, 120.0);
        LegQuote outQ = buildLegQuote(wiki, fourDose, nowSec, 120.0);
        if (inQ == null || outQ == null)
        {
            return false;
        }
        int g = gcd(dose, 4);
        long inPerBatch = 4L / g;
        long outPerBatch = dose / g;
        long sellRawRev = inPerBatch * (inQ.sellPrice - GeMaths.geTax(inQ.sellPrice, heldItem.id, taxExempt));
        long decantRev = outPerBatch * (outQ.sellPrice - GeMaths.geTax(outQ.sellPrice, fourDose.id, taxExempt));
        return decantRev > sellRawRev;
    }

    private Suggestion buildUnpackSuggestion(
        WikiMarketClient wiki,
        ItemMapping setMap,
        List<ItemMapping> comps,
        long qty,
        long buyCostPerSet,
        long nowSec
    )
    {
        long piecesNet = 0L;
        long totalTax = 0L;
        List<String> lines = new ArrayList<>();
        lines.add("1. Collect & right-click GE Clerk -> Sets -> Unpack " + qty + " x " + (setMap != null ? setMap.name : "Set"));
        lines.add("2. Sell unpacked pieces (GE Copilot will auto-price each once unpacked):");
        for (ItemMapping cm : comps)
        {
            LegQuote cq = wiki != null ? buildLegQuote(wiki, cm, nowSec, 240.0) : null;
            LatestPrice clp = wiki != null ? wiki.getLatestPrices().get(cm.id) : null;
            long sp = cq != null ? cq.sellPrice : (clp != null && clp.high != null ? Math.max(1L, clp.high - 1L) : 0L);
            long tx = sp > 0L ? GeMaths.geTax(sp, cm.id, taxExempt) : 0L;
            piecesNet += Math.max(0L, sp - tx);
            totalTax += tx;
            lines.add("   Sell " + qty + " x " + cm.name + " @ " + NF.format(sp) + " gp (2% tax " + NF.format(tx * qty) + ")");
        }
        long expP = (piecesNet - buyCostPerSet) * qty;
        lines.add("Pieces net total: " + NF.format(piecesNet * qty) + " gp | Est. profit: " + (expP >= 0L ? "+" : "") + NF.format(expP) + " gp");

        Suggestion s = new Suggestion();
        s.type = "unpack";
        s.slot = -1;
        s.itemId = setMap != null ? setMap.id : 0;
        s.itemName = setMap != null ? setMap.name : "Item set";
        s.price = piecesNet;
        s.qty = qty;
        s.expectedProfit = expP;
        s.etaMin = 2;
        s.confidence = 0.95;
        s.reason = "Unpack at GE Clerk -> sell " + comps.size() + " pieces individually (tap Why for prices)";
        s.sellTarget = piecesNet;
        s.tier = "Unpack";
        s.passedFilters.addAll(lines);
        return s;
    }

    private Suggestion buildDecantSuggestion(
        WikiMarketClient wiki,
        ItemMapping heldItem,
        Map<String, ItemMapping> byLowerName,
        long qty,
        long buyCostPerPot,
        long nowSec
    )
    {
        Matcher matcher = POTION_DOSE_PATTERN.matcher(heldItem.name.trim());
        if (!matcher.matches()) return null;
        String base = matcher.group(1).trim();
        int dose = Integer.parseInt(matcher.group(2));
        ItemMapping fourDose = byLowerName.get((base + "(4)").toLowerCase(Locale.ROOT));
        if (fourDose == null) return null;

        LegQuote outQ = buildLegQuote(wiki, fourDose, nowSec, 240.0);
        if (outQ == null) return null;

        long outQty = (qty * (long) dose) / 4L;
        if (outQty <= 0L) return null;
        long outTax = GeMaths.geTax(outQ.sellPrice, fourDose.id, taxExempt);
        long netRev = outQty * (outQ.sellPrice - outTax);
        long expP = netRev - (qty * buyCostPerPot);

        Suggestion s = new Suggestion();
        s.type = "decant";
        s.slot = -1;
        s.itemId = heldItem.id;
        s.itemName = heldItem.name;
        s.price = outQ.sellPrice;
        s.qty = qty;
        s.expectedProfit = expP;
        s.etaMin = 2;
        s.confidence = 0.95;
        s.reason = "Decant at Bob Barter (GE SW) -> " + NF.format(outQty) + " x " + fourDose.name + " @ " + NF.format(outQ.sellPrice) + " gp";
        s.sellTarget = outQ.sellPrice;
        s.tier = "Decant";
        s.passedFilters.add("1. Take noted " + NF.format(qty) + " x " + heldItem.name + " to Bob Barter (GE SW)");
        s.passedFilters.add("2. Decant into " + NF.format(outQty) + " x " + fourDose.name);
        s.passedFilters.add("3. Sell " + NF.format(outQty) + " x " + fourDose.name + " @ " + NF.format(outQ.sellPrice) + " gp (2% tax " + NF.format(outTax * outQty) + ")");
        return s;
    }

    private LegQuote buildLegQuote(WikiMarketClient wiki, ItemMapping mapping, long nowSec, double maxAgeMin)
    {
        LatestPrice lp = wiki.getLatestPrices().get(mapping.id);
        if (lp == null || lp.low == null || lp.high == null || lp.low <= 0L || lp.high <= 0L)
        {
            return null;
        }
        long loT = lp.lowTime != null ? lp.lowTime : nowSec;
        long hiT = lp.highTime != null ? lp.highTime : nowSec;
        double ageMin = Math.max(0.0, (nowSec - Math.min(loT, hiT)) / 60.0);
        if (ageMin > maxAgeMin)
        {
            return null;
        }

        // Gather 1h and 24h volume + smooth low/high reference prices to guard against single-print spikes
        long loVol1h = 0L, hiVol1h = 0L, loVol24h = 0L, hiVol24h = 0L;
        double sumLo5 = 0.0, sumHi5 = 0.0;
        long cntLo5 = 0L, cntHi5 = 0L;

        Map<Long, PriceBucket> b5 = wiki.getBuckets5m().get(mapping.id);
        long cut1h = nowSec - 3600L;
        if (b5 != null)
        {
            for (PriceBucket pb : b5.values())
            {
                if (pb == null || pb.timestamp < cut1h) continue;
                loVol1h += pb.lowPriceVolume;
                hiVol1h += pb.highPriceVolume;
                if (pb.avgLowPrice != null && pb.avgLowPrice > 0.0 && pb.lowPriceVolume > 0L)
                {
                    sumLo5 += pb.avgLowPrice * pb.lowPriceVolume;
                    cntLo5 += pb.lowPriceVolume;
                }
                if (pb.avgHighPrice != null && pb.avgHighPrice > 0.0 && pb.highPriceVolume > 0L)
                {
                    sumHi5 += pb.avgHighPrice * pb.highPriceVolume;
                    cntHi5 += pb.highPriceVolume;
                }
            }
        }

        Map<Long, PriceBucket> b1 = wiki.getBuckets1h().get(mapping.id);
        long cut24h = nowSec - 86400L;
        if (b1 != null)
        {
            for (PriceBucket pb : b1.values())
            {
                if (pb == null || pb.timestamp < cut24h) continue;
                loVol24h += pb.lowPriceVolume;
                hiVol24h += pb.highPriceVolume;
            }
        }

        long rawLo = lp.low;
        long rawHi = lp.high;
        if (rawHi < rawLo)
        {
            // Inverted latest prints: swap to conservative bounds
            long tmp = rawLo;
            rawLo = rawHi;
            rawHi = tmp;
        }

        // Conservative, fillable execution prices:
        // - Buy slightly above low (or blended with 1h VWAP low if latest low was a lowball print)
        // - Sell slightly below high (or blended with 1h VWAP high if latest high was a spike)
        double vwapLo = cntLo5 > 0L ? (sumLo5 / cntLo5) : (double) rawLo;
        double vwapHi = cntHi5 > 0L ? (sumHi5 / cntHi5) : (double) rawHi;

        long refLo = Math.max(rawLo, Math.round(0.55 * rawLo + 0.45 * vwapLo));
        long refHi = Math.min(rawHi, Math.round(0.55 * rawHi + 0.45 * vwapHi));
        long spread = Math.max(0L, rawHi - rawLo);
        long buyP = Math.min(rawHi, refLo + Math.max(1L, Math.round(spread * 0.12)));
        long sellP = Math.max(rawLo, refHi - Math.max(1L, Math.round(spread * 0.12)));
        if (buyP <= 0L || sellP <= 0L)
        {
            return null;
        }

        return new LegQuote(mapping, buyP, sellP, loVol1h, hiVol1h, loVol24h, hiVol24h, ageMin);
    }

    private static int gcd(int a, int b)
    {
        a = Math.abs(a);
        b = Math.abs(b);
        while (b != 0)
        {
            int t = a % b;
            a = b;
            b = t;
        }
        return Math.max(1, a);
    }
}
