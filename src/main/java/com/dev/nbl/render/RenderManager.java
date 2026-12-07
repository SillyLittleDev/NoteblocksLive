package com.dev.nbl.render;

import com.dev.nbl.NoteblocksLive;
import com.dev.nbl.util.PreciseNotes;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import io.netty.channel.Channel;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/*
 * Pre-renders songs into audio segments and gets them onto clients:
 *  - Clients >= 1.20.3 can stack server packs, so each song gets its own small pack pushed when it is played.
 *  - Older clients can only hold one server pack, so they get a single legacy pack (base instruments + all
 *    pre-rendered songs that fit the size budget), built in the background at startup / reload.
 * Song players ask isReady() per listener and fall back to live notes when a listener is not ready.
 */
public final class RenderManager implements Listener {
    private static final int PROTOCOL_1_20_3 = 765;
    private static final UUID LEGACY_PACK_ID = UUID.nameUUIDFromBytes("noteblockslive:legacy-pack".getBytes(StandardCharsets.UTF_8));

    private static RenderManager instance;

    public enum Delivery {
        // Audio is loaded on the client.
        READY,
        // A pack with the audio is on its way (downloading / applying).
        PENDING,
        // Nothing sent yet; requestDelivery() will push it.
        NOT_REQUESTED,
        // This client will not get the audio (declined, failed, or legacy pack without this song).
        UNAVAILABLE
    }

    // Text shown on the client while song packs download / apply, and in-game while a song is being prepared.
    public static final String LOADING_TEXT = "Loading Music \u266B";
    private static final List<String> LOADING_LANG_KEYS = List.of(
            "download.pack.title", "multiplayer.applyingPack", "resourcepack.downloading"
    );
    private static final List<String> LANGUAGES = List.of(
            "en_us", "en_gb", "en_ca", "en_au", "zh_cn", "zh_tw", "zh_hk", "lzh", "ja_jp", "ko_kr",
            "de_de", "fr_fr", "es_es", "es_mx", "pt_br", "pt_pt", "ru_ru", "it_it", "pl_pl", "uk_ua"
    );

    private final NoteblocksLive plugin;
    private final Logger logger;

    private boolean enabled;
    private Ffmpeg ffmpeg;
    private ExecutorService workers;
    private ExecutorService onDemand;
    private ExecutorService batch;
    private PackServer packServer;
    private Path cacheDir;
    private Path packDir;
    private String publicUrl;
    private boolean legacyEnabled;
    private boolean prerenderLibrary;
    private long legacyMaxBytes;

    private volatile CompletableFuture<SongRenderer> renderer;

    private final Map<String, CompletableFuture<RenderedSong>> renders = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<PackBuilder.BuiltPack>> songPacks = new ConcurrentHashMap<>();
    private final Map<UUID, ClientState> clients = new ConcurrentHashMap<>();
    private final AtomicLong legacyGeneration = new AtomicLong();

    private volatile LegacyPack legacyPack;
    private volatile PackBuilder.BuiltPack basePack;
    private long maxWaitNs;
    private long settleNs;
    private volatile boolean forceLive;
    private boolean gamePortHttp;
    private WaitMode waitMode = WaitMode.ASK;

    /*
     * Whether a song waits for listeners other than the one who started it.
     */
    public enum WaitMode {
        // Wait for everyone (up to max-wait-seconds).
        ALWAYS,
        // Only wait for the player who started the song; others switch to the audio when it arrives.
        NEVER,
        // Wait, but tell the player who started it who is still loading and let them start right away.
        ASK;

        public static WaitMode parse(String value) {
            try {
                return valueOf(value.trim().toUpperCase(Locale.ROOT));
            } catch (Exception e) {
                return ASK;
            }
        }
    }

    private record LegacyPack(PackBuilder.BuiltPack pack, Set<String> songHashes, String url) {}

    private static final class ClientState {
        final boolean legacy;
        final Set<UUID> loaded = ConcurrentHashMap.newKeySet();
        final Set<UUID> requested = ConcurrentHashMap.newKeySet();
        final Set<UUID> failed = ConcurrentHashMap.newKeySet();
        volatile String sentLegacySha;
        volatile String loadedLegacySha;
        // Packs downloaded and being applied (client is reloading resources).
        final Set<UUID> applying = ConcurrentHashMap.newKeySet();
        volatile long lastLoadedNs;

        ClientState(boolean legacy) {
            this.legacy = legacy;
        }
    }

    public RenderManager(NoteblocksLive plugin) {
        this.plugin = plugin;
        this.logger = plugin.getLogger();
        instance = this;
    }

    public static RenderManager get() {
        return instance;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void start() {
        FileConfiguration config = plugin.getConfig();

        if (!config.getBoolean("segment-rendering.enabled", true)) {
            logger.info("Segment rendering disabled in config; all songs use live note playback.");
            return;
        }

        ffmpeg = Ffmpeg.locate(config.getString("segment-rendering.ffmpeg-path", ""));

        if (ffmpeg == null) {
            logger.warning("Segment rendering disabled: no ffmpeg with libvorbis found (set segment-rendering.ffmpeg-path).");
            return;
        }

        int threads = config.getInt("segment-rendering.threads", 0);
        if (threads <= 0) threads = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);

        workers = Executors.newFixedThreadPool(threads, Thread.ofPlatform().name("nbl-render-", 0).daemon().priority(Thread.MIN_PRIORITY).factory());
        onDemand = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("nbl-render-ondemand").daemon().factory());
        batch = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("nbl-render-batch").daemon().priority(Thread.MIN_PRIORITY).factory());

        cacheDir = plugin.getDataFolder().toPath().resolve("render-cache");
        packDir = cacheDir.resolve("packs");

        try {
            Files.createDirectories(packDir);
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Segment rendering disabled: could not create the pack directory.", e);
            shutdownPools();
            return;
        }

        int port = config.getInt("segment-rendering.pack-server.port", 25580);

        if (port > 0) {
            try {
                packServer = new PackServer(config.getString("segment-rendering.pack-server.bind", "0.0.0.0"), port, packDir);
            } catch (IOException e) {
                logger.log(Level.WARNING, "Could not start the separate pack HTTP server on port " + port + ".", e);
            }
        }

        publicUrl = config.getString("segment-rendering.pack-server.public-url", "").trim();
        if (publicUrl.endsWith("/")) publicUrl = publicUrl.substring(0, publicUrl.length() - 1);

        maxWaitNs = (long) (config.getDouble("segment-rendering.max-wait-seconds", 30) * 1_000_000_000L);
        waitMode = WaitMode.parse(config.getString("segment-rendering.wait-for-others", "ask"));
        settleNs = (long) (config.getDouble("segment-rendering.settle-seconds", 2.0) * 1_000_000_000L);

        if (config.getBoolean("segment-rendering.pack-server.serve-on-game-port", true))
            gamePortHttp = GamePortHttp.install(packDir, logger);
        legacyEnabled = config.getBoolean("segment-rendering.legacy-pack.enabled", false);
        prerenderLibrary = config.getBoolean("segment-rendering.prerender-library", true);
        legacyMaxBytes = (long) (config.getDouble("segment-rendering.legacy-pack.max-size-mb", 200) * 1024 * 1024);

        SongRenderer.Settings settings = new SongRenderer.Settings(
                config.getInt("segment-rendering.sample-rate", 48000),
                (long) (config.getDouble("segment-rendering.segment-seconds", 8.0) * 1_000_000_000L),
                config.getDouble("segment-rendering.quality", 10.0),
                config.getDouble("segment-rendering.gain", 1.0),
                config.getInt("segment-rendering.max-voices", 247),
                Math.max(1, Math.min(8, config.getInt("segment-rendering.stems", 2)))
        );

        File basePack = new File(plugin.getDataFolder(), "pack-26.2.zip");
        String version = Bukkit.getMinecraftVersion();
        ExecutorService pool = workers;

        renderer = CompletableFuture.supplyAsync(() -> {
            try {
                SoundLibrary library = new SoundLibrary(logger, ffmpeg, settings.sampleRate(), cacheDir, basePack, version);
                return new SongRenderer(library, ffmpeg, settings, pool, logger);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }, batch);

        CompletableFuture.runAsync(this::buildBasePack, batch);

        renderer.whenComplete((r, error) -> {
            if (error != null) logger.log(Level.SEVERE, "Segment rendering unavailable: failed to load sound assets.", error);
        });

        enabled = true;

        logger.info("Segment rendering enabled (ffmpeg: " + ffmpeg.executable() + ", " + threads + " render threads, packs served "
                + (gamePortHttp ? "on the game port" : "") + (gamePortHttp && packServer != null ? " and " : "")
                + (packServer != null ? "on port " + packServer.port() : "") + ", wait-for-others: "
                + waitMode.name().toLowerCase(Locale.ROOT) + ").");

        if (!gamePortHttp && packServer == null) {
            logger.severe("Segment rendering disabled: no way to serve packs.");
            stop();
        }
    }

    public long maxWaitNs() {
        return maxWaitNs;
    }

    static Map<String, byte[]> loadingLangEntries() {
        JsonObject strings = new JsonObject();
        for (String key : LOADING_LANG_KEYS) strings.addProperty(key, LOADING_TEXT);
        byte[] json = strings.toString().getBytes(StandardCharsets.UTF_8);

        Map<String, byte[]> entries = new HashMap<>();
        for (String language : LANGUAGES) entries.put("assets/minecraft/lang/" + language + ".json", json);
        return entries;
    }

    /*
     * The default instrument pack plus the loading text, served from the pack server so the text is already in
     * place when song packs download later.
     */
    private void buildBasePack() {
        try {
            File source = new File(plugin.getDataFolder(), "pack-26.2.zip");
            PackBuilder.BuiltPack built = PackBuilder.build(packDir.resolve("base-building.zip"), source, true, List.of(), loadingLangEntries());
            Path finalFile = packDir.resolve("base-" + built.sha1().substring(0, 16) + ".zip");
            Files.move(built.file(), finalFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            basePack = new PackBuilder.BuiltPack(finalFile, built.sha1(), built.size());
        } catch (IOException e) {
            logger.log(Level.WARNING, "Could not build the self-hosted base pack; using the default download.", e);
        }
    }

    /*
     * The default pack to send to newer clients on join, or null to use the plugin's built-in GitHub download.
     */
    public ResourcePackInfo basePackInfo(Player player, UUID id) {
        PackBuilder.BuiltPack pack = basePack;
        if (!enabled || pack == null) return null;

        return ResourcePackInfo.resourcePackInfo()
                .id(id)
                .uri(packUri(player, pack.file().getFileName().toString()))
                .hash(pack.sha1())
                .build();
    }

    public WaitMode waitMode() {
        return waitMode;
    }

    /*
     * Live-only playback for A/B comparison; rendering keeps running in the background.
     */
    public boolean isForceLive() {
        return forceLive;
    }

    public boolean toggleForceLive() {
        forceLive = !forceLive;
        return forceLive;
    }

    /*
     * True while the client is applying a pack, and for a short settle time after: it stalls during a resource
     * reload and catches up on queued packets afterwards, so anything sent then would play bunched together.
     */
    public boolean isClientBusy(UUID player) {
        ClientState state = clients.get(player);
        if (state == null) return false;
        if (!state.applying.isEmpty()) return true;

        long loaded = state.lastLoadedNs;
        return loaded != 0 && System.nanoTime() - loaded < settleNs;
    }

    public void stop() {
        enabled = false;
        if (gamePortHttp) GamePortHttp.uninstall();
        if (packServer != null) packServer.stop();
        shutdownPools();
    }

    private void shutdownPools() {
        if (workers != null) workers.shutdownNow();
        if (onDemand != null) onDemand.shutdownNow();
        if (batch != null) batch.shutdownNow();
    }

    /*
     * Called after songs are (re)loaded. Rebuilds the legacy pack in the background.
     */
    public void onSongsReloaded() {
        if (!enabled || (!legacyEnabled && !prerenderLibrary)) return;

        long generation = legacyGeneration.incrementAndGet();
        Map<String, ArrayList<PreciseNotes.PacketPreciseNote>> songs = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

        for (String name : NoteblocksLive.getSongManager().getSongNames()) {
            ArrayList<PreciseNotes.PacketPreciseNote> notes = NoteblocksLive.getSongManager().getMusicSheet(name);
            if (notes != null && !notes.isEmpty()) songs.put(name, notes);
        }

        CompletableFuture.runAsync(() -> buildLegacyPack(generation, songs), batch);
    }

    private void buildLegacyPack(long generation, Map<String, ArrayList<PreciseNotes.PacketPreciseNote>> songs) {
        long started = System.nanoTime();
        List<RenderedSong> included = new ArrayList<>();
        Set<String> libraryHashes = new HashSet<>();
        StringBuilder indexText = new StringBuilder();
        Set<String> hashes = new LinkedHashSet<>();
        long budget = legacyMaxBytes - new File(plugin.getDataFolder(), "pack-26.2.zip").length();
        int index = 0;
        int skipped = 0;

        logger.info((legacyEnabled ? "Building legacy song pack from " : "Pre-rendering ") + songs.size() + " songs...");

        for (Map.Entry<String, ArrayList<PreciseNotes.PacketPreciseNote>> entry : songs.entrySet()) {
            if (generation != legacyGeneration.get()) return;
            index++;

            RenderedSong song;

            try {
                song = prepare(entry.getValue()).join();
            } catch (CompletionException | CancellationException e) {
                logger.warning("Could not render '" + entry.getKey() + "': " + e.getMessage());
                continue;
            }

            if (song != null) {
                libraryHashes.add(song.hash());
                indexText.append(song.hash()).append('\t').append(entry.getKey()).append('\n');
            }

            if (song == null) {
                SongRenderer songRenderer = renderer.getNow(null);
                String missing = songRenderer == null ? null : songRenderer.lastUnresolved();
                logger.info("[" + index + "/" + songs.size() + "] '" + entry.getKey() + "' uses unrenderable sounds"
                        + (missing == null ? "" : " (e.g. " + missing + ")") + "; live playback only.");
                continue;
            }

            if (hashes.contains(song.hash())) continue;

            if (legacyEnabled && song.totalBytes() > budget) {
                skipped++;
                logger.warning("[" + index + "/" + songs.size() + "] '" + entry.getKey() + "' does not fit the legacy pack size budget; legacy clients use live playback for it.");
                continue;
            }

            budget -= song.totalBytes();
            included.add(song);
            hashes.add(song.hash());

            if (index % 10 == 0) logger.info("Rendered " + index + "/" + songs.size() + " songs.");
        }

        if (generation != legacyGeneration.get()) return;

        if (!legacyEnabled) {
            logger.info(String.format("Pre-rendered %d songs in %.1fs (older clients use live playback).",
                    libraryHashes.size(), (System.nanoTime() - started) / 1e9));
            pruneCache(libraryHashes);
            return;
        }

        try {
            File basePack = new File(plugin.getDataFolder(), "pack-26.2.zip");
            PackBuilder.BuiltPack built = PackBuilder.build(packDir.resolve("legacy-building.zip"), basePack, true, included, loadingLangEntries());
            Path finalFile = packDir.resolve("legacy-" + built.sha1().substring(0, 16) + ".zip");
            Files.move(built.file(), finalFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            PackBuilder.BuiltPack pack = new PackBuilder.BuiltPack(finalFile, built.sha1(), built.size());

            LegacyPack previous = legacyPack;
            legacyPack = new LegacyPack(pack, Set.copyOf(hashes), finalFile.getFileName().toString());

            if (previous != null && !previous.pack().file().equals(finalFile)) Files.deleteIfExists(previous.pack().file());

            logger.info(String.format("Legacy pack ready: %d songs, %.1f MB (%d over budget) in %.1fs.",
                    included.size(), pack.size() / 1048576.0, skipped, (System.nanoTime() - started) / 1e9));
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Failed to build legacy song pack.", e);
            return;
        }

        for (Player player : Bukkit.getOnlinePlayers()) {
            ClientState state = clients.get(player.getUniqueId());
            if (state != null && state.legacy && plugin.enableDefaultResourcePack) sendLegacyPack(player, state);
        }

        try {
            Path indexFile = cacheDir.resolve("index.txt");
            if (Files.isRegularFile(indexFile))
                Files.move(indexFile, cacheDir.resolve("index.prev.txt"), StandardCopyOption.REPLACE_EXISTING);
            Files.writeString(indexFile, indexText.toString());
        } catch (IOException e) {
            logger.log(Level.FINE, "Could not write render index", e);
        }

        pruneCache(libraryHashes);
    }

    /*
     * Removes renders and song packs of songs that are no longer in the library and were not played this session.
     */
    private void pruneCache(Set<String> keep) {
        Set<String> active = new HashSet<>(keep);
        active.addAll(renders.keySet());

        try (var dirs = Files.list(cacheDir.resolve("songs"))) {
            for (Path dir : dirs.toList()) {
                if (active.contains(dir.getFileName().toString())) continue;

                try (var files = Files.walk(dir)) {
                    for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
                }
            }
        } catch (IOException e) {
            logger.log(Level.FINE, "Render cache prune failed", e);
        }

        try (var packs = Files.list(packDir)) {
            for (Path pack : packs.toList()) {
                String name = pack.getFileName().toString();
                LegacyPack current = legacyPack;

                if (name.startsWith("song-") && !active.contains(name.substring(5, name.length() - 4)))
                    Files.deleteIfExists(pack);
                else if (name.startsWith("legacy-") && (current == null || !pack.equals(current.pack().file())))
                    Files.deleteIfExists(pack);
                else if (name.startsWith("base-") && basePack != null && !pack.equals(basePack.file()))
                    Files.deleteIfExists(pack);
            }
        } catch (IOException e) {
            logger.log(Level.FINE, "Pack cache prune failed", e);
        }
    }

    /*
     * Renders (or loads from cache) the song. Completes with null if the song cannot be rendered.
     */
    public CompletableFuture<RenderedSong> prepare(List<PreciseNotes.PacketPreciseNote> notes) {
        if (!enabled || notes == null || notes.isEmpty()) return CompletableFuture.completedFuture(null);

        CompletableFuture<SongRenderer> rendererFuture = renderer;
        if (rendererFuture.isCompletedExceptionally()) return CompletableFuture.completedFuture(null);

        if (!rendererFuture.isDone()) {
            return rendererFuture.thenCompose(_ -> prepare(notes)).exceptionally(_ -> null);
        }

        SongRenderer songRenderer = rendererFuture.join();
        String hash = songRenderer.hash(notes);
        List<PreciseNotes.PacketPreciseNote> copy = List.copyOf(notes);

        return renders.computeIfAbsent(hash, h -> CompletableFuture.supplyAsync(() -> {
            try {
                long start = System.nanoTime();
                RenderedSong song = songRenderer.render(copy, cacheDir.resolve("songs").resolve(h), h);

                if (song != null && (System.nanoTime() - start) > 500_000_000L) {
                    int[] voices = songRenderer.lastVoiceStats();
                    logger.info(String.format("Rendered %s: %d segments, %.1f MB in %.1fs%s.",
                            h, song.segmentCount(), song.totalBytes() / 1048576.0, (System.nanoTime() - start) / 1e9,
                            voices == null ? "" : String.format(" (peak %d voices, %d/%d notes over the client limit)", voices[2], voices[0], voices[1])));
                }

                return song;
            } catch (IOException e) {
                logger.log(Level.WARNING, "Rendering " + h + " failed; using live playback.", e);
                return null;
            }
        }, onDemand));
    }

    /*
     * Whether this listener has the audio for the song loaded on their client.
     */
    public boolean isReady(UUID player, RenderedSong song) {
        ClientState state = clients.get(player);
        if (state == null) return false;

        if (state.legacy) {
            LegacyPack pack = legacyPack;
            return pack != null
                    && pack.songHashes().contains(song.hash())
                    && pack.pack().sha1().equals(state.loadedLegacySha);
        }

        return state.loaded.contains(songPackId(song));
    }

    public Delivery delivery(UUID player, RenderedSong song) {
        ClientState state = clients.get(player);
        if (state == null || song == null) return Delivery.UNAVAILABLE;

        if (state.legacy) {
            LegacyPack pack = legacyPack;
            if (pack == null || !pack.songHashes().contains(song.hash())) return Delivery.UNAVAILABLE;
            if (pack.pack().sha1().equals(state.loadedLegacySha)) return isClientBusy(player) ? Delivery.PENDING : Delivery.READY;
            if (pack.pack().sha1().equals(state.sentLegacySha) && !state.failed.contains(LEGACY_PACK_ID)) return Delivery.PENDING;
            return Delivery.UNAVAILABLE;
        }

        UUID packId = songPackId(song);
        if (state.loaded.contains(packId)) return isClientBusy(player) ? Delivery.PENDING : Delivery.READY;
        if (state.failed.contains(packId)) return Delivery.UNAVAILABLE;
        if (state.requested.contains(packId)) return Delivery.PENDING;
        return Delivery.NOT_REQUESTED;
    }

    /*
     * Makes sure the listener will get the song's audio. For newer clients this pushes the song pack once.
     */
    public void requestDelivery(UUID playerId, RenderedSong song) {
        if (!enabled || song == null) return;

        ClientState state = clients.get(playerId);
        if (state == null || state.legacy) return;

        UUID packId = songPackId(song);
        if (state.loaded.contains(packId) || state.failed.contains(packId) || !state.requested.add(packId)) return;

        songPack(song).whenComplete((pack, error) -> {
            Player player = Bukkit.getPlayer(playerId);

            if (error != null || pack == null || player == null) {
                state.requested.remove(packId);
                if (error != null) logger.log(Level.WARNING, "Failed to build pack for " + song.hash(), error);
                return;
            }

            URI uri = packUri(player, pack.file().getFileName().toString());

            ResourcePackRequest request = ResourcePackRequest.resourcePackRequest()
                    .replace(false)
                    .required(false)
                    .packs(ResourcePackInfo.resourcePackInfo().id(packId).uri(uri).hash(pack.sha1()))
                    .prompt(Component.text(LOADING_TEXT, NamedTextColor.LIGHT_PURPLE))
                    .build();

            player.getScheduler().run(plugin, _ -> player.sendResourcePacks(request), null);
        });
    }

    private CompletableFuture<PackBuilder.BuiltPack> songPack(RenderedSong song) {
        return songPacks.computeIfAbsent(song.hash(), hash -> CompletableFuture.supplyAsync(() -> {
            try {
                return PackBuilder.build(packDir.resolve("song-" + hash + ".zip"),
                        new File(plugin.getDataFolder(), "pack-26.2.zip"), false, List.of(song), loadingLangEntries(), true);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }, onDemand));
    }

    private static UUID songPackId(RenderedSong song) {
        return UUID.nameUUIDFromBytes(("noteblockslive:song:" + song.hash()).getBytes(StandardCharsets.UTF_8));
    }

    private URI packUri(Player player, String fileName) {
        if (!publicUrl.isEmpty()) return URI.create(publicUrl + "/packs/" + fileName);

        Channel channel = null;
        try {
            User user = PacketEvents.getAPI().getPlayerManager().getUser(player);
            if (user != null && user.getChannel() instanceof Channel c) channel = c;
        } catch (Exception ignored) {
        }

        // Same host and port the player used to join; the game port answers HTTP pack requests too.
        if (gamePortHttp && channel != null) {
            String connectHost = channel.attr(GamePortHttp.CONNECT_HOST).get();
            if (connectHost != null) return URI.create("http://" + connectHost + "/packs/" + fileName);
        }

        String host = null;
        if (channel != null && channel.localAddress() instanceof InetSocketAddress local) {
            InetAddress address = local.getAddress();
            if (address != null && !address.isAnyLocalAddress()) host = address.getHostAddress();
        }

        if (host == null) host = Bukkit.getIp().isBlank() ? "127.0.0.1" : Bukkit.getIp();
        if (host.contains(":")) host = "[" + host.replaceAll("%.*$", "") + "]";

        int port = packServer != null ? packServer.port() : Bukkit.getPort();
        return URI.create("http://" + host + ":" + port + "/packs/" + fileName);
    }

    /*
     * Join handling for the server pack. Returns true if the legacy pack was sent (replacing the default pack).
     */
    public boolean handleJoin(Player player, boolean sendPacks) {
        boolean legacy = isLegacyClient(player);
        ClientState state = new ClientState(legacy);
        clients.put(player.getUniqueId(), state);

        if (!enabled || !sendPacks || !legacy || legacyPack == null) return false;

        sendLegacyPack(player, state);
        return true;
    }

    private void sendLegacyPack(Player player, ClientState state) {
        LegacyPack pack = legacyPack;
        if (pack == null) return;

        state.sentLegacySha = pack.pack().sha1();

        ResourcePackRequest request = ResourcePackRequest.resourcePackRequest()
                .replace(true)
                .required(plugin.requireResourcePack)
                .packs(ResourcePackInfo.resourcePackInfo()
                        .id(LEGACY_PACK_ID)
                        .uri(packUri(player, pack.url()))
                        .hash(pack.pack().sha1()))
                .prompt(Component.text("Would you like to enable the resource pack for NoteblocksLive?", NamedTextColor.WHITE)
                        .append(Component.newline())
                        .append(Component.text("It includes pre-rendered songs for smooth playback.", NamedTextColor.GRAY)))
                .build();

        player.getScheduler().run(plugin, _ -> player.sendResourcePacks(request), null);
    }

    private boolean isLegacyClient(Player player) {
        try {
            Class<?> via = Class.forName("com.viaversion.viaversion.api.Via");
            Object api = via.getMethod("getAPI").invoke(null);
            Object version = api.getClass().getMethod("getPlayerVersion", UUID.class).invoke(api, player.getUniqueId());

            if (version instanceof Integer protocol && protocol > 0) return protocol < PROTOCOL_1_20_3;
        } catch (ReflectiveOperationException | LinkageError ignored) {
        }

        try {
            User user = PacketEvents.getAPI().getPlayerManager().getUser(player);
            if (user != null && user.getClientVersion() != null && user.getClientVersion() != ClientVersion.UNKNOWN)
                return user.getClientVersion().isOlderThan(ClientVersion.V_1_20_3);
        } catch (Exception ignored) {
        }

        return false;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPackStatus(PlayerResourcePackStatusEvent event) {
        ClientState state = clients.get(event.getPlayer().getUniqueId());
        if (state == null) return;

        UUID id = event.getID();

        switch (event.getStatus()) {
            case DOWNLOADED -> state.applying.add(id);
            case SUCCESSFULLY_LOADED -> {
                state.applying.remove(id);
                state.lastLoadedNs = System.nanoTime();
                state.loaded.add(id);
                state.requested.remove(id);
                if (state.legacy && id.equals(LEGACY_PACK_ID)) state.loadedLegacySha = state.sentLegacySha;
            }
            case DECLINED, FAILED_DOWNLOAD, INVALID_URL, FAILED_RELOAD, DISCARDED -> {
                state.applying.remove(id);
                state.loaded.remove(id);
                state.requested.remove(id);
                state.failed.add(id);
                logger.info(event.getPlayer().getName() + " pack " + id + ": " + event.getStatus());
            }
            default -> {}
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        clients.remove(event.getPlayer().getUniqueId());
    }
}
