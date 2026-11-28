package com.yutaka.apotheosis_self_affix.manager;

import com.google.common.collect.HashMultimap;
import com.google.common.collect.Multimap;
import com.yutaka.apotheosis_self_affix.capability.ISoulHandler;
import com.yutaka.apotheosis_self_affix.capability.SoulCapabilityProvider;
import com.yutaka.apotheosis_self_affix.network.ModPacketHandler;
import com.yutaka.apotheosis_self_affix.network.SyncSoulPacket;
import com.yutaka.apotheosis_self_affix.util.SoulAffixHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class SoulAttributeManager {

    public static final UUID SOUL_SLOT_UUID = UUID.fromString("44444444-5555-6666-7777-888888888888");
    public static final String MODIFIER_PREFIX = "Soul Affix:";
    private static final String LEGACY_MODIFIER_PREFIX = "Soul Affix Unified:";

    /**
     * Tracks the last applied Soul attribute state per player UUID on the server,
     * enabling fast integrity verification and reliable cleanup across all attributes
     * (including non-syncable modded attributes).
     */
    private static final Map<UUID, AppliedSoulState> APPLIED_STATES = new ConcurrentHashMap<>();

    private static final class AppliedSoulState {
        final int soulFingerprint;
        final Multimap<Attribute, AttributeModifier> appliedModifiers;
        int fastCheckTicksRemaining;
        boolean needsPostTransitionResync;

        AppliedSoulState(int soulFingerprint, Multimap<Attribute, AttributeModifier> appliedModifiers, int fastCheckTicksRemaining, boolean needsPostTransitionResync) {
            this.soulFingerprint = soulFingerprint;
            this.appliedModifiers = appliedModifiers;
            this.fastCheckTicksRemaining = fastCheckTicksRemaining;
            this.needsPostTransitionResync = needsPostTransitionResync;
        }
    }

    /**
     * Re-calculates and applies attribute modifiers from the player's Soul slot
     * directly to the player's AttributeMap as transient modifiers.
     */
    public static void updateSoulAttributes(Player player) {
        updateSoulAttributes(player, false);
    }

    /**
     * Re-calculates and applies attribute modifiers from the player's Soul slot,
     * optionally scheduling a delayed post-transition resync for dimension changes/respawns.
     */
    public static void updateSoulAttributes(Player player, boolean schedulePostTransitionResync) {
        if (player == null || player.level().isClientSide) {
            return;
        }

        UUID playerId = player.getUUID();
        AppliedSoulState previous = APPLIED_STATES.get(playerId);

        // 1. Remove previously tracked modifiers using vanilla AttributeMap API
        if (previous != null && !previous.appliedModifiers.isEmpty()) {
            player.getAttributes().removeAttributeModifiers(previous.appliedModifiers);
        }

        // 2. Sweep any orphaned or legacy soul modifiers across all registered attributes
        //    (covers both syncable and non-syncable attributes and pre-1.1.6 legacy modifiers)
        sweepOrphanedSoulModifiers(player);

        // 3. Retrieve equipped Soul item from the dedicated Soul capability
        ItemStack soul = player.getCapability(SoulCapabilityProvider.SOUL_CAPABILITY)
                .map(ISoulHandler::getSoul)
                .orElse(ItemStack.EMPTY);

        Multimap<Attribute, AttributeModifier> applied = HashMultimap.create();

        if (!soul.isEmpty()) {
            Multimap<Attribute, AttributeModifier> modifiers = SoulAffixHelper.getSoulAttributeModifiers(soul, SOUL_SLOT_UUID);
            if (!modifiers.isEmpty()) {
                player.getAttributes().addTransientAttributeModifiers(modifiers);
                // Verify each modifier was applied cleanly (guards against any AttributeMap override quirks)
                for (Map.Entry<Attribute, AttributeModifier> entry : modifiers.entries()) {
                    Attribute attr = entry.getKey();
                    AttributeModifier mod = entry.getValue();
                    AttributeInstance instance = player.getAttribute(attr);
                    if (instance != null) {
                        if (!instance.hasModifier(mod)) {
                            instance.removeModifier(mod.getId());
                            instance.addTransientModifier(mod);
                        }
                        applied.put(attr, mod);
                    }
                }
            }
        }

        // Clamp health if max health decreased below current health
        if (player.isAlive() && player.getHealth() > player.getMaxHealth()) {
            player.setHealth(player.getMaxHealth());
        }

        APPLIED_STATES.put(playerId, new AppliedSoulState(computeSoulFingerprint(soul), applied, 40, schedulePostTransitionResync));

        // 4. Sync equipped soul stack to client
        if (player instanceof ServerPlayer serverPlayer) {
            ModPacketHandler.sendToPlayer(serverPlayer, new SyncSoulPacket(soul));
        }
    }

    /**
     * Lightweight server-side tick verification.
     * Ensures that if another mod resets/rebuilds attributes after login, respawn, or dimension change,
     * or if the Soul's NBT changes externally, the Soul modifiers are automatically restored.
     */
    public static void tickSync(Player player) {
        if (player == null || player.level().isClientSide || !player.isAlive()) {
            return;
        }

        UUID playerId = player.getUUID();
        AppliedSoulState state = APPLIED_STATES.get(playerId);

        if (state == null) {
            updateSoulAttributes(player);
            return;
        }

        boolean shouldCheck;
        if (state.fastCheckTicksRemaining > 0) {
            state.fastCheckTicksRemaining--;
            // Perform a single delayed resync a few ticks after dimension change/respawn
            // so client-side LocalPlayer replacement never misses the attribute/soul sync.
            if (state.needsPostTransitionResync && state.fastCheckTicksRemaining == 35) {
                state.needsPostTransitionResync = false;
                updateSoulAttributes(player, false);
                return;
            }
            // Check every 5 ticks during initial post-join/respawn stabilization window
            shouldCheck = (state.fastCheckTicksRemaining % 5 == 0);
        } else {
            // Steady-state periodic integrity check once per second
            shouldCheck = (player.tickCount % 20 == 0);
        }

        if (!shouldCheck) {
            return;
        }

        ItemStack currentSoul = player.getCapability(SoulCapabilityProvider.SOUL_CAPABILITY)
                .map(ISoulHandler::getSoul)
                .orElse(ItemStack.EMPTY);

        int currentFingerprint = computeSoulFingerprint(currentSoul);
        if (currentFingerprint != state.soulFingerprint) {
            updateSoulAttributes(player);
            return;
        }

        // Verify all expected modifiers are still present on the player's AttributeMap
        if (!state.appliedModifiers.isEmpty()) {
            for (Map.Entry<Attribute, AttributeModifier> entry : state.appliedModifiers.entries()) {
                AttributeInstance instance = player.getAttribute(entry.getKey());
                if (instance != null) {
                    AttributeModifier existing = instance.getModifier(entry.getValue().getId());
                    if (existing == null || Double.compare(existing.getAmount(), entry.getValue().getAmount()) != 0) {
                        updateSoulAttributes(player);
                        return;
                    }
                }
            }
        } else if (!currentSoul.isEmpty() && SoulAffixHelper.hasAffixesOrSockets(currentSoul)) {
            // Soul has affixes/sockets (e.g., registries finished loading after initial join), re-apply
            updateSoulAttributes(player);
        }
    }

    public static void invalidatePlayerCache(Player player) {
        if (player != null) {
            APPLIED_STATES.remove(player.getUUID());
        }
    }

    public static void onPlayerLogout(Player player) {
        if (player != null) {
            APPLIED_STATES.remove(player.getUUID());
        }
    }

    public static void clearAllCaches() {
        APPLIED_STATES.clear();
    }

    private static int computeSoulFingerprint(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return 0;
        }
        int hash = System.identityHashCode(stack.getItem()) * 31 + stack.getCount();
        CompoundTag tag = stack.getTag();
        if (tag != null) {
            hash = 31 * hash + tag.hashCode();
        }
        return hash == 0 ? 1 : hash;
    }

    private static void sweepOrphanedSoulModifiers(Player player) {
        for (Attribute attr : ForgeRegistries.ATTRIBUTES.getValues()) {
            if (!player.getAttributes().hasAttribute(attr)) {
                continue;
            }
            AttributeInstance instance = player.getAttribute(attr);
            if (instance == null || instance.getModifiers().isEmpty()) {
                continue;
            }
            removeSoulModifiers(instance);
        }
    }

    private static void removeSoulModifiers(AttributeInstance instance) {
        if (instance == null) return;
        List<UUID> toRemove = null;
        for (AttributeModifier mod : instance.getModifiers()) {
            String name = mod.getName();
            if (name.startsWith(MODIFIER_PREFIX) || name.startsWith(LEGACY_MODIFIER_PREFIX)) {
                if (toRemove == null) {
                    toRemove = new ArrayList<>();
                }
                toRemove.add(mod.getId());
            }
        }
        if (toRemove != null) {
            for (UUID uuid : toRemove) {
                instance.removeModifier(uuid);
            }
        }
    }
}
