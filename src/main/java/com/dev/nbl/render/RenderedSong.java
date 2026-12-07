package com.dev.nbl.render;

import com.github.retrooper.packetevents.protocol.sound.Sound;
import com.github.retrooper.packetevents.protocol.sound.Sounds;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/*
 * A song pre-rendered into consecutive audio segments. Segment i starts exactly on note group
 * segmentStartGroups[i] (same grouping as AbstractSongPlayer), so playback can switch between live notes and
 * segments on group boundaries.
 */
public final class RenderedSong {
    public static final String NAMESPACE = "nblr";

    private final String hash;
    private final int groupCount;
    private final int[] segmentStartGroups;
    private final List<Path> files;
    private final long totalBytes;
    private final Sound[] sounds;

    public RenderedSong(String hash, int groupCount, int[] segmentStartGroups, List<Path> files) {
        this.hash = hash;
        this.groupCount = groupCount;
        this.segmentStartGroups = segmentStartGroups.clone();
        this.files = List.copyOf(files);

        long bytes = 0;
        for (Path file : files) bytes += file.toFile().length();
        this.totalBytes = bytes;

        this.sounds = new Sound[segmentStartGroups.length];
        for (int i = 0; i < sounds.length; i++) sounds[i] = Sounds.getByNameOrCreate(soundKey(i));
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

    public List<Path> files() {
        return files;
    }

    public long totalBytes() {
        return totalBytes;
    }

    public String soundKey(int segment) {
        return NAMESPACE + ":" + eventName(segment);
    }

    public String eventName(int segment) {
        return hash + "." + segment;
    }

    public String filePath(int segment) {
        return hash + "/" + segment;
    }

    public Sound sound(int segment) {
        return sounds[segment];
    }

    public int segmentOfGroup(int group) {
        int index = Arrays.binarySearch(segmentStartGroups, group);
        return index >= 0 ? index : -index - 2;
    }

    public boolean isSegmentStart(int group) {
        return Arrays.binarySearch(segmentStartGroups, group) >= 0;
    }
}
