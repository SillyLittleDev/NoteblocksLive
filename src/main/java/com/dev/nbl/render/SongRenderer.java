package com.dev.nbl.render;

import com.dev.nbl.util.PreciseNotes;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;

/*
 * Mixes a song's notes into mono segments using the same samples, pitch and gain rules the client applies to
 * individual note sounds, then encodes each segment to Ogg Vorbis. Segments are mixed and encoded in parallel.
 */
public final class SongRenderer {
    // Bump when the mixing output changes so stale caches are not reused.
    private static final int RENDER_VERSION = 2;
    // Soft limiter knee. Below it samples pass unchanged so levels match live notes; above it peaks are
    // compressed smoothly towards 1.0 (similar to the client's OpenAL output limiter) instead of clipping.
    private static final float LIMIT_KNEE = 0.8f;
    private static final double MAX_TAIL_SECONDS = 6.0;

    public record Settings(int sampleRate, long segmentLengthNs, double quality, double gain) {}

    public record Plan(int groupCount, long[] groupTimesNs, int[] groupFirstNote, int[] segmentStartGroups) {}

    private final SoundLibrary library;
    private final Ffmpeg ffmpeg;
    private final Settings settings;
    private final ExecutorService pool;
    private volatile String lastUnresolved;

    public String lastUnresolved() {
        return lastUnresolved;
    }

    public SongRenderer(SoundLibrary library, Ffmpeg ffmpeg, Settings settings, ExecutorService pool) {
        this.library = library;
        this.ffmpeg = ffmpeg;
        this.settings = settings;
        this.pool = pool;
    }

    public Settings settings() {
        return settings;
    }

    /*
     * Mirrors AbstractSongPlayer.buildNoteGroups at speed 1: a group closes after every note with a positive
     * post pause. Segments start on the first group at or after the previous segment start + segment length.
     */
    public static Plan plan(List<PreciseNotes.PacketPreciseNote> notes, long segmentLengthNs) {
        List<Long> times = new ArrayList<>();
        List<Integer> firstNotes = new ArrayList<>();

        long current = 0;
        boolean open = false;

        for (int i = 0; i < notes.size(); i++) {
            if (!open) {
                times.add(current);
                firstNotes.add(i);
                open = true;
            }

            long pause = Math.max(0L, notes.get(i).postPause());
            current += pause;

            if (pause > 0) open = false;
        }

        int groupCount = times.size();
        long[] groupTimes = new long[groupCount];
        int[] groupFirst = new int[groupCount + 1];

        for (int i = 0; i < groupCount; i++) {
            groupTimes[i] = times.get(i);
            groupFirst[i] = firstNotes.get(i);
        }
        groupFirst[groupCount] = notes.size();

        List<Integer> starts = new ArrayList<>();

        if (groupCount > 0) {
            starts.add(0);
            long segmentStart = groupTimes[0];

            for (int g = 1; g < groupCount; g++) {
                if (groupTimes[g] - segmentStart >= segmentLengthNs) {
                    starts.add(g);
                    segmentStart = groupTimes[g];
                }
            }
        }

        return new Plan(groupCount, groupTimes, groupFirst, starts.stream().mapToInt(Integer::intValue).toArray());
    }

    public String hash(List<PreciseNotes.PacketPreciseNote> notes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            ByteBuffer header = ByteBuffer.allocate(40);
            header.putInt(RENDER_VERSION).putInt(settings.sampleRate()).putLong(settings.segmentLengthNs()).putDouble(settings.quality());
            if (settings.gain() != 1.0) header.putDouble(settings.gain());
            digest.update(header.array(), 0, header.position());

            ByteBuffer buffer = ByteBuffer.allocate(20);

            for (PreciseNotes.PacketPreciseNote note : notes) {
                digest.update(note.sound().getSoundId().toString().getBytes(StandardCharsets.UTF_8));
                buffer.clear();
                buffer.putFloat(note.pitch()).putLong(note.postPause()).putDouble(note.volume());
                digest.update(buffer.array(), 0, buffer.position());
            }

            return HexFormat.of().formatHex(digest.digest()).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /*
     * Returns null if any of the song's sounds cannot be resolved; those songs stay on live playback.
     */
    public RenderedSong render(List<PreciseNotes.PacketPreciseNote> notes, Path songDir, String hash) throws IOException {
        Plan plan = plan(notes, settings.segmentLengthNs());
        int segments = plan.segmentStartGroups().length;

        if (segments == 0) return null;

        for (PreciseNotes.PacketPreciseNote note : notes) {
            if (!library.canResolve(note.sound().getSoundId().toString())) {
                lastUnresolved = note.sound().getSoundId().toString();
                return null;
            }
        }

        Files.createDirectories(songDir);

        List<Path> files = new ArrayList<>(segments);
        for (int i = 0; i < segments; i++) files.add(songDir.resolve(i + ".ogg"));

        Path marker = songDir.resolve("complete");

        if (Files.isRegularFile(marker) && files.stream().allMatch(Files::isRegularFile))
            return new RenderedSong(hash, plan.groupCount(), plan.segmentStartGroups(), files);

        long seed = Long.parseUnsignedLong(hash, 16);

        List<CompletableFuture<float[]>> mixes = new ArrayList<>(segments);
        for (int i = 0; i < segments; i++) {
            int segment = i;
            mixes.add(CompletableFuture.supplyAsync(() -> mixSegment(notes, plan, segment, seed), pool));
        }

        List<float[]> buffers = new ArrayList<>(segments);

        try {
            for (CompletableFuture<float[]> mix : mixes) {
                float[] buffer = mix.join();
                if (buffer == null) return null;
                buffers.add(buffer);
            }
        } catch (CompletionException e) {
            throw unwrap(e);
        }

        List<CompletableFuture<Void>> encodes = new ArrayList<>(segments);
        for (int i = 0; i < segments; i++) {
            float[] buffer = buffers.get(i);
            Path file = files.get(i);

            encodes.add(CompletableFuture.runAsync(() -> {
                try {
                    softLimit(buffer);

                    byte[] ogg = ffmpeg.encodeVorbisMono(buffer, settings.sampleRate(), settings.quality());
                    Path tmp = Files.createTempFile(file.getParent(), "seg", ".tmp");
                    Files.write(tmp, ogg);
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException e) {
                    throw new CompletionException(e);
                }
            }, pool));
        }

        try {
            CompletableFuture.allOf(encodes.toArray(CompletableFuture[]::new)).join();
        } catch (CompletionException e) {
            throw unwrap(e);
        }

        Files.writeString(marker, Integer.toString(segments));

        return new RenderedSong(hash, plan.groupCount(), plan.segmentStartGroups(), files);
    }

    private float[] mixSegment(List<PreciseNotes.PacketPreciseNote> notes, Plan plan, int segment, long seed) {
        int[] starts = plan.segmentStartGroups();
        int firstGroup = starts[segment];
        int endGroup = segment + 1 < starts.length ? starts[segment + 1] : plan.groupCount();
        long segmentStartNs = plan.groupTimesNs()[firstGroup];

        int rate = settings.sampleRate();
        long nextStartNs = endGroup < plan.groupCount()
                ? plan.groupTimesNs()[endGroup]
                : plan.groupTimesNs()[plan.groupCount() - 1];
        int maxLength = (int) Math.min(Integer.MAX_VALUE - 8,
                Math.ceil((nextStartNs - segmentStartNs) / 1e9 * rate + MAX_TAIL_SECONDS * rate));

        float[] out = new float[Math.max(1, maxLength)];
        int used = 1;

        try {
            for (int g = firstGroup; g < endGroup; g++) {
                int offset = (int) Math.round((plan.groupTimesNs()[g] - segmentStartNs) / 1e9 * rate);

                for (int n = plan.groupFirstNote()[g]; n < plan.groupFirstNote()[g + 1]; n++) {
                    PreciseNotes.PacketPreciseNote note = notes.get(n);
                    Random random = new Random(seed * 31 + n);
                    SoundLibrary.Sample sample = library.resolve(note.sound().getSoundId().toString(), random);

                    if (sample == null) return null;

                    // Same clamps the client applies in SoundEngine.calculateVolume / calculatePitch.
                    float gain = clamp((float) note.volume() * sample.volume(), 0f, 1f) * (float) settings.gain();
                    float pitch = clamp(note.pitch() * sample.pitch(), 0.5f, 2.0f);

                    if (gain <= 0f) continue;

                    used = Math.max(used, mixInto(out, offset, sample.pcm(), pitch, gain));
                }
            }
        } catch (IOException e) {
            throw new CompletionException(e);
        }

        float[] trimmed = new float[used];
        System.arraycopy(out, 0, trimmed, 0, used);
        return trimmed;
    }

    /*
     * Resamples src by the playback rate (pitch) with cubic Hermite interpolation and adds it to out.
     * Returns the end index written.
     */
    private static int mixInto(float[] out, int offset, float[] src, float pitch, float gain) {
        if (src.length == 0 || offset >= out.length) return offset;

        int length = (int) Math.min(out.length - offset, Math.floor((src.length - 1) / (double) pitch));
        double position = 0;

        for (int i = 0; i < length; i++, position += pitch) {
            int index = (int) position;
            float t = (float) (position - index);

            float xm1 = src[Math.max(0, index - 1)];
            float x0 = src[index];
            float x1 = src[Math.min(src.length - 1, index + 1)];
            float x2 = src[Math.min(src.length - 1, index + 2)];

            float c1 = 0.5f * (x1 - xm1);
            float c2 = xm1 - 2.5f * x0 + 2f * x1 - 0.5f * x2;
            float c3 = 0.5f * (x2 - xm1) + 1.5f * (x0 - x1);

            out[offset + i] += gain * (((c3 * t + c2) * t + c1) * t + x0);
        }

        return offset + Math.max(length, 0);
    }

    private static void softLimit(float[] buffer) {
        float range = 1f - LIMIT_KNEE;

        for (int i = 0; i < buffer.length; i++) {
            float x = buffer[i];
            float magnitude = Math.abs(x);
            if (magnitude <= LIMIT_KNEE) continue;

            float limited = LIMIT_KNEE + range * (float) Math.tanh((magnitude - LIMIT_KNEE) / range);
            buffer[i] = Math.copySign(limited, x);
        }
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static IOException unwrap(CompletionException e) {
        Throwable cause = e.getCause();
        while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
        if (cause instanceof IOException io) return io;
        return new IOException(cause);
    }
}
