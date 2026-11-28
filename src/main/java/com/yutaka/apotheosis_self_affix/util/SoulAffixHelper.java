package com.yutaka.apotheosis_self_affix.util;

import com.google.common.collect.HashMultimap;
import com.google.common.collect.Multimap;
import com.yutaka.apotheosis_self_affix.ApotheosisSelfAffix;
import com.yutaka.apotheosis_self_affix.capability.ISoulHandler;
import com.yutaka.apotheosis_self_affix.capability.SoulCapabilityProvider;
import com.yutaka.apotheosis_self_affix.manager.SoulAttributeManager;
import dev.shadowsoffire.apotheosis.adventure.affix.Affix;
import dev.shadowsoffire.apotheosis.adventure.affix.AffixHelper;
import dev.shadowsoffire.apotheosis.adventure.affix.AffixInstance;
import dev.shadowsoffire.apotheosis.adventure.affix.AffixRegistry;
import dev.shadowsoffire.apotheosis.adventure.affix.AttributeAffix;
import dev.shadowsoffire.apotheosis.adventure.affix.effect.DurableAffix;
import dev.shadowsoffire.apotheosis.adventure.loot.LootCategory;
import dev.shadowsoffire.apotheosis.adventure.loot.LootRarity;
import dev.shadowsoffire.apotheosis.adventure.loot.RarityRegistry;
import dev.shadowsoffire.apotheosis.adventure.socket.SocketHelper;
import dev.shadowsoffire.placebo.reload.DynamicHolder;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MobType;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.HitResult;
import net.minecraftforge.registries.ForgeRegistries;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class SoulAffixHelper {

    public static final List<LootCategory> WEAPON_CATEGORIES = List.of(
            LootCategory.SWORD,
            LootCategory.HEAVY_WEAPON,
            LootCategory.BOW,
            LootCategory.CROSSBOW,
            LootCategory.TRIDENT
    );

    public static final List<LootCategory> ARMOR_CATEGORIES = List.of(
            LootCategory.HELMET,
            LootCategory.CHESTPLATE,
            LootCategory.LEGGINGS,
            LootCategory.BOOTS,
            LootCategory.SHIELD
    );

    public static final List<LootCategory> ALL_SOUL_CATEGORIES;

    private record CategoryProbe(LootCategory category, EquipmentSlot slot, Item representativeItem) {
        ItemStack createStack() {
            return new ItemStack(representativeItem);
        }
    }

    private static final List<CategoryProbe> CATEGORY_PROBES;

    static {
        List<LootCategory> list = new ArrayList<>();
        list.addAll(WEAPON_CATEGORIES);
        list.addAll(ARMOR_CATEGORIES);
        ALL_SOUL_CATEGORIES = Collections.unmodifiableList(list);

        CATEGORY_PROBES = List.of(
                new CategoryProbe(LootCategory.SWORD, EquipmentSlot.MAINHAND, Items.DIAMOND_SWORD),
                new CategoryProbe(LootCategory.HEAVY_WEAPON, EquipmentSlot.MAINHAND, Items.DIAMOND_AXE),
                new CategoryProbe(LootCategory.BOW, EquipmentSlot.MAINHAND, Items.BOW),
                new CategoryProbe(LootCategory.CROSSBOW, EquipmentSlot.MAINHAND, Items.CROSSBOW),
                new CategoryProbe(LootCategory.TRIDENT, EquipmentSlot.MAINHAND, Items.TRIDENT),
                new CategoryProbe(LootCategory.HELMET, EquipmentSlot.HEAD, Items.DIAMOND_HELMET),
                new CategoryProbe(LootCategory.CHESTPLATE, EquipmentSlot.CHEST, Items.DIAMOND_CHESTPLATE),
                new CategoryProbe(LootCategory.LEGGINGS, EquipmentSlot.LEGS, Items.DIAMOND_LEGGINGS),
                new CategoryProbe(LootCategory.BOOTS, EquipmentSlot.FEET, Items.DIAMOND_BOOTS),
                new CategoryProbe(LootCategory.SHIELD, EquipmentSlot.OFFHAND, Items.SHIELD)
        );
    }

    /**
     * Retrieves the equipped Soul item from the entity's dedicated Soul capability.
     */
    public static ItemStack getEquippedSoul(LivingEntity entity) {
        if (entity instanceof Player player) {
            return player.getCapability(SoulCapabilityProvider.SOUL_CAPABILITY)
                    .map(ISoulHandler::getSoul)
                    .orElse(ItemStack.EMPTY);
        }
        return ItemStack.EMPTY;
    }

    /**
     * Safely checks whether the Soul stack has any affixes, including direct NBT fallback.
     */
    public static boolean hasAffixesSafe(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.hasTag()) {
            return false;
        }
        if (AffixHelper.hasAffixes(stack)) {
            return true;
        }
        CompoundTag afxData = stack.getTagElement(AffixHelper.AFFIX_DATA);
        if (afxData == null || !afxData.contains(AffixHelper.AFFIXES)) {
            return false;
        }
        return !afxData.getCompound(AffixHelper.AFFIXES).isEmpty();
    }

    /**
     * Checks whether the Soul stack has any affixes or sockets that can grant player bonuses.
     */
    public static boolean hasAffixesOrSockets(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        return hasAffixesSafe(stack) || SocketHelper.getSockets(stack) > 0;
    }

    /**
     * Finds the most suitable fallback rarity if the given affix does not natively
     * support targetRarity (e.g. for esoteric/artifact/heirloom/infinite rarities).
     */
    public static LootRarity getEffectiveRarity(Affix affix, LootRarity targetRarity) {
        if (affix == null || targetRarity == null) {
            return targetRarity;
        }

        // Test if the affix directly supports targetRarity
        if (doesAffixSupportRarity(affix, targetRarity)) {
            return targetRarity;
        }

        // Search backward from targetRarity using prev() with cycle protection (no fixed 10-step cap)
        Set<LootRarity> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        LootRarity current = targetRarity;
        while (current != null && visited.add(current)) {
            LootRarity prev = current.prev();
            if (prev == null || prev == current) {
                break;
            }
            if (doesAffixSupportRarity(affix, prev)) {
                return prev;
            }
            current = prev;
        }

        // Fallback search across all known rarities in descending order of ordinal
        List<LootRarity> rarities = new ArrayList<>(RarityRegistry.INSTANCE.getValues());
        rarities.sort((a, b) -> Integer.compare(b.ordinal(), a.ordinal()));
        for (LootRarity r : rarities) {
            if (r.ordinal() <= targetRarity.ordinal() && doesAffixSupportRarity(affix, r)) {
                return r;
            }
        }
        // Final fallback: any supported rarity regardless of ordinal ordering
        for (LootRarity r : rarities) {
            if (doesAffixSupportRarity(affix, r)) {
                return r;
            }
        }

        return targetRarity;
    }

    /**
     * Checks if the affix can be applied under the specified rarity for any soul category.
     */
    public static boolean doesAffixSupportRarity(Affix affix, LootRarity rarity) {
        if (affix == null || rarity == null) return false;
        if (affix instanceof DurableAffix) return true;

        for (CategoryProbe probe : CATEGORY_PROBES) {
            ItemStack dummy = probe.createStack();
            try {
                if (affix.canApplyTo(dummy, probe.category(), rarity)) {
                    return true;
                }
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    /**
     * Determines whether an affix can be applied to the Soul.
     * Souls accept any affix valid for weapon or armor categories,
     * including custom rarities via fallback check.
     */
    public static boolean canAffixApplyToSoul(Affix affix, ItemStack stack, LootRarity rarity) {
        if (affix == null) {
            return false;
        }

        if (affix instanceof DurableAffix) {
            return true;
        }

        // 1. Direct check with the requested rarity
        for (LootCategory category : ALL_SOUL_CATEGORIES) {
            try {
                if (affix.canApplyTo(stack, category, rarity)) {
                    return true;
                }
            } catch (Exception ignored) {
            }
        }

        // 2. Fallback check for custom tiers (e.g. esoteric, artifact, heirloom)
        LootRarity effective = getEffectiveRarity(affix, rarity);
        if (effective != null && effective != rarity) {
            for (LootCategory category : ALL_SOUL_CATEGORIES) {
                try {
                    if (affix.canApplyTo(stack, category, effective)) {
                        return true;
                    }
                } catch (Exception ignored) {
                }
            }
        }

        return false;
    }

    /**
     * Safely retrieves all affixes from the Soul stack, with fallback to direct NBT parsing
     * if Apotheosis's cached map was cleared or failed category validation.
     */
    public static Map<DynamicHolder<? extends Affix>, AffixInstance> getAffixesSafe(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.hasTag()) {
            return Collections.emptyMap();
        }

        Map<DynamicHolder<? extends Affix>, AffixInstance> affixes = AffixHelper.getAffixes(stack);
        if (affixes != null && !affixes.isEmpty()) {
            return affixes;
        }

        // Direct fallback from NBT if AffixHelper.getAffixes returns empty
        CompoundTag afxData = stack.getTagElement(AffixHelper.AFFIX_DATA);
        if (afxData == null || !afxData.contains(AffixHelper.AFFIXES)) {
            return Collections.emptyMap();
        }

        CompoundTag affixesTag = afxData.getCompound(AffixHelper.AFFIXES);
        DynamicHolder<LootRarity> rarityHolder = AffixHelper.getRarity(afxData);
        if (!rarityHolder.isBound()) {
            rarityHolder = RarityRegistry.getMinRarity();
        }

        Map<DynamicHolder<? extends Affix>, AffixInstance> map = new HashMap<>();
        for (String key : affixesTag.getAllKeys()) {
            ResourceLocation id = ResourceLocation.tryParse(key);
            if (id == null) continue;
            DynamicHolder<Affix> holder = AffixRegistry.INSTANCE.holder(id);
            if (holder.isBound()) {
                float level = affixesTag.getFloat(key);
                map.put(holder, new AffixInstance(holder, stack, rarityHolder, level));
            }
        }
        return map;
    }

    private static Field ATTRIBUTE_AFFIX_MODIFIERS_FIELD = null;

    static {
        try {
            ATTRIBUTE_AFFIX_MODIFIERS_FIELD = AttributeAffix.class.getDeclaredField("modifiers");
            ATTRIBUTE_AFFIX_MODIFIERS_FIELD.setAccessible(true);
        } catch (Exception ignored) {
        }
    }

    private record AttrOpKey(Attribute attribute, AttributeModifier.Operation operation) {}

    /**
     * Aggregates all attribute modifiers from all affixes on the Soul item.
     * Consolidates and sums multiple modifiers that share the same Attribute and Operation
     * (e.g. helmet max health +7 and chestplate max health +5 are unified into a single +12 modifier).
     */
    public static Multimap<Attribute, AttributeModifier> getSoulAttributeModifiers(ItemStack stack, UUID slotUuid) {
        if (!hasAffixesOrSockets(stack)) {
            return HashMultimap.create();
        }

        Map<DynamicHolder<? extends Affix>, AffixInstance> affixes = getAffixesSafe(stack);

        // Map to aggregate and sum modifier amounts per (Attribute, Operation)
        Map<AttrOpKey, Double> aggregatedAmounts = new LinkedHashMap<>();

        for (AffixInstance inst : affixes.values()) {
            Affix affix = inst.affix().get();
            if (affix == null) continue;

            LootRarity originalRarity = inst.rarity().get();
            LootRarity effectiveRarity = getEffectiveRarity(affix, originalRarity);
            float level = inst.level();

            // Calculate scaling factor if original rarity is higher than effective rarity
            double scale = 1.0;
            if (originalRarity != null && effectiveRarity != null && originalRarity != effectiveRarity
                    && originalRarity.ordinal() > effectiveRarity.ordinal()) {
                int tierDiff = Math.min(20, originalRarity.ordinal() - effectiveRarity.ordinal());
                scale = 1.0 + (tierDiff * 0.15); // +15% per tier above effective
            }

            final double finalScale = scale;
            boolean resolved = false;

            // Strategy 1 (Standard API first): Invoke affix.addModifiers across all weapon/armor
            // category probes so subclasses and third-party mixins on addModifiers are respected.
            for (CategoryProbe probe : CATEGORY_PROBES) {
                ItemStack dummyStack = probe.createStack();
                boolean[] addedForProbe = new boolean[]{false};
                try {
                    affix.addModifiers(dummyStack, effectiveRarity, level, probe.slot(), (attr, mod) -> {
                        if (attr == null || mod == null) return;
                        double scaledAmount = mod.getAmount() * finalScale;
                        if (!Double.isFinite(scaledAmount)) return;
                        AttrOpKey key = new AttrOpKey(attr, mod.getOperation());
                        aggregatedAmounts.merge(key, scaledAmount, Double::sum);
                        addedForProbe[0] = true;
                    });
                } catch (Exception e) {
                    ApotheosisSelfAffix.LOGGER.debug("Error in affix addModifiers probe ({}): {}", probe.category(), e.getMessage());
                }
                if (addedForProbe[0]) {
                    // Extracted modifiers for this affix instance; do not duplicate across other categories
                    resolved = true;
                    break;
                }
            }

            // Strategy 2 (Fallback): Direct extraction from AttributeAffix internal map if standard API returned nothing
            if (!resolved && affix instanceof AttributeAffix && ATTRIBUTE_AFFIX_MODIFIERS_FIELD != null) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<LootRarity, AttributeAffix.ModifierInst> map =
                            (Map<LootRarity, AttributeAffix.ModifierInst>) ATTRIBUTE_AFFIX_MODIFIERS_FIELD.get(affix);
                    if (map != null) {
                        AttributeAffix.ModifierInst modInst = map.get(effectiveRarity);
                        if (modInst != null && modInst.attr() != null) {
                            Attribute attr = modInst.attr();
                            AttributeModifier.Operation op = modInst.op();
                            double rawValue = modInst.valueFactory().get(level);
                            double scaledAmount = rawValue * finalScale;
                            if (Double.isFinite(scaledAmount)) {
                                AttrOpKey key = new AttrOpKey(attr, op);
                                aggregatedAmounts.merge(key, scaledAmount, Double::sum);
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }

        // Socket blessing: +3 Max Health, +1 Armor, +1 Armor Toughness per socket
        int sockets = SocketHelper.getSockets(stack);
        if (sockets > 0) {
            aggregatedAmounts.merge(
                    new AttrOpKey(Attributes.MAX_HEALTH, AttributeModifier.Operation.ADDITION),
                    sockets * 3.0,
                    Double::sum
            );
            aggregatedAmounts.merge(
                    new AttrOpKey(Attributes.ARMOR, AttributeModifier.Operation.ADDITION),
                    sockets * 1.0,
                    Double::sum
            );
            aggregatedAmounts.merge(
                    new AttrOpKey(Attributes.ARMOR_TOUGHNESS, AttributeModifier.Operation.ADDITION),
                    sockets * 1.0,
                    Double::sum
            );
        }

        Multimap<Attribute, AttributeModifier> modifiers = HashMultimap.create();
        for (Map.Entry<AttrOpKey, Double> entry : aggregatedAmounts.entrySet()) {
            Attribute attr = entry.getKey().attribute();
            AttributeModifier.Operation op = entry.getKey().operation();
            double totalAmount = entry.getValue();

            if (!Double.isFinite(totalAmount) || Math.abs(totalAmount) < 0.0001) continue;

            ResourceLocation attrRegKey = ForgeRegistries.ATTRIBUTES.getKey(attr);
            String attrId = attrRegKey != null ? attrRegKey.toString() : attr.getDescriptionId();

            UUID modUuid = UUID.nameUUIDFromBytes(
                    ("apotheosis_self_affix:" + slotUuid + ":" + attrId + ":" + op.toValue()).getBytes(StandardCharsets.UTF_8)
            );

            AttributeModifier unifiedMod = new AttributeModifier(
                    modUuid,
                    SoulAttributeManager.MODIFIER_PREFIX + " " + attrId,
                    totalAmount,
                    op
            );
            modifiers.put(attr, unifiedMod);
        }
        return modifiers;
    }

    // ==========================================
    // Safe Invocation Helpers for Affix Effects
    // ==========================================

    public static float getSafeDurabilityBonus(DurableAffix durable, ItemStack soul, LootRarity rarity, float level) {
        try {
            LootRarity eff = getEffectiveRarity(durable, rarity);
            float bonus = durable.getDurabilityBonusPercentage(soul, eff, level, null);
            return Float.isFinite(bonus) ? bonus : 0.0f;
        } catch (Exception e) {
            ApotheosisSelfAffix.LOGGER.debug("Error in DurableAffix getDurabilityBonusPercentage: {}", e.getMessage());
            return 0.0f;
        }
    }

    public static int getSafeDamageProtection(Affix affix, ItemStack soul, LootRarity rarity, float level, DamageSource source) {
        try {
            LootRarity eff = getEffectiveRarity(affix, rarity);
            return affix.getDamageProtection(soul, eff, level, source);
        } catch (Exception e) {
            ApotheosisSelfAffix.LOGGER.debug("Error in affix getDamageProtection: {}", e.getMessage());
            return 0;
        }
    }

    public static float getSafeDamageBonus(Affix affix, ItemStack soul, LootRarity rarity, float level, MobType mobType) {
        try {
            LootRarity eff = getEffectiveRarity(affix, rarity);
            float bonus = affix.getDamageBonus(soul, eff, level, mobType);
            return Float.isFinite(bonus) ? bonus : 0.0f;
        } catch (Exception e) {
            ApotheosisSelfAffix.LOGGER.debug("Error in affix getDamageBonus: {}", e.getMessage());
            return 0.0f;
        }
    }

    public static float safeOnHurt(Affix affix, ItemStack soul, LootRarity rarity, float level, DamageSource source, LivingEntity entity, float damage) {
        try {
            LootRarity eff = getEffectiveRarity(affix, rarity);
            float result = affix.onHurt(soul, eff, level, source, entity, damage);
            return Float.isFinite(result) ? result : damage;
        } catch (Exception e) {
            ApotheosisSelfAffix.LOGGER.debug("Error in affix onHurt: {}", e.getMessage());
            return damage;
        }
    }

    public static void safeDoPostHurt(Affix affix, ItemStack soul, LootRarity rarity, float level, LivingEntity victim, Entity attacker) {
        try {
            LootRarity eff = getEffectiveRarity(affix, rarity);
            affix.doPostHurt(soul, eff, level, victim, attacker);
        } catch (Exception e) {
            ApotheosisSelfAffix.LOGGER.debug("Error in affix doPostHurt: {}", e.getMessage());
        }
    }

    public static void safeDoPostAttack(Affix affix, ItemStack soul, LootRarity rarity, float level, LivingEntity attacker, Entity target) {
        try {
            LootRarity eff = getEffectiveRarity(affix, rarity);
            affix.doPostAttack(soul, eff, level, attacker, target);
        } catch (Exception e) {
            ApotheosisSelfAffix.LOGGER.debug("Error in affix doPostAttack: {}", e.getMessage());
        }
    }

    public static float safeOnShieldBlock(Affix affix, ItemStack soul, LootRarity rarity, float level, LivingEntity blocker, DamageSource source, float blocked) {
        try {
            LootRarity eff = getEffectiveRarity(affix, rarity);
            float result = affix.onShieldBlock(soul, eff, level, blocker, source, blocked);
            return Float.isFinite(result) ? result : blocked;
        } catch (Exception e) {
            ApotheosisSelfAffix.LOGGER.debug("Error in affix onShieldBlock: {}", e.getMessage());
            return blocked;
        }
    }

    public static void safeOnArrowFired(Affix affix, ItemStack soul, LootRarity rarity, float level, LivingEntity shooter, AbstractArrow arrow) {
        try {
            LootRarity eff = getEffectiveRarity(affix, rarity);
            affix.onArrowFired(soul, eff, level, shooter, arrow);
        } catch (Exception e) {
            ApotheosisSelfAffix.LOGGER.debug("Error in affix onArrowFired: {}", e.getMessage());
        }
    }

    public static void safeOnArrowImpact(Affix affix, LootRarity rarity, float level, AbstractArrow arrow, HitResult result, HitResult.Type type) {
        try {
            LootRarity eff = getEffectiveRarity(affix, rarity);
            affix.onArrowImpact(arrow, eff, level, result, type);
        } catch (Exception e) {
            ApotheosisSelfAffix.LOGGER.debug("Error in affix onArrowImpact: {}", e.getMessage());
        }
    }

    public static void safeOnBlockBreak(Affix affix, ItemStack soul, LootRarity rarity, float level, Player player, LevelAccessor levelAccessor, BlockPos pos, BlockState state) {
        try {
            LootRarity eff = getEffectiveRarity(affix, rarity);
            affix.onBlockBreak(soul, eff, level, player, levelAccessor, pos, state);
        } catch (Exception e) {
            ApotheosisSelfAffix.LOGGER.debug("Error in affix onBlockBreak: {}", e.getMessage());
        }
    }
}
