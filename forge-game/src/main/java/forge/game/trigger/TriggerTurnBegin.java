package forge.game.trigger;

import java.util.Map;

import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.spellability.SpellAbility;
import forge.util.Localizer;

// Turn Begin isn't a "real" trigger, but is useful for Advanced Scripting Techniques
public class TriggerTurnBegin extends Trigger {
    public TriggerTurnBegin(final Map<String, String> params, final Card host, final boolean intrinsic) {
        super(params, host, intrinsic);
    }

    @Override
    public final boolean performTest(final Map<AbilityKey, Object> runParams) {
        if (!matchesValidParam("ValidPlayer", runParams.get(AbilityKey.Player))) {
            return false;
        }
        // moxgate 2HG stage 3 (CR 805.4d): the turn of a team begins once. A TurnBegin trigger that names no player (the
        // "reset at the beginning of any turn" scripts) fires on the primary head's pass only; one that names players
        // (ValidPlayer$ Player) keeps firing once per head.
        final Object who = runParams.get(AbilityKey.Player);
        if (!hasParam("ValidPlayer") && who instanceof forge.game.player.Player) {
            final forge.game.phase.PhaseHandler ph = getHostCard().getGame().getPhaseHandler();
            if (ph.getActivePlayers().size() > 1 && ph.actingPlayers().get(0) != who) {
                return false; // once per team turn, on the first head still in the game
            }
        }
        return true;
    }

    @Override
    public final void setTriggeringObjects(final Map<AbilityKey, Object> objects, Map<AbilityKey, Object> runParams) {
        AbilityKey.copyKeys(runParams, objects, AbilityKey.Player);
    }

    @Override
    public String getImportantStackObjects(SpellAbility sa) {
        StringBuilder sb = new StringBuilder();
        sb.append(Localizer.getInstance().getMessage("lblPlayer")).append(": ").append(sa.getTriggeringObject(AbilityKey.Player));
        return sb.toString();
    }
}
