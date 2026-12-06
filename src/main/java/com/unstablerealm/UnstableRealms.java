package com.unstablerealm;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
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
import net.minecraft.command.argument.EntityArgumentType;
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
import net.minecraft.entity.projectile.WindChargeEntity;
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
import net.minecraft.util.math.Box;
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
 * Unstable Realms - Part 1 (orbital rods). Everything lives in this one file as nested classes
 * so it is easy to paste on a phone. Mod id: unstablerealm.
 */
public class UnstableRealms implements ModInitializer {
    public static final String MOD_ID = "unstablerealm";
    public static final Logger LOGGER = LoggerFactory.getLogger("UnstableRealms");

    @Override
    public void onInitialize() {
        Config.load();
        ModItems.register();
        Scheduler.init();
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            SRodCommand.register(dispatcher);
            UnstableCommand.register(dispatcher);
        });
        LOGGER.info("Unstable Realms loaded (Part 1: orbital rods).");
    }

    /**
     * Tiny server-tick scheduler. Orbitals spread their work over many ticks
     * (staged TNT rings, block removal, skull streams) so the server never freezes.
     * Only call from the server thread.
     */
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
            // Drop pending work when a world/server closes so nothing leaks between worlds.
            ServerLifecycleEvents.SERVER_STOPPING.register(server -> TASKS.clear());
        }

        /** Run {@code action} after {@code delayTicks} (minimum 1). */
        public static void later(int delayTicks, Runnable action) {
            TASKS.add(new Task(now + Math.max(1, delayTicks), action));
        }
    }

    /**
     * Single place that decides who may run admin commands (op level "gamemaster").
     * Minecraft reworked its permission API around 1.21.9, so if this line ever fails to compile
     * on your mappings, this is the ONLY place that needs changing.
     */
    public static final class Perms {
        private Perms() {}

        public static Predicate<ServerCommandSource> admin() {
            return CommandManager.requirePermissionLevel(CommandManager.GAMEMASTERS_CHECK);
        }
    }

    /**
     * Every tunable value lives here. File: config/unstablerealm.json (created on first launch).
     * Missing keys fall back to the defaults below; /unstable reload re-reads the file.
     */
    public static final class Config {
        private static Config instance = new Config();
        public static Config get() { return instance; }

        // ---- general ----
        public int maxCastRange = 100;
        public List<String> disabledWorlds = new ArrayList<>();           // e.g. "minecraft:the_nether"
        public List<String> protectedBlocks = new ArrayList<>(List.of(
                "minecraft:bedrock", "minecraft:barrier", "minecraft:command_block",
                "minecraft:chain_command_block", "minecraft:repeating_command_block",
                "minecraft:structure_block", "minecraft:jigsaw"));         // used by Chunk Eater
        public Map<String, Boolean> enabled = new LinkedHashMap<>();      // per-orbital on/off
        public Map<String, Integer> cooldownSeconds = new LinkedHashMap<>(); // per-orbital, for reusable rods

        // ---- nuke ----
        public int nukeRings = 10;
        public double nukeRadius = 32;          // outermost ring radius
        public double nukeHeight = 80;          // spawn height above target
        public double nukeSpacing = 3.5;        // blocks between TNT on a ring
        public double nukeSkipChance = 0.15;    // chance each TNT is omitted
        public int nukeRingDelayTicks = 4;      // delay between rings
        public int nukeFuseTicks = 85;
        public int nukeMaxTnt = 600;            // hard safety cap
        public boolean nukeInnerFirst = false;  // false = outer rings detonate first

        // ---- stab ----
        public double stabPower = 3.5;
        public int stabStep = 3;                // blocks between explosions going down
        public int stabDelayTicks = 1;

        // ---- wither ----
        public int witherMaxSkulls = 60;
        public int witherIntervalTicks = 4;
        public double witherPower = 2.5;
        public boolean witherBreakBlocks = true;
        public boolean witherBreakObsidian = true;
        public double witherHeight = 40;
        public double witherTrackRadius = 5;    // a player this close to the aim point gets tracked

        // ---- wolf ----
        public int wolfCount = 50;
        public double wolfTargetRange = 64;
        public double wolfHealth = 20;
        public double wolfDamage = 6;
        public int wolfLifetimeTicks = 300;     // 15 s
        public int wolfEffectAmplifier = 1;     // 1 = level II (Speed + Strength)
        public boolean wolfArmor = true;

        // ---- thorns ----
        public double thornsTargetRadius = 6;
        public double thornsDamage = 1.0;       // HP per second (2.0 = one heart)
        public int thornsDurationSeconds = 60;
        public double thornsMaxRange = 150;     // victim escapes by getting this far from where they were caught
        public int thornsCueDelaySeconds = 15;  // first (subtle) hint

        // ---- lightning ----
        public int lightningStrikes = 12;
        public double lightningRadius = 12;
        public int lightningDelayTicks = 5;

        // ---- mob ----
        public int mobMaxAmount = 200;
        public double mobFallHeight = 60;
        public double mobSpread = 6;
        public boolean mobFallDamage = false;

        // ---- mafia ----
        public int mafiaGraceSeconds = 3;
        public double mafiaTargetRadius = 6;

        // ---- chunk eater ----
        public int chunkEaterTnt = 250;
        public int chunkEaterDelayTicks = 100;
        public int chunkEaterLayersPerTick = 8;

        // ---- wind ----
        public int windCount = 40;
        public double windRadius = 8;
        public double windHeight = 40;

        // ---- railgun (my own interpretation) ----
        public int railgunChargeTicks = 30;
        public double railgunBeamHeight = 120;
        public double railgunRadius = 2.5;
        public double railgunDamage = 60;
        public int railgunDepth = 16;
        public double railgunPower = 4;

        public Config() {
            for (OrbitalType t : OrbitalType.values()) {
                enabled.put(t.commandId, true);
                cooldownSeconds.put(t.commandId, 30);
            }
        }

        public boolean isEnabled(OrbitalType t) { return enabled.getOrDefault(t.commandId, true); }
        public int cooldownTicks(OrbitalType t) { return Math.max(0, cooldownSeconds.getOrDefault(t.commandId, 30)) * 20; }

        /** Loads (or creates) the config file. Never throws; bad files keep the previous values. */
        public static void load() {
            Path path = FabricLoader.getInstance().getConfigDir().resolve("unstablerealm.json");
            Gson gson = new GsonBuilder().setPrettyPrinting().create();
            try {
                if (Files.exists(path)) {
                    try (Reader reader = Files.newBufferedReader(path)) {
                        Config loaded = gson.fromJson(reader, Config.class);
                        if (loaded != null) instance = loaded;
                    }
                }
                Files.writeString(path, gson.toJson(instance)); // rewrite so new keys appear
            } catch (Exception e) {
                UnstableRealms.LOGGER.error("Could not load unstablerealm.json, keeping previous values", e);
            }
        }
    }

    /** Every orbital implemented in Part 1. Item id = unstablerealm:orbital_<commandId>_rod */
    public enum OrbitalType {
        NUKE("nuke", "Orbital Nuke Cannon", Formatting.RED, "Rains 10 rings of TNT from the sky over a huge area."),
        STAB("stab", "Orbital Stab Cannon", Formatting.DARK_RED, "A narrow vertical TNT strike drilling down to bedrock."),
        WITHER("wither", "Orbital Wither Cannon", Formatting.DARK_AQUA, "Streams blue skull blasts that track the target."),
        WOLF("wolf", "Orbital Wolf Cannon", Formatting.GRAY, "Drops a pack of angry armored wolves on the target."),
        THORNS("thorns", "Thorns Orbital", Formatting.GREEN, "Hidden trap: slowly hurts a nearby player until they escape."),
        LIGHTNING("lightning", "Lightning Orbital", Formatting.YELLOW, "Calls down lightning strikes around the target."),
        MOB("mob", "Mob Orbital", Formatting.GOLD, "Drops a chosen mob type from the sky onto the target."),
        MAFIA("mafia", "Mafia Orbital", Formatting.DARK_PURPLE, "Sends the nearest player at the target into the void."),
        CHUNK_EATER("chunk_eater", "Chunk Eater Orbital", Formatting.DARK_GRAY, "Rains TNT, then erases every non-protected block in the chunk."),
        WIND("wind", "Wind Charged Orbital", Formatting.AQUA, "A barrage of wind charges falls onto the target."),
        RAILGUN("railgun", "Railgun Orbital", Formatting.WHITE, "A charged beam that punches straight down through the target.");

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

        public String itemName() {
            return "orbital_" + commandId + "_rod";
        }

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
                case NUKE -> NukeOrbital.fire(w, caster, t);
                case STAB -> StabOrbital.fire(w, caster, t);
                case WITHER -> WitherOrbital.fire(w, caster, t);
                case WOLF -> WolfOrbital.fire(w, caster, t);
                case THORNS -> ThornsOrbital.fire(w, caster, t);
                case LIGHTNING -> LightningOrbital.fire(w, caster, t);
                case MOB -> MobOrbital.fire(w, caster, t, data);
                case MAFIA -> MafiaOrbital.fire(w, caster, t);
                case CHUNK_EATER -> ChunkEaterOrbital.fire(w, caster, t);
                case WIND -> WindOrbital.fire(w, caster, t);
                case RAILGUN -> RailgunOrbital.fire(w, caster, t);
            };
        }
    }

    /** 10 concentric rings of primed TNT dropped from high above; thin coverage over a huge area. */
    public static final class NukeOrbital {
        private NukeOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t) {
            Config c = Config.get();
            int rings = Math.max(1, c.nukeRings);
            int[] budget = {c.nukeMaxTnt};   // shared safety cap across all rings

            for (int ring = 1; ring <= rings; ring++) {
                final int r = ring;
                int order = c.nukeInnerFirst ? r - 1 : rings - r;
                Scheduler.later(1 + order * c.nukeRingDelayTicks, () -> spawnRing(w, caster, t, r, rings, budget));
            }
            w.spawnParticles(ParticleTypes.FLAME, t.x, t.y + 1, t.z, 80, 1.0, 2.0, 1.0, 0.05);
            return null;
        }

        private static void spawnRing(ServerWorld w, ServerPlayerEntity caster, Vec3d t, int ring, int rings, int[] budget) {
            Config c = Config.get();
            Random rnd = w.getRandom();
            double radius = c.nukeRadius * ring / rings;
            int count = Math.max(4, (int) Math.round(2 * Math.PI * radius / Math.max(1.0, c.nukeSpacing)));
            double offset = rnd.nextDouble() * Math.PI * 2;

            for (int k = 0; k < count; k++) {
                if (budget[0] <= 0) return;
                if (rnd.nextDouble() < c.nukeSkipChance) continue;   // random gaps: no two nukes look alike
                double ang = offset + Math.PI * 2 * k / count;
                double jitter = (rnd.nextDouble() - 0.5) * c.nukeSpacing * 0.6;
                double x = t.x + Math.cos(ang) * (radius + jitter);
                double z = t.z + Math.sin(ang) * (radius + jitter);

                TntEntity tnt = new TntEntity(w, x, t.y + c.nukeHeight, z, caster);
                tnt.setFuse(c.nukeFuseTicks + rnd.nextInt(8));
                tnt.setVelocity(0, -1.0, 0);
                w.spawnEntity(tnt);
                budget[0]--;
            }
        }
    }

    /** Narrow vertical strike: a chain of explosions marching down to the world bottom (bedrock survives). */
    public static final class StabOrbital {
        private StabOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t) {
            Config c = Config.get();
            double x = t.x, z = t.z;
            int top = (int) Math.floor(t.y);
            int bottom = w.getBottomY() + 1;
            int step = Math.max(1, c.stabStep);

            int i = 0;
            for (int y = top; y >= bottom; y -= step, i++) {
                final double fy = y;
                Scheduler.later(1 + i * Math.max(1, c.stabDelayTicks),
                        () -> w.createExplosion(caster, x, fy, z, (float) c.stabPower, World.ExplosionSourceType.TNT));
            }
            // Sky beam so people can see where it came from.
            for (double y = t.y + 80; y > t.y; y -= 2) {
                w.spawnParticles(ParticleTypes.CLOUD, x, y, z, 1, 0.1, 0, 0.1, 0);
            }
            return null;
        }
    }

    /**
     * Stream of blue skull-style blasts. These are particle trails + explosions (not real WitherSkull
     * entities) so they are cheap and never get stuck. Re-aims at a tracked player until they die.
     */
    public static final class WitherOrbital {
        private WitherOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t) {
            Config c = Config.get();
            PlayerEntity near = w.getClosestPlayer(t.x, t.y, t.z, c.witherTrackRadius, e -> e != caster);
            ServerPlayerEntity tracked = near instanceof ServerPlayerEntity sp ? sp : null;

            for (int i = 0; i < c.witherMaxSkulls; i++) {
                Scheduler.later(1 + i * Math.max(1, c.witherIntervalTicks), () -> {
                    Vec3d pos = t;
                    if (tracked != null) {
                        if (!tracked.isAlive() || tracked.isRemoved()) return;   // target died: stop firing
                        pos = new Vec3d(tracked.getX(), tracked.getY(), tracked.getZ());
                    }
                    shoot(w, caster, pos);
                });
            }
            return null;
                  }

          private static void shoot(ServerWorld w, ServerPlayerEntity caster, Vec3d pos) {
            Config c = Config.get();
            for (double y = pos.y + c.witherHeight; y > pos.y; y -= 2) {
                w.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, pos.x, y, pos.z, 1, 0.05, 0, 0.05, 0);
            }
            if (c.witherBreakObsidian) {
                BlockPos base = BlockPos.ofFloored(pos.x, pos.y, pos.z);
                for (int dx = -1; dx <= 1; dx++)
                    for (int dy = -1; dy <= 1; dy++)
                        for (int dz = -1; dz <= 1; dz++) {
                            BlockPos p = base.add(dx, dy, dz);
                            BlockState s = w.getBlockState(p);
                            if (s.isOf(Blocks.OBSIDIAN) || s.isOf(Blocks.CRYING_OBSIDIAN)) w.breakBlock(p, false);
                        }
            }
            w.createExplosion(caster, pos.x, pos.y, pos.z, (float) c.witherPower,
                    c.witherBreakBlocks ? World.ExplosionSourceType.TNT : World.ExplosionSourceType.NONE);
        }
    }

    /** Angry armored wolves that hunt the nearest player (not the caster) and despawn after 15 s. */
    public static final class WolfOrbital {
        private WolfOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t) {
            Config c = Config.get();
            Random rnd = w.getRandom();
            PlayerEntity victim = w.getClosestPlayer(t.x, t.y, t.z, c.wolfTargetRange, e -> e != caster);

            for (int i = 0; i < c.wolfCount; i++) {
                WolfEntity wolf = EntityType.WOLF.create(w, SpawnReason.COMMAND);
                if (wolf == null) continue;
                double ang = rnd.nextDouble() * Math.PI * 2;
                double dist = 2 + rnd.nextDouble() * 5;
                wolf.setPosition(t.x + Math.cos(ang) * dist, t.y + 1, t.z + Math.sin(ang) * dist);
                wolf.setYaw(rnd.nextFloat() * 360f);

                setAttr(wolf.getAttributeInstance(EntityAttributes.MAX_HEALTH), c.wolfHealth);
                wolf.setHealth((float) c.wolfHealth);
                setAttr(wolf.getAttributeInstance(EntityAttributes.ATTACK_DAMAGE), c.wolfDamage);
                wolf.addStatusEffect(new StatusEffectInstance(StatusEffects.SPEED, c.wolfLifetimeTicks + 40, c.wolfEffectAmplifier));
                wolf.addStatusEffect(new StatusEffectInstance(StatusEffects.STRENGTH, c.wolfLifetimeTicks + 40, c.wolfEffectAmplifier));
                if (c.wolfArmor) wolf.equipStack(EquipmentSlot.BODY, new ItemStack(Items.WOLF_ARMOR));
                if (victim != null) wolf.setTarget(victim);

                w.spawnEntity(wolf);
                Scheduler.later(c.wolfLifetimeTicks, wolf::discard);   // never permanently raises wolf count
            }
            return null;
        }

        private static void setAttr(EntityAttributeInstance attr, double value) {
            if (attr != null) attr.setBaseValue(value);
        }
    }

    /**
     * Hidden trap: the nearest player (not the caster) to the aim point is hurt once per second,
     * even while moving, until the effect expires or they get thornsMaxRange away. No message at
     * first; a subtle hint appears after thornsCueDelaySeconds. Traps are in-memory (lost on restart).
     */
    public static final class ThornsOrbital {
        private static final class Trap {
            final ServerWorld world;
            final Vec3d origin;
            int elapsed = 0;
            Trap(ServerWorld world, Vec3d origin) { this.world = world; this.origin = origin; }
        }

        private static final Map<UUID, Trap> TRAPS = new HashMap<>();

        private ThornsOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t) {
            Config c = Config.get();
            PlayerEntity near = w.getClosestPlayer(t.x, t.y, t.z, c.thornsTargetRadius, e -> e != caster);
            if (!(near instanceof ServerPlayerEntity victim)) {
                return "No player near the target (radius " + (int) c.thornsTargetRadius + ").";
            }
            UUID id = victim.getUuid();
            if (TRAPS.containsKey(id)) return "That player is already caught.";

            TRAPS.put(id, new Trap(w, new Vec3d(victim.getX(), victim.getY(), victim.getZ())));
            MinecraftServer server = w.getServer();
            Scheduler.later(20, () -> tick(server, id));
            return null;
        }

        private static void tick(MinecraftServer server, UUID id) {
            Trap trap = TRAPS.get(id);
            if (trap == null) return;                       // cleared by an admin
            Config c = Config.get();
            trap.elapsed++;
            if (trap.elapsed > c.thornsDurationSeconds) { TRAPS.remove(id); return; }

            ServerPlayerEntity p = server.getPlayerManager().getPlayer(id);
            if (p != null) {
                double maxSq = c.thornsMaxRange * c.thornsMaxRange;
                if (c.thornsMaxRange > 0 && p.squaredDistanceTo(trap.origin.x, trap.origin.y, trap.origin.z) > maxSq) {
                    TRAPS.remove(id);                       // escaped
                    return;
                }
                if (trap.elapsed == c.thornsCueDelaySeconds) {
                    p.sendMessage(Text.literal("Something prickles under your skin...").formatted(Formatting.DARK_GREEN), true);
                }
                p.damage(trap.world, trap.world.getDamageSources().magic(), (float) c.thornsDamage);
            }
            Scheduler.later(20, () -> tick(server, id));
        }

        public static List<String> list(MinecraftServer server) {
            List<String> out = new ArrayList<>();
            for (Map.Entry<UUID, Trap> e : TRAPS.entrySet()) {
                ServerPlayerEntity p = server.getPlayerManager().getPlayer(e.getKey());
                String name = p != null ? p.getName().getString() : e.getKey().toString();
                int left = Math.max(0, Config.get().thornsDurationSeconds - e.getValue().elapsed);
                out.add(name + " (" + left + "s left)");
            }
            return out;
        }

        public static boolean clear(UUID id) { return TRAPS.remove(id) != null; }

        public static int clearAll() {
            int n = TRAPS.size();
            TRAPS.clear();
            return n;
        }
    }

    /** Lightning strikes scattered around the target (real bolts: damage + fire). */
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
      /** Drops N copies of any summonable entity (vanilla or modded id) from the sky, in small batches. */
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

    /** After a short warning, drops the nearest player (not the caster) far below the world so the void kills them. */
    public static final class MafiaOrbital {
        private MafiaOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t) {
            Config c = Config.get();
            PlayerEntity near = w.getClosestPlayer(t.x, t.y, t.z, c.mafiaTargetRadius, e -> e != caster);
            if (!(near instanceof ServerPlayerEntity victim)) return "No player near the target.";

            UUID id = victim.getUuid();
            MinecraftServer server = w.getServer();
            int voidY = w.getBottomY() - 70;   // below the void-damage threshold
            victim.sendMessage(Text.literal("The ground gives way...").formatted(Formatting.DARK_RED), true);

            Scheduler.later(Math.max(1, c.mafiaGraceSeconds * 20), () -> {
                ServerPlayerEntity p = server.getPlayerManager().getPlayer(id);
                if (p == null || !p.isAlive()) return;
                // Uses the vanilla /tp command so it works across mapping changes.
                String cmd = String.format(Locale.ROOT, "tp %s %d %d %d",
                        p.getUuidAsString(), (int) p.getX(), voidY, (int) p.getZ());
                server.getCommandManager().executeWithPrefix(server.getCommandSource(), cmd);
            });
            return null;
        }
    }

    /** Warns, rains TNT on the chunk, then erases every block that is not in protectedBlocks (layer by layer, top down). */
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

            // TNT rain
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

            // Erase phase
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

    /** Barrage of real wind charges falling from above: huge knockback, no block damage. */
    public static final class WindOrbital {
        private static final int PER_TICK = 4;

        private WindOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t) {
            Config c = Config.get();
            Random rnd = w.getRandom();
            for (int b = 0; b * PER_TICK < c.windCount; b++) {
                final int start = b * PER_TICK;
                Scheduler.later(1 + b, () -> {
                    int end = Math.min(c.windCount, start + PER_TICK);
                    for (int i = start; i < end; i++) {
                        WindChargeEntity wc = EntityType.WIND_CHARGE.create(w, SpawnReason.COMMAND);
                        if (wc == null) continue;
                        double ang = rnd.nextDouble() * Math.PI * 2;
                        double dist = rnd.nextDouble() * c.windRadius;
                        wc.setOwner(caster);
                        wc.setPosition(t.x + Math.cos(ang) * dist, t.y + c.windHeight, t.z + Math.sin(ang) * dist);
                        wc.setVelocity(0, -1.2, 0);
                        w.spawnEntity(wc);
                    }
                });
            }
            return null;
        }
    }
      /**
     * My own take on a "railgun orbital" (I did not have its exact behavior): a ring of particles
     * charges at the target, then a beam hits, heavily damaging everything in a thin column and
     * punching a shaft downward. Tune everything in the config.
     */
    public static final class RailgunOrbital {
        private RailgunOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t) {
            Config c = Config.get();
            double x = t.x, z = t.z;
            double topY = t.y + c.railgunBeamHeight;

            // Charge-up: spinning ring at the impact point
            for (int i = 0; i < c.railgunChargeTicks; i += 2) {
                final int tick = i;
                Scheduler.later(1 + i, () -> {
                    for (int a = 0; a < 8; a++) {
                        double ang = tick * 0.4 + a * Math.PI / 4;
                        w.spawnParticles(ParticleTypes.END_ROD, x + Math.cos(ang) * 2.0, t.y + 0.5, z + Math.sin(ang) * 2.0, 1, 0, 0, 0, 0);
                    }
                });
            }

            // Beam
            Scheduler.later(Math.max(2, c.railgunChargeTicks), () -> {
                for (double y = topY; y > t.y - c.railgunDepth; y -= 1.0) {
                    w.spawnParticles(ParticleTypes.END_ROD, x, y, z, 2, 0.05, 0, 0.05, 0);
                }
                double r = c.railgunRadius;
                Box column = new Box(x - r, t.y - 2, z - r, x + r, topY, z + r);
                for (Entity e : w.getOtherEntities(caster, column, en -> en instanceof LivingEntity)) {
                    e.damage(w, w.getDamageSources().magic(), (float) c.railgunDamage);
                }
                for (int k = 0; k <= c.railgunDepth; k += 2) {
                    final double y = t.y - k;
                    Scheduler.later(1 + k / 2, () ->
                            w.createExplosion(caster, x, y, z, (float) c.railgunPower, World.ExplosionSourceType.TNT));
                }
            });
            return null;
        }
    }

    /** Registers one 1-durability fishing-rod item per orbital type. */
    public static final class ModItems {
        private static final Map<OrbitalType, Item> RODS = new EnumMap<>(OrbitalType.class);

        private ModItems() {}

        public static Item get(OrbitalType type) { return RODS.get(type); }

        public static void register() {
            for (OrbitalType type : OrbitalType.values()) {
                Identifier id = Identifier.of(UnstableRealms.MOD_ID, type.itemName());
                RegistryKey<Item> key = RegistryKey.of(RegistryKeys.ITEM, id); // required since 1.21.2
                Item.Settings settings = new Item.Settings()
                        .registryKey(key)
                        .maxDamage(1)                       // 1 durability
                        .rarity(Rarity.EPIC)
                        .component(DataComponentTypes.ITEM_NAME,
                                Text.literal(type.displayName + " Rod").formatted(type.color))
                        .component(DataComponentTypes.ITEM_MODEL, Identifier.of("minecraft", "fishing_rod"))
                        .component(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
                RODS.put(type, Registry.register(Registries.ITEM, key, new OrbitalRodItem(type, settings)));
            }
        }
    }

    /**
     * A one-shot orbital rod. The orbital type is the ITEM TYPE and all extra data
     * (one_time_use, mob_type...) lives in the CUSTOM_DATA component, so renaming
     * the rod on an anvil never changes what it does.
     *
     * "Casting" is an instant raycast from your eyes (no bobber entity) up to maxCastRange.
     */
    public static class OrbitalRodItem extends FishingRodItem {
        private final OrbitalType type;

        public OrbitalRodItem(OrbitalType type, Item.Settings settings) {
            super(settings);
            this.type = type;
        }

        @Override
        public ActionResult use(World world, PlayerEntity user, Hand hand) {
            // Client side: just swing the arm; the server does the real work.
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

            HitResult hit = user.raycast(cfg.maxCastRange, 0.0F, false);
            if (hit.getType() == HitResult.Type.MISS) {
                player.sendMessage(Text.literal("No target within " + cfg.maxCastRange + " blocks.").formatted(Formatting.RED), true);
                return ActionResult.FAIL;
            }

            NbtCompound data = new NbtCompound();
            NbtComponent comp = stack.get(DataComponentTypes.CUSTOM_DATA);
            if (comp != null) data = comp.copyNbt();
            boolean oneTime = data.getBoolean("one_time_use").orElse(true);

            Vec3d target = hit.getPos();
            String error = Orbitals.fire(type, sw, player, target, data);
            if (error != null) {
                player.sendMessage(Text.literal(error).formatted(Formatting.RED), true);
                return ActionResult.FAIL;
            }

            sw.playSound(null, player.getX(), player.getY(), player.getZ(),
                    SoundEvents.BLOCK_BEACON_ACTIVATE, SoundCategory.PLAYERS, 1.0F, 0.7F);
            player.sendMessage(Text.literal(type.displayName + " activated").formatted(type.color), true);

            if (oneTime) {
                stack.decrement(1);                                   // breaks immediately
            } else {
                user.getItemCooldownManager().set(stack, cfg.cooldownTicks(type));
            }
            return ActionResult.SUCCESS;
        }

        /** Builds a rod stack with its data + tooltip lore (used by /sRod). */
        public static ItemStack create(OrbitalType type, boolean oneTime, Identifier mob, int mobAmount) {
            ItemStack stack = new ItemStack(ModItems.get(type));
            NbtCompound nbt = new NbtCompound();
            nbt.putString("orbital", type.commandId);
            nbt.putBoolean("one_time_use", oneTime);
            if (mob != null) {
                nbt.putString("mob_type", mob.toString());
                nbt.putInt("mob_amount", mobAmount);
            }
            stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt));

            List<Text> lore = new ArrayList<>();
            lore.add(line(type.description, Formatting.GRAY));
            lore.add(line(oneTime ? "One use - breaks after firing" : "Reusable - cooldown applies", Formatting.DARK_GRAY));
            if (mob != null) lore.add(line("Payload: " + mobAmount + " x " + mob, Formatting.GOLD));
            stack.set(DataComponentTypes.LORE, new LoreComponent(lore));
            return stack;
        }

        private static Text line(String s, Formatting f) {
            return Text.literal(s).formatted(f).styled(st -> st.withItalic(false));
        }
                                   }
      /**
     * /sRod <player> <type> <amount> [one_time_use]
     * /sRod <player> mob <amount> <one_time_use> <mob_type> <mob_amount>
     */
    public static final class SRodCommand {
        private static final SuggestionProvider<ServerCommandSource> TYPES =
                (ctx, builder) -> CommandSource.suggestMatching(OrbitalType.ids(), builder);
        private static final SuggestionProvider<ServerCommandSource> MOBS =
                (ctx, builder) -> CommandSource.suggestIdentifiers(Registries.ENTITY_TYPE.getIds(), builder);

        private SRodCommand() {}

        public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
            dispatcher.register(literal("srod")
                    .requires(Perms.admin())
                    .then(argument("player", EntityArgumentType.players())
                            .then(argument("type", StringArgumentType.word())
                                    .suggests(TYPES)
                                    .then(argument("amount", IntegerArgumentType.integer(1, 64))
                                            .executes(ctx -> give(ctx, true, null, 1))
                                            .then(argument("one_time_use", BoolArgumentType.bool())
                                                    .executes(ctx -> give(ctx, BoolArgumentType.getBool(ctx, "one_time_use"), null, 1))
                                                    .then(argument("mob_type", IdentifierArgumentType.identifier())
                                                            .suggests(MOBS)
                                                            .then(argument("mob_amount", IntegerArgumentType.integer(1, 500))
                                                                    .executes(ctx -> give(ctx,
                                                                            BoolArgumentType.getBool(ctx, "one_time_use"),
                                                                            IdentifierArgumentType.getIdentifier(ctx, "mob_type"),
                                                                            IntegerArgumentType.getInteger(ctx, "mob_amount"))))))))));
        }

        private static int give(CommandContext<ServerCommandSource> ctx, boolean oneTime, Identifier mob, int mobAmount)
                throws CommandSyntaxException {
            ServerCommandSource src = ctx.getSource();
            String typeId = StringArgumentType.getString(ctx, "type").toLowerCase(Locale.ROOT);
            OrbitalType type = OrbitalType.byCommandId(typeId);
            if (type == null) {
                src.sendError(Text.literal("Unknown orbital '" + typeId + "'. Valid: " + String.join(", ", OrbitalType.ids())));
                return 0;
            }
            if (type == OrbitalType.MOB) {
                if (mob == null) {
                    src.sendError(Text.literal("Usage: /sRod <player> mob <amount> <true|false> <mob_type> <mob_amount>"));
                    return 0;
                }
                if (!Registries.ENTITY_TYPE.containsId(mob) || !Registries.ENTITY_TYPE.get(mob).isSummonable()) {
                    src.sendError(Text.literal("'" + mob + "' is not a summonable entity."));
                    return 0;
                }
            }

            int amount = IntegerArgumentType.getInteger(ctx, "amount");
            Collection<ServerPlayerEntity> targets = EntityArgumentType.getPlayers(ctx, "player");
            for (ServerPlayerEntity target : targets) {
                for (int i = 0; i < amount; i++) {
                    target.getInventory().offerOrDrop(OrbitalRodItem.create(type, oneTime, mob, mobAmount));
                }
            }
            src.sendFeedback(() -> Text.literal("Gave " + amount + " x " + type.displayName + " Rod to "
                    + targets.size() + " player(s)."), true);
            return targets.size() * amount;
        }
    }

    /** /unstable reload | thorns list | thorns clear <player|all> */
    public static final class UnstableCommand {
        private UnstableCommand() {}

        public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
            dispatcher.register(literal("unstable")
                    .requires(Perms.admin())
                    .then(literal("reload").executes(ctx -> {
                        Config.load();
                        ctx.getSource().sendFeedback(() -> Text.literal("Unstable Realms config reloaded."), true);
                        return 1;
                    }))
                    .then(literal("thorns")
                            .then(literal("list").executes(ctx -> {
                                List<String> traps = ThornsOrbital.list(ctx.getSource().getServer());
                                String msg = traps.isEmpty() ? "No active thorns traps." : "Thorns traps: " + String.join(", ", traps);
                                ctx.getSource().sendFeedback(() -> Text.literal(msg), false);
                                return traps.size();
                            }))
                            .then(literal("clear")
                                    .then(literal("all").executes(ctx -> {
                                        int n = ThornsOrbital.clearAll();
                                        ctx.getSource().sendFeedback(() -> Text.literal("Cleared " + n + " thorns trap(s)."), true);
                                        return n;
                                    }))
                                    .then(argument("player", EntityArgumentType.player()).executes(ctx -> {
                                        ServerPlayerEntity p = EntityArgumentType.getPlayer(ctx, "player");
                                        boolean removed = ThornsOrbital.clear(p.getUuid());
                                        ctx.getSource().sendFeedback(() -> Text.literal(removed
                                                ? "Cleared thorns on " + p.getName().getString()
                                                : p.getName().getString() + " had no thorns trap."), true);
                                        return removed ? 1 : 0;
                                    })))));
        }
    }
              }
