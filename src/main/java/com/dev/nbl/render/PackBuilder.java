package com.dev.nbl.render;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public final class PackBuilder {
    private static final String DEFAULT_MCMETA = """
            {
              "pack": {
                "pack_format": 75,
                "description": "NoteblocksLive rendered songs",
                "supported_formats": [4, 75]
              }
            }
            """;

    public record BuiltPack(Path file, String sha1, long size) {}

    private PackBuilder() {}

    /*
     * Builds a pack with the given rendered songs, taking pack.mcmeta from basePack. With includeBase, all of the
     * base pack's entries are included as well (used for clients that can only hold a single server pack).
     */
    public static BuiltPack build(Path target, File basePack, boolean includeBase, List<RenderedSong> songs,
                                  Map<String, byte[]> extraEntries) throws IOException {
        return build(target, basePack, includeBase, songs, extraEntries, false);
    }

    /*
     * preload makes the client decode the segments while loading the pack instead of when each one first plays,
     * so segments (and their stems) start without decode delay. Only worth it for small packs.
     */
    public static BuiltPack build(Path target, File basePack, boolean includeBase, List<RenderedSong> songs,
                                  Map<String, byte[]> extraEntries, boolean preload) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), "pack", ".tmp");

        MessageDigest sha1;
        try {
            sha1 = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }

        try (OutputStream file = Files.newOutputStream(tmp);
             DigestOutputStream digest = new DigestOutputStream(file, sha1);
             ZipOutputStream zip = new ZipOutputStream(digest)) {

            zip.setLevel(1);

            boolean wroteMeta = false;

            if (includeBase && basePack != null && basePack.isFile()) {
                try (ZipFile base = new ZipFile(basePack)) {
                    Enumeration<? extends ZipEntry> entries = base.entries();

                    while (entries.hasMoreElements()) {
                        ZipEntry entry = entries.nextElement();
                        if (entry.isDirectory()) continue;

                        zip.putNextEntry(entry(entry.getName()));
                        try (InputStream in = base.getInputStream(entry)) {
                            in.transferTo(zip);
                        }
                        zip.closeEntry();

                        if (entry.getName().equals("pack.mcmeta")) wroteMeta = true;
                    }
                }
            }

            if (!wroteMeta) {
                zip.putNextEntry(entry("pack.mcmeta"));
                zip.write(metaFrom(basePack).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }

            JsonObject soundsJson = new JsonObject();

            for (RenderedSong song : songs) {
                for (int i = 0; i < song.segmentCount(); i++) {
                    for (int stem = 0; stem < song.stems(); stem++) {
                        JsonObject sound = new JsonObject();
                        sound.addProperty("name", RenderedSong.NAMESPACE + ":" + song.filePath(i, stem));
                        if (preload) sound.addProperty("preload", true);

                        JsonArray sounds = new JsonArray();
                        sounds.add(sound);

                        JsonObject event = new JsonObject();
                        event.add("sounds", sounds);
                        soundsJson.add(song.eventName(i, stem), event);

                        zip.putNextEntry(entry("assets/" + RenderedSong.NAMESPACE + "/sounds/" + song.filePath(i, stem) + ".ogg"));
                        Files.copy(song.file(i, stem), zip);
                        zip.closeEntry();
                    }
                }
            }

            if (!songs.isEmpty()) {
                zip.putNextEntry(entry("assets/" + RenderedSong.NAMESPACE + "/sounds.json"));
                zip.write(soundsJson.toString().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }

            for (Map.Entry<String, byte[]> entry : new TreeMap<>(extraEntries).entrySet()) {
                zip.putNextEntry(entry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }

        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);

        return new BuiltPack(target, HexFormat.of().formatHex(sha1.digest()), Files.size(target));
    }

    // Fixed timestamps keep the pack's SHA-1 stable across rebuilds, so clients don't re-download unchanged packs.
    private static ZipEntry entry(String name) {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(315532800000L);
        return entry;
    }

    private static String metaFrom(File basePack) {
        if (basePack == null || !basePack.isFile()) return DEFAULT_MCMETA;

        try (ZipFile base = new ZipFile(basePack)) {
            ZipEntry entry = base.getEntry("pack.mcmeta");
            if (entry == null) return DEFAULT_MCMETA;

            try (InputStream in = base.getInputStream(entry)) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            return DEFAULT_MCMETA;
        }
    }
}
