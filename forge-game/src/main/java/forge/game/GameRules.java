package forge.game;

import java.util.EnumSet;
import java.util.Set;

public class GameRules {
    private final GameType gameType;
    private boolean manaBurn;
    private boolean orderCombatants;
    private int poisonCountersToLose = 10; // is commonly 10, but turns into 15 for 2HG
    private int commanderDamageThreshold = 21; // CR 903.10a; Moxgate sets 16 for Pauper Commander
    // moxgate 0066: a heads-up format whose London mulligan is plain (Duel Commander 401.2) even under the
    // Commander variant, which 0028 otherwise frees at two seats. Off by default: the stock verdict.
    private boolean firstMulliganChargedHeadsUp = false;
    // Two-Headed Giant (CR 810) is upstream's GameType.TwoHeadedGiant VARIANT (2.0.16): one predicate, hasSharedTeamTurns(),
    // decides turns, priority, combat, shared life, shared poison and team fate. Moxgate's four old switches
    // (isSharedTeamLife / Poison / Fate / Turns, kept as READ-ONLY accessors below for the host and our residual hunks) are
    // derived from it. The one thing the variant cannot express is Archenemy's shared HERO turns (CR 904: the archenemy's
    // opponents take a turn together but keep separate life, poison and fate, CR 104.3g), so that case is a single flag,
    // sharedHeroTurns, set only for Archenemy tables and never by a giant.
    private boolean sharedHeroTurns = false;
    // moxgate 0066: Treachery (CR 907): hidden teams (907.5), Leader first (907.7), the Treachery win and loss rules (907.8).
    // Set by the host for a 4-6 seat Treachery table only; off, every one of those rules is the stock engine's.
    private boolean treachery = false;
    private int gamesPerMatch = 3;
    private int gamesToWinMatch = 2;
    private boolean playForAnte = false;
    private boolean matchAnteRarity = false;
    private boolean anteIncludeBasicLands = false;
    private boolean AISideboardingEnabled = false;
    private boolean sideboardForAI = false;
    private boolean allowCheatShuffle = false;
    private final Set<GameType> appliedVariants = EnumSet.noneOf(GameType.class);
    private int simTimeout = 120;

    // it's a preference, not rule... but I could hardly find a better place for it
    private boolean useGrayText;

    // whether to warn about cards AI can't play well
    private boolean warnAboutAICards = true;

    public GameRules(final GameType type) {
        this.gameType = type;
    }

    public GameType getGameType() {
        return gameType;
    }

    public boolean hasManaBurn() {
        return manaBurn;
    }
    public void setManaBurn(final boolean manaBurn) {
        this.manaBurn = manaBurn;
    }

    public boolean hasOrderCombatants() {
        return orderCombatants;
    }
    public void setOrderCombatants(final boolean ordered) {
        this.orderCombatants = ordered;
    }

    public int getPoisonCountersToLose() {
        return hasAppliedVariant(GameType.TwoHeadedGiant) ? 15 : poisonCountersToLose; // 810.8d
    }
    public void setPoisonCountersToLose(final int amount) {
        this.poisonCountersToLose = amount;
    }

    public int getCommanderDamageThreshold() {
        return commanderDamageThreshold;
    }
    public void setCommanderDamageThreshold(final int amount) {
        this.commanderDamageThreshold = amount;
    }

    /** True when a two-player game charges the first mulligan even under Commander or Brawl (moxgate 0066). */
    public boolean isFirstMulliganChargedHeadsUp() {
        return firstMulliganChargedHeadsUp;
    }
    public void setFirstMulliganChargedHeadsUp(final boolean charged) {
        this.firstMulliganChargedHeadsUp = charged;
    }

    /** CR 810.4 / 810.9: one life total per team. Derived: the TwoHeadedGiant variant. */
    public boolean isSharedTeamLife() {
        return hasAppliedVariant(GameType.TwoHeadedGiant);
    }

    /** CR 810.10: the team's poison pool. Derived: the TwoHeadedGiant variant. */
    public boolean isSharedTeamPoison() {
        return hasAppliedVariant(GameType.TwoHeadedGiant);
    }

    /** CR 810.8a/b: a team wins, loses and concedes as one. Derived: the TwoHeadedGiant variant (an ordinary team loses only when every player on it has, CR 104.3g). */
    public boolean isSharedTeamFate() {
        return hasAppliedVariant(GameType.TwoHeadedGiant);
    }

    /** CR 805 shared team turns: a giant or Archenemy's shared hero turns (= upstream's hasSharedTeamTurns). Never gates team fate. */
    public boolean isSharedTeamTurns() {
        return hasSharedTeamTurns();
    }

    /** Archenemy (CR 904): the archenemy's opponents take their turns together but keep separate life, poison and fate. */
    public boolean isSharedHeroTurns() {
        return sharedHeroTurns;
    }
    public void setSharedHeroTurns(final boolean shared) {
        this.sharedHeroTurns = shared;
    }

    /** Treachery (CR 907): see {@link IdentityRules}. */
    public boolean isTreachery() {
        return treachery;
    }
    public void setTreachery(final boolean treachery) {
        this.treachery = treachery;
    }

    public int getGamesPerMatch() {
        return gamesPerMatch;
    }
    public void setGamesPerMatch(final int gamesPerMatch) {
        this.gamesPerMatch = gamesPerMatch;
        this.gamesToWinMatch = gamesPerMatch / 2 + 1;
    }

    public boolean useAnte() {
        return playForAnte;
    }
    public void setPlayForAnte(final boolean useAnte) {
        this.playForAnte = useAnte;
    }

    public boolean getMatchAnteRarity() {
        return matchAnteRarity;
    }
    public void setMatchAnteRarity(final boolean matchRarity) {
        matchAnteRarity = matchRarity;
    }

    public boolean getAnteIncludeBasicLands() {
        return anteIncludeBasicLands;
    }
    public void setAnteIncludeBasicLands(final boolean includeBasicLands) {
        anteIncludeBasicLands = includeBasicLands;
    }

    public boolean getSideboardForAI() {
        return sideboardForAI;
    }
    public void setSideboardForAI(final boolean sideboard) {
        sideboardForAI = sideboard;
    }

    public boolean getAISideboardingEnabled() {
        return AISideboardingEnabled;
    }
    public void setAISideboardingEnabled(final boolean aiSideboarding) {
        AISideboardingEnabled = aiSideboarding;
    }

    public boolean isAllowCheatShuffle() {
        return allowCheatShuffle;
    }
    public void setAllowCheatShuffle(boolean allowCheatShuffle) {
        this.allowCheatShuffle = allowCheatShuffle;
    }

    public int getGamesToWinMatch() {
        return gamesToWinMatch;
    }

    public void setAppliedVariants(final Set<GameType> appliedVariants) {
        if (appliedVariants != null && !appliedVariants.isEmpty())
            this.appliedVariants.addAll(appliedVariants);
    }

    public void addAppliedVariant(final GameType variant) {
        this.appliedVariants.add(variant);
    }

    public boolean hasAppliedVariant(final GameType variant) {
        return appliedVariants.contains(variant);
    }

    public boolean hasCommander() {
        return appliedVariants.contains(GameType.Commander)
                || appliedVariants.contains(GameType.Oathbreaker)
                || appliedVariants.contains(GameType.TinyLeaders)
                || appliedVariants.contains(GameType.Brawl);
    }

    /** Teams take turns and hold priority together (CR 805), as in Two-Headed Giant. moxgate 0066: also Archenemy's shared hero turns
     *  (sharedHeroTurns), the one case where turns are shared and life / poison / fate are not: see Player.getSharedFateTeam. */
    public boolean hasSharedTeamTurns() {
        return appliedVariants.contains(GameType.TwoHeadedGiant) || sharedHeroTurns;
    }

    public boolean useGrayText() {
        return useGrayText;
    }
    public void setUseGrayText(final boolean useGrayText) {
        this.useGrayText = useGrayText;
    }

    public boolean warnAboutAICards() {
        return warnAboutAICards;
    }
    public void setWarnAboutAICards(final boolean warnAboutAICards) {
        this.warnAboutAICards = warnAboutAICards;
    }

    public int getSimTimeout() {
        return this.simTimeout;
    }

    public void setSimTimeout(final int duration) {
        this.simTimeout = duration;
    }
}
