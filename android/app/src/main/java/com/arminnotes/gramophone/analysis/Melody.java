package com.arminnotes.gramophone.analysis;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Melody extraction for full mixes — a port of src/audio/melody.ts (keep the two in step). The per-frame work
 * (STFT, peak enhancement, harmonic-sum salience) is independent frame to frame and runs on every core; the Viterbi
 * path, voicing and note segmentation follow, single-threaded and cheap.
 */
final class Melody {
    /** midi, t0, t1 per note */
    static final class Note {
        int midi; double t0, t1;
        Note(int midi, double t0, double t1) { this.midi = midi; this.t0 = t0; this.t1 = t1; }
    }

    static List<Note> extract(short[] x, int len, double fs, Job job) throws Exception {
        final int N = 4096, hop = 512, half = N / 2;
        final int F = (int) Math.floor((len - N) / (double) hop);
        List<Note> notes = new ArrayList<>();
        if (F < 8) return notes;
        final double hopT = hop / fs, binHz = fs / N;

        final int midiLo = 52, midiHi = 84, PB = 3, nC = (midiHi - midiLo) * PB + 1;
        final int NH = 9;
        final float[] hw = new float[NH];
        for (int h = 0; h < NH; h++) hw[h] = (float) Math.pow(0.82, h);
        final float[] pos = new float[nC * NH];
        final float[] prior = new float[nC];
        for (int i = 0; i < nC; i++) {
            double m = midiLo + i / (double) PB, f0 = 440 * Math.pow(2, (m - 69) / 12);
            for (int h = 0; h < NH; h++) { double p = (h + 1) * f0 / binHz; pos[i * NH + h] = p < half - 2 ? (float) p : -1; }
            prior[i] = (float) (0.5 + 0.5 * Math.exp(-0.5 * Math.pow((m - 67) / 9, 2)));
        }
        final float[] win = new float[N];
        for (int i = 0; i < N; i++) win[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / (N - 1)));
        final Fft fft = new Fft(N);
        final float[] sal = new float[F * nC], peak = new float[F];
        final int kMin = (int) Math.ceil(90 / binHz), W = 26;
        final float S = Decoder.SCALE;
        final int[] done = { 0 };

        Par.chunks(F, 48, job, (from, to) -> {
            float[] re = new float[N], im = new float[N], comp = new float[half], e = new float[half];
            double[] pre = new double[half + 1];
            for (int f = from; f < to; f++) {
                int o = f * hop;
                for (int i = 0; i < N; i++) { re[i] = x[o + i] * S * win[i]; im[i] = 0; }
                fft.transform(re, im);
                for (int k = 0; k < half; k++) comp[k] = (float) Math.pow((double) re[k] * re[k] + (double) im[k] * im[k], 0.3);
                pre[0] = 0;
                for (int k = 0; k < half; k++) pre[k + 1] = pre[k] + comp[k];
                for (int k = 0; k < half; k++) {
                    int a = Math.max(0, k - W), b = Math.min(half, k + W + 1);
                    double avg = (pre[b] - pre[a]) / (b - a);
                    e[k] = k < kMin ? 0 : (float) Math.max(0, comp[k] - 1.15 * avg);
                }
                double pk = 0;
                int base = f * nC;
                for (int i = 0; i < nC; i++) {
                    double s = 0;
                    for (int h = 0; h < NH; h++) {
                        float p = pos[i * NH + h];
                        if (p < 0) break;
                        int k = (int) p;
                        double fr = p - k;
                        s += hw[h] * (e[k] * (1 - fr) + e[k + 1] * fr);
                    }
                    s *= prior[i];
                    sal[base + i] = (float) s;
                    if (s > pk) pk = s;
                }
                peak[f] = (float) pk;
            }
            int d;
            synchronized (done) { d = done[0] += to - from; }
            job.report(d / (double) F * 0.8, "tracking melody");
        });

        float[] sortedPeak = Arrays.copyOf(peak, F);
        Arrays.sort(sortedPeak);
        double p95 = sortedPeak[(int) Math.floor(F * 0.95)];
        if (p95 == 0) p95 = 1;
        final double inv = 1 / p95;
        for (int i = 0; i < sal.length; i++) sal[i] = (float) Math.min(1.6, sal[i] * inv);

        // Viterbi
        job.report(0.82, "tracking melody");
        final int MAXJ = 9;
        final double lam = 0.07;
        byte[] back = new byte[F * nC];
        float[] cur = new float[nC], nxt = new float[nC];
        for (int i = 0; i < nC; i++) cur[i] = -sal[i];
        for (int f = 1; f < F; f++) {
            if ((f & 4095) == 0) job.check();
            int base = f * nC;
            for (int i = 0; i < nC; i++) {
                double best = Double.POSITIVE_INFINITY;
                int arg = 0;
                int lo = Math.max(-MAXJ, -i), hi = Math.min(MAXJ, nC - 1 - i);
                for (int d = lo; d <= hi; d++) {
                    double c = cur[i + d] + lam * Math.abs(d);
                    if (c < best) { best = c; arg = d; }
                }
                nxt[i] = (float) (best - sal[base + i]);
                back[base + i] = (byte) arg;
            }
            float[] t = cur; cur = nxt; nxt = t;
        }
        short[] path = new short[F];
        int bi = 0;
        for (int i = 1; i < nC; i++) if (cur[i] < cur[bi]) bi = i;
        for (int f = F - 1; f >= 0; f--) { path[f] = (short) bi; bi += back[f * nC + bi]; }

        // voicing
        job.report(0.9, "tracking melody");
        byte[] voiced = new byte[F];
        for (int f = 0; f < F; f++) {
            float nPeak = (float) (peak[f] * inv);
            float at = sal[f * nC + path[f]];
            voiced[f] = (byte) (nPeak > 0.28 && at > 0.2 ? 1 : 0);
        }
        for (int f = 1; f < F - 1; f++) if (voiced[f] == 0 && voiced[f - 1] != 0 && voiced[f + 1] != 0) voiced[f] = 1;
        for (int f = 1; f < F - 1; f++) if (voiced[f] != 0 && voiced[f - 1] == 0 && voiced[f + 1] == 0) voiced[f] = 0;

        // tuning offset (circular mean of the fractional semitone)
        double sx = 0, sy = 0;
        int nv = 0;
        for (int f = 0; f < F; f++) if (voiced[f] != 0) {
            double fr = (path[f] / (double) PB) % 1;
            sx += Math.cos(2 * Math.PI * fr); sy += Math.sin(2 * Math.PI * fr); nv++;
        }
        double tuning = nv > 0 ? Math.atan2(sy, sx) / (2 * Math.PI) : 0;
        float[] mf = new float[F];
        for (int f = 0; f < F; f++) mf[f] = (float) (midiLo + path[f] / (double) PB - tuning);
        // median smooth over ±2 voiced frames
        float[] ms = new float[F];
        float[] v = new float[5];
        for (int f = 0; f < F; f++) {
            if (voiced[f] == 0) continue;
            int n = 0;
            for (int k = -2; k <= 2; k++) { int q = f + k; if (q >= 0 && q < F && voiced[q] != 0) v[n++] = mf[q]; }
            Arrays.sort(v, 0, n);
            ms[f] = v[n >> 1];
        }
        // energy dips → note boundaries for repeated same-pitch notes
        byte[] brk = new byte[F];
        for (int f = 2; f < F - 2; f++) {
            float l = Math.max(peak[f - 2], peak[f - 1]), r = Math.max(peak[f + 1], peak[f + 2]);
            if (peak[f] < 0.5 * l && peak[f] < 0.5 * r && peak[f] <= peak[f - 1] && peak[f] <= peak[f + 1]) brk[f] = 1;
        }

        // segment into notes
        final int MIN = 4;
        double cSum = 0;
        int cN = 0, cStart = 0, cEnd = 0;
        boolean open = false;
        for (int f = 0; f <= F; f++) {
            boolean flush;
            if (f == F || voiced[f] == 0) flush = true;
            else {
                double m = ms[f];
                if (open && Math.abs(m - cSum / cN) < 0.7 && brk[f] == 0) { cSum += m; cN++; cEnd = f; continue; }
                flush = true;
            }
            if (flush && open && cN >= MIN) {
                int m = (int) Math.round(cSum / cN);
                Note last = notes.isEmpty() ? null : notes.get(notes.size() - 1);
                boolean dip = false;
                if (last != null) for (int q = (int) Math.floor(last.t1 / hopT) - 1; q <= cStart; q++) if (q >= 0 && q < F && brk[q] != 0) dip = true;
                double t0 = (cStart * hop + half - hop / 2.0) / fs, t1 = (cEnd * hop + half + hop / 2.0) / fs;
                if (last != null && last.midi == m && cStart * hopT - last.t1 < 0.06 && !dip) last.t1 = t1;
                else notes.add(new Note(m, t0, t1));
            }
            open = false;
            // a voiced frame that didn't extend the current note starts the next one
            if (f < F && voiced[f] != 0) { open = true; cSum = ms[f]; cN = 1; cStart = f; cEnd = f; }
        }
        job.report(1, "tracking melody");
        return notes;
    }

    private Melody() {}
}
