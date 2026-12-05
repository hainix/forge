package forge.game.phase;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import forge.game.trigger.Trigger;

public class ExtraPhase {
    private final PhaseType phase;
    // moxgate 0046: true for the entry that BEGINS an inserted group of phases (the phase the turn jumps
    // to out of its ordinary flow); false for the hops inside a group and for the resume back to the
    // ordinary flow. advanceToNextPhase labels a phase "Additional" from this, not from "is it the
    // natural next phase" (an extra combat straight after main 1 IS the natural next phase, and the
    // regular combat the turn resumes to is not).
    private final boolean groupStart;
    private List<Trigger> delTrig = Collections.synchronizedList(new ArrayList<>());

    public ExtraPhase(PhaseType phase) {
        this(phase, false);
    }

    public ExtraPhase(PhaseType phase, boolean groupStart) {
        this.phase = phase;
        this.groupStart = groupStart;
    }

    public boolean isGroupStart() {
        return groupStart;
    }

    public PhaseType getPhase() {
        return phase;
    }

    public void addTrigger(Trigger deltrigger) {
        this.delTrig.add(deltrigger);
    }

    public List<Trigger> getDelayedTriggers() {
        return delTrig;
    }

}
