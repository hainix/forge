package forge.game.player;

/** 
 * Used by PlayerController.confirmAction - to avoid a lot of hardcoded strings for mode
 *
 */
public enum PlayerActionConfirmMode {
    Random,
    FromOpeningHand,
    ChangeZoneToAltDestination,
    ChangeZoneFromAltSource,
    ChangeZoneGeneral,
    /** moxgate 0093: the "Fail to find / keep looking?" ask after a search pick is declined (ChangeZoneEffect). */
    ChangeZoneKeepSearching,
    BidLife,
    OptionalChoose,
    Tribute,
    AlternativeDamageAssignment
    // Ripple;
    ;
    
}
