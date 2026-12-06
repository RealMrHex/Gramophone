package com.arminnotes.gramophone;

import android.net.Uri;
import android.util.Base64;

import com.arminnotes.gramophone.analysis.Analyzer;
import com.arminnotes.gramophone.analysis.Decoder;
import com.arminnotes.gramophone.analysis.Job;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONException;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Melody / beat analysis of songs on the phone, natively: Android decodes the file itself and the DSP runs on
 * every core, instead of the whole file crossing into the WebView and one JS worker doing the work.
 *
 *  - analyze({ key, uri }): notes, booms, tempo (phrase building stays in JS); progress events: "progress"
 *  - cancelExcept({ keep }): drop queued / running analyses of songs that are no longer near the deck
 *  - pcm({ key, from, count }): a slice of the decoded mono signal (16-bit, base64) for the backspin sound
 */
@CapacitorPlugin(name = "Analysis")
public class AnalysisPlugin extends Plugin {
    /** decoded signals kept for the backspin: the deck and its neighbours, plus a little slack */
    private static final int KEEP_PCM = 6;
    /** one song at a time (each one already uses every core); bounded memory */
    private final ExecutorService jobs = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "gramophone-analysis");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });
    /** look-aheads (the next song, while this one plays) queue apart, so they never hold up the song just tapped */
    private final ExecutorService lookahead = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "gramophone-lookahead");
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    /** cores a look-ahead may use: slow enough to stay cool, still done long before the current song ends */
    private static final int LOOKAHEAD_THREADS = 2;
    private final Map<String, Job> pending = new ConcurrentHashMap<>();

    private File pcmDir() {
        File d = new File(getContext().getCacheDir(), "pcm");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    private static String safe(String key) { return key.replaceAll("[^A-Za-z0-9_-]", "_"); }

    @PluginMethod
    public void analyze(PluginCall call) {
        String key = call.getString("key"), uri = call.getString("uri");
        boolean background = Boolean.TRUE.equals(call.getBoolean("background", false));
        if (key == null || uri == null) { call.reject("key and uri are required"); return; }
        Job old = pending.remove(key);
        if (old != null) old.cancel();
        Job job = new Job(key, (p, stage) -> {
            JSObject e = new JSObject();
            e.put("key", key); e.put("p", p); e.put("stage", stage);
            notifyListeners("progress", e);
        });
        if (background) job.maxThreads = LOOKAHEAD_THREADS;
        pending.put(key, job);
        (background ? lookahead : jobs).execute(() -> {
            try {
                if (job.cancelled()) throw new CancellationException("cancelled");
                File pcm = new File(pcmDir(), safe(key) + ".pcm");
                Analyzer.Result r = Analyzer.run(getContext(), Uri.parse(uri), job, pcm);
                prunePcm(pcm);
                call.resolve(toJs(r));
            } catch (CancellationException e) {
                call.reject("cancelled", "CANCELLED");
            } catch (OutOfMemoryError e) {
                call.reject("not enough memory to analyse this song", "MEMORY");
            } catch (Throwable e) {
                call.reject(e.getMessage() != null ? e.getMessage() : e.toString(), "FAILED");
            } finally {
                pending.remove(key, job);
            }
        });
    }

    /** a look-ahead is now the song on the deck: let it use every core from here on */
    @PluginMethod
    public void prioritize(PluginCall call) {
        Job j = pending.get(call.getString("key", ""));
        if (j != null) j.maxThreads = Integer.MAX_VALUE;
        call.resolve();
    }

    @PluginMethod
    public void cancelExcept(PluginCall call) {
        Set<String> keep = new HashSet<>();
        JSArray a = call.getArray("keep", new JSArray());
        for (int i = 0; i < a.length(); i++) keep.add(a.optString(i));
        for (Map.Entry<String, Job> e : pending.entrySet()) if (!keep.contains(e.getKey())) e.getValue().cancel();
        call.resolve();
    }

    @PluginMethod
    public void pcm(PluginCall call) {
        String key = call.getString("key");
        Integer from = call.getInt("from"), count = call.getInt("count");
        if (key == null || from == null || count == null || from < 0 || count <= 0) { call.reject("bad range"); return; }
        File f = new File(pcmDir(), safe(key) + ".pcm");
        String uri = call.getString("uri");
        if (!f.exists() && uri != null) {
            // the full decode of this song isn't kept (its analysis came from storage): decode just this stretch
            getBridge().execute(() -> {
                try {
                    short[] x = Decoder.window(getContext(), Uri.parse(uri), from, Math.min(count, Decoder.FS * 10));
                    byte[] b = new byte[x.length * 2];
                    for (int i = 0; i < x.length; i++) { b[2 * i] = (byte) x[i]; b[2 * i + 1] = (byte) (x[i] >> 8); }
                    JSObject r = new JSObject();
                    r.put("data", Base64.encodeToString(b, Base64.NO_WRAP));
                    call.resolve(r);
                } catch (Exception e) {
                    call.reject("couldn't decode this part of the song", "MISSING");
                }
            });
            return;
        }
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long start = Math.min(raf.length(), from * 2L);
            int n = (int) Math.min(count * 2L, raf.length() - start);
            byte[] b = new byte[Math.max(0, n)];
            raf.seek(start);
            raf.readFully(b);
            JSObject r = new JSObject();
            r.put("data", Base64.encodeToString(b, Base64.NO_WRAP));
            call.resolve(r);
        } catch (Exception e) {
            call.reject("no decoded audio for this song", "MISSING");
        }
    }

    private void prunePcm(File justWritten) {
        File[] fs = pcmDir().listFiles((d, n) -> n.endsWith(".pcm") || n.endsWith(".part"));
        if (fs == null || fs.length <= KEEP_PCM) return;
        Arrays.sort(fs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = KEEP_PCM; i < fs.length; i++) if (!fs[i].equals(justWritten)) //noinspection ResultOfMethodCallIgnored
            fs[i].delete();
    }

    private static JSObject toJs(Analyzer.Result r) throws JSONException {
        JSObject o = new JSObject();
        o.put("notes", new JSArray(r.notes));
        o.put("booms", new JSArray(r.booms));
        if (!Double.isNaN(r.bpm)) {
            JSObject t = new JSObject();
            t.put("bpm", r.bpm); t.put("confidence", r.confidence);
            o.put("tempo", t);
        }
        o.put("fs", r.fs);
        o.put("length", r.length);
        JSObject ms = new JSObject();
        ms.put("decode", r.decodeMs); ms.put("melody", r.melodyMs); ms.put("rhythm", r.rhythmMs);
        o.put("ms", ms);
        return o;
    }
}
