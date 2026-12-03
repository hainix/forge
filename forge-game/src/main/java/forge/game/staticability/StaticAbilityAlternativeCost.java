package forge.game.staticability;

import java.util.List;
import java.util.Set;

import com.google.common.collect.Lists;

import forge.card.mana.ManaCostParser;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.player.Player;
import forge.game.spellability.OptionalCost;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

public class StaticAbilityAlternativeCost {

    // moxgate 0077: see StaticModeIndex.
    private static final StaticModeIndex.Spec SOURCES =
            new StaticModeIndex.Spec(ZoneType.STATIC_ABILITIES_SOURCE_ZONES, StaticAbilityMode.AlternativeCost);

    public static List<SpellAbility> alternativeCosts(final SpellAbility sa, final Card source, final Player pl) {
        List<SpellAbility> result = Lists.newArrayList();
        // add source first in case it's LKI (alternate host)
        for (final Card ca : StaticModeIndex.sourcesFirst(source.getGame(), SOURCES, source)) {
            for (final StaticAbility stAb : ca.getStaticAbilities()) {
                if (!stAb.checkMode(StaticAbilityMode.AlternativeCost)) {
                    continue;
                }

                // moxgate 0077: the caster controls a spell while it is cast (CR 601.2a, 109.5), so a card's own
                // alternative cost reads "you" and its condition from the caster's seat, not from the owner a card
                // in exile or a hand still reports (Tinybones casting an opponent's Deadly Rollick).
                final boolean castBySomeoneElse = sa.isSpell() && source.equals(stAb.getHostCard()) && !pl.equals(source.getController());
                // The stamp is FIXED, not game.getNextTimestamp(): a probe is not a game event, and a burned timestamp
                // moves the offer sweep's cache key every window (OfferSweepCache.version), so nothing ever settles.
                // Long.MAX_VALUE outranks every real controller stamp (Card.getController takes the highest temp key),
                // and any entry it displaces (an outer probe for another seat) is put back below.
                final long casterStamp = Long.MAX_VALUE;
                final Player displaced = castBySomeoneElse ? source.getTempControllers().get(casterStamp) : null;
                if (castBySomeoneElse) {
                    source.addTempController(pl, casterStamp);
                }
                try {
                    // apply() is cheap, checkConditions() may scan the battlefield
                    if (!apply(stAb, sa, source, pl)) {
                        continue;
                    }

                    if (!stAb.checkConditions()) {
                        continue;
                    }
                } finally {
                    if (castBySomeoneElse) {
                        source.removeTempController(casterStamp);
                        if (displaced != null) {
                            source.addTempController(displaced, casterStamp);
                        }
                    }
                }

                String costTemplate = stAb.getParam("Cost");
                costTemplate = costTemplate.replace("ConvertedManaCost", Integer.toString(source.getCMC()));

                Cost cost = new Cost(costTemplate, sa.isAbility());
                // set the cost to this directly to bypass non mana cost
                final SpellAbility newSA = sa.isAbility() ? sa.copyWithDefinedCost(cost) : sa.copyWithManaCostReplaced(pl, cost);
                newSA.setActivatingPlayer(pl);
                newSA.setBasicSpell(false);

                if (stAb.hasParam("XAlternative")) {
                    newSA.putParam("XAlternative", stAb.getParam("XAlternative"));
                }

                if (stAb.hasParam("Announce")) {
                    newSA.putParam("Announce", stAb.getParam("Announce"));
                }

                if (stAb.hasParam("ManaRestriction")) {
                    newSA.putParam("ManaRestriction", stAb.getParam("ManaRestriction"));
                }

                if (!stAb.getHostCard().isImmutable()) {
                    Set<ZoneType> zones = stAb.getActiveZone();
                    if (zones != null && zones.size() == 1) {
                        newSA.getRestrictions().setZone(zones.stream().findFirst().get());
                    }
                }

                if (stAb.hasParam("StackDescription")) {
                    newSA.putParam("StackDescription", stAb.getParam("StackDescription"));
                }

                // makes new SpellDescription
                final StringBuilder sb = new StringBuilder();

                // CostDesc only for ManaCost?
                if (sa.isAbility()) {
                    newSA.putParam("CostDesc", stAb.hasParam("CostDesc") ? ManaCostParser.parse(stAb.getParam("CostDesc")) : cost.toSimpleString());
                    sb.append(newSA.getCostDescription());
                }

                // skip reminder text for now, Keywords might be too complicated
                //sb.append("(").append(newKi.getReminderText()).append(")");
                if (sa.isSpell()) {
                    sb.append(sa.getDescription());
                    // moxgate 0077: a cast that pays an alternative cost IS an alternative-cost cast whichever
                    // card grants it (Rooftop Storm's "pay {0} rather than ..." for Zombies, Fist of Suns, Jodah):
                    // stock tagged AltCost only when the static sits on the cast card itself, so everything that
                    // asks "was the alternative cost paid" (AltCost conditions, Count$AltCost, the stack view)
                    // and the host's mode label read false for the cross-card grant.
                    newSA.addOptionalCost(OptionalCost.AltCost);
                    if (source.equals(stAb.getHostCard())) {
                        sb.append(" ("+ stAb.getParam("Description") +") ");
                    } else {
                        sb.append(" (by paying " + cost.toSimpleString() + " instead of its mana cost)");
                    }
                }
                newSA.setDescription(sb.toString());

                // Support for custom cards alternative costs targeting
                if (stAb.hasParam("Named")) {
                    newSA.setName(stAb.getParam("Named"));
                }

                result.add(newSA);
            }
        }
        return result;
    }

    private static boolean apply(final StaticAbility stAb, final SpellAbility sa, final Card source, final Player pl) {
        if (!stAb.matchesValidParam("ValidSA", sa)) {
            return false;
        }
        if (!stAb.matchesValidParam("ValidCard", source)) {
            return false;
        }
        if (!stAb.matchesValidParam("ValidPlayer", pl)) {
            return false;
        }

        return true;
    }

}
