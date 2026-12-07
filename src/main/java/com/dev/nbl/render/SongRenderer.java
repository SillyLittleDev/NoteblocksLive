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
    private static final int RENDER_VERSION = 4;

    // Output limiter modelled on OpenAL Soft's device limiter (what the client applies to live notes):
    // look-ahead peak limiting at the threshold, gain released exponentially over ~200 ms.
    private static final float LIMIT_THRESHOLD = 0.98f;
    private static final double LIMIT_LOOKAHEAD_S = 0.001;
    private static final double LIMIT_HOLD_S = 0.002;
    private static final double LIMIT_RELEASE_S = 0.2;

    // The client frees finished sound channels on its 50 ms tick, so a note's voice is held up to a tick longer.
    private static final double VOICE_RELEASE_DELAY_S = 0.05;
    private static final double MAX_TAIL_SECONDS = 6.0;

    public record Settings(int sampleRate, long segmentLengthNs, double quality, double gain, int maxVoices, int stems) {}

    public record Plan(int groupCount, long[] groupTimesNs, int[] groupFirstNote, int[] segmentStartGroups) {}

    private final SoundLibrary library;
    private final Ffmpeg ffmpeg;
    private final Settings settings;
    private final ExecutorService pool;
    private final java.util.logging.Logger logger;
    private volatile String lastUnresolved;

    public String lastUnresolved() {
        return lastUnresolved;
    }

    public SongRenderer(SoundLibrary library, Ffmpeg ffmpeg, Settings settings, ExecutorService pool, java.util.logging.Logger logger) {
        this.logger = logger;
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
            ByteBuffer header = ByteBuffer.allocate(56);
            header.putInt(RENDER_VERSION).putInt(settings.sampleRate()).putLong(settings.segmentLengthNs()).putDouble(settings.quality());
            if (settings.gain() != 1.0) header.putDouble(settings.gain());
            header.putInt(settings.maxVoices());
            header.putInt(settings.stems());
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

        int stems = Math.max(1, settings.stems());
        List<Path> files = new ArrayList<>(segments * stems);
        for (int i = 0; i < segments; i++)
            for (int st = 0; st < stems; st++) files.add(songDir.resolve(i + "_" + st + ".ogg"));

        Path marker = songDir.resolve("complete");

        if (Files.isRegularFile(marker) && files.stream().allMatch(Files::isRegularFile))
            return new RenderedSong(hash, plan.groupCount(), plan.segmentStartGroups(), stems, files);

        long seed = Long.parseUnsignedLong(hash, 16);
        int[] stemOf = simulateVoices(notes, plan, seed, stems);
        if (stemOf == null) return null;

        List<CompletableFuture<float[]>> mixes = new ArrayList<>(files.size());
        for (int i = 0; i < segments; i++) {
            for (int st = 0; st < stems; st++) {
                int segment = i;
                int stem = st;
                mixes.add(CompletableFuture.supplyAsync(() -> mixSegment(notes, plan, segment, seed, stemOf, stem), pool));
            }
        }

        List<CompletableFuture<Void>> encodes = new ArrayList<>(files.size());

        for (int i = 0; i < files.size(); i++) {
            Path file = files.get(i);

            encodes.add(mixes.get(i).thenAcceptAsync(buffer -> {
                if (buffer == null) throw new CompletionException(new IOException("Unresolvable sound while mixing"));

                try {
                    // Only guards against clipping inside one stem; the client limits the summed stems itself.
                    limit(buffer);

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

        Files.writeString(marker, segments + "x" + stems);

        return new RenderedSong(hash, plan.groupCount(), plan.segmentStartGroups(), stems, files);
    }

    /*
     * Replays the client's sound channel pool over the whole song: a live note only sounds if a channel is free when
     * it starts, and keeps the channel until its sample ends. Notes the client would drop are left out of the mix,
     * otherwise dense songs render far denser (and louder, with a long wash of tails) than they sound live.
     */
    private int[] simulateVoices(List<PreciseNotes.PacketPreciseNote> notes, Plan plan, long seed, int stems) throws IOException {
        // stemOf[n] = stem the note is mixed into, or -1 if the client would not play it.
        int[] stemOf = new int[notes.size()];
        java.util.Arrays.fill(stemOf, -1);

        int maxVoices = settings.maxVoices();
        int rate = settings.sampleRate();
        long releaseDelay = Math.round(VOICE_RELEASE_DELAY_S * rate);
        java.util.PriorityQueue<Long> voices = new java.util.PriorityQueue<>();
        int dropped = 0;
        int peak = 0;
        int nextStem = 0;

        List<int[]> groupNotes = new ArrayList<>(); // {note index, gain bits}

        for (int g = 0; g < plan.groupCount(); g++) {
            long start = Math.round(plan.groupTimesNs()[g] / 1e9 * rate);

            while (!voices.isEmpty() && voices.peek() <= start) voices.poll();

            groupNotes.clear();

            for (int n = plan.groupFirstNote()[g]; n < plan.groupFirstNote()[g + 1]; n++) {
                PreciseNotes.PacketPreciseNote note = notes.get(n);
                SoundLibrary.Sample sample = library.resolve(note.sound().getSoundId().toString(), new Random(seed * 31 + n));
                if (sample == null) return null;

                float gain = clamp((float) note.volume() * sample.volume(), 0f, 1f);

                // The client skips silent sounds without taking a channel.
                if (gain <= 0f) continue;

                if (maxVoices > 0 && voices.size() >= maxVoices) {
                    dropped++;
                    continue;
                }

                float pitch = clamp(note.pitch() * sample.pitch(), 0.5f, 2.0f);
                voices.add(start + (long) Math.floor((sample.pcm().length - 1) / (double) pitch) + releaseDelay);
                groupNotes.add(new int[]{n, Float.floatToIntBits(gain)});
                peak = Math.max(peak, voices.size());
            }

            // Spread each chord over the stems, loudest notes first, so no single stem carries a whole loud chord.
            groupNotes.sort((a, b) -> Float.compare(Float.intBitsToFloat(b[1]), Float.intBitsToFloat(a[1])));
            for (int[] entry : groupNotes) {
                stemOf[entry[0]] = nextStem;
                nextStem = (nextStem + 1) % stems;
            }
        }

        if (dropped > 0 && logger != null)
            logger.fine("Voice limit: " + dropped + " of " + notes.size() + " notes would not sound live (peak " + peak + " voices).");

        lastVoiceStats = new int[]{dropped, notes.size(), peak};
        return stemOf;
    }

    private volatile int[] lastVoiceStats;

    public int[] lastVoiceStats() {
        return lastVoiceStats;
    }

    private float[] mixSegment(List<PreciseNotes.PacketPreciseNote> notes, Plan plan, int segment, long seed, int[] stemOf, int stem) {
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
                    if (stemOf[n] != stem) continue;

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

    /*
     * Look-ahead peak limiter: the gain drops ahead of any peak above the threshold, is held briefly, then recovers
     * exponentially. Unlike clipping this ducks the following tails the way the client's output limiter does.
     */
    private void limit(float[] buffer) {
        int rate = settings.sampleRate();
        int lookahead = Math.max(1, (int) Math.round(LIMIT_LOOKAHEAD_S * rate));
        int hold = (int) Math.round(LIMIT_HOLD_S * rate);
        double release = 1.0 - Math.exp(-1.0 / (LIMIT_RELEASE_S * rate));

        // Peak of |x| over [i, i + lookahead] using a monotonic deque.
        int length = buffer.length;
        float[] windowPeak = new float[length];
        int[] deque = new int[length + lookahead + 1];
        int head = 0, tail = 0;

        for (int i = length - 1 + lookahead; i >= 0; i--) {
            if (i < length) {
                float magnitude = Math.abs(buffer[i]);
                while (tail > head && Math.abs(buffer[deque[tail - 1]]) <= magnitude) tail--;
                deque[tail++] = i;
            }

            while (tail > head && deque[head] > i + lookahead) head++;

            if (i < length) windowPeak[i] = tail > head ? Math.abs(buffer[deque[head]]) : 0f;
        }

        double gain = 1.0;
        int holdLeft = 0;

        for (int i = 0; i < length; i++) {
            double target = windowPeak[i] > LIMIT_THRESHOLD ? LIMIT_THRESHOLD / windowPeak[i] : 1.0;

            if (target < gain) {
                gain = target;
                holdLeft = hold;
            } else if (holdLeft > 0) {
                holdLeft--;
            } else {
                gain = Math.min(target, gain + (1.0 - gain) * release);
            }

            buffer[i] = (float) (buffer[i] * gain);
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
