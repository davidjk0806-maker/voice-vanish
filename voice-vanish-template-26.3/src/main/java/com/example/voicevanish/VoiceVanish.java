package com.example.voicevanish;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class VoiceVanish implements ModInitializer {
    public static final String MOD_ID = "voicevanish";

    // This logger is used to write text to the console and the log file.
    // It is considered best practice to use your mod id as the logger's name.
    // That way, it's clear which mod wrote info, warnings, and errors.
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static final int DEFAULT_PORT = 8765;
    private static final int MAX_BODY_BYTES = 4096;

    // Vanish quietly: no drops, no spilled container contents, no neighbour shape updates.
    private static final int REMOVE_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE
            | Block.UPDATE_SUPPRESS_DROPS | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS;

    // Entity ids that can never be named (players, Ender Dragon, Wither).
    private static final Set<String> PROTECTED_ENTITY_IDS = Set.of("player", "ender_dragon", "wither");

    private record Target(Set<Block> blocks, Set<EntityType<?>> entities) {}

    private static volatile Map<String, Target> phrases = Map.of();
    private static volatile int maxPhraseWords = 1;

    private static HttpServer http;
    private static ExecutorService httpExecutor;

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> dispatcher.register(
                Commands.literal("vv")
                        .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        .then(Commands.argument("words", StringArgumentType.greedyString())
                                .executes(ctx -> {
                                    CommandSourceStack source = ctx.getSource();
                                    String words = StringArgumentType.getString(ctx, "words");
                                    String result = vanish(source.getServer(), words);
                                    if (result == null) {
                                        source.sendFailure(Component.literal("No block or entity names in: " + words));
                                        return 0;
                                    }
                                    source.sendSuccess(() -> Component.literal(result), true);
                                    return 1;
                                }))));

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            buildPhrases();
            startHttp(server);
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> stopHttp());
    }

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }

    // ---------------------------------------------------------------- names

    private static void buildPhrases() {
        Map<String, Target> map = new HashMap<>();
        for (Block block : BuiltInRegistries.BLOCK) {
            if (block.defaultBlockState().isAir()) {
                continue;
            }
            for (String phrase : spokenForms(block.getName().getString(), BuiltInRegistries.BLOCK.getKey(block))) {
                map.computeIfAbsent(phrase, k -> new Target(new HashSet<>(), new HashSet<>())).blocks().add(block);
            }
        }
        for (EntityType<?> type : BuiltInRegistries.ENTITY_TYPE) {
            Identifier key = BuiltInRegistries.ENTITY_TYPE.getKey(type);
            if (key.getNamespace().equals("minecraft") && PROTECTED_ENTITY_IDS.contains(key.getPath())) {
                continue;
            }
            for (String phrase : spokenForms(type.getDescription().getString(), key)) {
                map.computeIfAbsent(phrase, k -> new Target(new HashSet<>(), new HashSet<>())).entities().add(type);
            }
        }
        maxPhraseWords = map.keySet().stream().mapToInt(p -> p.split(" ").length).max().orElse(1);
        phrases = Map.copyOf(map);
        LOGGER.info("Voice Vanish knows {} spoken names", map.size());
    }

    /** "Oak Log" / minecraft:oak_log -> "oak log", "oak logs", "oak loges". */
    private static Set<String> spokenForms(String displayName, Identifier key) {
        Set<String> forms = new LinkedHashSet<>();
        for (String base : List.of(normalize(displayName), normalize(key.getPath().replace('_', ' ')))) {
            if (!base.isEmpty()) {
                forms.add(base);
                forms.add(base + "s");
                forms.add(base + "es");
            }
        }
        return forms;
    }

    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").strip();
    }

    /** Greedy longest-match scan, so "stone bricks" doesn't also remove plain stone. */
    private static List<Target> match(String text) {
        String[] words = normalize(text).split(" ");
        Map<String, Target> known = phrases;
        List<Target> found = new ArrayList<>();
        for (int i = 0; i < words.length; ) {
            int step = 1;
            for (int n = Math.min(maxPhraseWords, words.length - i); n > 0; n--) {
                Target target = known.get(String.join(" ", Arrays.copyOfRange(words, i, i + n)));
                if (target != null) {
                    found.add(target);
                    step = n;
                    break;
                }
            }
            i += step;
        }
        return found;
    }

    // -------------------------------------------------------------- removal

    /** Must run on the server thread. Returns a summary, or null if no names were recognised. */
    private static String vanish(MinecraftServer server, String text) {
        Set<Block> blocks = new HashSet<>();
        Set<EntityType<?>> types = new HashSet<>();
        for (Target target : match(text)) {
            blocks.addAll(target.blocks());
            types.addAll(target.entities());
        }
        if (blocks.isEmpty() && types.isEmpty()) {
            return null;
        }

        Map<ServerLevel, Set<ChunkPos>> chunks = new LinkedHashMap<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            chunks.computeIfAbsent(player.level(), level -> new LinkedHashSet<>()).add(player.chunkPosition());
        }

        Map<Block, Integer> removedBlocks = new LinkedHashMap<>();
        Map<EntityType<?>, Integer> removedEntities = new LinkedHashMap<>();
        int chunkCount = 0;
        for (Map.Entry<ServerLevel, Set<ChunkPos>> entry : chunks.entrySet()) {
            for (ChunkPos pos : entry.getValue()) {
                chunkCount++;
                if (!blocks.isEmpty()) {
                    removeBlocks(entry.getKey(), pos, blocks, removedBlocks);
                }
                if (!types.isEmpty()) {
                    removeEntities(entry.getKey(), pos, types, removedEntities);
                }
            }
        }

        List<String> parts = new ArrayList<>();
        removedBlocks.forEach((block, n) -> parts.add(n + " " + block.getName().getString()));
        removedEntities.forEach((type, n) -> parts.add(n + " " + type.getDescription().getString()));
        String where = chunkCount + (chunkCount == 1 ? " chunk" : " chunks");
        return parts.isEmpty()
                ? "Nothing matching \"" + text + "\" in " + where
                : "Removed " + String.join(", ", parts) + " from " + where;
    }

    private static void removeBlocks(ServerLevel level, ChunkPos pos, Set<Block> blocks, Map<Block, Integer> removed) {
        LevelChunkSection[] sections = level.getChunk(pos.x(), pos.z()).getSections();
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection section = sections[i];
            if (section.hasOnlyAir() || !section.maybeHas(state -> blocks.contains(state.getBlock()))) {
                continue;
            }
            int baseY = level.getSectionYFromSectionIndex(i) << 4;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        Block block = section.getBlockState(x, y, z).getBlock();
                        if (blocks.contains(block)) {
                            cursor.set(pos.getMinBlockX() + x, baseY + y, pos.getMinBlockZ() + z);
                            level.setBlock(cursor, air, REMOVE_FLAGS);
                            removed.merge(block, 1, Integer::sum);
                        }
                    }
                }
            }
        }
    }

    private static void removeEntities(ServerLevel level, ChunkPos pos, Set<EntityType<?>> types,
                                       Map<EntityType<?>, Integer> removed) {
        AABB column = new AABB(pos.getMinBlockX(), level.getMinY(), pos.getMinBlockZ(),
                pos.getMaxBlockX() + 1, level.getMaxY() + 1, pos.getMaxBlockZ() + 1);
        List<Entity> doomed = level.getEntities((Entity) null, column, entity ->
                types.contains(entity.getType()) && !isProtected(entity) && entity.chunkPosition().equals(pos));
        for (Entity entity : doomed) {
            entity.discard();
            removed.merge(entity.getType(), 1, Integer::sum);
        }
    }

    private static boolean isProtected(Entity entity) {
        return entity instanceof Player || entity instanceof EnderDragon
                || entity instanceof EnderDragonPart || entity instanceof WitherBoss;
    }

    // ----------------------------------------------------------------- HTTP

    private static void startHttp(MinecraftServer server) {
        Properties config = loadConfig();
        String token = config.getProperty("token", "").strip();
        if (token.isEmpty()) {
            LOGGER.error("Voice Vanish: no token configured, HTTP endpoint disabled");
            return;
        }
        int port;
        try {
            port = Integer.parseInt(config.getProperty("port", String.valueOf(DEFAULT_PORT)).strip());
        } catch (NumberFormatException e) {
            port = DEFAULT_PORT;
        }

        try {
            http = HttpServer.create(new InetSocketAddress(port), 0);
        } catch (IOException e) {
            LOGGER.error("Voice Vanish: couldn't open port {}", port, e);
            return;
        }
        httpExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "VoiceVanish-HTTP");
            thread.setDaemon(true);
            return thread;
        });
        http.setExecutor(httpExecutor);
        http.createContext("/say", exchange -> handleSay(server, token, exchange));
        http.start();
        LOGGER.info("Voice Vanish listening on port {} (token is in config/{}.properties)", port, MOD_ID);
    }

    private static void stopHttp() {
        if (http != null) {
            http.stop(0);
            http = null;
        }
        if (httpExecutor != null) {
            httpExecutor.shutdownNow();
            httpExecutor = null;
        }
    }

    private static void handleSay(MinecraftServer server, String token, HttpExchange exchange) {
        int status;
        String reply;
        try {
            String givenToken = exchange.getRequestHeaders().getFirst("X-Token");
            if (!"POST".equals(exchange.getRequestMethod())) {
                status = 405;
                reply = "Use POST";
            } else if (givenToken == null || !MessageDigest.isEqual(
                    givenToken.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
                status = 401;
                reply = "Bad token";
            } else {
                byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
                if (body.length > MAX_BODY_BYTES) {
                    status = 413;
                    reply = "Too long";
                } else {
                    String text = new String(body, StandardCharsets.UTF_8).strip();
                    String speaker = cleanSpeaker(exchange.getRequestHeaders().getFirst("X-Speaker"));
                    status = 200;
                    reply = server.submit(() -> announce(server, speaker, text)).get(15, TimeUnit.SECONDS);
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Voice Vanish: request failed", e);
            status = 500;
            reply = "Server error";
        }

        try {
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } catch (IOException e) {
            LOGGER.debug("Voice Vanish: couldn't send reply", e);
        } finally {
            exchange.close();
        }
    }

    private static String announce(MinecraftServer server, String speaker, String text) {
        String result = vanish(server, text);
        if (result == null) {
            return "No block or entity names in: " + text;
        }
        String message = "[Voice Vanish] " + speaker + " said \"" + text + "\": " + result;
        server.getPlayerList().broadcastSystemMessage(Component.literal(message), false);
        LOGGER.info(message);
        return result;
    }

    private static String cleanSpeaker(String speaker) {
        String cleaned = speaker == null ? "" : speaker.replaceAll("\\p{Cntrl}", "").strip();
        if (cleaned.isEmpty()) {
            return "Someone";
        }
        return cleaned.length() > 32 ? cleaned.substring(0, 32) : cleaned;
    }

    // --------------------------------------------------------------- config

    private static Properties loadConfig() {
        Path file = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID + ".properties");
        Properties config = new Properties();
        try {
            if (Files.exists(file)) {
                try (Reader reader = Files.newBufferedReader(file)) {
                    config.load(reader);
                }
            }
            boolean changed = false;
            if (config.getProperty("token", "").isBlank()) {
                byte[] random = new byte[18];
                new SecureRandom().nextBytes(random);
                config.setProperty("token", Base64.getUrlEncoder().withoutPadding().encodeToString(random));
                changed = true;
            }
            if (!config.containsKey("port")) {
                config.setProperty("port", String.valueOf(DEFAULT_PORT));
                changed = true;
            }
            if (changed) {
                Files.createDirectories(file.getParent());
                try (Writer writer = Files.newBufferedWriter(file)) {
                    config.store(writer, "Voice Vanish - the listener must send this token in the X-Token header");
                }
            }
        } catch (IOException e) {
            LOGGER.error("Voice Vanish: couldn't read or write {}", file, e);
        }
        return config;
    }
}
