/*
 * Forge: Play Magic: the Gathering.
 * Copyright (C) 2011  Forge Team
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 * 
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 * 
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package forge.card;

import java.util.Set;

import com.google.common.collect.Lists;

import forge.card.CardType.CoreType;
import forge.util.IterableUtil;

public record CardChangedType(CardTypeView addType, CardTypeView removeType, boolean addAllCreatureTypes, Set<RemoveType> remove) implements ICardChangedType {

    public boolean isRemoveSuperTypes() {
        return remove.contains(RemoveType.SuperTypes);
    }

    public boolean isRemoveCardTypes() {
        return remove.contains(RemoveType.CardTypes);
    }

    public boolean isRemoveSubTypes() {
        return remove.contains(RemoveType.SubTypes);
    }

    @Override
    public boolean isRemoveLandTypes() {
        return remove.contains(RemoveType.LandTypes);
    }

    public boolean isRemoveCreatureTypes() {
        return remove.contains(RemoveType.CreatureTypes);
    }

    public boolean isRemoveArtifactTypes() {
        return remove.contains(RemoveType.ArtifactTypes);
    }

    public boolean isRemoveEnchantmentTypes() {
        return remove.contains(RemoveType.EnchantmentTypes);
    }

    @Override
    public CardType applyChanges(CardType newType) {
        if (isRemoveCardTypes()) {
            // 205.1a However, an object with either the instant or sorcery card type retains that type.
            newType.coreTypes.retainAll(CoreType.spellTypes);
        }
        if (isRemoveSuperTypes()) {
            newType.supertypes.clear();
        }
        if (isRemoveSubTypes()) {
            newType.subtypes.clear();
        } else if (!newType.subtypes.isEmpty()) {
            if (isRemoveLandTypes()) {
                newType.subtypes.removeIf(CardType::isALandType);
            }
            if (isRemoveCreatureTypes()) {
                newType.subtypes.removeIf(CardType::isACreatureType);
                // need to remove AllCreatureTypes too when removing creature Types
                newType.allCreatureTypes = false;
            }
            if (isRemoveArtifactTypes()) {
                newType.subtypes.removeIf(CardType::isAnArtifactType);
            }
            if (isRemoveEnchantmentTypes()) {
                newType.subtypes.removeIf(CardType::isAnEnchantmentType);
            }
        }
        // moxgate patch (br-20260923-knq9ka, br-20260924-fuxpvf): this method folds ONE
        // ICardChangedType entry into a CardType that CardType.getTypeWithChanges is still
        // building up entry-by-entry, in timestamp order, across the whole changed-types list. The
        // public addAll/removeAll(CardTypeView) sanisfy their result EVERY time they are called
        // (CardType.sanisfySubtypes(), which drops any subtype the type's CURRENT core types don't
        // allow -- e.g. every non-land subtype on a type that is still Land-only). Calling them
        // here means an older entry's added subtype (Earthbend's Angel) gets sanisfied away while
        // the merge is still mid-flight, before a LATER entry's own core-type change (Sigarda's
        // Summons turning the land into a Creature) has been folded in -- so a legitimately
        // finished result loses a subtype it should keep. Use the non-sanitising overloads instead
        // and let CardType.getTypeWithChanges sanisfy once, after every entry has applied.
        if (removeType() != null) {
            newType.removeAll(removeType(), false);
        }
        if (addType() != null) {
            newType.addAll(addType(), false);
            if (addType().hasAllCreatureTypes()) {
                newType.allCreatureTypes = true;
            }
        }
        if (addAllCreatureTypes()) {
            newType.allCreatureTypes = true;
        }
        // remove specific creature types from all creature types
        if (removeType() != null && newType.allCreatureTypes) {
            newType.excludedCreatureSubtypes.addAll(Lists.newArrayList(IterableUtil.filter(removeType().getSubtypes(), CardType::isACreatureType)));
        }
        return newType;
    }
}
