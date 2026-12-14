package com.unstablerealm;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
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
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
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
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.command.CommandSource;
import net.minecraft.command.argument.EntityArgumentType;
import net.minecraft.command.argument.IdentifierArgumentType;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.enchantment.Enchantments;
import net.minecraft.enchantment.EnchantmentHelper;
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
 * Unstable Orbitals - stage 2 (v0.3). Everything lives in this one file as nested classes.
 * Mod id: unstable_orbitals.
 *
 * Changes from v0.2, per feedback:
 * - Nuke / Stab / Wolves spawn at ground level near the target/caster, not high in the sky.
 * - Stab throws nearby entities further. Railgun arrows are faster and one-shot.
 * - Wither converges tighter (8 blocks). Lightning strikes one point hard.
 * - Wolves never despawn, carry Strength/Fire Resistance/Speed, hunt until death.
 * - Wind Charge is one command and spawns a huge burst forming around the caster.
 * - Stasis Aim / Mafia teleports show portal particles at both ends.
 * - Reusable rods have NO cooldown. Rods no longer glint (name is kept).
 * - Chunk Eater clears a 5-chunk radius around the caster, with explosion particles.
 * - New: Chunk Ban orbital places a shulker trap; breaking it curses the breaker; if they
 *   disconnect while still in that chunk, they are vanilla-banned with a disguised message;
 *   leaving the chunk before disconnecting clears the curse; an admin can also dissolve it.
 * - New command shape: /unstable orbitals give <type> ...  and
 *   /unstable orbitals commence <type> <x> <y> <z> ... (fire directly, no rod needed).
 *
 * NOT built yet (told the person why): Stasis Chamber, Totem Chamber, Totem of Null,
 * Null Orbital, Thorns Machine - physical "machines" that disable an orbital if broken.
 * These need either a defined multi-block shape to detect, or mechanics that were never
 * described (Totem of Null / Null Orbital), so guessing at them risked shipping something
 * broken or exploitable. Caps are NOT literally 100000 everywhere - see each orbital's
 * comment for why and what number was used instead.
 */
public class UnstableRealms implements ModInitializer {
    public static final String MOD_ID = "unstable_orbitals";
    public static final Logger LOGGER = LoggerFactory.getLogger("UnstableOrbitals");

    @Override
    public void onInitialize() {
        Config.load();
        SpentStore.load();
        ChunkBanStore.load();
        ModItems.register();
        Scheduler.init();
        ChunkBanStore.registerHooks();
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                UnstableCommand.register(dispatcher));
        LOGGER.info("Unstable Orbitals loaded (stage 2: orbital rods + chunk ban).");
    }

    // ------------------------------------------------------------------ scheduler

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

    public static final class Perms {
        private Perms() {}

        public static Predicate<ServerCommandSource> admin() {
            return CommandManager.requirePermissionLevel(CommandManager.GAMEMASTERS_CHECK);
        }
    }

    /** Teleport + portal-particle helper, shared by Stasis Aim and Mafia. */
    public static final class Tp {
        private Tp() {}

        public static void to(ServerWorld fromWorld, String toDimensionId, ServerPlayerEntity p, double x, double y, double z) {
            fromWorld.spawnParticles(ParticleTypes.PORTAL, p.getX(), p.getY() + 1, p.getZ(), 40, 0.4, 0.8, 0.4, 0.1);
            fromWorld.playSound(null, p.getX(), p.getY(), p.getZ(),
                    SoundEvents.ENTITY_ENDERMAN_TELEPORT, SoundCategory.PLAYERS, 1.0F, 1.0F);
            MinecraftServer server = fromWorld.getServer();
            String cmd = String.format(Locale.ROOT, "execute in %s run tp %s %.2f %.2f %.2f",
                    toDimensionId, p.getUuidAsString(), x, y, z);
            server.getCommandManager().parseAndExecute(server.getCommandSource(), cmd);
            Scheduler.later(2, () -> {
                ServerWorld dest = server.getWorld(net.minecraft.registry.RegistryKey.of(
                        net.minecraft.registry.RegistryKeys.WORLD, Identifier.of(toDimensionId.replace("minecraft:", ""))));
                ServerWorld w2 = dest != null ? dest : fromWorld;
                w2.spawnParticles(ParticleTypes.PORTAL, x, y + 1, z, 40, 0.4, 0.8, 0.4, 0.1);
                w2.playSound(null, x, y, z, SoundEvents.ENTITY_ENDERMAN_TELEPORT, SoundCategory.PLAYERS, 1.0F, 1.0F);
            });
        }
    }

    // ------------------------------------------------------------------ config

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

        // nuke - rings now form directly at ground level in a spiral, not from a high charge
        public int nukeDefaultRings = 10;
        public double nukeRadius = 32;
        public double nukeSpacing = 1.3;          // denser rings = closer to the reference image
        public double nukeSkipChance = 0.04;
        public double nukeHeight = 50;           // TNT falls from this far above before it explodes
        public int nukeFuseTicks = 65;             // long enough to survive a 50-block fall
        // Capped at 6000, not 100000: this many TNT entities in one burst is already close to
        // the packet-size crash you hit. Batched spawning (below) keeps it from freezing the
        // server, but it can't make 100000 real entities safe to send to every nearby client.
        public int nukeMaxTnt = 6000;
        public int nukeBatch = 150;

        // stab
        public int stabMaxCharges = 192;
        public int stabStep = 2;
        public int stabPerTick = 6;
        public int stabStartDelayTicks = 6;
        public double stabJitter = 1.0;
        public double stabPower = 3.5;             // explosion power (affects block + launch force)
        public double stabKnockback = 2.2;          // extra direct launch applied to entities in the shaft
        public double stabKnockRadius = 4.0;

        // wolves - spawn at the caster's own feet, never despawn
        public int wolfMax = 300;                  // raised a lot; they are now permanent, so this is a standing cap
        public int wolfBatch = 10;
        public double wolfTargetRange = 48;
        public double wolfHealth = 20;
        public double wolfDamage = 6;

        // wither - converge tightly on one point, 8-block radius
        public int witherMaxSkulls = 4000;          // raised from 1000; same packet-size caveat as nuke
        public double witherBallHeight = 50;
        public int witherBallTicks = 60;
        public int witherPerTick = 6;
        public double witherSpeed = 1.3;
        public double witherConvergeRadius = 8;
        public double witherCircularRange = 100;       // circular variant: diameter of the impact circle, in blocks (Orbital+ default)
        public int witherCircularDelayTicks = 40;      // circular variant: 2 second wait before the volley (Orbital+ default)

        // railgun - fast, one-shot arrows
        public int railgunMaxArrows = 4000;
        public double railgunHeight = 50;
        public int railgunPerTick = 25;
        public double railgunSpeed = 6.0;           // much faster fall
        public double railgunSpread = 3.0;
        public int railgunLifetimeTicks = 60;
        public double railgunDamage = 12.0;         // 6 hearts

        // mob
        public int mobMaxAmount = 500;
        public double mobFallHeight = 60;
        public double mobSpread = 6;
        public boolean mobFallDamage = false;

        // wind charge - one command now, forms a big burst around the caster
        public int windCount = 1000;                // raised a lot, see comment in WindOrbital
        public double windRadius = 5;
        public int windPerTick = 25;

        // stasis aim
        public int stasisAimSearchUp = 8;

        // mafia - 0.4s delay, and names are picked with real tab-complete now
        public int mafiaGraceTicks = 8;             // 0.4s
        public int mafiaMaxNames = 100;

        // lightning - one point, heavy damage
        public int lightningStrikes = 12;
        public int lightningDelayTicks = 4;
        public double lightningExtraDamage = 18.0;  // 9 hearts

        // chunk eater - 5-chunk radius around the caster, keeps the caster's own chunk intact.
        // No TNT entities anymore: just the explosion sound/particles, so this is fast.
        public int chunkEaterRadius = 5;            // in chunks
        public int chunkEaterLayersPerTick = 40;    // still batched a little to avoid the packet-size crash


        // chunk ban
        public String chunkBanReason = "\u00A77Internal Exception: io.netty.handler.codec.DecoderException: "
                + "java.lang.RuntimeException: Tried to read NBT tag that was too big; "
                + "tried to allocate: 2097163bytes where max allowed: 2097152";
                // "\u00A77" is the legacy color code for gray ("§7"), written as an escape so it
                // survives being typed/edited in plain text; it should make the ban-screen text
                // readable instead of blending into the dark background.

        // thorns machine
        public double thornsDamage = 2.0;
        public int thornsIntervalTicks = 20;

        // null orbital (talks to the separately-installed Vexbot mod)
        public int nullDefaultBots = 26;
        public int nullDefaultPortals = 26;

        public Config() {
            for (OrbitalType t : OrbitalType.values()) {
                enabled.put(t.commandId, true);
            }
        }

        public boolean isEnabled(OrbitalType t) { return enabled.getOrDefault(t.commandId, true); }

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

    // ------------------------------------------------------------------ spent rods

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

    // ------------------------------------------------------------------ chunk ban

    /**
     * Chunk Ban: places a shulker box trap. Breaking it curses the breaker (tagged with the
     * chunk they were standing in). If a cursed player disconnects while still inside that
     * chunk, they are banned with the disguised "corrupted NBT" message as the ban reason -
     * the game's own ban screen shows it, so nothing needed to be faked beyond the text.
     * Walking out of the chunk before disconnecting clears the curse (no ban). An admin can
     * always run /unstable orbitals chunkban dissolve <player> to pardon + clear it by hand.
     *
     * This does NOT catch every way an item could change hands (e.g. hoppers, trading away the
     * shulker item itself) - only breaking the placed trap block is detected. Said so rather
     * than pretending it is airtight.
     */
    public static final class ChunkBanStore {
        private static final Set<String> TRAPS = new HashSet<>();                 // "dim x y z"
        private static final Map<UUID, String> CURSED = new HashMap<>();          // playerId -> "dim cx cz"

        private ChunkBanStore() {}

        private static Path file() {
            return FabricLoader.getInstance().getConfigDir().resolve("unstable_orbitals_chunkban.json");
        }

        private static final class Data {
            List<String> traps = new ArrayList<>();
            Map<String, String> cursed = new HashMap<>();
        }

        public static void load() {
            TRAPS.clear();
            CURSED.clear();
            try {
                Path p = file();
                if (Files.exists(p)) {
                    try (Reader r = Files.newBufferedReader(p)) {
                        Data d = new Gson().fromJson(r, Data.class);
                        if (d != null) {
                            if (d.traps != null) TRAPS.addAll(d.traps);
                            if (d.cursed != null) for (var e : d.cursed.entrySet()) CURSED.put(UUID.fromString(e.getKey()), e.getValue());
                        }
                    }
                }
            } catch (Exception e) {
                UnstableRealms.LOGGER.error("Could not read chunk ban file", e);
            }
        }

        private static void save() {
            try {
                Data d = new Data();
                d.traps.addAll(TRAPS);
                for (var e : CURSED.entrySet()) d.cursed.put(e.getKey().toString(), e.getValue());
                Files.writeString(file(), new GsonBuilder().setPrettyPrinting().create().toJson(d));
            } catch (Exception e) {
                UnstableRealms.LOGGER.error("Could not save chunk ban file", e);
            }
        }

        private static String trapKey(String dim, BlockPos pos) {
            return dim + " " + pos.getX() + " " + pos.getY() + " " + pos.getZ();
        }

        private static String chunkKey(String dim, ChunkPos cp) {
            return dim + " " + cp.x + " " + cp.z;
        }

        public static void addTrap(String dim, BlockPos pos) {
            TRAPS.add(trapKey(dim, pos));
            save();
        }

        public static void curse(ServerPlayerEntity p, String dim, ChunkPos cp) {
            CURSED.put(p.getUuid(), chunkKey(dim, cp));
            save();
            p.sendMessage(Text.literal("Something about that felt very wrong...").formatted(Formatting.DARK_GRAY), false);
        }

        public static boolean isCursed(UUID id) { return CURSED.containsKey(id); }

        public static void clearCurse(UUID id) {
            if (CURSED.remove(id) != null) save();
        }

        /** Registers the break/disconnect/tick hooks. Call once from onInitialize. */
        public static void registerHooks() {
            PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
                if (!(world instanceof ServerWorld sw) || !(player instanceof ServerPlayerEntity sp)) return;
                String dim = sw.getRegistryKey().getValue().toString();
                String key = trapKey(dim, pos);
                if (TRAPS.remove(key)) {
                    save();
                    curse(sp, dim, new ChunkPos(pos));
                }
            });

            ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
                ServerPlayerEntity p = handler.getPlayer();
                if (p == null) return;
                UUID id = p.getUuid();
                String cursedChunk = CURSED.get(id);
                if (cursedChunk == null) return;
                String dim = p.getEntityWorld().getRegistryKey().getValue().toString();
                ChunkPos cp = new ChunkPos(p.getBlockPos());
                if (cursedChunk.equals(chunkKey(dim, cp))) {
                    String cmd = "ban " + p.getGameProfile().name() + " " + Config.get().chunkBanReason;
                    server.getCommandManager().parseAndExecute(server.getCommandSource(), cmd);
                }
                CURSED.remove(id);
                save();
            });

            ServerTickEvents.END_SERVER_TICK.register(server -> {
                if (CURSED.isEmpty() || server.getTicks() % 20 != 0) return;
                for (UUID id : new ArrayList<>(CURSED.keySet())) {
                    ServerPlayerEntity p = server.getPlayerManager().getPlayer(id);
                    if (p == null) continue;   // offline: stays cursed until they disconnect/rejoin logic above handles it
                    String dim = p.getEntityWorld().getRegistryKey().getValue().toString();
                    ChunkPos cp = new ChunkPos(p.getBlockPos());
                    if (!CURSED.get(id).equals(chunkKey(dim, cp))) {
                        clearCurse(id);
                        p.sendMessage(Text.literal("The feeling fades.").formatted(Formatting.GRAY), false);
                    }
                }
            });
        }

        public static int dissolve(MinecraftServer server, String playerName) {
            server.getCommandManager().parseAndExecute(server.getCommandSource(), "pardon " + playerName);
            int cleared = 0;
            for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                if (p.getGameProfile().name().equalsIgnoreCase(playerName) && CURSED.remove(p.getUuid()) != null) cleared++;
            }
            save();
            return cleared;
        }
    }

    // ------------------------------------------------------------------ orbital types

    public enum OrbitalType {
        NUKE("nuke", "Nuke Shot", Formatting.RED, "A spiral of TNT rings erupts across the ground.", true),
        STAB("stab", "Stab Shot", Formatting.DARK_RED, "A narrow shaft blasted straight down, launching anything caught in it.", true),
        WOLVES("wolves", "Wolf Machine", Formatting.GRAY, "Armored wolves appear at your feet and hunt until they die.", false),
        WITHER("wither", "Wither Cannon", Formatting.DARK_AQUA, "A storm of wither skulls converges on one point.", true),
        RAILGUN("railgun", "Railgun Array", Formatting.WHITE, "A dense hail of arrows fast enough to kill in one hit.", true),
        MOB("mob", "Mob Shot", Formatting.GOLD, "Drops a chosen mob from the sky.", true),
        WIND_CHARGE("wind_charge", "Wind Orbital", Formatting.AQUA, "A huge burst of wind charges forms around you.", false),
        STASIS_AIM("stasis_aim", "Aiming Stasis", Formatting.LIGHT_PURPLE, "Teleports you to the spot you aim at.", true),
        STASIS("stasis", "Stasis Chamber", Formatting.LIGHT_PURPLE, "Instantly teleports you to coordinates fixed when the rod was made.", false),
        MAFIA("mafia", "Mafia Shot", Formatting.DARK_PURPLE, "Sends the listed players into the void.", false),
        CHUNK_EATER("chunk_eater", "Chunk Eater", Formatting.DARK_GRAY, "Erases a 5-chunk radius around you in a wave of explosions.", false),
        CHUNK_BAN("chunk_ban", "Chunk Ban", Formatting.BLACK, "Places a cursed trap; breaking it risks a ban.", true),
        LIGHTNING("lightning", "Lightning Storm", Formatting.YELLOW, "Repeated lightning strikes hammer one point.", true),
        THORNS("thorns", "Thorns Machine", Formatting.DARK_GREEN, "Toggle: tagged players take repeating damage until you pull it again or they die.", false),
        TOTEM_OF_NULL("totem_of_null", "Totem of Null", Formatting.DARK_PURPLE, "Held item for Null Orbital. Its own 'pops on death' trigger is not wired up yet.", false),
        TOTEM_STASIS("totemstasis", "Totem Stasis", Formatting.LIGHT_PURPLE, "A real totem that should teleport you to fixed coordinates when it pops. Trigger not wired up yet.", false),
        NULL_ORBITAL("null", "Null Orbital", Formatting.DARK_GRAY, "Needs the Totem of Null in your offhand; summons the Null army via Vexbot.", false);

        public final String commandId;
        public final String displayName;
        public final Formatting color;
        public final String description;
        public final boolean needsAim;

        OrbitalType(String commandId, String displayName, Formatting color, String description, boolean needsAim) {
            this.commandId = commandId;
            this.displayName = displayName;
            this.color = color;
            this.description = description;
            this.needsAim = needsAim;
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

    public static final class Orbitals {
        private Orbitals() {}

        public static String fire(OrbitalType type, ServerWorld w, ServerPlayerEntity caster, Vec3d t, NbtCompound data) {
            return switch (type) {
                case NUKE -> NukeOrbital.fire(w, caster, t, data);
                case STAB -> StabOrbital.fire(w, caster, t);
                case WOLVES -> WolvesOrbital.fire(w, caster, data);
                case WITHER -> WitherOrbital.fire(w, caster, t, data);
                case RAILGUN -> RailgunOrbital.fire(w, caster, t, data);
                case MOB -> MobOrbital.fire(w, caster, t, data);
                case WIND_CHARGE -> WindOrbital.fire(w, caster);
                case STASIS_AIM -> StasisAimOrbital.fire(w, caster, t);
                case STASIS -> StasisChamberOrbital.fire(w, caster, data);
                case MAFIA -> MafiaOrbital.fire(w, caster, data);
                case CHUNK_EATER -> ChunkEaterOrbital.fire(w, caster);
                case CHUNK_BAN -> ChunkBanOrbital.fire(w, caster, t);
                case LIGHTNING -> LightningOrbital.fire(w, t);
                case THORNS -> ThornsOrbital.fire(w, data);
                case TOTEM_OF_NULL -> "This item has no right-click effect; hold it in your offhand for Null Orbital.";
                case TOTEM_STASIS -> "This totem's trigger is not wired up yet; it does nothing on right-click.";
                case NULL_ORBITAL -> NullOrbital.fire(w, caster, data);
            };
        }
    }

    // ------------------------------------------------------------------ orbitals

    /**
     * Nuke mechanics based on Orbital+ by Jhiro, used with the author's permission (credited in
     * fabric.mod.json). Orbital+'s pattern: TNT hang still 67 blocks above the target, then
     * ring after ring of TNT burst outward at once, each ring faster than the last.
     *
     * Change from the original, so the blast is symmetric and simultaneous on any terrain: the
     * burst now expands as a perfectly flat, gravity-free disc, then every TNT is dropped at the
     * same instant with a vertical speed worked out so that it reaches the ground under its own
     * landing spot exactly when its fuse ends. All of them explode on the same tick, each at
     * ground level, instead of some hitting hills early and others still falling over valleys.
     */
    public static final class NukeOrbital {
        private static final int FUSE = 80;
        private static final int BURST_DELAY = 3;    // ticks held still before the burst (as in Orbital+)
        private static final int FLAT_TICKS = 22;    // ticks of flat expansion before the drop
        private static final double DRAG = 0.98;     // TNT's per-tick velocity multiplier
        private static final double GRAVITY = 0.04;

        private NukeOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t, NbtCompound data) {
            Config c = Config.get();
            int rings = Math.max(1, data.getInt("rings").orElse(c.nukeDefaultRings));
            double x = t.x, y = t.y + 67.0, z = t.z;
            double baseSpeed = 0.025, speedStep = 0.2;
            Map<UUID, Vec3d> burst = new HashMap<>();
            Random rnd = w.getRandom();

            for (int i = 0; i < 5 && burst.size() < c.nukeMaxTnt; i++) {
                burst.put(spawn(w, caster, x, y, z).getUuid(), Vec3d.ZERO);
            }
            for (int r = 1; r <= rings && burst.size() < c.nukeMaxTnt; r++) {
                double ringSpeed = baseSpeed + r * speedStep;
                int tntCount = 90 + (r - 1);
                for (int i = 0; i < tntCount && burst.size() < c.nukeMaxTnt; i++) {
                    double angle = rnd.nextDouble() * Math.PI * 2;
                    burst.put(spawn(w, caster, x, y, z).getUuid(),
                            new Vec3d(Math.cos(angle) * ringSpeed, 0, Math.sin(angle) * ringSpeed));
                }
            }

            Scheduler.later(BURST_DELAY, () -> {
                for (Map.Entry<UUID, Vec3d> e : burst.entrySet()) {
                    if (w.getEntity(e.getKey()) instanceof TntEntity tnt) {
                        tnt.setVelocity(e.getValue());
                        tnt.velocityDirty = true;
                    }
                }
            });
            double fallbackGround = t.y;
            Scheduler.later(BURST_DELAY + FLAT_TICKS, () -> drop(w, burst.keySet(), fallbackGround));
            return null;
        }

        /** Spawns a motionless, gravity-free primed TNT so every piece starts from identical conditions. */
        private static TntEntity spawn(ServerWorld w, ServerPlayerEntity caster, double x, double y, double z) {
            TntEntity tnt = new TntEntity(w, x, y, z, caster);
            tnt.setVelocity(Vec3d.ZERO);
            tnt.setNoGravity(true);
            tnt.setFuse(FUSE);
            w.spawnEntity(tnt);
            return tnt;
        }

        /**
         * Gives every TNT the vertical speed that lands it on the ground under its own landing
         * spot at the very tick its fuse runs out. Per tick TNT does: v -= gravity; move by v;
         * v *= drag - so over k ticks the horizontal travel is v*(1-drag^k)/(1-drag), and the
         * vertical speed needed to cover a drop D is solved from the same series.
         */
        private static void drop(ServerWorld w, Set<UUID> ids, double fallbackGroundY) {
            int k = FUSE - (BURST_DELAY + FLAT_TICKS);
            double span = (1 - Math.pow(DRAG, k)) / (1 - DRAG);
            double terminal = GRAVITY / (1 - DRAG);
            for (UUID id : ids) {
                if (!(w.getEntity(id) instanceof TntEntity tnt)) continue;
                Vec3d v = tnt.getVelocity();
                int bx = (int) Math.floor(tnt.getX() + v.x * span);
                int bz = (int) Math.floor(tnt.getZ() + v.z * span);
                double groundY = w.getChunkManager().isChunkLoaded(bx >> 4, bz >> 4)
                        ? w.getTopY(Heightmap.Type.MOTION_BLOCKING, bx, bz)
                        : fallbackGroundY;
                double drop = groundY - tnt.getY();
                double vy = (drop + terminal * k) / span - terminal + GRAVITY;
                tnt.setNoGravity(false);
                tnt.setVelocity(v.x, vy, v.z);
                tnt.velocityDirty = true;
            }
        }
    }

    /** A narrow shaft of 1-tick TNT, top to bottom, plus a direct launch for anything caught in it. */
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
            // Launch and the first explosions happen together, on this very tick.
            launch(w, x, t.y, z, c);
            shaft(w, caster, x, z, top, step, charges, 0, rnd);
            return null;
        }

        private static void launch(ServerWorld w, double x, double y, double z, Config c) {
            double r = c.stabKnockRadius;
            for (Entity e : w.getOtherEntities(null, new net.minecraft.util.math.Box(x - r, y - 2, z - r, x + r, y + 20, z + r),
                    en -> en instanceof LivingEntity)) {
                double dx = e.getX() - x, dz = e.getZ() - z;
                double len = Math.max(0.1, Math.sqrt(dx * dx + dz * dz));
                e.setVelocity(dx / len * c.stabKnockback, c.stabKnockback * 1.4, dz / len * c.stabKnockback);
                e.velocityDirty = true;
            }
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

    /** Armored wolves appear at coordinates fixed when the rod was made, and hunt until they die - no despawn. */
    public static final class WolvesOrbital {
        private WolvesOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, NbtCompound data) {
            if (!data.getDouble("wx").isPresent()) return "This rod has no destination set.";
            Config c = Config.get();
            int count = Math.min(data.getInt("wolf").orElse(20), c.wolfMax);
            int per = Math.max(1, c.wolfBatch);
            Random rnd = w.getRandom();
            double cx = data.getDouble("wx").orElse(0.0);
            double cy = data.getDouble("wy").orElse(0.0);
            double cz = data.getDouble("wz").orElse(0.0);
            PlayerEntity victim = w.getClosestPlayer(cx, cy, cz, c.wolfTargetRange, e -> e != caster);

            for (int b = 0; b * per < count; b++) {
                final int start = b * per;
                Scheduler.later(1 + b, () -> {
                    int end = Math.min(count, start + per);
                    for (int i = start; i < end; i++) {
                        WolfEntity wolf = EntityType.WOLF.create(w, SpawnReason.COMMAND);
                        if (wolf == null) continue;
                        double ang = rnd.nextDouble() * Math.PI * 2;
                        double dist = 1 + rnd.nextDouble() * 3;
                        wolf.setPosition(cx + Math.cos(ang) * dist, cy, cz + Math.sin(ang) * dist);
                        wolf.setYaw(rnd.nextFloat() * 360f);
                        setAttr(wolf.getAttributeInstance(EntityAttributes.MAX_HEALTH), c.wolfHealth);
                        wolf.setHealth((float) c.wolfHealth);
                        setAttr(wolf.getAttributeInstance(EntityAttributes.ATTACK_DAMAGE), c.wolfDamage);
                        wolf.addStatusEffect(new StatusEffectInstance(StatusEffects.SPEED, Integer.MAX_VALUE, 1, true, false));
                        wolf.addStatusEffect(new StatusEffectInstance(StatusEffects.STRENGTH, Integer.MAX_VALUE, 1, true, false));
                        wolf.addStatusEffect(new StatusEffectInstance(StatusEffects.FIRE_RESISTANCE, Integer.MAX_VALUE, 0, true, false));
                        wolf.equipStack(EquipmentSlot.BODY, new ItemStack(Items.WOLF_ARMOR));
                        if (victim != null) wolf.setTarget(victim);
                        w.spawnEntity(wolf);
                    }
                });
            }
            return null;
        }

        private static void setAttr(EntityAttributeInstance attr, double value) {
            if (attr != null) attr.setBaseValue(value);
        }
    }

    /**
     * Two variants, picked when the rod is made:
     *  - "circular": the pattern from Orbital+ by Jhiro, used with the author's permission
     *    (credited in fabric.mod.json). After a short wait, a volley of charged skulls spawns
     *    at one point 57 blocks above the target and flies outward in a downward cone, so they
     *    land spread across a circle (default 100 blocks wide).
     *  - "straight": this mod's original version - a spinning ball of soul fire, then skulls
     *    stream down and converge tightly onto the target.
     * Rods made before variants existed have no variant stored, so they stay "straight".
     */
    public static final class WitherOrbital {
        private WitherOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t, NbtCompound data) {
            Config c = Config.get();
            int skulls = Math.min(data.getInt("skulls").orElse(100), c.witherMaxSkulls);
            String variant = data.getString("variant").orElse("straight");
            if (variant.equals("circular")) return fireCircular(w, t, skulls, c);
            return fireStraight(w, caster, t, skulls, c);
        }

        private static String fireCircular(ServerWorld w, Vec3d t, int skulls, Config c) {
            double spawnX = t.x, spawnY = t.y + 57.0, spawnZ = t.z;
            // The cone is chosen so the skulls reach the ground within "range" blocks across.
            double k = c.witherCircularRange / 2.0 / 57.0;
            double rangeRatio = 1.0 - 1.0 / Math.sqrt(k * k + 1.0);
            double speed = 1.25;
            Random rnd = w.getRandom();

            Scheduler.later(Math.max(1, c.witherCircularDelayTicks), () -> {
                for (int i = 0; i < skulls; i++) {
                    double y = -1.0 + rnd.nextDouble() * rangeRatio;
                    double theta = rnd.nextDouble() * 2.0 * Math.PI;
                    double radiusAtY = Math.sqrt(Math.max(0.0, 1.0 - y * y));
                    WitherSkullEntity skull = EntityType.WITHER_SKULL.create(w, SpawnReason.COMMAND);
                    if (skull == null) continue;
                    skull.setCharged(true);
                    skull.setInvulnerable(true);
                    skull.setPosition(spawnX, spawnY, spawnZ);
                    skull.setVelocity(Math.cos(theta) * radiusAtY * speed, y * speed, Math.sin(theta) * radiusAtY * speed);
                    w.spawnEntity(skull);
                }
            });
            return null;
        }

        private static String fireStraight(ServerWorld w, ServerPlayerEntity caster, Vec3d t, int skulls, Config c) {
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
                        double r = c.witherConvergeRadius;
                        double dx = (t.x + (rnd.nextDouble() - 0.5) * r) - sx;
                        double dy = t.y - by;
                        double dz = (t.z + (rnd.nextDouble() - 0.5) * r) - sz;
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

    /** Dense hail of very fast arrows that one-shot whatever they hit. */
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
                        arrow.setDamage(c.railgunDamage);
                        w.spawnEntity(arrow);
                        Scheduler.later(c.railgunLifetimeTicks, arrow::discard);
                    }
                });
            }
            return null;
        }
    }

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

    /**
     * A huge burst of wind charges forming around the caster (a rough sphere), spread over many
     * ticks. windCount defaults to 1000 as asked; that many real projectiles is still a lot of
     * network traffic, so it is batched hard (windPerTick) - if your server is weak, lower
     * windCount in the config rather than the per-tick batch size.
     */
    public static final class WindOrbital {
        private WindOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster) {
            Config c = Config.get();
            double cx = caster.getX(), cy = caster.getY() + 1, cz = caster.getZ();
            int total = Math.max(1, c.windCount);
            int per = Math.max(1, c.windPerTick);
            double goldenAngle = Math.PI * (3 - Math.sqrt(5));   // Fibonacci sphere spacing

            for (int b = 0; b * per < total; b++) {
                final int start = b * per;
                Scheduler.later(1 + b, () -> {
                    int end = Math.min(total, start + per);
                    for (int i = start; i < end; i++) {
                        WindChargeEntity wc = EntityType.WIND_CHARGE.create(w, SpawnReason.COMMAND);
                        if (wc == null) continue;
                        double yFrac = 1 - (i / (double) Math.max(1, total - 1)) * 2;
                        double radiusAtY = Math.sqrt(Math.max(0, 1 - yFrac * yFrac));
                        double theta = goldenAngle * i;
                        double px = cx + Math.cos(theta) * radiusAtY * c.windRadius;
                        double pz = cz + Math.sin(theta) * radiusAtY * c.windRadius;
                        double py = cy + yFrac * c.windRadius;
                        wc.setOwner(caster);
                        wc.setPosition(px, py, pz);
                        double dx = px - cx, dy = py - cy, dz = pz - cz;
                        double len = Math.max(0.1, Math.sqrt(dx * dx + dy * dy + dz * dz));
                        wc.setVelocity(dx / len * 0.6, dy / len * 0.6, dz / len * 0.6);
                        w.spawnEntity(wc);
                    }
                });
            }
            return null;
        }
    }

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
                            Tp.to(w, w.getRegistryKey().getValue().toString(), caster, p.getX() + 0.5, p.getY(), p.getZ() + 0.5);
                            return null;
                        }
                    }
                }
            }
            return "No safe landing spot there.";
        }
    }

    /** Targets are space-separated names baked into the rod at creation time (offline names allowed). */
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
            Scheduler.later(Math.max(1, c.mafiaGraceTicks), () -> {
                for (UUID id : victims) {
                    ServerPlayerEntity p = server.getPlayerManager().getPlayer(id);
                    if (p == null || !p.isAlive()) continue;
                    Tp.to((ServerWorld) p.getEntityWorld(), dim, p, p.getX(), voidY, p.getZ());
                }
            });
            return null;
        }
    }

    /**
     * Clears every chunk in a radius around the caster EXCEPT the one the caster is standing on.
     * No TNT entities: just the explosion sound and particles, so it is fast. Blocks still clear
     * a little at a time per tick (not all 121 chunks in one instant) - that limit is what keeps
     * this from re-triggering the same packet-size crash a real TNT-rain version hit earlier.
     */
    public static final class ChunkEaterOrbital {
        private ChunkEaterOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster) {
            Config c = Config.get();
            ChunkPos center = new ChunkPos(caster.getBlockPos());
            List<ChunkPos> chunks = new ArrayList<>();
            for (int dx = -c.chunkEaterRadius; dx <= c.chunkEaterRadius; dx++) {
                for (int dz = -c.chunkEaterRadius; dz <= c.chunkEaterRadius; dz++) {
                    if (dx == 0 && dz == 0) continue;   // keep the caster's own chunk
                    chunks.add(new ChunkPos(center.x + dx, center.z + dz));
                }
            }
            w.playSound(null, caster.getX(), caster.getY(), caster.getZ(),
                    SoundEvents.ENTITY_GENERIC_EXPLODE, SoundCategory.BLOCKS, 4.0F, 0.8F);
            for (ChunkPos cp : chunks) {
                double px = cp.getStartX() + 8, pz = cp.getStartZ() + 8;
                double py = w.getTopY(Heightmap.Type.MOTION_BLOCKING, (int) px, (int) pz);
                w.spawnParticles(ParticleTypes.EXPLOSION_EMITTER, px, py, pz, 3, 6, 3, 6, 0);
            }
            Set<String> protectedIds = new HashSet<>(c.protectedBlocks);
            int maxY = w.getBottomY() + w.getHeight() - 1;
            eatChunk(w, chunks, 0, maxY, w.getBottomY(), Math.max(1, c.chunkEaterLayersPerTick), protectedIds);
            return null;
        }

        private static void eatChunk(ServerWorld w, List<ChunkPos> chunks, int index,
                                      int maxY, int minY, int layersPerTick, Set<String> prot) {
            if (index >= chunks.size()) return;
            ChunkPos cp = chunks.get(index);
            eat(w, cp.getStartX(), cp.getStartZ(), maxY, minY, layersPerTick, prot,
                    () -> eatChunk(w, chunks, index + 1, maxY, minY, layersPerTick, prot));
        }

        private static void eat(ServerWorld w, int sx, int sz, int y, int minY, int layersPerTick, Set<String> prot, Runnable onDone) {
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
                Scheduler.later(1, () -> eat(w, sx, sz, next, minY, layersPerTick, prot, onDone));
            } else {
                onDone.run();
            }
        }
    }

    /** Places a shulker box trap in front of the caster; see ChunkBanStore for what breaking it does. */
    public static final class ChunkBanOrbital {
        private ChunkBanOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, Vec3d t) {
            BlockPos pos = BlockPos.ofFloored(t.x, t.y + 1, t.z);
            if (!w.getBlockState(pos).isAir()) pos = pos.up();
            w.setBlockState(pos, Blocks.SHULKER_BOX.getDefaultState(), Block.NOTIFY_ALL);
            // No custom name here: BlockEntity's NBT-read API keeps changing across versions,
            // and the name was purely cosmetic, so a plain shulker box is used instead of
            // risking another build break over a "???" label.
            ChunkBanStore.addTrap(w.getRegistryKey().getValue().toString(), pos);
            return null;
        }
    }

    /** Instantly teleports to coordinates fixed when the rod was created. 0-tick delay, no machine. */
    public static final class StasisChamberOrbital {
        private StasisChamberOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, NbtCompound data) {
            if (!data.getDouble("sx").isPresent()) return "This rod has no destination set.";
            double x = data.getDouble("sx").orElse(0.0);
            double y = data.getDouble("sy").orElse(0.0);
            double z = data.getDouble("sz").orElse(0.0);
            String dim = data.getString("sdim").orElse(w.getRegistryKey().getValue().toString());
            Tp.to(w, dim, caster, x, y, z);
            return null;
        }
    }

    /**
     * Toggle: pulling a Thorns rod the first time starts a loop that repeatedly damages every
     * tagged player who is online and alive. Pulling the SAME rod again (matched by its rod_id)
     * stops the loop. A target who dies simply stops being hurt until they respawn; only
     * re-pulling the rod turns the whole thing off.
     */
    public static final class ThornsOrbital {
        private static final Set<String> ACTIVE = new HashSet<>();

        private ThornsOrbital() {}

        public static String fire(ServerWorld w, NbtCompound data) {
            String rodId = data.getString("rod_id").orElse("");
            if (rodId.isEmpty()) return "This rod has no id.";
            if (!ACTIVE.add(rodId)) {
                ACTIVE.remove(rodId);
                return null;   // was active: this pull turns it off
            }
            String playersCsv = data.getString("players").orElse("");
            tick(w, rodId, playersCsv);
            return null;
        }

        private static void tick(ServerWorld w, String rodId, String playersCsv) {
            if (!ACTIVE.contains(rodId)) return;
            Config c = Config.get();
            MinecraftServer server = w.getServer();
            for (String n : playersCsv.split(",")) {
                if (n.isBlank()) continue;
                ServerPlayerEntity p = server.getPlayerManager().getPlayer(n.trim());
                if (p != null && p.isAlive()) {
                    p.damage(w, w.getDamageSources().magic(), (float) c.thornsDamage);
                }
            }
            Scheduler.later(Math.max(1, c.thornsIntervalTicks), () -> tick(w, rodId, playersCsv));
        }
    }

    /**
     * Checks for the Totem of Null in your offhand before doing anything. Only the "portal"
     * style is built - that is the exact Vexbot command confirmed to work. The ender-pearl
     * style described alongside it is not built: it would need either a different Vexbot
     * command or a public spawning API that was not provided, so guessing at it risked
     * shipping something that silently does nothing.
     */
    public static final class NullOrbital {
        private NullOrbital() {}

        public static String fire(ServerWorld w, ServerPlayerEntity caster, NbtCompound data) {
            ItemStack off = caster.getOffHandStack();
            if (off.getItem() != ModItems.get(OrbitalType.TOTEM_OF_NULL)) {
                return "You need the Totem of Null in your offhand for this to do anything.";
            }
            Config c = Config.get();
            int bots = data.getInt("bots").orElse(c.nullDefaultBots);
            int portals = data.getInt("portals").orElse(c.nullDefaultPortals);
            String variant = data.getString("variant").orElse("cluster");
            MinecraftServer server = w.getServer();
            // Uses the caster's own command source so the "~1 ~ ~" offsets resolve relative to
            // the caster, matching how this command behaves when a person types it themselves.
            String spawnCmd = String.format(Locale.ROOT, "vexbot null portalspawn ~1 ~ ~ %d %d %s", bots, portals, variant);
            server.getCommandManager().parseAndExecute(caster.getCommandSource(), spawnCmd);
            String joinCmd = "vexbot team join null " + caster.getGameProfile().name();
            server.getCommandManager().parseAndExecute(caster.getCommandSource(), joinCmd);
            return null;
        }
    }

    /** Several bolts, all centered on one point, plus a hard direct damage hit. */
    public static final class LightningOrbital {
        private LightningOrbital() {}

        public static String fire(ServerWorld w, Vec3d t) {
            Config c = Config.get();
            for (int i = 0; i < c.lightningStrikes; i++) {
                Scheduler.later(1 + i * Math.max(1, c.lightningDelayTicks), () -> {
                    LightningEntity bolt = EntityType.LIGHTNING_BOLT.create(w, SpawnReason.COMMAND);
                    if (bolt == null) return;
                    bolt.setPosition(t.x, t.y, t.z);
                    w.spawnEntity(bolt);
                    double r = 2.0;
                    for (Entity e : w.getOtherEntities(null, new net.minecraft.util.math.Box(t.x - r, t.y - 2, t.z - r, t.x + r, t.y + 4, t.z + r),
                            en -> en instanceof LivingEntity)) {
                        e.damage(w, w.getDamageSources().lightningBolt(), (float) c.lightningExtraDamage);
                    }
                });
            }
            return null;
        }
    }

    // ------------------------------------------------------------------ items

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
                        .rarity(Rarity.EPIC);
                RODS.put(type, Registry.register(Registries.ITEM, key, new OrbitalRodItem(type, settings)));
            }
        }
    }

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

            NbtCompound data = new NbtCompound();
            NbtComponent comp = stack.get(DataComponentTypes.CUSTOM_DATA);
            if (comp != null) data = comp.copyNbt();
            boolean oneTime = data.getBoolean("one_time_use").orElse(true);
            String rodId = data.getString("rod_id").orElse("");

            if (oneTime && SpentStore.isSpent(rodId)) {
                player.sendMessage(Text.literal("This orbital rod has already been spent.").formatted(Formatting.RED), true);
                return ActionResult.FAIL;
            }

            Vec3d target = player.getEntityPos();
            if (type.needsAim) {
                HitResult hit = user.raycast(cfg.maxCastRange, 0.0F, false);
                if (hit.getType() == HitResult.Type.MISS) {
                    player.sendMessage(Text.literal("No target within " + cfg.maxCastRange + " blocks.").formatted(Formatting.RED), true);
                    return ActionResult.FAIL;
                }
                target = hit.getPos();
            }

            String error = Orbitals.fire(type, sw, player, target, data);
            if (error != null) {
                player.sendMessage(Text.literal(error).formatted(Formatting.RED), true);
                return ActionResult.FAIL;
            }

            // No cast sound for any orbital. Only teleports make a sound (ender-style, from Tp.to).
            player.sendMessage(Text.literal(type.displayName + " activated").formatted(type.color), true);

            if (oneTime) {
                SpentStore.markSpent(rodId);
                if (user.isCreative()) {
                    stack.decrement(1);
                } else {
                    stack.damage(1, user, hand == Hand.MAIN_HAND ? EquipmentSlot.MAINHAND : EquipmentSlot.OFFHAND);
                }
            }
            // Reusable rods: no cooldown at all, as asked - they can be fired again immediately.
            return ActionResult.SUCCESS;
        }

        /** Builds a rod stack: name, vanilla fishing-rod model, no glint, data, rod id and lore. */
        public static ItemStack create(OrbitalType type, boolean oneTime, NbtCompound params) {
            ItemStack stack = new ItemStack(ModItems.get(type));
            NbtCompound nbt = params.copy();
            nbt.putString("orbital", type.commandId);
            nbt.putBoolean("one_time_use", oneTime);
            nbt.putString("rod_id", UUID.randomUUID().toString());
            stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt));
            stack.set(DataComponentTypes.ITEM_NAME, Text.literal(type.displayName).formatted(type.color));
            stack.set(DataComponentTypes.ITEM_MODEL, Identifier.of("minecraft",
                    (type == OrbitalType.TOTEM_OF_NULL || type == OrbitalType.TOTEM_STASIS) ? "totem_of_undying" : "fishing_rod"));

            List<Text> lore = new ArrayList<>();
            lore.add(line(type.description, Formatting.GRAY));
            addInt(lore, nbt, "rings", "Rings");
            addInt(lore, nbt, "wolf", "Wolves");
            addInt(lore, nbt, "skulls", "Skulls");
            if (type == OrbitalType.WITHER && nbt.getString("variant").isPresent()) {
                lore.add(line("Variant: " + nbt.getString("variant").orElse(""), Formatting.GOLD));
            }
            addInt(lore, nbt, "arrows", "Arrows");
            if (nbt.getString("mob_type").isPresent()) {
                lore.add(line("Mob: " + nbt.getString("mob_type").orElse("") + " x" + nbt.getInt("mob_amount").orElse(1), Formatting.GOLD));
            }
            if (nbt.getString("players").isPresent()) {
                lore.add(line("Targets: " + nbt.getString("players").orElse("").replace(",", ", "), Formatting.GOLD));
            }
            lore.add(line(oneTime ? "One use - breaks after firing" : "Reusable - no cooldown", Formatting.DARK_GRAY));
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
     * /unstable orbitals give <type> ...params... <amount> [breakable]
     * /unstable orbitals commence <type> <x> <y> <z> ...params...   (fires directly, no rod)
     * /unstable orbitals chunkban dissolve <player>
     * /unstable orbitals list     /unstable reload
     *
     * "commence" does not apply to mafia (targets players, not a point) or chunk_ban/stasis_aim's
     * own player-teleport step - stasis_aim under commence instead teleports the command's
     * executor to the given coordinates, same logic as the rod.
     */
    public static final class UnstableCommand {
        private static final SuggestionProvider<ServerCommandSource> WITHER_VARIANTS =
                (ctx, builder) -> CommandSource.suggestMatching(List.of("circular", "straight"), builder);
        private static final SuggestionProvider<ServerCommandSource> MOBS =
                (ctx, builder) -> CommandSource.suggestIdentifiers(Registries.ENTITY_TYPE.getIds(), builder);

        private record Spec(String name, ArgumentType<?> type, SuggestionProvider<ServerCommandSource> suggest) {}

        private UnstableCommand() {}

        private static Spec spec(String name, ArgumentType<?> type) { return new Spec(name, type, null); }
        private static Spec spec(String name, ArgumentType<?> type, SuggestionProvider<ServerCommandSource> s) { return new Spec(name, type, s); }

        public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
            LiteralArgumentBuilder<ServerCommandSource> give = literal("give");
            give.then(giveOrbital("nuke", OrbitalType.NUKE, true, spec("rings", IntegerArgumentType.integer(1, 100))));
            give.then(giveOrbital("stab", OrbitalType.STAB, true));
            give.then(literal("wolf").then(argument("x", DoubleArgumentType.doubleArg())
                    .then(argument("y", DoubleArgumentType.doubleArg())
                    .then(argument("z", DoubleArgumentType.doubleArg())
                    .then(argument("wolf", IntegerArgumentType.integer(1, 300))
                    .then(argument("amount", IntegerArgumentType.integer(1, 64))
                    .then(argument("breakable", BoolArgumentType.bool()).executes(ctx -> giveWolf(ctx)))))))));
            give.then(giveOrbital("wither", OrbitalType.WITHER, true,
                    spec("variant", StringArgumentType.word(), WITHER_VARIANTS),
                    spec("skulls", IntegerArgumentType.integer(1, 4000))));
            give.then(giveOrbital("railgun", OrbitalType.RAILGUN, true, spec("arrows", IntegerArgumentType.integer(1, 4000))));
            give.then(giveOrbital("mob", OrbitalType.MOB, true,
                    spec("mobtype", IdentifierArgumentType.identifier(), MOBS),
                    spec("mobamount", IntegerArgumentType.integer(1, 500))));
            give.then(giveOrbital("wind_charge", OrbitalType.WIND_CHARGE, true));
            give.then(giveOrbital("stasis_aim", OrbitalType.STASIS_AIM, true));
            give.then(literal("mafia").then(argument("amount", IntegerArgumentType.integer(1, 64))
                    .then(argument("breakable", BoolArgumentType.bool())
                    .then(argument("players", StringArgumentType.greedyString()).executes(ctx -> giveMafia(ctx))))));
            give.then(giveOrbital("chunk_eater", OrbitalType.CHUNK_EATER, true));
            give.then(giveOrbital("chunk_ban", OrbitalType.CHUNK_BAN, true));
            give.then(giveOrbital("lightning", OrbitalType.LIGHTNING, true, spec("strikes", IntegerArgumentType.integer(1, 100))));
            give.then(literal("stasis").then(argument("x", DoubleArgumentType.doubleArg())
                    .then(argument("y", DoubleArgumentType.doubleArg())
                    .then(argument("z", DoubleArgumentType.doubleArg())
                    .then(argument("amount", IntegerArgumentType.integer(1, 64))
                    .then(argument("breakable", BoolArgumentType.bool()).executes(ctx -> giveStasis(ctx))))))));
            give.then(literal("totemstasis").then(argument("x", DoubleArgumentType.doubleArg())
                    .then(argument("y", DoubleArgumentType.doubleArg())
                    .then(argument("z", DoubleArgumentType.doubleArg())
                    .then(argument("amount", IntegerArgumentType.integer(1, 64)).executes(ctx -> giveTotemStasis(ctx)))))));
            give.then(literal("thorns").then(argument("amount", IntegerArgumentType.integer(1, 64))
                    .then(argument("breakable", BoolArgumentType.bool())
                    .then(argument("players", StringArgumentType.greedyString()).executes(ctx -> giveThorns(ctx))))));
            give.then(literal("totem_of_null").then(argument("amount", IntegerArgumentType.integer(1, 64))
                    .then(argument("players", StringArgumentType.greedyString()).executes(ctx -> giveTotemOfNull(ctx)))));
            give.then(giveOrbital("null", OrbitalType.NULL_ORBITAL, true,
                    spec("variant", StringArgumentType.word()),
                    spec("bots", IntegerArgumentType.integer(1, 1000)),
                    spec("portals", IntegerArgumentType.integer(1, 1000))));

            LiteralArgumentBuilder<ServerCommandSource> commence = literal("commence");
            commence.then(commenceOrbital("nuke", OrbitalType.NUKE, spec("rings", IntegerArgumentType.integer(1, 100))));
            commence.then(commenceOrbital("stab", OrbitalType.STAB));
            commence.then(commenceOrbital("wolf", OrbitalType.WOLVES, spec("wolf", IntegerArgumentType.integer(1, 300))));
            commence.then(commenceOrbital("wither", OrbitalType.WITHER,
                    spec("variant", StringArgumentType.word(), WITHER_VARIANTS),
                    spec("skulls", IntegerArgumentType.integer(1, 4000))));
            commence.then(commenceOrbital("railgun", OrbitalType.RAILGUN, spec("arrows", IntegerArgumentType.integer(1, 4000))));
            commence.then(commenceOrbital("mob", OrbitalType.MOB,
                    spec("mobtype", IdentifierArgumentType.identifier(), MOBS),
                    spec("mobamount", IntegerArgumentType.integer(1, 500))));
            commence.then(commenceOrbital("chunk_eater", OrbitalType.CHUNK_EATER));
            commence.then(commenceOrbital("chunk_ban", OrbitalType.CHUNK_BAN));
            commence.then(commenceOrbital("lightning", OrbitalType.LIGHTNING, spec("strikes", IntegerArgumentType.integer(1, 100))));

            LiteralArgumentBuilder<ServerCommandSource> orb = literal("orbitals");
            orb.then(give);
            orb.then(commence);
            orb.then(literal("chunkban").then(literal("dissolve")
                    .then(argument("player", StringArgumentType.word()).executes(ctx -> {
                        String name = StringArgumentType.getString(ctx, "player");
                        int n = ChunkBanStore.dissolve(ctx.getSource().getServer(), name);
                        ctx.getSource().sendFeedback(() -> Text.literal("Pardoned " + name + " and cleared " + n + " curse flag(s)."), true);
                        return n;
                    }))));

            LiteralArgumentBuilder<ServerCommandSource> untag = literal("untag");
            untag.then(literal("mafia").then(argument("players", StringArgumentType.greedyString())
                    .executes(ctx -> untag(ctx, OrbitalType.MAFIA))));
            untag.then(literal("thorns").then(argument("players", StringArgumentType.greedyString())
                    .executes(ctx -> untag(ctx, OrbitalType.THORNS))));
            untag.then(literal("totem_of_null").then(argument("players", StringArgumentType.greedyString())
                    .executes(ctx -> untag(ctx, OrbitalType.TOTEM_OF_NULL))));
            untag.then(literal("chunkban").then(argument("players", StringArgumentType.word())
                    .executes(ctx -> {
                        String name = StringArgumentType.getString(ctx, "players");
                        int n = ChunkBanStore.dissolve(ctx.getSource().getServer(), name);
                        ctx.getSource().sendFeedback(() -> Text.literal("Pardoned " + name + " and cleared " + n + " curse flag(s)."), true);
                        return n;
                    })));
            orb.then(literal("list").executes(ctx -> {
                ctx.getSource().sendFeedback(() -> Text.literal("Orbitals: " + String.join(", ", OrbitalType.ids())), false);
                return OrbitalType.values().length;
            }));

            dispatcher.register(literal("Yunstable")
                    .requires(Perms.admin())
                    .then(literal("reload").executes(ctx -> {
                        Config.load();
                        SpentStore.load();
                        ChunkBanStore.load();
                        ctx.getSource().sendFeedback(() -> Text.literal("Unstable Orbitals config reloaded."), true);
                        return 1;
                    }))
                    .then(orb)
                    .then(untag));
        }

        // ---- give subtree ----

        private static LiteralArgumentBuilder<ServerCommandSource> giveOrbital(String name, OrbitalType type, boolean amount, Spec... specs) {
            Command<ServerCommandSource> run = ctx -> giveRod(ctx, type);
            LiteralArgumentBuilder<ServerCommandSource> lit = literal(name);
            ArgumentBuilder<ServerCommandSource, ?> inner = argument("breakable", BoolArgumentType.bool()).executes(run);
            if (amount) {
                RequiredArgumentBuilder<ServerCommandSource, Integer> a =
                        argument("amount", IntegerArgumentType.integer(1, 64)).executes(run);
                a.then(inner);
                inner = a;
            }
            for (int i = specs.length - 1; i >= 0; i--) {
                RequiredArgumentBuilder<ServerCommandSource, ?> n = argument(specs[i].name(), specs[i].type());
                if (specs[i].suggest() != null) n.suggests(specs[i].suggest());
                n.then(inner);
                inner = n;
            }
            lit.then(inner);
            return lit;
        }

        private static int giveMafia(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
            ServerCommandSource src = ctx.getSource();
            ServerPlayerEntity player = src.getPlayerOrThrow();
            Set<String> names = namesOf(ctx);
            if (names == null) return 0;
            int amount = IntegerArgumentType.getInteger(ctx, "amount");
            boolean breakable = BoolArgumentType.getBool(ctx, "breakable");
            NbtCompound params = new NbtCompound();
            params.putString("players", String.join(",", names));
            for (int i = 0; i < amount; i++) {
                player.getInventory().offerOrDrop(OrbitalRodItem.create(OrbitalType.MAFIA, breakable, params));
            }
            src.sendFeedback(() -> Text.literal("Gave you " + amount + " x Mafia Shot targeting " + String.join(", ", names) + "."), true);
            return amount;
        }

        /**
         * Parses space-separated player names (not live selectors, so offline names can be
         * tagged too, same as before) from the greedy "players" argument. Returns null (after
         * sending an error) if a token is not a plausible name or the list is too long.
         */
        private static Set<String> namesOf(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
            ServerCommandSource src = ctx.getSource();
            Set<String> names = new LinkedHashSet<>();
            String raw;
            try {
                raw = StringArgumentType.getString(ctx, "players");
            } catch (IllegalArgumentException e) {
                return names;
            }
            for (String n : raw.trim().split("\\s+")) {
                if (n.isBlank()) continue;
                if (!n.matches("[A-Za-z0-9_]{1,16}")) {
                    src.sendError(Text.literal("'" + n + "' is not a valid player name."));
                    return null;
                }
                names.add(n);
            }
            if (names.size() > Config.get().mafiaMaxNames) {
                src.sendError(Text.literal("Too many names (max " + Config.get().mafiaMaxNames + ")."));
                return null;
            }
            return names;
        }

        private static int giveStasis(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
            ServerCommandSource src = ctx.getSource();
            ServerPlayerEntity player = src.getPlayerOrThrow();
            double x = DoubleArgumentType.getDouble(ctx, "x");
            double y = DoubleArgumentType.getDouble(ctx, "y");
            double z = DoubleArgumentType.getDouble(ctx, "z");
            int amount = IntegerArgumentType.getInteger(ctx, "amount");
            boolean breakable = BoolArgumentType.getBool(ctx, "breakable");
            NbtCompound params = new NbtCompound();
            params.putDouble("sx", x);
            params.putDouble("sy", y);
            params.putDouble("sz", z);
            params.putString("sdim", src.getWorld().getRegistryKey().getValue().toString());
            for (int i = 0; i < amount; i++) {
                player.getInventory().offerOrDrop(OrbitalRodItem.create(OrbitalType.STASIS, breakable, params));
            }
            src.sendFeedback(() -> Text.literal("Gave you " + amount + " x Stasis Chamber Rod to " + (int) x + ", " + (int) y + ", " + (int) z + "."), true);
            return amount;
        }

        private static int giveWolf(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
            ServerCommandSource src = ctx.getSource();
            ServerPlayerEntity player = src.getPlayerOrThrow();
            double x = DoubleArgumentType.getDouble(ctx, "x");
            double y = DoubleArgumentType.getDouble(ctx, "y");
            double z = DoubleArgumentType.getDouble(ctx, "z");
            int wolves = IntegerArgumentType.getInteger(ctx, "wolf");
            int amount = IntegerArgumentType.getInteger(ctx, "amount");
            boolean breakable = BoolArgumentType.getBool(ctx, "breakable");
            NbtCompound params = new NbtCompound();
            params.putDouble("wx", x);
            params.putDouble("wy", y);
            params.putDouble("wz", z);
            params.putInt("wolf", wolves);
            for (int i = 0; i < amount; i++) {
                player.getInventory().offerOrDrop(OrbitalRodItem.create(OrbitalType.WOLVES, breakable, params));
            }
            src.sendFeedback(() -> Text.literal("Gave you " + amount + " x Wolf Machine Rod (" + wolves + " wolves) at "
                    + (int) x + ", " + (int) y + ", " + (int) z + "."), true);
            return amount;
        }

        private static int giveTotemStasis(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
            ServerCommandSource src = ctx.getSource();
            ServerPlayerEntity player = src.getPlayerOrThrow();
            double x = DoubleArgumentType.getDouble(ctx, "x");
            double y = DoubleArgumentType.getDouble(ctx, "y");
            double z = DoubleArgumentType.getDouble(ctx, "z");
            int amount = IntegerArgumentType.getInteger(ctx, "amount");
            NbtCompound params = new NbtCompound();
            params.putDouble("sx", x);
            params.putDouble("sy", y);
            params.putDouble("sz", z);
            params.putString("sdim", src.getWorld().getRegistryKey().getValue().toString());
            for (int i = 0; i < amount; i++) {
                player.getInventory().offerOrDrop(OrbitalRodItem.create(OrbitalType.TOTEM_STASIS, false, params));
            }
            src.sendFeedback(() -> Text.literal("Gave you " + amount + " x Totem Stasis to " + (int) x + ", " + (int) y + ", " + (int) z
                    + ". Its 'pops on death' trigger is not wired up yet.").formatted(Formatting.GRAY), true);
            return amount;
        }

        private static int giveThorns(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
            ServerCommandSource src = ctx.getSource();
            ServerPlayerEntity player = src.getPlayerOrThrow();
            Set<String> names = namesOf(ctx);
            if (names == null) return 0;
            int amount = IntegerArgumentType.getInteger(ctx, "amount");
            boolean breakable = BoolArgumentType.getBool(ctx, "breakable");
            NbtCompound params = new NbtCompound();
            params.putString("players", String.join(",", names));
            for (int i = 0; i < amount; i++) {
                player.getInventory().offerOrDrop(OrbitalRodItem.create(OrbitalType.THORNS, breakable, params));
            }
            src.sendFeedback(() -> Text.literal("Gave you " + amount + " x Thorns Machine Rod tagging " + String.join(", ", names) + "."), true);
            if (breakable) {
                src.sendFeedback(() -> Text.literal("Note: a one-use Thorns rod can only ever turn the effect ON, since it breaks after the first pull.").formatted(Formatting.GRAY), false);
            }
            return amount;
        }

        private static int giveTotemOfNull(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
            ServerCommandSource src = ctx.getSource();
            ServerPlayerEntity player = src.getPlayerOrThrow();
            Set<String> names = namesOf(ctx);
            if (names == null) return 0;
            int amount = IntegerArgumentType.getInteger(ctx, "amount");
            NbtCompound params = new NbtCompound();
            params.putString("players", String.join(",", names));
            ItemStack stack = null;
            try {
                var curse = ctx.getSource().getServer().getRegistryManager()
                        .getOptionalEntry(Enchantments.VANISHING_CURSE).orElse(null);
                for (int i = 0; i < amount; i++) {
                    stack = OrbitalRodItem.create(OrbitalType.TOTEM_OF_NULL, false, params);
                    if (curse != null) {
                        EnchantmentHelper.apply(stack, builder -> builder.add(curse, 1));
                    }
                    player.getInventory().offerOrDrop(stack);
                }
            } catch (Exception e) {
                // Enchantment lookup can fail across API changes; still give the totem unenchanted
                // rather than give nothing, and say so plainly.
                for (int i = 0; i < amount; i++) {
                    player.getInventory().offerOrDrop(OrbitalRodItem.create(OrbitalType.TOTEM_OF_NULL, false, params));
                }
                src.sendFeedback(() -> Text.literal("Could not apply Curse of Vanishing (gave the totem without it).").formatted(Formatting.RED), false);
            }
            src.sendFeedback(() -> Text.literal("Gave you " + amount + " x Totem of Null tagging " + String.join(", ", names)
                    + ". Its 'pops on death' trigger is not wired up yet.").formatted(Formatting.GRAY), true);
            return amount;
        }

        /** Edits the matching rod currently in the executor's main hand, removing the listed names. */
        private static int untag(CommandContext<ServerCommandSource> ctx, OrbitalType type) throws CommandSyntaxException {
            ServerCommandSource src = ctx.getSource();
            ServerPlayerEntity player = src.getPlayerOrThrow();
            ItemStack held = player.getMainHandStack();
            if (held.getItem() != ModItems.get(type)) {
                src.sendError(Text.literal("Hold a " + type.displayName + " rod in your main hand first."));
                return 0;
            }
            NbtComponent comp = held.get(DataComponentTypes.CUSTOM_DATA);
            NbtCompound nbt = comp != null ? comp.copyNbt() : new NbtCompound();
            Set<String> remove = namesOf(ctx);
            if (remove == null) return 0;
            Set<String> remaining = new LinkedHashSet<>();
            for (String n : nbt.getString("players").orElse("").split(",")) {
                if (!n.isBlank() && remove.stream().noneMatch(n.trim()::equalsIgnoreCase)) remaining.add(n.trim());
            }
            nbt.putString("players", String.join(",", remaining));
            held.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt));
            List<Text> lore = new ArrayList<>(held.getOrDefault(DataComponentTypes.LORE, LoreComponent.DEFAULT).lines());
            for (int i = 0; i < lore.size(); i++) {
                if (lore.get(i).getString().startsWith("Targets:")) {
                    lore.set(i, Text.literal("Targets: " + String.join(", ", remaining)).formatted(Formatting.GOLD).styled(st -> st.withItalic(false)));
                }
            }
            held.set(DataComponentTypes.LORE, new LoreComponent(lore));
            src.sendFeedback(() -> Text.literal("Remaining tags: " + (remaining.isEmpty() ? "(none)" : String.join(", ", remaining))), true);
            return remaining.size();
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

        private static NbtCompound buildParams(CommandContext<ServerCommandSource> ctx, OrbitalType type, ServerCommandSource src)
                throws CommandSyntaxException {
            Config cfg = Config.get();
            NbtCompound params = new NbtCompound();
            switch (type) {
                case NUKE -> params.putInt("rings", optInt(ctx, "rings", cfg.nukeDefaultRings));
                case WOLVES -> params.putInt("wolf", optInt(ctx, "wolf", 20));
                case WITHER -> {
                    String variant;
                    try {
                        variant = StringArgumentType.getString(ctx, "variant").toLowerCase(Locale.ROOT);
                    } catch (IllegalArgumentException e) {
                        variant = "circular";
                    }
                    if (!variant.equals("circular") && !variant.equals("straight")) {
                        src.sendError(Text.literal("variant must be 'circular' or 'straight'."));
                        return null;
                    }
                    params.putString("variant", variant);
                    params.putInt("skulls", optInt(ctx, "skulls", 100));
                }
                case RAILGUN -> params.putInt("arrows", optInt(ctx, "arrows", 200));
                case LIGHTNING -> params.putInt("strikes", optInt(ctx, "strikes", cfg.lightningStrikes));
                case NULL_ORBITAL -> {
                    String variant;
                    try {
                        variant = StringArgumentType.getString(ctx, "variant");
                    } catch (IllegalArgumentException e) {
                        variant = "cluster";
                    }
                    if (!variant.equals("cluster") && !variant.equals("square")) {
                        src.sendError(Text.literal("variant must be 'cluster' or 'square'."));
                        return null;
                    }
                    params.putString("variant", variant);
                    params.putInt("bots", optInt(ctx, "bots", cfg.nullDefaultBots));
                    params.putInt("portals", optInt(ctx, "portals", cfg.nullDefaultPortals));
                }
                case MOB -> {
                    Identifier mob;
                    try {
                        mob = IdentifierArgumentType.getIdentifier(ctx, "mobtype");
                    } catch (IllegalArgumentException e) {
                        mob = null;
                    }
                    if (mob == null || !Registries.ENTITY_TYPE.containsId(mob) || !Registries.ENTITY_TYPE.get(mob).isSummonable()) {
                        src.sendError(Text.literal("'" + mob + "' is not a summonable entity."));
                        return null;
                    }
                    params.putString("mob_type", mob.toString());
                    params.putInt("mob_amount", optInt(ctx, "mobamount", 1));
                }
                default -> { }
            }
            return params;
        }

        private static int giveRod(CommandContext<ServerCommandSource> ctx, OrbitalType type) throws CommandSyntaxException {
            ServerCommandSource src = ctx.getSource();
            ServerPlayerEntity player = src.getPlayerOrThrow();
            int amount = optInt(ctx, "amount", 1);
            boolean breakable = optBool(ctx, "breakable", true);
            NbtCompound params = buildParams(ctx, type, src);
            if (params == null) return 0;

            for (int i = 0; i < amount; i++) {
                player.getInventory().offerOrDrop(OrbitalRodItem.create(type, breakable, params));
            }
            src.sendFeedback(() -> Text.literal("Gave you " + amount + " x " + type.displayName
                    + (breakable ? " (one use)." : " (reusable, no cooldown).")), true);
            return amount;
        }

        // ---- commence subtree ----

        private static LiteralArgumentBuilder<ServerCommandSource> commenceOrbital(String name, OrbitalType type, Spec... specs) {
            Command<ServerCommandSource> run = ctx -> commence(ctx, type);
            RequiredArgumentBuilder<ServerCommandSource, Double> x = argument("x", DoubleArgumentType.doubleArg());
            RequiredArgumentBuilder<ServerCommandSource, Double> y = argument("y", DoubleArgumentType.doubleArg());
            RequiredArgumentBuilder<ServerCommandSource, Double> z = argument("z", DoubleArgumentType.doubleArg());
            ArgumentBuilder<ServerCommandSource, ?> inner = z.executes(run);
            for (int i = specs.length - 1; i >= 0; i--) {
                RequiredArgumentBuilder<ServerCommandSource, ?> n = argument(specs[i].name(), specs[i].type());
                if (specs[i].suggest() != null) n.suggests(specs[i].suggest());
                n.executes(run);
                n.then(inner);
                inner = n;
            }
            y.then(inner);
            x.then(y);
            return literal(name).then(x);
        }

        private static int commence(CommandContext<ServerCommandSource> ctx, OrbitalType type) throws CommandSyntaxException {
            ServerCommandSource src = ctx.getSource();
            ServerPlayerEntity player = src.getPlayerOrThrow();
            double x = DoubleArgumentType.getDouble(ctx, "x");
            double y = DoubleArgumentType.getDouble(ctx, "y");
            double z = DoubleArgumentType.getDouble(ctx, "z");
            Vec3d pos = new Vec3d(x, y, z);
            NbtCompound params = buildParams(ctx, type, src);
            if (params == null) return 0;
            if (type == OrbitalType.WOLVES) {
                params.putDouble("wx", x);
                params.putDouble("wy", y);
                params.putDouble("wz", z);
            }

            String error = Orbitals.fire(type, (ServerWorld) src.getWorld(), player, pos, params);
            if (error != null) {
                src.sendError(Text.literal(error));
                return 0;
            }
            src.sendFeedback(() -> Text.literal(type.displayName + " commenced at " + (int) x + ", " + (int) y + ", " + (int) z + "."), true);
            return 1;
        }
    }
}
