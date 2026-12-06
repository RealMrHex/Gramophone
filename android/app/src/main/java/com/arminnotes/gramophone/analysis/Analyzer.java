package com.arminnotes.gramophone.analysis;

import android.content.Context;
import android.net.Uri;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.List;

/**
 * A song on the phone → its melody notes, tempo and booms, the same as the web build's analysis worker produces
 * before phrase building (which stays in JS, so lines / hooks / key come out identical on both).
 */
public final class Analyzer {
    public static final class Result {
        /** midi, t0, t1 per note, flattened */
        public double[] notes;
        /** t, s per boom, flattened */
        public double[] booms;
        /** NaN when no tempo was found */
        public double bpm, confidence;
        public int fs, length;
        /** stage timings for diagnostics */
        public long decodeMs, melodyMs, rhythmMs;
    }

    /**
     * @param pcmOut where to keep the decoded 16-bit mono signal (the reversed backspin sound reads it back);
     *               null to skip
     */
    public static Result run(Context ctx, Uri uri, Job job, File pcmOut) throws Exception {
        long t0 = System.nanoTime();
        Decoder.Pcm pcm = Decoder.decode(ctx, uri, job);
        long t1 = System.nanoTime();
        if (pcmOut != null) writePcm(pcm, pcmOut);
        List<Melody.Note> notes = Melody.extract(pcm.x, pcm.length, Decoder.FS, job);
        long t2 = System.nanoTime();
        job.report(1, "finding the beat");
        Rhythm.Result rh = Rhythm.analyze(pcm.x, pcm.length, Decoder.FS, job);
        long t3 = System.nanoTime();

        Result r = new Result();
        r.notes = new double[notes.size() * 3];
        for (int i = 0; i < notes.size(); i++) {
            Melody.Note n = notes.get(i);
            r.notes[i * 3] = n.midi; r.notes[i * 3 + 1] = n.t0; r.notes[i * 3 + 2] = n.t1;
        }
        r.booms = new double[rh.booms.size() * 2];
        for (int i = 0; i < rh.booms.size(); i++) { r.booms[i * 2] = rh.booms.get(i)[0]; r.booms[i * 2 + 1] = rh.booms.get(i)[1]; }
        r.bpm = rh.bpm; r.confidence = rh.confidence;
        r.fs = Decoder.FS; r.length = pcm.length;
        r.decodeMs = (t1 - t0) / 1_000_000; r.melodyMs = (t2 - t1) / 1_000_000; r.rhythmMs = (t3 - t2) / 1_000_000;
        return r;
    }

    private static void writePcm(Decoder.Pcm pcm, File f) throws Exception {
        File tmp = new File(f.getPath() + ".part");
        byte[] b = new byte[1 << 16];
        try (OutputStream o = new BufferedOutputStream(new FileOutputStream(tmp), 1 << 16)) {
            int j = 0;
            for (int i = 0; i < pcm.length; i++) {
                short s = pcm.x[i];
                b[j++] = (byte) s; b[j++] = (byte) (s >> 8); // little-endian, like the JS reader expects
                if (j == b.length) { o.write(b, 0, j); j = 0; }
            }
            o.write(b, 0, j);
        }
        if (!tmp.renameTo(f)) throw new IllegalStateException("couldn't keep the decoded audio");
    }

    private Analyzer() {}
}
