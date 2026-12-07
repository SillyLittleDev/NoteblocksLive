package com.dev.nbl.render;

/*
 * Port of the resampler the Minecraft client uses for every sound: OpenAL Soft 1.25.2 (bundled via LWJGL 3.4.3)
 * with its default "spline" resampler, i.e. the 4-point cubic filter table from core/cubic_tables.cpp
 * (SplineTable, 32 phases with linearly interpolated coefficients) driven by the 16.16 fixed-point stepping of
 * core/mixer/mixer_c.cpp (DoResample / do_cubic) and the step calculation of alc/alu.cpp.
 *
 * Mixing notes through this produces the same samples OpenAL would produce for the same notes played live.
 */
final class OpenAlSplineResampler {
    private static final int FRAC_BITS = 16;
    private static final int FRAC_ONE = 1 << FRAC_BITS;
    private static final int FRAC_MASK = FRAC_ONE - 1;
    private static final int MAX_PITCH = 10; // MaxPitch in OpenAL Soft
    private static final int PHASE_BITS = 5;
    private static final int PHASE_COUNT = 1 << PHASE_BITS;
    private static final int PHASE_DIFF_BITS = FRAC_BITS - PHASE_BITS;
    private static final int PHASE_DIFF_MASK = (1 << PHASE_DIFF_BITS) - 1;
    private static final float PHASE_DIFF_SCALE = 1.0f / (1 << PHASE_DIFF_BITS);

    private static final float[][] COEFFS = new float[PHASE_COUNT][4];
    private static final float[][] DELTAS = new float[PHASE_COUNT][4];

    static {
        final double third = 1.0 / 3.0;
        final double sixth = 1.0 / 6.0;

        for (int pi = 0; pi < PHASE_COUNT; pi++) {
            double mu = (double) pi / PHASE_COUNT;
            double mu2 = mu * mu;
            double mu3 = mu * mu2;

            COEFFS[pi][0] = (float) (-third * mu + 0.5 * mu2 - sixth * mu3);
            COEFFS[pi][1] = (float) (1.0 - 0.5 * mu - mu2 + 0.5 * mu3);
            COEFFS[pi][2] = (float) (mu + 0.5 * mu2 - 0.5 * mu3);
            COEFFS[pi][3] = (float) (-sixth * mu + sixth * mu3);
        }

        for (int pi = 0; pi < PHASE_COUNT - 1; pi++)
            for (int c = 0; c < 4; c++) DELTAS[pi][c] = COEFFS[pi + 1][c] - COEFFS[pi][c];

        int last = PHASE_COUNT - 1;
        DELTAS[last][0] = 0.0f - COEFFS[last][0];
        DELTAS[last][1] = COEFFS[0][0] - COEFFS[last][1];
        DELTAS[last][2] = COEFFS[0][1] - COEFFS[last][2];
        DELTAS[last][3] = COEFFS[0][2] - COEFFS[last][3];
    }

    private OpenAlSplineResampler() {}

    /*
     * Fixed-point step for a source played at the given (already clamped) AL pitch:
     * pitch * (buffer rate / device rate), converted with round-to-nearest like fastf2u (SSE cvtss2si).
     */
    static int step(float pitch, int sourceRate, int outputRate) {
        float p = pitch * ((float) sourceRate / (float) outputRate);
        if (p > MAX_PITCH) return MAX_PITCH << FRAC_BITS;
        return Math.max((int) Math.rint(p * FRAC_ONE), 1);
    }

    /*
     * Number of output samples OpenAL produces before the voice runs past the end of the buffer.
     */
    static long outputLength(int sourceLength, int step) {
        return ((long) sourceLength * FRAC_ONE + step - 1) / step;
    }

    /*
     * Adds gain * resampled src into out starting at offset, exactly as a new OpenAL voice (zero history, zero
     * phase) would render it. Returns the end index written.
     */
    static int mixInto(float[] out, int offset, float[] src, int step, float gain) {
        if (src.length == 0 || offset >= out.length) return offset;

        if (step == FRAC_ONE) {
            // OpenAL copies directly when the step is exactly 1.0 with no phase offset.
            int length = Math.min(out.length - offset, src.length);
            for (int i = 0; i < length; i++) out[offset + i] += gain * src[i];
            return offset + length;
        }

        int length = (int) Math.min(out.length - offset, outputLength(src.length, step));
        int pos = 0;
        int frac = 0;

        for (int i = 0; i < length; i++) {
            int pi = frac >>> PHASE_DIFF_BITS;
            float pf = (frac & PHASE_DIFF_MASK) * PHASE_DIFF_SCALE;
            float[] fil = COEFFS[pi];
            float[] phd = DELTAS[pi];

            float s0 = pos >= 1 ? src[pos - 1] : 0f;
            float s1 = src[pos];
            float s2 = pos + 1 < src.length ? src[pos + 1] : 0f;
            float s3 = pos + 2 < src.length ? src[pos + 2] : 0f;

            float value = (fil[0] + pf * phd[0]) * s0 + (fil[1] + pf * phd[1]) * s1
                    + (fil[2] + pf * phd[2]) * s2 + (fil[3] + pf * phd[3]) * s3;

            out[offset + i] += gain * value;

            frac += step;
            pos += frac >>> FRAC_BITS;
            frac &= FRAC_MASK;

            if (pos >= src.length) return offset + i + 1;
        }

        return offset + length;
    }
}
