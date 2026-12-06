package com.arminnotes.gramophone.analysis;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A song file → mono 22,050 Hz, the signal the analysis works on (the web build gets the same from
 * decodeAudioData at 22,050 Hz). Android's own decoders read the file directly: no copy through the WebView.
 *
 * Android's software decoders run in a separate system process and every frame is a round trip to it (~1 ms for an
 * MP3 frame on a Galaxy A54): fine for playback, slow for a whole song at once — 14 s for 5 minutes. So a longer
 * song is cut into time slices, each decoded by its own decoder at the same time, and every slice writes its
 * samples at the place its timestamps say (≈ 6 s for 5 minutes; more slices, or Google's decoder instead of the
 * phone maker's, measured no faster).
 *
 * Kept as 16-bit samples: half the memory of floats (a 30-minute mix ≈ 80 MB) and far more resolution than the
 * analysis can tell apart.
 */
public final class Decoder {
    public static final int FS = 22050;
    static final float SCALE = 1f / 32768f;
    /** decoders at once; the slices are at least ~20 s */
    private static final int SLICES = 6;
    private static final long MIN_SLICE_US = 20_000_000L;
    /**
     * Each slice starts decoding this far before its start (and the previous one runs this far past its end): the
     * overlap where the two are lined up by their waveforms. A seek's timestamp is only an estimate in a
     * variable-bitrate MP3 — slices placed by it alone landed 0.1–0.3 s off, worse toward the end of the file.
     */
    private static final long OVERLAP_US = 2_500_000L, TAIL_US = 1_500_000L;
    /** the window that is matched (long enough that a repeating beat can't fool it), ending this long before the
     *  slice's start, and how far the slice may move */
    private static final double MATCH_S = 1.0, MATCH_END_S = 0.2, MAX_SHIFT_S = 1.0;

    static final class Pcm {
        final short[] x;
        final int length;
        Pcm(short[] x, int length) { this.x = x; this.length = length; }
    }

    /** one slice's samples; `base` is where its first sample sits on the song's 22,050 Hz timeline */
    private static final class Seg {
        final Growing buf = new Growing();
        long base = Long.MIN_VALUE;
    }

    static Pcm decode(Context ctx, Uri uri, Job job) throws Exception {
        MediaFormat probe = probe(ctx, uri);
        long durUs = probe.containsKey(MediaFormat.KEY_DURATION) ? probe.getLong(MediaFormat.KEY_DURATION) : 0;
        // priming samples the encoder put in front (AAC: ~2048): the browser drops them before playing, so the
        // notes have to be measured from after them too, or the lanes run late
        final double delayS = delayOf(probe);
        AtomicLong done = new AtomicLong();
        int slices = durUs <= 0 ? 1 : (int) Math.max(1, Math.min(SLICES, durUs / MIN_SLICE_US));
        final long step = durUs / slices;
        final Seg[] segs = new Seg[slices];
        Par.chunks(slices, 1, job, (from, to) -> {
            for (int k = from; k < to; k++) {
                long a = k * step, b = k == slices - 1 ? Long.MAX_VALUE : (k + 1) * step;
                segs[k] = slice(ctx, uri, k == 0 ? 0 : a - OVERLAP_US, b == Long.MAX_VALUE ? b : b + TAIL_US, a, b, delayS, job, done, durUs);
            }
        });

        // stitch: slice 0 as it is, every later one lined up against what's already placed
        long total = 0;
        for (Seg sg : segs) if (sg.base != Long.MIN_VALUE) total = Math.max(total, sg.base + sg.buf.n);
        total += FS;
        if (total > Integer.MAX_VALUE - 16) throw new IllegalStateException("this song is too long to analyse");
        short[] x = new short[(int) total];
        long valid = 0;
        for (int k = 0; k < slices; k++) {
            Seg sg = segs[k];
            if (sg.base == Long.MIN_VALUE) continue; // nothing decoded (past the real end)
            long from = k == 0 ? 0 : Math.round(k * step * (double) FS / 1e6);
            long shift = k == 0 ? 0 : align(x, valid, sg, from);
            if (k > 0) android.util.Log.i("GramophoneDecode", "slice " + k + " moved " + Math.round(shift * 1000.0 / FS) + " ms");
            long at = sg.base + shift;
            for (long i = Math.max(0, from - at); i < sg.buf.n; i++) {
                long g = at + i;
                if (g >= 0 && g < x.length) x[(int) g] = sg.buf.x[(int) i];
            }
            valid = Math.max(from, at + sg.buf.n);
            segs[k] = null; // let it go
        }
        return new Pcm(x, (int) Math.min(x.length, valid));
    }

    /** where the song's first audible sample sits relative to the decoder's timestamps, in seconds */
    private static double delayOf(MediaFormat probe) {
        int srcRate = probe.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? probe.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 0;
        double delay = probe.containsKey("encoder-delay") && srcRate > 0 ? probe.getInteger("encoder-delay") / (double) srcRate : 0;
        // MP3: Android's decoders drop the format's 529-sample decoder delay, the browser keeps it — measured as
        // exactly 12.0 ms at 44.1 kHz, the same all through the song
        if ("audio/mpeg".equals(probe.getString(MediaFormat.KEY_MIME)) && srcRate > 0) delay -= 529.0 / srcRate;
        return delay;
    }

    /**
     * Samples [from, from + count) of the song's 22,050 Hz mono signal, decoded on the spot from the file (a few tens
     * of ms): the backspin's sound for a song whose full decode is no longer kept. Placed by the decoder's timestamps
     * — a VBR seek may be a few ms off, which a reversed half second of music doesn't show.
     */
    public static short[] window(Context ctx, Uri uri, int from, int count) throws Exception {
        double delayS = delayOf(probe(ctx, uri));
        long a = Math.max(0, (long) ((from / (double) FS - 0.3) * 1e6)), b = (long) (((from + count) / (double) FS + 0.3) * 1e6);
        Seg sg = slice(ctx, uri, a, b, a, b, delayS, new Job("window", (p, st) -> { }), new AtomicLong(), 0);
        short[] out = new short[count];
        if (sg.base == Long.MIN_VALUE) return out;
        for (int i = 0; i < count; i++) {
            long j = from + i - sg.base;
            if (j >= 0 && j < sg.buf.n) out[i] = sg.buf.x[(int) j];
        }
        return out;
    }

    /**
     * How far (in samples) a slice must move from where its timestamps put it so that the stretch just before its
     * start matches the audio already placed there: normalized cross-correlation, coarse (1/8 rate) then exact.
     * 0 when there's nothing to match (silence, or too little overlap).
     */
    private static long align(short[] x, long valid, Seg sg, long from) {
        int W = (int) (MATCH_S * FS), L = (int) (MAX_SHIFT_S * FS);
        long gw = from - (long) ((MATCH_S + MATCH_END_S) * FS); // window start on the timeline (nominal)
        long ls = gw - sg.base;                                   // the same in the slice's own samples
        if (ls < 0 || ls + W > sg.buf.n || gw - L < 0) return 0;
        L = (int) Math.min(L, valid - (gw + W));                  // only compare with audio that is placed
        if (L < 32) return 0;
        short[] s = sg.buf.x;
        // coarse
        final int D = 8, w = W / D, l = L / D;
        float[] a = new float[w], b = new float[w + 2 * l];
        for (int i = 0; i < w; i++) { int t = 0; for (int j = 0; j < D; j++) t += s[(int) ls + i * D + j]; a[i] = t; }
        for (int i = 0; i < b.length; i++) { int t = 0; long g0 = gw - (long) l * D + (long) i * D; for (int j = 0; j < D; j++) t += x[(int) (g0 + j)]; b[i] = t; }
        double ea = 0;
        for (float v : a) ea += (double) v * v;
        if (ea < 1e3 * w) return 0; // silence: nothing to line up
        int bestC = 0;
        double best = -2;
        for (int c = -l; c <= l; c++) {
            double dot = 0, eb = 0;
            for (int i = 0; i < w; i++) { double v = b[i + c + l]; dot += a[i] * v; eb += v * v; }
            double r = eb > 0 ? dot / Math.sqrt(ea * eb) : 0;
            // looped music can match a whole bar away almost as well: among near-equal matches, the one closest
            // to where the timestamps put it wins
            double score = r - 0.05 * Math.abs(c) / l;
            if (score > best) { best = score; bestC = c; }
        }
        if (best < 0.5) return 0; // no convincing match: keep the timestamps
        // exact, around the coarse answer
        long bestF = (long) bestC * D;
        double bestR = -2;
        double es = 0;
        for (int i = 0; i < W; i++) { double v = s[(int) ls + i]; es += v * v; }
        for (long c = bestC * (long) D - D; c <= bestC * (long) D + D; c++) {
            long g0 = gw + c;
            if (g0 < 0 || g0 + W > valid) continue;
            double dot = 0, eb = 0;
            for (int i = 0; i < W; i++) { double v = x[(int) (g0 + i)]; dot += s[(int) ls + i] * v; eb += v * v; }
            double r = eb > 0 ? dot / Math.sqrt(es * eb) : 0;
            if (r > bestR) { bestR = r; bestF = c; }
        }
        return bestF;
    }

    private static MediaFormat probe(Context ctx, Uri uri) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(ctx, uri, null);
            return ex.getTrackFormat(audioTrack(ex));
        } finally { ex.release(); }
    }

    private static int audioTrack(MediaExtractor ex) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) return i;
        }
        throw new IllegalStateException("no audio in this file");
    }

    /**
     * Decode [startUs, stopUs) of the song (stopUs: Long.MAX_VALUE = to the end); [aUs, bUs) is the part this
     * slice is responsible for, used only for progress.
     */
    private static Seg slice(Context ctx, Uri uri, long startUs, long stopUs, long aUs, long bUs, double delayS,
                             Job job, AtomicLong done, long durUs) throws Exception {
        Seg seg = new Seg();
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        try {
            ex.setDataSource(ctx, uri, null);
            int track = audioTrack(ex);
            MediaFormat fmt = ex.getTrackFormat(track);
            ex.selectTrack(track);
            if (startUs > 0) ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            codec.configure(fmt, null, null, 0);
            codec.start();

            int rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            int encoding = AudioFormat.ENCODING_PCM_16BIT;
            Resampler rs = null;
            float[] mono = new float[0];
            long lastUs = aUs;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inDone = false, outDone = false;
            // keep the decoder saturated: queue every free input and take every ready output without waiting;
            // block (briefly) only when neither side had anything
            while (!outDone) {
                job.check();
                boolean moved = false;
                while (!inDone) {
                    int ii = codec.dequeueInputBuffer(0);
                    if (ii < 0) break;
                    ByteBuffer ib = codec.getInputBuffer(ii);
                    int n = ib == null ? -1 : ex.readSampleData(ib, 0);
                    if (n < 0 || ex.getSampleTime() > stopUs) {
                        codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inDone = true;
                    } else {
                        codec.queueInputBuffer(ii, 0, n, ex.getSampleTime(), 0);
                        ex.advance();
                    }
                    moved = true;
                }
                for (;;) {
                    int oi = codec.dequeueOutputBuffer(info, moved ? 0 : 2000);
                    if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    moved = true;
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat of = codec.getOutputFormat();
                        rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING);
                        if (rs != null) rs.flush();
                        rs = null;
                        continue;
                    }
                    if (oi < 0) continue; // output buffers changed (old API): nothing to do
                    ByteBuffer ob = codec.getOutputBuffer(oi);
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset).limit(info.offset + info.size);
                        ob = ob.slice().order(ByteOrder.nativeOrder());
                        int frames = toMono(ob, encoding, channels, mono.length >= ob.remaining() / 2 ? mono : (mono = new float[ob.remaining() / 2]));
                        // the first buffer's timestamp places the slice on the song's timeline (lined up later)
                        if (seg.base == Long.MIN_VALUE) seg.base = Math.round((info.presentationTimeUs / 1e6 - delayS) * FS);
                        if (rs == null) rs = new Resampler(rate, FS, seg.buf);
                        rs.push(mono, frames);
                        long now = Math.min(info.presentationTimeUs, bUs == Long.MAX_VALUE ? durUs : bUs);
                        if (now > lastUs && durUs > 0) {
                            long d = done.addAndGet(now - lastUs);
                            lastUs = now;
                            job.report(Math.min(1, d / (double) durUs), "decoding");
                        }
                    }
                    codec.releaseOutputBuffer(oi, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) { outDone = true; break; }
                }
            }
            if (rs != null) rs.flush();
            return seg;
        } finally {
            if (codec != null) { try { codec.stop(); } catch (Exception ignored) {} codec.release(); }
            ex.release();
        }
    }

    /** fold to mono: the channels' average (the web build does the same); returns the frame count */
    private static int toMono(ByteBuffer ob, int encoding, int channels, float[] mono) {
        int frames;
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            FloatBuffer fb = ob.asFloatBuffer();
            frames = fb.remaining() / channels;
            for (int i = 0; i < frames; i++) {
                float s = 0;
                for (int c = 0; c < channels; c++) s += fb.get(i * channels + c);
                mono[i] = s / channels;
            }
        } else {
            ShortBuffer sb = ob.asShortBuffer();
            frames = sb.remaining() / channels;
            float k = SCALE / channels;
            for (int i = 0; i < frames; i++) {
                int s = 0;
                for (int c = 0; c < channels; c++) s += sb.get(i * channels + c);
                mono[i] = s * k;
            }
        }
        return frames;
    }

    private static short clip(float v) {
        int s = Math.round(v * 32767f);
        return (short) (s > 32767 ? 32767 : s < -32768 ? -32768 : s);
    }

    /** growable 16-bit buffer the resampler appends to */
    private static final class Growing implements Resampler.Emit {
        short[] x = new short[FS * 120];
        int n;
        @Override public void emit(float v) {
            if (n == x.length) x = Arrays.copyOf(x, x.length + (x.length >> 1));
            x[n++] = clip(v);
        }
    }

    /**
     * Streaming windowed-sinc resampler (Blackman window, 8 zero crossings each side, 512-phase table): low-passed
     * below the new Nyquist so nothing folds back into the melody range.
     */
    static final class Resampler {
        interface Emit { void emit(float v); }

        private static final int PHASES = 512, ZC = 8;
        private final double step; // input samples per output sample
        private final int hw;      // half-width in input samples
        private final float[][] table;
        private final boolean copy;
        private final Emit out;
        private float[] buf = new float[1 << 16];
        private int len;
        private double t; // position of the next output sample in `buf`

        Resampler(int in, int outRate, Emit out) {
            this.out = out;
            step = in / (double) outRate;
            copy = in == outRate;
            double scale = Math.max(1, step);
            double fc = 0.5 / scale * 0.95; // cutoff, cycles per input sample
            hw = (int) Math.ceil(ZC * scale);
            table = new float[PHASES + 1][2 * hw];
            for (int p = 0; p <= PHASES; p++) {
                double frac = p / (double) PHASES, sum = 0;
                for (int j = 0; j < 2 * hw; j++) {
                    double d = (j - hw + 1) - frac; // tap distance from the output instant
                    double x = 2 * fc * d;
                    double sinc = Math.abs(x) < 1e-9 ? 1 : Math.sin(Math.PI * x) / (Math.PI * x);
                    double w = Math.abs(d) >= hw ? 0 : 0.42 + 0.5 * Math.cos(Math.PI * d / hw) + 0.08 * Math.cos(2 * Math.PI * d / hw);
                    double v = sinc * w;
                    table[p][j] = (float) v;
                    sum += v;
                }
                for (int j = 0; j < 2 * hw; j++) table[p][j] /= sum; // unity gain
            }
        }

        void push(float[] in, int n) {
            if (copy) { for (int i = 0; i < n; i++) out.emit(in[i]); return; }
            append(in, n);
            run(len - hw);
        }

        /** the tail: pad with silence so the last samples get their full filter, stop at the real end */
        void flush() {
            if (copy) return;
            int end = len;
            end -= append(new float[2 * hw], 2 * hw);
            run(end);
        }

        /** returns how far the buffer shifted down to make room */
        private int append(float[] in, int n) {
            int keep = 0;
            if (len + n > buf.length) {
                // drop what no future output sample can reach
                keep = Math.max(0, (int) Math.floor(t) - hw);
                if (keep > 0) { System.arraycopy(buf, keep, buf, 0, len - keep); len -= keep; t -= keep; }
                if (len + n > buf.length) buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + n));
            }
            System.arraycopy(in, 0, buf, len, n);
            len += n;
            return keep;
        }

        private void run(int limit) {
            while (t < limit) {
                int i0 = (int) Math.floor(t);
                int p = (int) Math.round((t - i0) * PHASES);
                float[] k = table[p];
                int first = i0 - hw + 1;
                double acc = 0;
                for (int j = 0; j < k.length; j++) {
                    int q = first + j;
                    if (q >= 0) acc += k[j] * buf[q];
                }
                out.emit((float) acc);
                t += step;
            }
        }
    }

    private Decoder() {}
}
