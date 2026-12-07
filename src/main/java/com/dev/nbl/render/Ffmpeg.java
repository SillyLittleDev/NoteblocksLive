package com.dev.nbl.render;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/*
 * Thin wrapper around an external ffmpeg binary. Every call is a single threaded ffmpeg process,
 * so parallelism comes from running several calls at once on the render pool.
 */
public final class Ffmpeg {
    private final String executable;

    private Ffmpeg(String executable) {
        this.executable = executable;
    }

    public static Ffmpeg locate(String configured) {
        List<String> candidates = new ArrayList<>();
        if (configured != null && !configured.isBlank()) candidates.add(configured);
        candidates.add("ffmpeg");
        candidates.add(System.getProperty("user.home") + "/.local/bin/ffmpeg");
        candidates.add("/usr/local/bin/ffmpeg");
        candidates.add("/usr/bin/ffmpeg");

        for (String candidate : candidates) {
            Ffmpeg ffmpeg = new Ffmpeg(candidate);
            if (ffmpeg.supportsVorbis()) return ffmpeg;
        }

        return null;
    }

    public String executable() {
        return executable;
    }

    private boolean supportsVorbis() {
        try {
            if (executable.contains(File.separator) && !new File(executable).canExecute()) return false;

            byte[] out = run(List.of(executable, "-hide_banner", "-encoders"), null, 15);
            return new String(out).contains("libvorbis");
        } catch (Exception e) {
            return false;
        }
    }

    /*
     * Decodes to mono float samples at the file's own sample rate (no resampling).
     */
    public float[] decodeMono(byte[] encoded) throws IOException {
        byte[] raw = run(List.of(
                executable, "-hide_banner", "-loglevel", "error", "-threads", "1",
                "-i", "pipe:0",
                "-f", "f32le", "-ac", "1",
                "pipe:1"
        ), encoded, 60);

        ByteBuffer buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        float[] samples = new float[raw.length / 4];
        buffer.asFloatBuffer().get(samples);
        return samples;
    }

    public byte[] encodeVorbisMono(float[] samples, int sampleRate, double quality) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(samples.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        buffer.asFloatBuffer().put(samples);

        return run(List.of(
                executable, "-hide_banner", "-loglevel", "error", "-threads", "1",
                "-f", "f32le", "-ac", "1", "-ar", Integer.toString(sampleRate),
                "-i", "pipe:0",
                "-c:a", "libvorbis", "-q:a", Double.toString(quality),
                "-f", "ogg", "pipe:1"
        ), buffer.array(), 120);
    }

    private static byte[] run(List<String> command, byte[] stdin, long timeoutSeconds) throws IOException {
        Process process = new ProcessBuilder(command).start();

        CompletableFuture<byte[]> stdout = readAsync(process.getInputStream());
        CompletableFuture<byte[]> stderr = readAsync(process.getErrorStream());

        try (OutputStream out = process.getOutputStream()) {
            if (stdin != null) out.write(stdin);
        } catch (IOException ignored) {
            // ffmpeg may close stdin early on error; the exit code below reports it.
        }

        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("ffmpeg timed out: " + String.join(" ", command));
            }

            byte[] result = stdout.get();

            if (process.exitValue() != 0) {
                throw new IOException("ffmpeg failed (" + process.exitValue() + "): " + new String(stderr.get()).trim());
            }

            return result;
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while running ffmpeg", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IOException("Failed reading ffmpeg output", e.getCause());
        }
    }

    private static CompletableFuture<byte[]> readAsync(InputStream stream) {
        return CompletableFuture.supplyAsync(() -> {
            try (stream) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                stream.transferTo(out);
                return out.toByteArray();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }, Thread::startVirtualThread);
    }
}
