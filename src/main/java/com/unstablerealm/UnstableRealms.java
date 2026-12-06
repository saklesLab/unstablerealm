package com.unstablerealm;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.command.CommandSource;
import net.minecraft.command.argument.IdentifierArgumentType;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.LightningEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.TntEntity;
import net.minecraft.entity.attribute.EntityAttributeInstance;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.passive.WolfEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.projectile.ArrowEntity;
import net.minecraft.entity.projectile.WindChargeEntity;
import net.minecraft.entity.projectile.WitherSkullEntity;
import net.minecraft.item.FishingRodItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.Rarity;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.random.Random;
import net.minecraft.world.Heightmap;
import net.minecraft.world.World;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

/**
 * Unstable Orbitals - stage 1 (v0.2). Everything lives in this one file as nested classes
 * so it is easy to upload from a phone. Mod id: unstable_orbitals.
 */
public class UnstableRealms implements ModInitializer {
    public static final String MOD_ID = "unstable_orbitals";
    public static final Logger LOGGER = LoggerFactory.getLogger("UnstableOrbitals");

    @Override
    public void onInitialize() {
        Config.load();
        SpentStore.load();
        ModItems.register();
        Scheduler.init();
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                UnstableCommand.register(dispatcher));
        LOGGER.info("Unstable Orbitals loaded (stage 1: orbital rods).");
    }

    // ------------------------------------------------------------------ scheduler

    /** Server-tick scheduler: spreads heavy work over many ticks. Server thread only. */
    public static final class Scheduler {
        private record Task(long runAt, Runnable action) {}

        private static final List<Task> TASKS = new ArrayList<>();
        private static long now = 0;

        private Scheduler() {}

        public static void init() {
            ServerTickEvents.END_SERVER_TICK.register(server -> {
                now++;
                if (TASKS.isEmpty()) return;
                List<Task> due = new ArrayList<>();
                Iterator<Task> it = TASKS.iterator();
                while (it.hasNext()) {
                    Task t = it.next();
                    if (t.runAt() <= now) {
                        due.add(t);
                        it.remove();
                    }
                }
                for (Task t : due) {
                    try {
                        t.action().run();
                    } catch (Throwable e) {
                        UnstableRealms.LOGGER.error("Scheduled orbital task failed", e);
                    }
                }
            });
            ServerLifecycleEvents.SERVER_STOPPING.register(server -> TASKS.clear());
        }

        public static void later(int delayTicks, Runnable action) {
            TASKS.add(new Task(now + Math.max(1, delayTicks), action));
        }
    }

    /** Who may run admin commands (op level gamemaster). */
    public static final class Perms {
        private Perms() {}

        public static Predicate<ServerCommandSource> admin() {
            return CommandManager.requirePermissionLevel(CommandManager.GAMEMASTERS_CHECK);
        }
    }

    /** Teleport helper using the vanilla /tp command (works in the right dimension). */
    public static final class Tp {
        private Tp() {}

        public static void to(MinecraftServer server, String dimensionId, ServerPlayerEntity p, double x, double y, double z) {
            String cmd = String.format(Locale.ROOT, "execute in %s run tp %s %.2f %.2f %.2f",
                    dimensionId, p.getUuidAsString(), x, y, z);
            server.getCommandManager().parseAndExecute(server.getCommandSource(), cmd);
        }
    }

    // ------------------------------------------------------------------ config

    /** All tunables. File: config/unstable_orbitals.json (created on first launch, /unstable reload). */
    public static final class Config {
        private static Config instance = new Config();
        public static Config get() { return instance; }

        // general
        public int maxCastRange = 128;
        public List<String> disabledWorlds = new ArrayList<>();
        public List<String> protectedBlocks = new ArrayList<>(List.of(
                "minecraft:bedrock", "minecraft:barrier", "minecraft:command_block",
                "minecraft:chain_command_block", "minecraft:repeating_command_block",
                "minecraft:structure_block", "minecraft:jigsaw"));
        public Map<String, Boolean> enabled = new LinkedHashMap<>();
        public Map<String, Integer> cooldownSeconds = new LinkedHashMap<>();

        // nuke
        public int nukeDefaultRings = 10;
        public double nukeRadius = 32;          // radius of 10 rings; more rings = wider
        public double nukeHeight = 80;
        public double nukeSpacing = 1.7;        // blocks between TNT on a ring (10 rings ~ 600 TNT)
        public double nukeSkipChance = 0.06;
        public int nukeChargeTicks = 30;        // the single charge hovers, then bursts into rings
        public int nukeFuseTicks = 88;
        public int nukeMaxTnt = 1500;
        public int nukeBatch = 150;

        // stab
        public int stabMaxCharges = 192;
        public int stabStep = 2;
        public int stabPerTick = 6;
        public int stabStartDelayTicks = 6;
        public double stabJitter = 1.0;

        // wolves
        public int wolfMax = 100;
        public int wolfBatch = 10;
        public double wolfTargetRange = 48;
        public double wolfHealth = 20;
        public double wolfDamage = 6;
        public int wolfLifetimeTicks = 300;
        public int wolfEffectAmplifier = 1;
        public double wolfFallHeight = 30;
        public boolean wolfArmor = true;

        // wither
        public int witherMaxSkulls = 1000;
        public double witherBallHeight = 50;
        public int witherBallTicks = 60;
        public int witherPerTick = 4;
        public double witherSpeed = 1.0;

        // railgun
        public int railgunMaxArrows = 1000;
        public double railgunHeight = 40;
        public int railgunPerTick = 20;
        public double railgunSpeed = 3.0;
        public double railgunSpread = 3.0;
        public int railgunLifetimeTicks = 100;

        // mob
        public int mobMaxAmount = 200;
        public double mobFallHeight = 60;
        public double mobSpread = 6;
        public boolean mobFallDamage = false;

        // wind charge
        public int windCount = 24;
        public double windRingRadius = 4;

        // stasis aim
        public int stasisAimSearchUp = 8;

        // mafia
        public int mafiaGraceSeconds = 3;
        public int mafiaMaxNames = 100;

        // chunk eater
        public int chunkEaterTnt = 250;
        public int chunkEaterDelayTicks = 100;
        public int chunkEaterLayersPerTick = 8;

        // lightning
        public int lightningStrikes = 12;
        public double lightningRadius = 12;
        public int lightningDelayTicks = 5;

        public Config() {
            for (OrbitalType t : OrbitalType.values()) {
                enabled.put(t.commandId, true);
                cooldownSeconds.put(t.commandId, 30);
            }
        }

        public boolean isEnabled(OrbitalType t) { return enabled.getOrDefault(t.commandId, true); }
        public int cooldownTicks(OrbitalType t) { return Math.max(0, cooldownSeconds.getOrDefault(t.commandId, 30)) * 20; }

        public static void load() {
            Path path = FabricLoader.getInstance().getConfigDir().resolve("unstable_orbitals.json");
            Gson gson = new GsonBuilder().setPrettyPrinting().create();
            try {
                if (Files.exists(path)) {
                    try (Reader reader = Files.newBufferedReader(path)) {
                        Config loaded = gson.fromJson(reader, Config.class);
                        if (loaded != null) instance = loaded;
                    }
                }
                Files.writeString(path, gson.toJson(instance));
            } catch (Exception e) {
                UnstableRealms.LOGGER.error("Could not load unstable_orbitals.json, keeping previous values", e);
            }
        }
    }

    // ------------------------------------------------------------------ spent rods (anti-duplication)

    /** Remembers the IDs of used one-shot rods so duplicated copies fail. Saved to disk. */
    public static final class SpentStore {
        private static final Set<String> SPENT = new HashSet<>();

        private SpentStore() {}

        private static Path file() {
            return FabricLoader.getInstance().getConfigDir().resolve("unstable_orbitals_spent.json");
        }

        public static void load() {
            SPENT.clear();
            try {
                Path p = file();
                if (Files.exists(p)) {
                    try (Reader r = Files.newBufferedReader(p)) {
                        String[] arr = new Gson().fromJson(r, String[].class);
                        if (arr != null) SPENT.addAll(List.of(arr));
                    }
                }
            } catch (Exception e) {
                UnstableRealms.LOGGER.error("Could not read spent rods file", e);
            }
        }

        public static boolean isSpent(String id) { return !id.isEmpty() && SPENT.contains(id); }

        public static void markSpent(String id) {
            if (id.isEmpty()) return;
            SPENT.add(id);
            try {
                Files.writeString(file(), new GsonBuilder().setPrettyPrinting().create().toJson(SPENT.toArray(new String[0])));
            } catch (Exception e) {
                UnstableRealms.LOGGER.error("Could not save spent rods file", e);
            }
        }
    }

    // ------------------------------------------------------------------ orbital types

    /** Orbitals in this stage. Rod item id = unstable_orbitals:orbital_<commandId>_rod */
    public enum OrbitalType {
        NUKE("nuke", "Nuke Shot", Formatting.RED, "Rings of TNT rain from a charge high above."),
        STAB("stab", "Stab Shot", Formatting.DARK_RED, "A narrow shaft blasted straight down."),
        WOLVES("wolves", "Wolf Cannon", Formatting.GRAY, "Armored attack wolves fall from the sky."),
        WITHER("wither", "Wither Cannon", Formatting.DARK_AQUA, "A ball of wither skulls rains down."),
        RAILGUN("railgun", "Railgun Shot", Formatting.WHITE, "A dense hail of fast arrows from above."),
        MOB("mob", "Mob Shot", Formatting.GOLD, "Drops a chosen mob from the sky."),
        WIND_CHARGE("wind_charge", "Wind Charge Shot", Formatting.AQUA, "A ring of wind charges around you."),
        STASIS_AIM("stasis_aim", "Stasis Aim", Formatting.LIGHT_PURPLE, "Teleports you to the spot you aim at."),
        MAFIA("mafia", "Mafia Shot", Formatting.DARK_PURPLE, "Sends the listed players into the void."),
        CHUNK_EATER("chunk_eater", "Chunk Eater", Formatting.DARK_GRAY, "Rains TNT, then erases the chunk."),
        LIGHTNING("lightning", "Lightning Shot", Formatting.YELLOW, "Lightning strikes around the target.");

        public final String commandId;
        public final String displayName;
        public final Formatting color;
        public final String description;

        OrbitalType(String commandId, String displayName, Formatting color, String description) {
            this.commandId = commandId;
            this.displayName = displayName;
            this.color = color;
            this.description = description;
        }

        public String itemName() { return "orbital_" + commandId + "_rod"; }

        public static OrbitalType byCommandId(String id) {
            String s = id.toLowerCase(Locale.ROOT);
            for (OrbitalType t : values()) if (t.commandId.equals(s)) return t;
            return null;
        }

        public static List<String> ids() {
            List<String> out = new ArrayList<>();
            for (OrbitalType t : values()) out.add(t.commandId);
            return out;
        }
    }

    /** Dispatcher. Each orbital returns null on success or a short error message. */
    public static final class Orbitals {
        private Orbitals() {}

        public static String fire(OrbitalType type, ServerWorld w, ServerPlayerEntity caster, Vec3d t, NbtCompound data) {
            return switch (type) {
                case NUKE -> NukeOrbital.fire(w, caster, t, data);
                case STAB -> StabOrbital.fire(w, caster, t);
                case WOLVES -> WolvesOrbital.fire(w, caster, t, data);
                case WITHER -> WitherOrbital.fire(w, caster, t, data);
                case RAILGUN -> RailgunOrbital.fire(w, caster, t, data);
                case MOB -> MobOrbital.fire(w, caster, t, data);
                case WIND_CHARGE -> WindOrbital.fire(w, caster);
                case STASIS_AIM -> StasisAimOrbital.fire(w, caster, t);
                case MAFIA -> MafiaOrbital.fire(w, caster, data);
                case CHUNK_EATER -> ChunkEaterOrbital.fire(w, caster, t);
                case LIGHTNING -> LightningOrbital.fire(w, caster, t);
            };
        }
    }

    // ------------------------------------------------------------------ orbitals

    /** One TNT charge hovers high above, bursts into uneven concentric rings that all detonate on the same tick. */
    public static final class NukeOrbital {
        private NukeOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t, NbtCompound data) {
            Config c = Config.get();
            int rings = Math.max(1, data.getInt("rings").orElse(c.nukeDefaultRings));
            double cx = t.x, cy = t.y + c.nukeHeight, cz = t.z;

            TntEntity charge = new TntEntity(w, cx, cy, cz, caster);
            charge.setFuse(100000);
            charge.setNoGravity(true);
            charge.setVelocity(0, 0, 0);
            w.spawnEntity(charge);
            w.spawnParticles(ParticleTypes.FLAME, cx, cy, cz, 40, 0.5, 0.5, 0.5, 0.05);

            Scheduler.later(Math.max(1, c.nukeChargeTicks), () -> {
                charge.discard();
                burst(w, caster, cx, cy, cz, rings);
            });
            return null;
        }

        private static void burst(ServerWorld w, ServerPlayerEntity caster, double cx, double cy, double cz, int rings) {
            Config c = Config.get();
            Random rnd = w.getRandom();
            List<double[]> targets = new ArrayList<>();
            double step = c.nukeRadius / 10.0;
            for (int ring = 1; ring <= rings && targets.size() < c.nukeMaxTnt; ring++) {
                double radius = step * ring;
                int count = Math.max(6, (int) Math.round(2 * Math.PI * radius / Math.max(0.8, c.nukeSpacing)));
                double offset = rnd.nextDouble() * Math.PI * 2;
                for (int k = 0; k < count && targets.size() < c.nukeMaxTnt; k++) {
                    if (rnd.nextDouble() < c.nukeSkipChance) continue;
                    double ang = offset + Math.PI * 2 * k / count + (rnd.nextDouble() - 0.5) * 0.15;
                    double r = radius + (rnd.nextDouble() - 0.5) * c.nukeSpacing;
                    targets.add(new double[]{Math.cos(ang) * r, Math.sin(ang) * r});
                }
            }
            int batch = Math.max(1, c.nukeBatch);
            int batches = (targets.size() + batch - 1) / batch;
            for (int b = 0; b < batches; b++) {
                final int start = b * batch;
                final int fuse = Math.max(1, c.nukeFuseTicks - b);   // later batches get shorter fuses: all explode together
                Scheduler.later(1 + b, () -> {
                    int end = Math.min(targets.size(), start + batch);
                    for (int i = start; i < end; i++) {
                        double[] d = targets.get(i);
                        TntEntity tnt = new TntEntity(w, cx, cy, cz, caster);
                        tnt.setFuse(fuse);
                        tnt.setVelocity(d[0] * 0.025, 0, d[1] * 0.025);   // drifts outward to its ring while falling
                        w.spawnEntity(tnt);
                    }
                });
            }
        }
    }

    /** A narrow, slightly irregular shaft: one TNT every 2 blocks with 1-tick fuses, top to bottom. */
    public static final class StabOrbital {
        private StabOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t) {
            Config c = Config.get();
            double x = t.x, z = t.z;
            double top = t.y + 1;
            int bottom = w.getBottomY() + 1;
            int step = Math.max(1, c.stabStep);
            int charges = (int) Math.min(c.stabMaxCharges, Math.max(1, (top - bottom) / step));
            Random rnd = w.getRandom();
            for (double y = top + 60; y > top; y -= 2) {
                w.spawnParticles(ParticleTypes.CLOUD, x, y, z, 1, 0.1, 0, 0.1, 0);
            }
            Scheduler.later(Math.max(1, c.stabStartDelayTicks), () -> shaft(w, caster, x, z, top, step, charges, 0, rnd));
            return null;
        }

        private static void shaft(ServerWorld w, ServerPlayerEntity caster, double x, double z, double top,
                                  int step, int charges, int index, Random rnd) {
            Config c = Config.get();
            int end = Math.min(charges, index + Math.max(1, c.stabPerTick));
            for (int i = index; i < end; i++) {
                double y = top - i * (double) step;
                double px = x + (rnd.nextDouble() - 0.5) * 2 * c.stabJitter;
                double pz = z + (rnd.nextDouble() - 0.5) * 2 * c.stabJitter;
                TntEntity tnt = new TntEntity(w, px, y, pz, caster);
                tnt.setFuse(1);
                tnt.setVelocity(0, 0, 0);
                w.spawnEntity(tnt);
            }
            if (end < charges) {
                final int next = end;
                Scheduler.later(1, () -> shaft(w, caster, x, z, top, step, charges, next, rnd));
            }
        }
    }

    /** Armored wolves fall on the target, hunt the nearest player (not the caster) and despawn. */
    public static final class WolvesOrbital {
        private WolvesOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t, NbtCompound data) {
            Config c = Config.get();
            int count = Math.min(data.getInt("wolf").orElse(20), c.wolfMax);
            int per = Math.max(1, c.wolfBatch);
            Random rnd = w.getRandom();
            PlayerEntity victim = w.getClosestPlayer(t.x, t.y, t.z, c.wolfTargetRange, e -> e != caster);

            for (int b = 0; b * per < count; b++) {
                final int start = b * per;
                Scheduler.later(1 + b, () -> {
                    int end = Math.min(count, start + per);
                    for (int i = start; i < end; i++) {
                        WolfEntity wolf = EntityType.WOLF.create(w, SpawnReason.COMMAND);
                        if (wolf == null) continue;
                        double ang = rnd.nextDouble() * Math.PI * 2;
                        double dist = 1 + rnd.nextDouble() * 6;
                        wolf.setPosition(t.x + Math.cos(ang) * dist, t.y + c.wolfFallHeight, t.z + Math.sin(ang) * dist);
                        wolf.setYaw(rnd.nextFloat() * 360f);
                        setAttr(wolf.getAttributeInstance(EntityAttributes.MAX_HEALTH), c.wolfHealth);
                        wolf.setHealth((float) c.wolfHealth);
                        setAttr(wolf.getAttributeInstance(EntityAttributes.ATTACK_DAMAGE), c.wolfDamage);
                        wolf.addStatusEffect(new StatusEffectInstance(StatusEffects.SPEED, c.wolfLifetimeTicks + 40, c.wolfEffectAmplifier));
                        wolf.addStatusEffect(new StatusEffectInstance(StatusEffects.STRENGTH, c.wolfLifetimeTicks + 40, c.wolfEffectAmplifier));
                        wolf.addStatusEffect(new StatusEffectInstance(StatusEffects.RESISTANCE, 50, 4));   // survive the fall
                        if (c.wolfArmor) wolf.equipStack(EquipmentSlot.BODY, new ItemStack(Items.WOLF_ARMOR));
                        if (victim != null) wolf.setTarget(victim);
                        w.spawnEntity(wolf);
                        Scheduler.later(c.wolfLifetimeTicks, wolf::discard);
                    }
                });
            }
            return null;
        }

        private static void setAttr(EntityAttributeInstance attr, double value) {
            if (attr != null) attr.setBaseValue(value);
        }
    }

    /** A ball of particles spins high above, then real wither skulls rain down in a steady stream. */
    public static final class WitherOrbital {
        private WitherOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t, NbtCompound data) {
            Config c = Config.get();
            int skulls = Math.min(data.getInt("skulls").orElse(100), c.witherMaxSkulls);
            int per = Math.max(1, c.witherPerTick);
            double bx = t.x, by = t.y + c.witherBallHeight, bz = t.z;
            Random rnd = w.getRandom();

            for (int i = 0; i < c.witherBallTicks; i += 2) {
                final int tick = i;
                Scheduler.later(1 + i, () -> {
                    for (int a = 0; a < 10; a++) {
                        double ang = tick * 0.35 + a * Math.PI / 5;
                        w.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, bx + Math.cos(ang) * 3, by + Math.sin(ang * 2) * 1.5, bz + Math.sin(ang) * 3, 1, 0, 0, 0, 0);
                    }
                });
            }
            for (int b = 0; b * per < skulls; b++) {
                final int start = b * per;
                Scheduler.later(c.witherBallTicks + 1 + b, () -> {
                    int end = Math.min(skulls, start + per);
                    for (int i = start; i < end; i++) {
                        WitherSkullEntity skull = EntityType.WITHER_SKULL.create(w, SpawnReason.COMMAND);
                        if (skull == null) continue;
                        double sx = bx + (rnd.nextDouble() - 0.5) * 6;
                        double sz = bz + (rnd.nextDouble() - 0.5) * 6;
                        double dx = (t.x + (rnd.nextDouble() - 0.5) * 8) - sx;
                        double dy = t.y - by;
                        double dz = (t.z + (rnd.nextDouble() - 0.5) * 8) - sz;
                        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
                        skull.setOwner(caster);
                        skull.setPosition(sx, by, sz);
                        skull.setVelocity(dx / len * c.witherSpeed, dy / len * c.witherSpeed, dz / len * c.witherSpeed);
                        w.spawnEntity(skull);
                    }
                });
            }
            return null;
        }
    }

    /** Dense hail of fast arrows from above. Arrows are removed after a short lifetime. */
    public static final class RailgunOrbital {
        private RailgunOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t, NbtCompound data) {
            Config c = Config.get();
            int arrows = Math.min(data.getInt("arrows").orElse(200), c.railgunMaxArrows);
            int per = Math.max(1, c.railgunPerTick);
            Random rnd = w.getRandom();
            for (int b = 0; b * per < arrows; b++) {
                final int start = b * per;
                Scheduler.later(1 + b, () -> {
                    int end = Math.min(arrows, start + per);
                    for (int i = start; i < end; i++) {
                        ArrowEntity arrow = EntityType.ARROW.create(w, SpawnReason.COMMAND);
                        if (arrow == null) continue;
                        double sx = t.x + (rnd.nextDouble() - 0.5) * 2 * c.railgunSpread;
                        double sz = t.z + (rnd.nextDouble() - 0.5) * 2 * c.railgunSpread;
                        arrow.setOwner(caster);
                        arrow.setPosition(sx, t.y + c.railgunHeight, sz);
                        arrow.setVelocity(0, -c.railgunSpeed, 0);
                        w.spawnEntity(arrow);
                        Scheduler.later(c.railgunLifetimeTicks, arrow::discard);
                    }
                });
            }
            return null;
        }
    }

    /** Drops N copies of any summonable entity from the sky, in small batches. */
    public static final class MobOrbital {
        private static final int PER_TICK = 20;

        private MobOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t, NbtCompound data) {
            Config c = Config.get();
            String raw = data.getString("mob_type").orElse("");
            int amount = Math.min(data.getInt("mob_amount").orElse(1), c.mobMaxAmount);
            Identifier id = Identifier.tryParse(raw);
            if (id == null || !Registries.ENTITY_TYPE.containsId(id)) return "This rod has no valid mob type.";
            EntityType<?> type = Registries.ENTITY_TYPE.get(id);
            if (!type.isSummonable()) return "That entity cannot be summoned.";

            Random rnd = w.getRandom();
            for (int batch = 0; batch * PER_TICK < amount; batch++) {
                final int start = batch * PER_TICK;
                Scheduler.later(1 + batch, () -> {
                    int end = Math.min(amount, start + PER_TICK);
                    for (int i = start; i < end; i++) {
                        Entity e = type.create(w, SpawnReason.COMMAND);
                        if (e == null) continue;
                        double ang = rnd.nextDouble() * Math.PI * 2;
                        double dist = rnd.nextDouble() * c.mobSpread;
                        e.setPosition(t.x + Math.cos(ang) * dist, t.y + c.mobFallHeight, t.z + Math.sin(ang) * dist);
                        e.setYaw(rnd.nextFloat() * 360f);
                        w.spawnEntity(e);
                        if (!c.mobFallDamage && e instanceof LivingEntity le) {
                            le.addStatusEffect(new StatusEffectInstance(StatusEffects.RESISTANCE, 400, 4));
                        }
                    }
                });
            }
            return null;
        }
    }

    /** Basic version: a ring of wind charges drops around the user and explodes nearby. */
    public static final class WindOrbital {
        private WindOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster) {
            Config c = Config.get();
            double cx = caster.getX(), cy = caster.getY() + 2, cz = caster.getZ();
            for (int i = 0; i < c.windCount; i++) {
                final int idx = i;
                Scheduler.later(1 + i / 6, () -> {
                    WindChargeEntity wc = EntityType.WIND_CHARGE.create(w, SpawnReason.COMMAND);
                    if (wc == null) return;
                    double ang = Math.PI * 2 * idx / Math.max(1, c.windCount);
                    wc.setOwner(caster);
                    wc.setPosition(cx + Math.cos(ang) * c.windRingRadius, cy, cz + Math.sin(ang) * c.windRingRadius);
                    wc.setVelocity(-Math.cos(ang) * 0.3, -0.6, -Math.sin(ang) * 0.3);
                    w.spawnEntity(wc);
                });
            }
            return null;
        }
    }

    /** Teleports the user to the spot they are aiming at (finds a safe 2-block-high spot nearby). */
    public static final class StasisAimOrbital {
        private StasisAimOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t) {
            Config c = Config.get();
            BlockPos base = BlockPos.ofFloored(t.x, t.y, t.z);
            for (int dy = 0; dy <= c.stasisAimSearchUp; dy++) {
                for (int dx = 0; dx >= -1 && dx <= 1; dx = dx == 0 ? 1 : (dx == 1 ? -1 : 2)) {
                    for (int dz = 0; dz >= -1 && dz <= 1; dz = dz == 0 ? 1 : (dz == 1 ? -1 : 2)) {
                        BlockPos p = base.add(dx, dy, dz);
                        if (w.getBlockState(p).isAir() && w.getBlockState(p.up()).isAir()) {
                            Tp.to(w.getServer(), w.getRegistryKey().getValue().toString(), caster,
                                    p.getX() + 0.5, p.getY(), p.getZ() + 0.5);
                            return null;
                        }
                    }
                }
            }
            return "No safe landing spot there.";
        }
    }

    /** After a warning, sends every listed online player (not the caster) far below the world. */
    public static final class MafiaOrbital {
        private MafiaOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, NbtCompound data) {
            Config c = Config.get();
            MinecraftServer server = w.getServer();
            List<UUID> victims = new ArrayList<>();
            for (String n : data.getString("players").orElse("").split(",")) {
                if (n.isBlank()) continue;
                ServerPlayerEntity p = server.getPlayerManager().getPlayer(n.trim());
                if (p != null && p != caster) {
                    victims.add(p.getUuid());
                    p.sendMessage(Text.literal("The ground gives way...").formatted(Formatting.DARK_RED), true);
                }
            }
            if (victims.isEmpty()) return "None of the listed players are online.";

            String dim = w.getRegistryKey().getValue().toString();
            int voidY = w.getBottomY() - 70;
            Scheduler.later(Math.max(1, c.mafiaGraceSeconds * 20), () -> {
                for (UUID id : victims) {
                    ServerPlayerEntity p = server.getPlayerManager().getPlayer(id);
                    if (p == null || !p.isAlive()) continue;
                    Tp.to(server, dim, p, p.getX(), voidY, p.getZ());
                }
            });
            return null;
        }
    }

    /** Warns, rains TNT on the chunk, then erases every block not in protectedBlocks (top down). */
    public static final class ChunkEaterOrbital {
        private static final int TNT_PER_TICK = 25;

        private ChunkEaterOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t) {
            Config c = Config.get();
            ChunkPos cp = new ChunkPos(BlockPos.ofFloored(t.x, t.y, t.z));
            int sx = cp.getStartX(), sz = cp.getStartZ();
            for (ServerPlayerEntity p : w.getPlayers()) {
                p.sendMessage(Text.literal("WARNING: Chunk Eater inbound at chunk " + cp.x + ", " + cp.z)
                        .formatted(Formatting.RED, Formatting.BOLD), false);
            }
            Random rnd = w.getRandom();
            int batches = (int) Math.ceil(c.chunkEaterTnt / (double) TNT_PER_TICK);
            for (int b = 0; b < batches; b++) {
                final int start = b * TNT_PER_TICK;
                Scheduler.later(1 + b, () -> {
                    int end = Math.min(c.chunkEaterTnt, start + TNT_PER_TICK);
                    for (int i = start; i < end; i++) {
                        TntEntity tnt = new TntEntity(w, sx + rnd.nextDouble() * 16, t.y + 50, sz + rnd.nextDouble() * 16, caster);
                        tnt.setFuse(40 + rnd.nextInt(40));
                        w.spawnEntity(tnt);
                    }
                });
            }
            Set<String> protectedIds = new HashSet<>(c.protectedBlocks);
            int maxY = w.getBottomY() + w.getHeight() - 1;
            Scheduler.later(Math.max(1, c.chunkEaterDelayTicks),
                    () -> eat(w, sx, sz, maxY, w.getBottomY(), Math.max(1, c.chunkEaterLayersPerTick), protectedIds));
            return null;
        }

        private static void eat(ServerWorld w, int sx, int sz, int y, int minY, int layersPerTick, Set<String> prot) {
            BlockPos.Mutable m = new BlockPos.Mutable();
            int done = 0;
            while (y >= minY && done < layersPerTick) {
                for (int x = sx; x < sx + 16; x++) {
                    for (int z = sz; z < sz + 16; z++) {
                        m.set(x, y, z);
                        BlockState s = w.getBlockState(m);
                        if (s.isAir()) continue;
                        if (prot.contains(Registries.BLOCK.getId(s.getBlock()).toString())) continue;
                        w.setBlockState(m, Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS);
                    }
                }
                y--;
                done++;
            }
            if (y >= minY) {
                final int next = y;
                Scheduler.later(1, () -> eat(w, sx, sz, next, minY, layersPerTick, prot));
            }
        }
    }

    /** Lightning strikes scattered around the target. */
    public static final class LightningOrbital {
        private LightningOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t) {
            Config c = Config.get();
            Random rnd = w.getRandom();
            for (int i = 0; i < c.lightningStrikes; i++) {
                double ang = rnd.nextDouble() * Math.PI * 2;
                double dist = rnd.nextDouble() * c.lightningRadius;
                double x = t.x + Math.cos(ang) * dist;
                double z = t.z + Math.sin(ang) * dist;
                Scheduler.later(1 + i * Math.max(1, c.lightningDelayTicks), () -> {
                    LightningEntity bolt = EntityType.LIGHTNING_BOLT.create(w, SpawnReason.COMMAND);
                    if (bolt == null) return;
                    double y = w.getTopY(Heightmap.Type.MOTION_BLOCKING, (int) Math.floor(x), (int) Math.floor(z));
                    bolt.setPosition(x, y, z);
                    w.spawnEntity(bolt);
                });
            }
            return null;
        }
    }

    // ------------------------------------------------------------------ items

    /** Registers one 1-durability fishing-rod item per orbital type. */
    public static final class ModItems {
        private static final Map<OrbitalType, Item> RODS = new EnumMap<>(OrbitalType.class);

        private ModItems() {}

        public static Item get(OrbitalType type) { return RODS.get(type); }

        public static void register() {
            for (OrbitalType type : OrbitalType.values()) {
                Identifier id = Identifier.of(UnstableRealms.MOD_ID, type.itemName());
                RegistryKey<Item> key = RegistryKey.of(RegistryKeys.ITEM, id);
                Item.Settings settings = new Item.Settings()
                        .registryKey(key)
                        .maxDamage(1)
                        .rarity(Rarity.EPIC)
                        .component(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
                RODS.put(type, Registry.register(Registries.ITEM, key, new OrbitalRodItem(type, settings)));
            }
        }
    }

    /**
     * A fishing rod with 1 durability. Type = item type; parameters, rod id and the
     * one_time_use flag live in the CUSTOM_DATA component. The name and the vanilla
     * fishing-rod look are set on each stack, so renaming on an anvil changes nothing.
     * Casting is an instant raycast from your eyes up to maxCastRange.
     */
    public static class OrbitalRodItem extends FishingRodItem {
        private final OrbitalType type;

        public OrbitalRodItem(OrbitalType type, Item.Settings settings) {
            super(settings);
            this.type = type;
        }

        @Override
        public ActionResult use(World world, PlayerEntity user, Hand hand) {
            if (!(world instanceof ServerWorld sw) || !(user instanceof ServerPlayerEntity player)) {
                return ActionResult.SUCCESS;
            }
            Config cfg = Config.get();
            ItemStack stack = user.getStackInHand(hand);

            if (!cfg.isEnabled(type)) { player.sendMessage(Text.literal("This orbital is disabled.").formatted(Formatting.RED), true); return ActionResult.FAIL; }
            if (cfg.disabledWorlds.contains(sw.getRegistryKey().getValue().toString())) {
                player.sendMessage(Text.literal("Orbitals are disabled in this world.").formatted(Formatting.RED), true);
                return ActionResult.FAIL;
            }
            if (user.getItemCooldownManager().isCoolingDown(stack)) return ActionResult.FAIL;

            NbtCompound data = new NbtCompound();
            NbtComponent comp = stack.get(DataComponentTypes.CUSTOM_DATA);
            if (comp != null) data = comp.copyNbt();
            boolean oneTime = data.getBoolean("one_time_use").orElse(true);
            String rodId = data.getString("rod_id").orElse("");

            if (oneTime && SpentStore.isSpent(rodId)) {
                player.sendMessage(Text.literal("This orbital rod has already been spent.").formatted(Formatting.RED), true);
                return ActionResult.FAIL;
            }

            HitResult hit = user.raycast(cfg.maxCastRange, 0.0F, false);
            if (hit.getType() == HitResult.Type.MISS) {
                player.sendMessage(Text.literal("No target within " + cfg.maxCastRange + " blocks.").formatted(Formatting.RED), true);
                return ActionResult.FAIL;
            }

            String error = Orbitals.fire(type, sw, player, hit.getPos(), data);
            if (error != null) {
                player.sendMessage(Text.literal(error).formatted(Formatting.RED), true);
                return ActionResult.FAIL;
            }

            sw.playSound(null, player.getX(), player.getY(), player.getZ(),
                    SoundEvents.BLOCK_BEACON_ACTIVATE, SoundCategory.PLAYERS, 1.0F, 0.7F);
            player.sendMessage(Text.literal(type.displayName + " activated").formatted(type.color), true);

            if (oneTime) {
                SpentStore.markSpent(rodId);
                if (user.isCreative()) {
                    stack.decrement(1);   // creative players take no item damage, so remove it directly
                } else {
                    // 1 durability: this breaks the rod with the normal item-break sound and particles
                    stack.damage(1, user, hand == Hand.MAIN_HAND ? EquipmentSlot.MAINHAND : EquipmentSlot.OFFHAND);
                }
            } else {
                user.getItemCooldownManager().set(stack, cfg.cooldownTicks(type));
            }
            return ActionResult.SUCCESS;
        }

        /** Builds a rod stack: name, vanilla fishing-rod model, data, rod id and lore. */
        public static ItemStack create(OrbitalType type, boolean oneTime, NbtCompound params) {
            ItemStack stack = new ItemStack(ModItems.get(type));
            NbtCompound nbt = params.copy();
            nbt.putString("orbital", type.commandId);
            nbt.putBoolean("one_time_use", oneTime);
            nbt.putString("rod_id", UUID.randomUUID().toString());
            stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt));
            stack.set(DataComponentTypes.ITEM_NAME, Text.literal(type.displayName).formatted(type.color));
            stack.set(DataComponentTypes.ITEM_MODEL, Identifier.of("minecraft", "fishing_rod"));

            List<Text> lore = new ArrayList<>();
            lore.add(line(type.description, Formatting.GRAY));
            addInt(lore, nbt, "rings", "Rings");
            addInt(lore, nbt, "wolf", "Wolves");
            addInt(lore, nbt, "skulls", "Skulls");
            addInt(lore, nbt, "arrows", "Arrows");
            addInt(lore, nbt, "strikes", "Strikes");
            if (nbt.getString("mob_type").isPresent()) {
                lore.add(line("Mob: " + nbt.getString("mob_type").orElse("") + " x" + nbt.getInt("mob_amount").orElse(1), Formatting.GOLD));
            }
            if (nbt.getString("players").isPresent()) {
                lore.add(line("Targets: " + nbt.getString("players").orElse("").replace(",", ", "), Formatting.GOLD));
            }
            lore.add(line(oneTime ? "One use - breaks after firing" : "Reusable - cooldown applies", Formatting.DARK_GRAY));
            stack.set(DataComponentTypes.LORE, new LoreComponent(lore));
            return stack;
        }

        private static void addInt(List<Text> lore, NbtCompound nbt, String key, String label) {
            if (nbt.getInt(key).isPresent()) lore.add(line(label + ": " + nbt.getInt(key).orElse(0), Formatting.GOLD));
        }

        private static Text line(String s, Formatting f) {
            return Text.literal(s).formatted(f).styled(st -> st.withItalic(false));
        }
    }

    // ------------------------------------------------------------------ commands

    /**
     * /unstable orbitals nuke <rings> <amount> [breakable]
     * /unstable orbitals stab <amount> [breakable]
     * /unstable orbitals wolves <wolf> <amount> [breakable]
     * /unstable orbitals wither <wither_skulls> <amount> [breakable]
     * /unstable orbitals railgun <arrows> <amount> [breakable]
     * /unstable orbitals mob <mobtype> <mobamount> <amount> [breakable]
     * /unstable orbitals wind_charge <amount> [breakable]
     * /unstable orbitals stasis_aim [breakable]
     * /unstable orbitals mafia <player1> <player2> ...
     * /unstable orbitals chunk_eater <amount> [breakable]
     * /unstable orbitals lightning <strikes> <amount> [breakable]
     * /unstable orbitals list     /unstable reload
     * breakable true (default) = 1 durability, breaks after one use. false = reusable.
     */
    public static final class UnstableCommand {
        private static final SuggestionProvider<ServerCommandSource> MOBS =
                (ctx, builder) -> CommandSource.suggestIdentifiers(Registries.ENTITY_TYPE.getIds(), builder);

        private record Spec(String name, ArgumentType<?> type, SuggestionProvider<ServerCommandSource> suggest) {}

        private UnstableCommand() {}

        private static Spec spec(String name, ArgumentType<?> type, SuggestionProvider<ServerCommandSource> suggest) {
            return new Spec(name, type, suggest);
        }

        public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
            LiteralArgumentBuilder<ServerCommandSource> orb = literal("orbitals");
            orb.then(orbital("nuke", OrbitalType.NUKE, true, true, spec("rings", IntegerArgumentType.integer(1, 100), null)));
            orb.then(orbital("stab", OrbitalType.STAB, true, true));
            orb.then(orbital("wolves", OrbitalType.WOLVES, true, true, spec("wolf", IntegerArgumentType.integer(1, 100), null)));
            orb.then(orbital("wither", OrbitalType.WITHER, true, true, spec("wither_skulls", IntegerArgumentType.integer(1, 1000), null)));
            orb.then(orbital("railgun", OrbitalType.RAILGUN, true, true, spec("arrows", IntegerArgumentType.integer(1, 1000), null)));
            orb.then(orbital("mob", OrbitalType.MOB, true, true,
                    spec("mobtype", IdentifierArgumentType.identifier(), MOBS),
                    spec("mobamount", IntegerArgumentType.integer(1, 500), null)));
            orb.then(orbital("wind_charge", OrbitalType.WIND_CHARGE, true, true));
            orb.then(orbital("Wind_charge", OrbitalType.WIND_CHARGE, true, true));
            orb.then(orbital("stasis_aim", OrbitalType.STASIS_AIM, false, true));
            orb.then(orbital("mafia", OrbitalType.MAFIA, false, false, spec("players", StringArgumentType.greedyString(), null)));
            orb.then(orbital("chunk_eater", OrbitalType.CHUNK_EATER, true, true));
            orb.then(orbital("lightning", OrbitalType.LIGHTNING, true, true, spec("strikes", IntegerArgumentType.integer(1, 100), null)));
            orb.then(literal("list").executes(ctx -> {
                ctx.getSource().sendFeedback(() -> Text.literal("Orbitals: " + String.join(", ", OrbitalType.ids())), false);
                return OrbitalType.values().length;
            }));

            dispatcher.register(literal("unstable")
                    .requires(Perms.admin())
                    .then(literal("reload").executes(ctx -> {
                        Config.load();
                        SpentStore.load();
                        ctx.getSource().sendFeedback(() -> Text.literal("Unstable Orbitals config reloaded."), true);
                        return 1;
                    }))
                    .then(orb));
        }

        private static LiteralArgumentBuilder<ServerCommandSource> orbital(String name, OrbitalType type,
                                                                           boolean amount, boolean breakable, Spec... specs) {
            Command<ServerCommandSource> run = ctx -> give(ctx, type);
            LiteralArgumentBuilder<ServerCommandSource> lit = literal(name);
            ArgumentBuilder<ServerCommandSource, ?> inner = null;
            if (breakable) {
                inner = argument("breakable", BoolArgumentType.bool()).executes(run);
            }
            if (amount) {
                RequiredArgumentBuilder<ServerCommandSource, Integer> a =
                        argument("amount", IntegerArgumentType.integer(1, 64)).executes(run);
                if (inner != null) a.then(inner);
                inner = a;
            }
            boolean tailOptional = !amount && breakable;
            for (int i = specs.length - 1; i >= 0; i--) {
                RequiredArgumentBuilder<ServerCommandSource, ?> n = argument(specs[i].name(), specs[i].type());
                if (specs[i].suggest() != null) n.suggests(specs[i].suggest());
                if (inner != null) n.then(inner);
                if (inner == null || (tailOptional && i == specs.length - 1)) n.executes(run);
                inner = n;
            }
            if (inner != null) lit.then(inner);
            if (specs.length == 0 && tailOptional) lit.executes(run);
            return lit;
        }

        private static int optInt(CommandContext<ServerCommandSource> ctx, String name, int def) {
            try {
                return IntegerArgumentType.getInteger(ctx, name);
            } catch (IllegalArgumentException e) {
                return def;
            }
        }

        private static boolean optBool(CommandContext<ServerCommandSource> ctx, String name, boolean def) {
            try {
                return BoolArgumentType.getBool(ctx, name);
            } catch (IllegalArgumentException e) {
                return def;
            }
        }

        private static int give(CommandContext<ServerCommandSource> ctx, OrbitalType type) throws CommandSyntaxException {
            ServerCommandSource src = ctx.getSource();
            Config cfg = Config.get();
            ServerPlayerEntity player = src.getPlayerOrThrow();
            int amount = optInt(ctx, "amount", 1);
            boolean breakable = optBool(ctx, "breakable", true);
            NbtCompound params = new NbtCompound();

            switch (type) {
                case NUKE -> params.putInt("rings", optInt(ctx, "rings", cfg.nukeDefaultRings));
                case WOLVES -> params.putInt("wolf", optInt(ctx, "wolf", 20));
                case WITHER -> params.putInt("skulls", optInt(ctx, "wither_skulls", 100));
                case RAILGUN -> params.putInt("arrows", optInt(ctx, "arrows", 200));
                case LIGHTNING -> params.putInt("strikes", optInt(ctx, "strikes", cfg.lightningStrikes));
                case MOB -> {
                    Identifier mob;
                    try {
                        mob = IdentifierArgumentType.getIdentifier(ctx, "mobtype");
                    } catch (IllegalArgumentException e) {
                        mob = null;
                    }
                    if (mob == null) {
                        src.sendError(Text.literal("Usage: /unstable orbitals mob <mobtype> <mobamount> <amount> [breakable]"));
                        return 0;
                    }
                    if (!Registries.ENTITY_TYPE.containsId(mob) || !Registries.ENTITY_TYPE.get(mob).isSummonable()) {
                        src.sendError(Text.literal("'" + mob + "' is not a summonable entity."));
                        return 0;
                    }
                    params.putString("mob_type", mob.toString());
                    params.putInt("mob_amount", optInt(ctx, "mobamount", 1));
                }
                case MAFIA -> {
                    Set<String> names = new LinkedHashSet<>();
                    for (String n : StringArgumentType.getString(ctx, "players").trim().split("\\s+")) {
                        if (!n.matches("[A-Za-z0-9_]{1,16}")) {
                            src.sendError(Text.literal("'" + n + "' is not a valid player name."));
                            return 0;
                        }
                        names.add(n);
                    }
                    if (names.size() > cfg.mafiaMaxNames) {
                        src.sendError(Text.literal("Too many names (max " + cfg.mafiaMaxNames + ")."));
                        return 0;
                    }
                    params.putString("players", String.join(",", names));
                }
                default -> { }
            }

            for (int i = 0; i < amount; i++) {
                player.getInventory().offerOrDrop(OrbitalRodItem.create(type, breakable, params));
            }
            src.sendFeedback(() -> Text.literal("Gave you " + amount + " x " + type.displayName
                    + (breakable ? " (one use)." : " (reusable).")), true);
            return amount;
        }
    }
}
