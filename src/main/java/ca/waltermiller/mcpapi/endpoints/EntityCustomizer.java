package ca.waltermiller.mcpapi.endpoints;

import net.minecraft.world.entity.PostSpawnProcessor;
import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;
import com.mojang.serialization.JsonOps;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.cubemob.Slime;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.entity.npc.villager.VillagerDataHolder;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * Builds the {@code afterConsumer} for {@code EntityType.create}: applies {@link SpawnOptions} to a
 * freshly created entity. It runs after {@code MobEntity.initialize}, so it overrides random
 * variants and gear. Options that do not apply to the entity are recorded in {@code ignored}.
 */
final class EntityCustomizer {
    /** Variant-like components, tried in order; the first one the entity exposes takes {@code variant}. */
    private static final List<DataComponentType<?>> VARIANT_COMPONENTS = List.of(
        DataComponents.CAT_VARIANT,
        DataComponents.WOLF_VARIANT,
        DataComponents.FROG_VARIANT,
        DataComponents.PIG_VARIANT,
        DataComponents.COW_VARIANT,
        DataComponents.CHICKEN_VARIANT,
        DataComponents.FOX_VARIANT,
        DataComponents.PARROT_VARIANT,
        DataComponents.RABBIT_VARIANT,
        DataComponents.AXOLOTL_VARIANT,
        DataComponents.LLAMA_VARIANT,
        DataComponents.HORSE_VARIANT,
        DataComponents.MOOSHROOM_VARIANT,
        DataComponents.SALMON_SIZE,
        DataComponents.TROPICAL_FISH_PATTERN,
        DataComponents.VILLAGER_VARIANT);

    private static final List<DataComponentType<?>> COLOR_COMPONENTS = List.of(
        DataComponents.SHEEP_COLOR,
        DataComponents.WOLF_COLLAR,
        DataComponents.CAT_COLLAR,
        DataComponents.TROPICAL_FISH_BASE_COLOR);

    private EntityCustomizer() {
    }

    /**
     * Checks every id that lives in a static registry (entity types, items, effects, professions)
     * so bad input fails with 400 before anything is spawned.
     */
    static void checkIds(String type, SpawnOptions options) {
        entityId(type);
        if (options == null) {
            return;
        }
        if (options.equipment != null) {
            options.equipment.values().forEach(EntityCustomizer::item);
        }
        if (options.effects != null) {
            options.effects.forEach(effect -> effect(effect.id));
        }
        if (options.profession != null) {
            profession(options.profession);
        }
        if (options.passengers != null) {
            options.passengers.forEach(p -> checkIds(p.type, p.options));
        }
    }

    static Identifier entityId(String type) {
        Identifier id = Identifier.tryParse(type);
        if (id == null || !BuiltInRegistries.ENTITY_TYPE.containsKey(id)) {
            throw new IllegalArgumentException("Invalid entity type: " + type);
        }
        return id;
    }

    static <T extends Entity> PostSpawnProcessor<T> of(SpawnOptions options, ServerLevel world, Set<String> ignored) {
        if (options == null) {
            return entity -> {
            };
        }
        return entity -> apply(entity, options, world, ignored);
    }

    private static void apply(Entity entity, SpawnOptions o, ServerLevel world, Set<String> ignored) {
        String typeId = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
        Ignored skip = option -> ignored.add(option + " (" + typeId + ")");
        Mob mob = entity instanceof Mob m ? m : null;
        LivingEntity living = entity instanceof LivingEntity l ? l : null;

        if (o.custom_name != null) {
            entity.setCustomName(Component.literal(o.custom_name));
            entity.setCustomNameVisible(o.name_visible == null || o.name_visible);
        } else if (o.name_visible != null) {
            entity.setCustomNameVisible(o.name_visible);
        }
        if (o.glowing != null) {
            entity.setGlowingTag(o.glowing);
        }
        if (o.silent != null) {
            entity.setSilent(o.silent);
        }
        if (o.no_gravity != null) {
            entity.setNoGravity(o.no_gravity);
        }
        if (o.invulnerable != null) {
            entity.setPermanentlyInvulnerable(o.invulnerable);
        }
        if (o.fire_seconds != null && o.fire_seconds > 0) {
            entity.igniteForTicks(o.fire_seconds * 20);
        }
        if (o.yaw != null) {
            entity.setYRot(o.yaw);
            entity.setYHeadRot(o.yaw);
            if (living != null) {
                living.setYBodyRot(o.yaw);
            }
        }
        if (o.pitch != null) {
            entity.setXRot(o.pitch);
        }
        if (o.velocity != null) {
            entity.setDeltaMovement(o.velocity.x, o.velocity.y, o.velocity.z);
        }

        if (o.no_ai != null) {
            if (mob != null) mob.setNoAi(o.no_ai); else skip.add("no_ai");
        }
        if (Boolean.TRUE.equals(o.persistent)) {
            if (mob != null) mob.setPersistenceRequired(); else skip.add("persistent");
        }
        if (o.baby != null) {
            if (mob != null) mob.setBaby(o.baby);
            if (mob == null || mob.isBaby() != o.baby) skip.add("baby");
        }

        if (o.max_health != null || o.health != null) {
            if (living != null) {
                if (o.max_health != null) {
                    AttributeInstance maxHealth = living.getAttribute(Attributes.MAX_HEALTH);
                    if (maxHealth != null) maxHealth.setBaseValue(o.max_health); else skip.add("max_health");
                }
                living.setHealth((float) (o.health != null ? o.health : living.getMaxHealth()));
            } else {
                skip.add("health");
            }
        }
        if (o.equipment != null) {
            applyEquipment(o, living, mob, skip);
        }
        if (o.effects != null) {
            if (living != null) {
                for (EffectSpec effect : o.effects) {
                    int seconds = effect.duration_seconds != null ? effect.duration_seconds : EffectSpec.DEFAULT_SECONDS;
                    int amplifier = effect.amplifier != null ? effect.amplifier : 0;
                    boolean particles = effect.particles == null || effect.particles;
                    living.addEffect(new MobEffectInstance(effect(effect.id), seconds * 20, amplifier, false, particles));
                }
            } else {
                skip.add("effects");
            }
        }

        if (o.variant != null && !setFirstComponent(entity, VARIANT_COMPONENTS, o.variant, world, "variant", typeId)) {
            skip.add("variant");
        }
        if (o.color != null && !setFirstComponent(entity, COLOR_COMPONENTS, o.color, world, "color", typeId)) {
            skip.add("color");
        }
        if (o.profession != null || o.villager_level != null) {
            if (entity instanceof VillagerDataHolder villager) {
                VillagerData data = villager.getVillagerData();
                if (o.profession != null) data = data.withProfession(profession(o.profession));
                if (o.villager_level != null) data = data.withLevel(o.villager_level);
                villager.setVillagerData(data);
            } else {
                skip.add("profession");
            }
        }
        if (o.size != null) {
            if (entity instanceof Slime slime) slime.setSize(o.size, true); else skip.add("size");
        }
        if (o.charged != null) {
            if (entity instanceof Creeper creeper) {
                creeper.getEntityData().set(Creeper.DATA_IS_POWERED, o.charged);
            } else {
                skip.add("charged");
            }
        }
        if (o.tamed_by != null) {
            applyTamedBy(entity, o.tamed_by, world, skip);
        }
    }

    private static void applyEquipment(SpawnOptions o, LivingEntity living, Mob mob, Ignored skip) {
        if (living == null) {
            skip.add("equipment");
            return;
        }
        for (Map.Entry<String, String> entry : o.equipment.entrySet()) {
            EquipmentSlot slot = EquipmentSlot.byName(entry.getKey());
            if (living instanceof ArmorStand stand && slot.getType() == EquipmentSlot.Type.HAND) {
                stand.setShowArms(true); // stands have no arms by default and refuse hand items without them
            }
            if (!living.canUseSlot(slot)) {
                skip.add("equipment." + entry.getKey());
                continue;
            }
            living.setItemSlot(slot, new ItemStack(item(entry.getValue())));
            if (mob != null) {
                mob.setDropChance(slot, Boolean.TRUE.equals(o.drop_equipment) ? 1.0f : 0.0f);
            }
        }
    }

    private static void applyTamedBy(Entity entity, String playerName, ServerLevel world, Ignored skip) {
        if (!(entity instanceof TamableAnimal) && !(entity instanceof AbstractHorse)) {
            skip.add("tamed_by");
            return;
        }
        ServerPlayer player = world.getServer().getPlayerList().getPlayerByName(playerName);
        if (player == null) {
            throw new IllegalArgumentException("Invalid tamed_by: player '" + playerName + "' is not online");
        }
        if (entity instanceof TamableAnimal tameable) {
            tameable.tame(player);
        } else {
            ((AbstractHorse) entity).tameWithName(player);
        }
    }

    private static boolean setFirstComponent(Entity entity, List<DataComponentType<?>> candidates, String raw,
                                             ServerLevel world, String option, String typeId) {
        RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, world.registryAccess());
        for (DataComponentType<?> type : candidates) {
            if (entity.get(type) != null) {
                setComponent(entity, type, raw, ops, option, typeId);
                return true;
            }
        }
        return false;
    }

    private static <T> void setComponent(Entity entity, DataComponentType<T> type, String raw,
                                         RegistryOps<JsonElement> ops, String option, String typeId) {
        T value = type.codecOrThrow().parse(ops, new JsonPrimitive(raw))
            .getOrThrow(message -> new IllegalArgumentException(
                "Invalid " + option + " '" + raw + "' for " + typeId + ": " + message));
        entity.setComponent(type, value);
    }

    private static Item item(String id) {
        Identifier identifier = Identifier.tryParse(id);
        if (identifier == null || !BuiltInRegistries.ITEM.containsKey(identifier)) {
            throw new IllegalArgumentException("Invalid item: " + id);
        }
        return BuiltInRegistries.ITEM.getValue(identifier);
    }

    private static Holder<MobEffect> effect(String id) {
        return Optional.ofNullable(Identifier.tryParse(id))
            .flatMap(BuiltInRegistries.MOB_EFFECT::get)
            .<Holder<MobEffect>>map(entry -> entry)
            .orElseThrow(() -> new IllegalArgumentException("Invalid effect: " + id));
    }

    private static Holder<VillagerProfession> profession(String id) {
        return Optional.ofNullable(Identifier.tryParse(id))
            .flatMap(BuiltInRegistries.VILLAGER_PROFESSION::get)
            .<Holder<VillagerProfession>>map(entry -> entry)
            .orElseThrow(() -> new IllegalArgumentException("Invalid profession: " + id));
    }

    @FunctionalInterface
    private interface Ignored {
        void add(String option);
    }
}
