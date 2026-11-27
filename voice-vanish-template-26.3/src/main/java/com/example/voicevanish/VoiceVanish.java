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
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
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
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public class VoiceVanish implements ModInitializer {
    public static final String MOD_ID = "voicevanish";

    // This logger is used to write text to the console and the log file.
    // It is considered best practice to use your mod id as the logger's name.
    // That way, it's clear which mod wrote info, warnings, and errors.
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static final int DEFAULT_PORT = 8765;
    // Chunks around each player's own chunk: 0 = just that chunk, 1 = 3x3, 2 = 5x5...
    private static final int DEFAULT_CHUNK_RADIUS = 1;
    private static final int MAX_CHUNK_RADIUS = 4;
    private static final int MAX_BODY_BYTES = 4096;

    // Vanish quietly: no drops, no spilled container contents, no neighbour shape updates.
    private static final int REMOVE_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE
            | Block.UPDATE_SUPPRESS_DROPS | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS;

    // Entity ids that can never be named (players, Ender Dragon, Wither).
    private static final Set<String> PROTECTED_ENTITY_IDS = Set.of("player", "ender_dragon", "wither");

    // Words that appear in names ("Block of Iron", "Lily of the Valley") but never trigger anything on their own.
    private static final Set<String> FILLER_WORDS = Set.of("of", "the", "a", "an", "o", "s", "and", "on", "in", "with", "to", "for");
    // Shorter spoken words are ignored: "is" or "it" would be inside half the names in the game.
    private static final int MIN_WORD_LENGTH = 3;

    /** What a word removes: blocks in the world, mobs, and items lying on the ground (never inventories). */
    private record Target(Set<Block> blocks, Set<EntityType<?>> entities, Set<Item> items) {
        Target() {
            this(new HashSet<>(), new HashSet<>(), new HashSet<>());
        }

        void addAll(Target other) {
            blocks.addAll(other.blocks);
            entities.addAll(other.entities);
            items.addAll(other.items);
        }

        int size() {
            return blocks.size() + entities.size() + items.size();
        }
    }

    private record Reply(int status, String body) {}

    private interface Handler {
        Reply handle() throws Exception;
    }

    // Every block/mob name ("mossy stone bricks", "seagrass"...) -> what it removes.
    private static volatile Map<String, Target> nameTargets = Map.of();
    private static volatile int maxNameWords = 1;
    // Spoken phrase -> everything whose name contains it. Only touched on the server thread.
    private static final Map<String, Target> phraseCache = new HashMap<>();
    // Extra words from config/voicevanish-categories.txt ("wood" -> logs and planks...).
    private static volatile Map<String, Target> categories = Map.of();

    private static final String DEFAULT_CATEGORIES = """
            # Voice Vanish categories
            #
            # Saying the word on the left ALSO removes everything on the right, on top of
            # every block and mob whose name contains the word. Plurals work automatically
            # ("woods", "flowers", "windows").
            #
            # On the right, separate entries with commas. Each entry is either:
            #   #namespace:tag   a Minecraft or mod tag, e.g. #minecraft:logs or #c:glass_panes.
            #                    Block, mob and item tags all work (items = dropped on the ground).
            #   a name           the exact name of a block, mob or item, e.g. glass pane
            #
            # Items in inventories, chests and other containers are never removed.
            # Restart the world or server after editing. Delete this file to get the defaults back.

            wood = #minecraft:logs, #minecraft:planks
            tree = #minecraft:logs, #minecraft:leaves
            leaf = #minecraft:leaves
            flower = #minecraft:flowers
            plant = #minecraft:flowers, #minecraft:saplings, #minecraft:crops
            crop = #minecraft:crops, #c:crops
            window = #c:glass_panes, #c:glass_blocks
            rock = #c:stones, #c:cobblestones
            metal = #c:storage_blocks/iron, #c:storage_blocks/gold, #c:storage_blocks/copper, #minecraft:copper, iron bars
            light = torch, wall torch, soul torch, soul wall torch, lantern, soul lantern, glowstone, redstone lamp, sea lantern, #c:froglights, shroomlight, end rod
            container = #c:chests, #c:barrels, #minecraft:shulker_boxes, hopper
            monster = #minecraft:undead, #minecraft:raiders, creeper, spider, cave spider, enderman, slime, witch, blaze, ghast, guardian, breeze, endermite, phantom
            animal = pig, cow, sheep, chicken, horse, donkey, mule, rabbit, llama, goat, cat, wolf, fox, panda, parrot, turtle, frog, camel, armadillo, sniffer, axolotl, bee, mooshroom, ocelot
            bug = #minecraft:arthropod
            fish = cod, salmon

            # Food items on the ground, anything that can be made into food (crops, eggs, sugar...),
            # blocks that give food, and every mob that drops food when killed.
            food = #c:foods, #c:crops, #c:eggs, #c:drinks/milk, sugar, wheat, cake, #minecraft:candle_cakes, carrots, potatoes, beetroots, melon, pumpkin, sugar cane, cocoa, sweet berry bush, cave vines, cave vines plant, kelp, kelp plant, dried kelp block, brown mushroom, red mushroom, brown mushroom block, red mushroom block, hay bale, bee nest, beehive, honey block, chorus plant, chorus flower, pig, cow, chicken, sheep, rabbit, mooshroom, cod, salmon, pufferfish, tropical fish, hoglin, zoglin, zombie, zombie villager, husk, drowned, zombie horse, zombified piglin, spider, cave spider, witch, polar bear, dolphin, guardian, elder guardian
            """;
    // Every word in every name, plus plurals, for the listener's speech grammar.
    private static volatile List<String> vocabulary = List.of();
    private static volatile int chunkRadius = DEFAULT_CHUNK_RADIUS;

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
                                    source.sendSuccess(() -> Component.literal(result), false);
                                    return 1;
                                }))));

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            Properties config = loadConfig();
            chunkRadius = Math.clamp(intSetting(config, "chunk_radius", DEFAULT_CHUNK_RADIUS), 0, MAX_CHUNK_RADIUS);
            buildKeywords();
            startHttp(server, config);
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> stopHttp());
    }

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }

    // ---------------------------------------------------------------- names

    private static void buildKeywords() {
        Map<String, Target> byName = new HashMap<>();
        Set<String> words = new TreeSet<>();
        int longest = 1;
        for (Block block : BuiltInRegistries.BLOCK) {
            if (block.defaultBlockState().isAir()) {
                continue;
            }
            for (String name : names(block.getName().getString(), BuiltInRegistries.BLOCK.getKey(block))) {
                longest = Math.max(longest, addName(words, name).size());
                byName.computeIfAbsent(name, k -> new Target()).blocks().add(block);
            }
        }
        for (EntityType<?> type : BuiltInRegistries.ENTITY_TYPE) {
            Identifier key = BuiltInRegistries.ENTITY_TYPE.getKey(type);
            if (key.getNamespace().equals("minecraft") && PROTECTED_ENTITY_IDS.contains(key.getPath())) {
                continue;
            }
            for (String name : names(type.getDescription().getString(), key)) {
                longest = Math.max(longest, addName(words, name).size());
                byName.computeIfAbsent(name, k -> new Target()).entities().add(type);
            }
        }
        for (Item item : BuiltInRegistries.ITEM) {
            if (item == Items.AIR) {
                continue;
            }
            for (String name : names(item.getName(new ItemStack(item)).getString(), BuiltInRegistries.ITEM.getKey(item))) {
                longest = Math.max(longest, addName(words, name).size());
                byName.computeIfAbsent(name, k -> new Target()).items().add(item);
            }
        }
        nameTargets = Map.copyOf(byName);
        phraseCache.clear();
        Map<String, Target> loaded = loadCategories(words);
        for (String word : loaded.keySet()) {
            longest = Math.max(longest, word.split(" ").length);
        }
        maxNameWords = longest;
        categories = Map.copyOf(loaded);
        vocabulary = List.copyOf(words);
        LOGGER.info("Voice Vanish knows {} names, {} categories ({} distinct words)",
                byName.size(), loaded.size(), words.size());
    }

    /** Reads (or creates) config/voicevanish-categories.txt; adds its words to the vocabulary. */
    private static Map<String, Target> loadCategories(Set<String> vocabulary) {
        Path file = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID + "-categories.txt");
        List<String> lines;
        try {
            if (!Files.exists(file)) {
                Files.createDirectories(file.getParent());
                Files.writeString(file, DEFAULT_CATEGORIES);
            }
            lines = Files.readAllLines(file);
        } catch (IOException e) {
            LOGGER.error("Voice Vanish: couldn't read or write {}", file, e);
            lines = DEFAULT_CATEGORIES.lines().toList();
        }

        Map<String, Target> result = new HashMap<>();
        for (String line : lines) {
            line = line.strip();
            int equals = line.indexOf('=');
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String word = normalize(equals < 0 ? "" : line.substring(0, equals));
            if (word.isEmpty()) {
                LOGGER.warn("Voice Vanish: ignoring category line without 'word = ...': {}", line);
                continue;
            }
            addName(vocabulary, word);
            Target target = result.computeIfAbsent(stemAll(word), k -> new Target());
            for (String entry : line.substring(equals + 1).split(",")) {
                addCategoryEntry(target, entry.strip(), word);
            }
        }
        return result;
    }

    private static void addCategoryEntry(Target target, String entry, String word) {
        if (entry.isEmpty()) {
            return;
        }
        if (entry.startsWith("#")) {
            Identifier tag = Identifier.tryParse(entry.substring(1));
            if (tag == null) {
                LOGGER.warn("Voice Vanish: \"{}\" has a bad tag: {}", word, entry);
                return;
            }
            // The same tag id can exist for blocks, mobs and items (#minecraft:logs is both a block and an item tag).
            Target tagged = new Target();
            for (Holder<Block> holder : BuiltInRegistries.BLOCK.getTagOrEmpty(TagKey.create(Registries.BLOCK, tag))) {
                if (!holder.value().defaultBlockState().isAir()) {
                    tagged.blocks().add(holder.value());
                }
            }
            for (Holder<EntityType<?>> holder : BuiltInRegistries.ENTITY_TYPE.getTagOrEmpty(TagKey.create(Registries.ENTITY_TYPE, tag))) {
                tagged.entities().add(holder.value());
            }
            for (Holder<Item> holder : BuiltInRegistries.ITEM.getTagOrEmpty(TagKey.create(Registries.ITEM, tag))) {
                if (holder.value() != Items.AIR) {
                    tagged.items().add(holder.value());
                }
            }
            if (tagged.size() == 0) {
                LOGGER.warn("Voice Vanish: \"{}\": tag {} is empty or doesn't exist", word, entry);
            }
            target.addAll(tagged);
            return;
        }
        // Exact names here, so "pig" in a list means the Pig, not every Piglin too.
        Target named = nameTargets.get(normalize(entry));
        if (named == null) {
            LOGGER.warn("Voice Vanish: \"{}\": no block, mob or item is called \"{}\"", word, entry);
            return;
        }
        target.addAll(named);
    }

    private static String stemAll(String phrase) {
        return Arrays.stream(phrase.split(" ")).map(VoiceVanish::stem).collect(Collectors.joining(" "));
    }

    /** "Oak Log" and minecraft:oak_log -> "oak log" (duplicates collapse). */
    private static Set<String> names(String displayName, Identifier key) {
        Set<String> names = new LinkedHashSet<>();
        for (String name : List.of(normalize(displayName), normalize(key.getPath().replace('_', ' ')))) {
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        return names;
    }

    /** Adds the name's words (and their plurals) to the vocabulary; returns the words. */
    private static List<String> addName(Set<String> vocabulary, String name) {
        List<String> words = List.of(name.split(" "));
        for (String word : words) {
            vocabulary.add(word);
            if (!FILLER_WORDS.contains(word)) {
                String singular = stem(word);   // "planks" -> "plank" + "planks", not "plankses"
                vocabulary.add(singular);
                vocabulary.add(plural(singular));
            }
        }
        return words;
    }

    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").strip();
    }

    /** Rough singular for spoken words: "creepers" -> "creeper", "torches" -> "torch". */
    private static String stem(String word) {
        if (word.length() > 3 && word.endsWith("es")) {
            String base = word.substring(0, word.length() - 2);
            if (base.endsWith("s") || base.endsWith("x") || base.endsWith("z") || base.endsWith("ch") || base.endsWith("sh")) {
                return base;
            }
        }
        if (word.length() > 3 && word.endsWith("s") && !word.endsWith("ss")) {
            return word.substring(0, word.length() - 1);
        }
        return word;
    }

    private static String plural(String word) {
        boolean sibilant = word.endsWith("s") || word.endsWith("x") || word.endsWith("z")
                || word.endsWith("ch") || word.endsWith("sh");
        return sibilant ? word + "es" : word + "s";
    }

    private static boolean isRealWord(String word) {
        return word.length() >= MIN_WORD_LENGTH && !FILLER_WORDS.contains(word);
    }

    /** Everything whose name contains the phrase anywhere, even mid-word ("grass" -> Seagrass too). Null if nothing. */
    private static Target lookup(String phrase) {
        Target cached = phraseCache.get(phrase);
        if (cached != null) {
            return cached;
        }
        Target merged = new Target();
        nameTargets.forEach((name, target) -> {
            if (name.contains(phrase)) {
                merged.addAll(target);
            }
        });
        if (merged.size() == 0) {
            return null;
        }
        phraseCache.put(phrase, merged);
        return merged;
    }

    private static Target merge(Target a, Target b) {
        if (a == null || b == null) {
            return a == null ? b : a;
        }
        Target both = new Target();
        both.addAll(a);
        both.addAll(b);
        return both;
    }

    /** Greedy longest-match scan, so "stone bricks" means the stone bricks family, not every stone block. */
    private static List<Target> match(String text) {
        String[] words = Arrays.stream(normalize(text).split(" ")).map(VoiceVanish::stem).toArray(String[]::new);
        List<Target> found = new ArrayList<>();
        for (int i = 0; i < words.length; ) {
            int step = 1;
            for (int n = Math.min(maxNameWords, words.length - i); n > 0; n--) {
                // A phrase has to start and end with a real word, so "of diamond" doesn't narrow "diamond".
                if (!isRealWord(words[i]) || !isRealWord(words[i + n - 1])) {
                    continue;
                }
                String phrase = String.join(" ", Arrays.copyOfRange(words, i, i + n));
                Target target = merge(lookup(phrase), categories.get(phrase));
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
        Target wanted = new Target();
        for (Target target : match(text)) {
            wanted.addAll(target);
        }
        if (wanted.size() == 0) {
            return null;
        }

        // Each player's chunk plus chunkRadius chunks around it; overlapping areas are only cleared once.
        int radius = chunkRadius;
        Map<ServerLevel, Set<ChunkPos>> chunks = new LinkedHashMap<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            ChunkPos centre = player.chunkPosition();
            Set<ChunkPos> area = chunks.computeIfAbsent(player.level(), level -> new LinkedHashSet<>());
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    area.add(new ChunkPos(centre.x() + dx, centre.z() + dz));
                }
            }
        }

        Map<Block, Integer> removedBlocks = new LinkedHashMap<>();
        Map<EntityType<?>, Integer> removedEntities = new LinkedHashMap<>();
        Map<Item, Integer> removedItems = new LinkedHashMap<>();
        int chunkCount = 0;
        for (Map.Entry<ServerLevel, Set<ChunkPos>> entry : chunks.entrySet()) {
            for (ChunkPos pos : entry.getValue()) {
                chunkCount++;
                if (!wanted.blocks().isEmpty()) {
                    removeBlocks(entry.getKey(), pos, wanted.blocks(), removedBlocks);
                }
                if (!wanted.entities().isEmpty() || !wanted.items().isEmpty()) {
                    removeEntities(entry.getKey(), pos, wanted, removedEntities, removedItems);
                }
            }
        }

        // Close any chest, donkey or minecart screen whose container just vanished, so nothing can be
        // taken out of it afterwards. Removal never drops anything, so items can't be duplicated.
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.containerMenu != player.inventoryMenu && !player.containerMenu.stillValid(player)) {
                player.closeContainer();
            }
        }

        List<String> parts = new ArrayList<>();
        removedBlocks.forEach((block, n) -> parts.add(n + " " + block.getName().getString()));
        removedEntities.forEach((type, n) -> parts.add(n + " " + type.getDescription().getString()));
        removedItems.forEach((item, n) -> parts.add(n + " dropped " + item.getName(new ItemStack(item)).getString()));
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

    /** Mobs of the wanted types, and item entities on the ground holding a wanted item. Never players. */
    private static void removeEntities(ServerLevel level, ChunkPos pos, Target wanted,
                                       Map<EntityType<?>, Integer> removedEntities, Map<Item, Integer> removedItems) {
        AABB column = new AABB(pos.getMinBlockX(), level.getMinY(), pos.getMinBlockZ(),
                pos.getMaxBlockX() + 1, level.getMaxY() + 1, pos.getMaxBlockZ() + 1);
        List<Entity> doomed = level.getEntities((Entity) null, column, entity ->
                !isProtected(entity) && entity.chunkPosition().equals(pos)
                        && (wanted.entities().contains(entity.getType())
                        || entity instanceof ItemEntity dropped && wanted.items().contains(dropped.getItem().getItem())));
        for (Entity entity : doomed) {
            entity.discard();
            if (entity instanceof ItemEntity dropped && !wanted.entities().contains(entity.getType())) {
                removedItems.merge(dropped.getItem().getItem(), dropped.getItem().getCount(), Integer::sum);
            } else {
                removedEntities.merge(entity.getType(), 1, Integer::sum);
            }
        }
    }

    private static boolean isProtected(Entity entity) {
        return entity instanceof Player || entity instanceof EnderDragon
                || entity instanceof EnderDragonPart || entity instanceof WitherBoss;
    }

    // ----------------------------------------------------------------- HTTP

    private static void startHttp(MinecraftServer server, Properties config) {
        String token = config.getProperty("token", "").strip();
        if (token.isEmpty()) {
            LOGGER.error("Voice Vanish: no token configured, HTTP endpoint disabled");
            return;
        }
        int port = intSetting(config, "port", DEFAULT_PORT);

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
        http.createContext("/say", exchange -> respond(exchange, token, "POST", () -> say(server, exchange)));
        http.createContext("/words", exchange -> respond(exchange, token, "GET",
                () -> new Reply(200, String.join("\n", vocabulary))));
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

    /** Checks the method and token, runs the handler, and sends its reply as plain text. */
    private static void respond(HttpExchange exchange, String token, String method, Handler handler) {
        Reply reply;
        try {
            String givenToken = exchange.getRequestHeaders().getFirst("X-Token");
            if (!method.equals(exchange.getRequestMethod())) {
                reply = new Reply(405, "Use " + method);
            } else if (givenToken == null || !MessageDigest.isEqual(
                    givenToken.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
                reply = new Reply(401, "Bad token");
            } else {
                reply = handler.handle();
            }
        } catch (Exception e) {
            LOGGER.warn("Voice Vanish: request failed", e);
            reply = new Reply(500, "Server error");
        }

        try {
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(reply.status(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } catch (IOException e) {
            LOGGER.debug("Voice Vanish: couldn't send reply", e);
        } finally {
            exchange.close();
        }
    }

    private static Reply say(MinecraftServer server, HttpExchange exchange) throws Exception {
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            return new Reply(413, "Too long");
        }
        String text = new String(body, StandardCharsets.UTF_8).strip();
        String speaker = cleanSpeaker(exchange.getRequestHeaders().getFirst("X-Speaker"));
        return new Reply(200, server.submit(() -> announce(server, speaker, text)).get(15, TimeUnit.SECONDS));
    }

    private static String announce(MinecraftServer server, String speaker, String text) {
        String result = vanish(server, text);
        if (result == null) {
            return "No block or entity names in: " + text;
        }
        // Server log only, so chat doesn't fill up with every word someone says.
        LOGGER.info("{} said \"{}\": {}", speaker, text, result);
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
            if (!config.containsKey("chunk_radius")) {
                config.setProperty("chunk_radius", String.valueOf(DEFAULT_CHUNK_RADIUS));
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

    private static int intSetting(Properties config, String key, int fallback) {
        try {
            return Integer.parseInt(config.getProperty(key, String.valueOf(fallback)).strip());
        } catch (NumberFormatException e) {
            LOGGER.warn("Voice Vanish: {} isn't a number, using {}", key, fallback);
            return fallback;
        }
    }
}
