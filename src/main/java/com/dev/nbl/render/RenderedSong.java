package com.dev.nbl.render;

import com.github.retrooper.packetevents.protocol.sound.Sound;
import com.github.retrooper.packetevents.protocol.sound.Sounds;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/*
 * A song pre-rendered into consecutive audio segments. Segment i starts exactly on note group
 * segmentStartGroups[i] (same grouping as AbstractSongPlayer), so playback can switch between live notes and
 * segments on group boundaries.
 *
 * Each segment is split into stems that are played together. The client decodes sounds to 16-bit, so a single file
 * cannot exceed full scale; with several stems the client mixes them and applies its own output limiter, exactly as
 * it does for live notes.
 */
public final class RenderedSong {
    public static final String NAMESPACE = "nblr";

    private final String hash;
    private final int groupCount;
    private final int[] segmentStartGroups;
    private final int stems;
    private final List<Path> files;
    private final long totalBytes;
    private final Sound[][] sounds;

    /*
     * files holds segment-major entries: index = segment * stems + stem.
     */
    public RenderedSong(String hash, int groupCount, int[] segmentStartGroups, int stems, List<Path> files) {
        this.hash = hash;
        this.groupCount = groupCount;
        this.segmentStartGroups = segmentStartGroups.clone();
        this.stems = stems;
        this.files = List.copyOf(files);

        long bytes = 0;
        for (Path file : files) bytes += file.toFile().length();
        this.totalBytes = bytes;

        this.sounds = new Sound[segmentStartGroups.length][stems];
        for (int i = 0; i < segmentStartGroups.length; i++)
            for (int s = 0; s < stems; s++) sounds[i][s] = Sounds.getByNameOrCreate(soundKey(i, s));
    }

    public String hash() {
        return hash;
    }

    public int groupCount() {
        return groupCount;
    }

    public int segmentCount() {
        return segmentStartGroups.length;
    }

    public int stems() {
        return stems;
    }

    public List<Path> files() {
        return files;
    }

    public Path file(int segment, int stem) {
        return files.get(segment * stems + stem);
    }

    public long totalBytes() {
        return totalBytes;
    }

    public String soundKey(int segment, int stem) {
        return NAMESPACE + ":" + eventName(segment, stem);
    }

    public List<String> soundKeys(int segment) {
        List<String> keys = new ArrayList<>(stems);
        for (int s = 0; s < stems; s++) keys.add(soundKey(segment, s));
        return keys;
    }

    public String eventName(int segment, int stem) {
        return hash + "." + segment + "." + stem;
    }

    public String filePath(int segment, int stem) {
        return hash + "/" + segment + "_" + stem;
    }

    public Sound sound(int segment, int stem) {
        return sounds[segment][stem];
    }

    public int segmentOfGroup(int group) {
        int index = Arrays.binarySearch(segmentStartGroups, group);
        return index >= 0 ? index : -index - 2;
    }

    public boolean isSegmentStart(int group) {
        return Arrays.binarySearch(segmentStartGroups, group) >= 0;
    }
}
