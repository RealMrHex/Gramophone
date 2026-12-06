package com.arminnotes.gramophone.analysis;

/**
 * In-place radix-2 complex FFT with cached twiddles — a line-for-line port of src/audio/fft.ts (float storage,
 * double arithmetic in between, like the JS Float32Array version) so both platforms find the same notes.
 * The tables are read-only after construction, so one instance is shared by every worker thread.
 */
final class Fft {
    final int n;
    private final float[] cos, sin;
    private final int[] rev;

    Fft(int n) {
        this.n = n;
        cos = new float[n / 2];
        sin = new float[n / 2];
        for (int i = 0; i < n / 2; i++) {
            cos[i] = (float) Math.cos(2 * Math.PI * i / n);
            sin[i] = (float) Math.sin(2 * Math.PI * i / n);
        }
        rev = new int[n];
        int bits = Integer.numberOfTrailingZeros(n);
        for (int i = 0; i < n; i++) {
            int r = 0;
            for (int b = 0; b < bits; b++) r |= ((i >> b) & 1) << (bits - 1 - b);
            rev[i] = r;
        }
    }

    void transform(float[] re, float[] im) {
        for (int i = 0; i < n; i++) {
            int j = rev[i];
            if (j > i) {
                float t = re[i]; re[i] = re[j]; re[j] = t;
                t = im[i]; im[i] = im[j]; im[j] = t;
            }
        }
        for (int size = 2; size <= n; size <<= 1) {
            int half = size >> 1, step = n / size;
            for (int start = 0; start < n; start += size) {
                for (int k = 0, t = 0; k < half; k++, t += step) {
                    double wr = cos[t], wi = -sin[t];
                    int a = start + k, b = a + half;
                    double xr = re[b] * wr - im[b] * wi;
                    double xi = re[b] * wi + im[b] * wr;
                    re[b] = (float) (re[a] - xr); im[b] = (float) (im[a] - xi);
                    re[a] = (float) (re[a] + xr); im[a] = (float) (im[a] + xi);
                }
            }
        }
    }
}
