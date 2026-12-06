package com.arminnotes.gramophone.analysis;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Tempo + "booms" (kick / bass hits) — a port of src/audio/tempo.ts (keep the two in step). The STFT behind the
 * spectral flux and the tempo autocorrelation run on every core.
 */
final class Rhythm {
    static final class Result {
        /** NaN when there is no tempo */
        double bpm = Double.NaN, confidence;
        /** t, s pairs */
        final List<double[]> booms = new ArrayList<>();
    }

    private static final class Flux {
        float[] flux, low; double fps, t0; int F;
    }

    static Result analyze(short[] x, int len, double fs, Job job) throws Exception {
        Result r = new Result();
        Flux fl = spectralFlux(x, len, fs, job);
        if (fl == null) return r;
        tempo(fl, r, job);
        r.booms.addAll(booms(fl, len / fs));
        return r;
    }

    /** one STFT pass → full-band and low-band (kick / bass, < ~160 Hz) spectral flux */
    private static Flux spectralFlux(short[] x, int len, double fs, Job job) throws Exception {
        final int N = 1024, hop = 256, half = N / 2;
        final int F = (int) Math.floor((len - N) / (double) hop);
        final double fps = fs / hop;
        if (F < fps * 4) return null; // need a few seconds
        final Fft fft = new Fft(N);
        final float[] win = new float[N];
        for (int i = 0; i < N; i++) win[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / (N - 1)));
        final int kMax = Math.min(half, (int) Math.ceil(10000 / (fs / N)));
        final int kLow = Math.max(2, (int) Math.round(160 / (fs / N)));
        final float[] flux = new float[F], low = new float[F];
        final float S = Decoder.SCALE;
        // each chunk first computes the magnitudes of the frame before it, so chunks are independent
        Par.chunks(F, 256, job, (from, to) -> {
            float[] re = new float[N], im = new float[N];
            float[] prev = new float[half], cur = new float[half];
            for (int f = Math.max(0, from - 1); f < to; f++) {
                int o = f * hop;
                for (int i = 0; i < N; i++) { re[i] = x[o + i] * S * win[i]; im[i] = 0; }
                fft.transform(re, im);
                double s = 0, sl = 0;
                for (int k = 1; k < kMax; k++) {
                    double m = Math.log1p(100 * Math.sqrt((double) re[k] * re[k] + (double) im[k] * im[k]));
                    cur[k] = (float) m;
                    double d = m - prev[k];
                    if (d > 0) { s += d; if (k <= kLow) sl += d; }
                }
                if (f >= from) { flux[f] = f > 0 ? (float) s : 0; low[f] = f > 0 ? (float) sl : 0; }
                float[] t = prev; prev = cur; cur = t;
            }
        });
        Flux out = new Flux();
        out.flux = flux; out.low = low; out.fps = fps; out.F = F; out.t0 = N / 2.0 / fs;
        return out;
    }

    /**
     * Peak-pick an onset curve with an adaptive threshold (local mean + 1.4·std over ±1.5 s), a ±50 ms local-max
     * window and a 180 ms refractory gap; low band first, full band (softer) when a track has hardly any low hits.
     */
    private static List<double[]> booms(Flux fl, double duration) {
        List<double[]> b = pick(fl, fl.low, 1);
        if (b.size() < duration / 6) b = pick(fl, fl.flux, 0.4);
        return b;
    }

    private static List<double[]> pick(Flux fl, float[] src, double gain) {
        int F = fl.F;
        double fps = fl.fps;
        float[] sm = new float[F];
        for (int f = 1; f < F - 1; f++) sm[f] = (float) ((src[f - 1] + 2.0 * src[f] + src[f + 1]) / 4);
        float[] sorted = Arrays.copyOf(sm, F);
        Arrays.sort(sorted);
        double p98 = sorted[(int) Math.floor(F * 0.98)];
        if (p98 == 0) p98 = 1;
        double top = sorted[(int) Math.floor(F * 0.995)];
        if (top == 0) top = p98;
        double[] pre = new double[F + 1], pre2 = new double[F + 1];
        for (int f = 0; f < F; f++) { pre[f + 1] = pre[f] + sm[f]; pre2[f + 1] = pre2[f] + (double) sm[f] * sm[f]; }
        int W = (int) Math.round(1.5 * fps), L = Math.max(1, (int) Math.round(0.05 * fps));
        double gap = 0.18;
        List<double[]> out = new ArrayList<>();
        for (int f = L; f < F - L; f++) {
            float v = sm[f];
            if (v < 0.12 * p98) continue;
            boolean isMax = true;
            for (int j = -L; j <= L; j++) if (sm[f + j] > v) { isMax = false; break; }
            if (!isMax) continue;
            int a = Math.max(0, f - W), b = Math.min(F, f + W + 1), n = b - a;
            double mean = (pre[b] - pre[a]) / n, sd = Math.sqrt(Math.max(0, (pre2[b] - pre2[a]) / n - mean * mean));
            if (v < mean + 1.4 * sd) continue;
            double t = f / fps + fl.t0;
            if (!out.isEmpty() && t - out.get(out.size() - 1)[0] < gap) continue;
            out.add(new double[] { t, Math.min(1, Math.pow(v / top, 1.5) * gain) });
        }
        return out;
    }

    private static void tempo(Flux fl, Result r, Job job) throws Exception {
        final int F = fl.F;
        final double fps = fl.fps;
        final float[] flux = fl.flux;
        // remove slow loudness changes, keep the transients
        int w = Math.max(1, (int) Math.round(0.3 * fps));
        double[] pre = new double[F + 1];
        for (int f = 0; f < F; f++) pre[f + 1] = pre[f] + flux[f];
        float[] raw = new float[F];
        for (int f = 0; f < F; f++) {
            int a = Math.max(0, f - w), b = Math.min(F, f + w + 1);
            double v = flux[f] - (pre[b] - pre[a]) / (b - a);
            raw[f] = v > 0 ? (float) v : 0;
        }
        // widen the one-frame onset spikes so beat periods between integer lags still correlate
        int[] K = { 1, 3, 4, 3, 1 };
        final int KS = 12;
        final float[] onset = new float[F];
        double sq = 0;
        for (int f = 0; f < F; f++) {
            double v = 0;
            for (int j = -2; j <= 2; j++) { int q = f + j; if (q >= 0 && q < F) v += raw[q] * K[j + 2]; }
            onset[f] = (float) (v / KS);
            sq += (double) onset[f] * onset[f];
        }
        double norm = Math.sqrt(sq / F);
        if (norm == 0) norm = 1;
        for (int f = 0; f < F; f++) onset[f] = (float) (onset[f] / norm);

        final int lagMin = (int) Math.floor(60 * fps / 200), lagMax = (int) Math.ceil(60 * fps / 55);
        final int acMax = Math.min(F - 1, lagMax * 4 + 2);
        final float[] ac = new float[acMax + 1];
        Par.chunks(acMax - lagMin + 1, 8, job, (from, to) -> {
            for (int l = lagMin + from; l < lagMin + to; l++) {
                double s = 0;
                for (int f = 0; f + l < F; f++) s += (double) onset[f] * onset[f + l];
                ac[l] = (float) (s / (F - l));
            }
        });
        float[] score = new float[lagMax + 2];
        double best = -1, sum = 0;
        int bestL = lagMin, n = 0;
        for (int l = lagMin; l <= lagMax; l++) {
            // multiples confirm the period; the half-period term rewards duple subdivision (rejects 1.5-beat periods)
            double comb = at(ac, acMax, l) + 0.5 * at(ac, acMax, 2 * l) + 0.33 * at(ac, acMax, 3 * l) + 0.25 * at(ac, acMax, 4 * l) + 0.5 * at(ac, acMax, l / 2.0);
            double bpm = 60 * fps / l;
            double prior = Math.exp(-0.5 * Math.pow(Math.log(bpm / 120) / Math.log(2) / 0.9, 2));
            score[l] = (float) (comb * prior);
            sum += score[l]; n++;
            if (score[l] > best) { best = score[l]; bestL = l; }
        }
        // parabolic refinement of the winning lag
        double lag = bestL;
        if (bestL > lagMin && bestL < lagMax) {
            double a = score[bestL - 1], b = score[bestL], c = score[bestL + 1], den = a - 2 * b + c;
            if (den != 0) lag = bestL + 0.5 * (a - c) / den;
        }
        double mean = n > 0 ? sum / n : 0;
        r.bpm = Math.round(600 * fps / lag) / 10.0;
        r.confidence = best / (mean == 0 ? 1 : mean);
    }

    /** autocorrelation at a fractional lag (linear interpolation) */
    private static double at(float[] ac, int acMax, double l) {
        int i = (int) Math.floor(l);
        double fr = l - i;
        if (i + 1 > acMax) return 0;
        return ac[i] * (1 - fr) + ac[i + 1] * fr;
    }

    private Rhythm() {}
}
