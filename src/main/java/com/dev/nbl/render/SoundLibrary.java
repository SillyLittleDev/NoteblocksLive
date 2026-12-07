package com.dev.nbl.render;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/*
 * Resolves sound event ids (e.g. "minecraft:block.note_block.harp" or "songs:harp_1_normalized") the same way the
 * client does, using the plugin resource pack first and the vanilla assets for the server version second, and
 * provides decoded mono PCM for the resulting sound files.
 */
public final class SoundLibrary {
    private static final String VERSION_MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final String RESOURCES_URL = "https://resources.download.minecraft.net/";

    public record Variant(String file, float volume, float pitch, int weight, String eventRef) {}

    public record Sample(float[] pcm, int sampleRate, float volume, float pitch) {}

    private record Pcm(float[] samples, int sampleRate) {}

    private final Logger logger;
    private final Ffmpeg ffmpeg;
    private final int sampleRate;
    private final Path assetCache;
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private final Map<String, List<Variant>> events = new HashMap<>();
    private final Map<String, String> packFiles = new HashMap<>(); // "ns:path" -> zip entry name
    private final Map<String, String> vanillaObjects = new HashMap<>(); // "minecraft/sounds/x.ogg" -> hash
    private final Map<String, Pcm> pcmCache = new ConcurrentHashMap<>();
    private final File packZip;

    public SoundLibrary(Logger logger, Ffmpeg ffmpeg, int sampleRate, Path cacheDir, File packZip, String minecraftVersion) throws IOException {
        this.logger = logger;
        this.ffmpeg = ffmpeg;
        this.sampleRate = sampleRate;
        this.assetCache = cacheDir.resolve("assets");
        this.packZip = packZip;

        Files.createDirectories(assetCache);

        loadVanilla(minecraftVersion);
        if (packZip != null && packZip.isFile()) loadPack(packZip);
    }

    private void loadVanilla(String minecraftVersion) throws IOException {
        Path indexFile = assetCache.resolve("index-" + minecraftVersion + ".json");

        if (!Files.isRegularFile(indexFile)) {
            JsonObject manifest = JsonParser.parseString(fetchString(VERSION_MANIFEST)).getAsJsonObject();
            String versionUrl = null;
            String latest = manifest.getAsJsonObject("latest").get("release").getAsString();
            String fallbackUrl = null;

            for (JsonElement element : manifest.getAsJsonArray("versions")) {
                JsonObject version = element.getAsJsonObject();
                String id = version.get("id").getAsString();
                if (id.equals(minecraftVersion)) versionUrl = version.get("url").getAsString();
                if (id.equals(latest)) fallbackUrl = version.get("url").getAsString();
            }

            if (versionUrl == null) {
                logger.warning("Minecraft version " + minecraftVersion + " not in Mojang manifest, using " + latest + " sound assets.");
                versionUrl = fallbackUrl;
            }

            JsonObject versionJson = JsonParser.parseString(fetchString(versionUrl)).getAsJsonObject();
            String indexUrl = versionJson.getAsJsonObject("assetIndex").get("url").getAsString();
            Path tmp = Files.createTempFile(assetCache, "index", ".tmp");
            Files.writeString(tmp, fetchString(indexUrl));
            Files.move(tmp, indexFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }

        JsonObject objects = JsonParser.parseString(Files.readString(indexFile)).getAsJsonObject().getAsJsonObject("objects");

        for (Map.Entry<String, JsonElement> entry : objects.entrySet()) {
            String key = entry.getKey();
            if (key.startsWith("minecraft/sounds/") || key.equals("minecraft/sounds.json"))
                vanillaObjects.put(key, entry.getValue().getAsJsonObject().get("hash").getAsString());
        }

        String soundsHash = vanillaObjects.get("minecraft/sounds.json");
        if (soundsHash == null) throw new IOException("Vanilla asset index has no minecraft/sounds.json");

        parseSoundsJson("minecraft", new String(vanillaObject(soundsHash), StandardCharsets.UTF_8));
    }

    private void loadPack(File zip) throws IOException {
        try (ZipFile zipFile = new ZipFile(zip)) {
            Enumeration<? extends ZipEntry> entries = zipFile.entries();

            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();

                if (!name.startsWith("assets/")) continue;

                String[] parts = name.split("/", 4);
                if (parts.length < 3) continue;

                String namespace = parts[1];

                if (parts.length == 3 && parts[2].equals("sounds.json")) {
                    try (InputStream in = zipFile.getInputStream(entry)) {
                        parseSoundsJson(namespace, new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                } else if (parts.length == 4 && parts[2].equals("sounds") && name.endsWith(".ogg")) {
                    String path = parts[3].substring(0, parts[3].length() - 4);
                    packFiles.put(namespace + ":" + path, name);
                }
            }
        }
    }

    private void parseSoundsJson(String namespace, String json) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();

        for (Map.Entry<String, JsonElement> entry : root.entrySet()) {
            String eventId = namespace + ":" + entry.getKey();
            JsonObject definition = entry.getValue().getAsJsonObject();
            JsonArray sounds = definition.getAsJsonArray("sounds");

            if (sounds == null) continue;

            List<Variant> variants = new ArrayList<>();

            for (JsonElement soundElement : sounds) {
                if (soundElement.isJsonPrimitive()) {
                    variants.add(new Variant(qualify(soundElement.getAsString()), 1f, 1f, 1, null));
                    continue;
                }

                JsonObject sound = soundElement.getAsJsonObject();
                String name = qualify(sound.get("name").getAsString());
                float volume = sound.has("volume") ? sound.get("volume").getAsFloat() : 1f;
                float pitch = sound.has("pitch") ? sound.get("pitch").getAsFloat() : 1f;
                int weight = sound.has("weight") ? sound.get("weight").getAsInt() : 1;
                boolean isEvent = sound.has("type") && sound.get("type").getAsString().equals("event");

                variants.add(new Variant(isEvent ? null : name, volume, pitch, weight, isEvent ? name : null));
            }

            boolean replace = definition.has("replace") && definition.get("replace").getAsBoolean();
            List<Variant> existing = events.get(eventId);

            if (existing != null && !replace) {
                List<Variant> merged = new ArrayList<>(existing);
                merged.addAll(variants);
                events.put(eventId, merged);
            } else {
                events.put(eventId, variants);
            }
        }
    }

    private static String qualify(String name) {
        return name.contains(":") ? name : "minecraft:" + name;
    }

    /*
     * Picks a variant for the given event like the client would (weighted random), using the supplied random
     * so renders stay deterministic. Returns null if the event or its files cannot be found.
     */
    public Sample resolve(String eventId, Random random) throws IOException {
        return resolve(qualify(eventId), random, 1f, 1f, 0);
    }

    private Sample resolve(String eventId, Random random, float volume, float pitch, int depth) throws IOException {
        if (depth > 8) return null;

        List<Variant> variants = events.get(eventId);
        if (variants == null || variants.isEmpty()) return null;

        int total = 0;
        for (Variant v : variants) total += Math.max(1, v.weight());

        int pick = random.nextInt(total);
        Variant chosen = variants.getFirst();

        for (Variant v : variants) {
            pick -= Math.max(1, v.weight());
            if (pick < 0) {
                chosen = v;
                break;
            }
        }

        if (chosen.eventRef() != null)
            return resolve(chosen.eventRef(), random, volume * chosen.volume(), pitch * chosen.pitch(), depth + 1);

        Pcm pcm = loadPcm(chosen.file());
        if (pcm == null) return null;

        return new Sample(pcm.samples(), pcm.sampleRate(), volume * chosen.volume(), pitch * chosen.pitch());
    }

    public boolean canResolve(String eventId) {
        return events.containsKey(qualify(eventId));
    }

    private Pcm loadPcm(String file) throws IOException {
        Pcm cached = pcmCache.get(file);
        if (cached != null) return cached;

        byte[] encoded = loadFile(file);
        if (encoded == null) return null;

        int rate = vorbisSampleRate(encoded);
        if (rate <= 0) throw new IOException("Not an Ogg Vorbis file: " + file);

        float[] samples = ffmpeg.decodeMono(encoded);

        // The client stores decoded sounds as 16-bit (ChunkedSampleByteBuf) and OpenAL reads them back as /32768.
        for (int i = 0; i < samples.length; i++) {
            int value = (int) (samples[i] * 32767.5f - 0.5f);
            value = Math.max(-32768, Math.min(32767, value));
            samples[i] = value * (1.0f / 32768.0f);
        }

        Pcm pcm = new Pcm(samples, rate);
        pcmCache.put(file, pcm);
        return pcm;
    }

    /*
     * Sample rate from the Vorbis identification header ("\x01vorbis", version, channels, rate).
     */
    private static int vorbisSampleRate(byte[] data) {
        for (int i = 0; i + 16 < data.length && i < 4096; i++) {
            if (data[i] == 1 && data[i + 1] == 'v' && data[i + 2] == 'o' && data[i + 3] == 'r'
                    && data[i + 4] == 'b' && data[i + 5] == 'i' && data[i + 6] == 's') {
                int r = i + 12;
                return (data[r] & 0xFF) | (data[r + 1] & 0xFF) << 8 | (data[r + 2] & 0xFF) << 16 | (data[r + 3] & 0xFF) << 24;
            }
        }
        return -1;
    }

    private byte[] loadFile(String file) throws IOException {
        String zipEntry = packFiles.get(file);

        if (zipEntry != null) {
            try (ZipFile zipFile = new ZipFile(packZip); InputStream in = zipFile.getInputStream(zipFile.getEntry(zipEntry))) {
                return in.readAllBytes();
            }
        }

        int colon = file.indexOf(':');
        String namespace = file.substring(0, colon);
        String path = file.substring(colon + 1);

        if (!namespace.equals("minecraft")) return null;

        String hash = vanillaObjects.get("minecraft/sounds/" + path + ".ogg");
        if (hash == null) return null;

        return vanillaObject(hash);
    }

    private byte[] vanillaObject(String hash) throws IOException {
        Path cached = assetCache.resolve("objects").resolve(hash.substring(0, 2)).resolve(hash);

        if (Files.isRegularFile(cached)) return Files.readAllBytes(cached);

        byte[] data = fetchBytes(RESOURCES_URL + hash.substring(0, 2) + "/" + hash);
        Files.createDirectories(cached.getParent());
        Path tmp = Files.createTempFile(cached.getParent(), hash, ".tmp");
        Files.write(tmp, data);
        Files.move(tmp, cached, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return data;
    }

    private String fetchString(String url) throws IOException {
        return new String(fetchBytes(url), StandardCharsets.UTF_8);
    }

    private byte[] fetchBytes(String url) throws IOException {
        try {
            HttpResponse<byte[]> response = http.send(
                    HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray()
            );

            if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode() + " for " + url);
            return response.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted downloading " + url, e);
        }
    }
}
