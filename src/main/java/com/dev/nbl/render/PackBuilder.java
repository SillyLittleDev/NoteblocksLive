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
    public static BuiltPack build(Path target, File basePack, boolean includeBase, List<RenderedSong> songs) throws IOException {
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

                        zip.putNextEntry(new ZipEntry(entry.getName()));
                        try (InputStream in = base.getInputStream(entry)) {
                            in.transferTo(zip);
                        }
                        zip.closeEntry();

                        if (entry.getName().equals("pack.mcmeta")) wroteMeta = true;
                    }
                }
            }

            if (!wroteMeta) {
                zip.putNextEntry(new ZipEntry("pack.mcmeta"));
                zip.write(metaFrom(basePack).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }

            JsonObject soundsJson = new JsonObject();

            for (RenderedSong song : songs) {
                for (int i = 0; i < song.segmentCount(); i++) {
                    JsonObject sound = new JsonObject();
                    sound.addProperty("name", RenderedSong.NAMESPACE + ":" + song.filePath(i));

                    JsonArray sounds = new JsonArray();
                    sounds.add(sound);

                    JsonObject event = new JsonObject();
                    event.add("sounds", sounds);
                    soundsJson.add(song.eventName(i), event);

                    zip.putNextEntry(new ZipEntry("assets/" + RenderedSong.NAMESPACE + "/sounds/" + song.filePath(i) + ".ogg"));
                    Files.copy(song.files().get(i), zip);
                    zip.closeEntry();
                }
            }

            zip.putNextEntry(new ZipEntry("assets/" + RenderedSong.NAMESPACE + "/sounds.json"));
            zip.write(soundsJson.toString().getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);

        return new BuiltPack(target, HexFormat.of().formatHex(sha1.digest()), Files.size(target));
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
