package com.arminnotes.gramophone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import androidx.core.content.ContextCompat;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * The phone's media volume, so the in-app volume slider and the hardware volume buttons are one control (like any
 * native player), instead of the slider scaling the app's audio on top of whatever the system level is.
 *
 *  - get(): { level, max }
 *  - set({ level }): set the media volume (no system volume panel)
 *  - "change" events { level, max } whenever the media volume changes: buttons, the system panel, other apps
 */
@CapacitorPlugin(name = "SystemVolume")
public class SystemVolumePlugin extends Plugin {
    private AudioManager am;
    private ContentObserver observer;
    private BroadcastReceiver receiver;
    private int last = -1;

    @Override
    public void load() {
        am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
        // the system's volume broadcast arrives the moment a button is pressed (Settings.System is written later,
        // ~1 s on Samsung); the settings observer stays as a fallback for phones that don't send it
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { emitIfChanged(); }
        };
        ContextCompat.registerReceiver(getContext(), receiver, new IntentFilter("android.media.VOLUME_CHANGED_ACTION"), ContextCompat.RECEIVER_EXPORTED);
        observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override public void onChange(boolean selfChange) { emitIfChanged(); }
        };
        getContext().getContentResolver().registerContentObserver(Settings.System.CONTENT_URI, true, observer);
    }

    @Override
    protected void handleOnResume() { emitIfChanged(); }

    @Override
    protected void handleOnDestroy() {
        if (observer != null) getContext().getContentResolver().unregisterContentObserver(observer);
        if (receiver != null) try { getContext().unregisterReceiver(receiver); } catch (IllegalArgumentException ignored) { }
    }

    private JSObject state() {
        JSObject o = new JSObject();
        o.put("level", am.getStreamVolume(AudioManager.STREAM_MUSIC));
        o.put("max", am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        return o;
    }

    private void emitIfChanged() {
        int now = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        if (now == last) return;
        last = now;
        notifyListeners("change", state());
    }

    @PluginMethod
    public void get(PluginCall call) { call.resolve(state()); }

    @PluginMethod
    public void set(PluginCall call) {
        Integer level = call.getInt("level");
        if (level == null) { call.reject("level is required"); return; }
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        try {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, Math.min(max, level)), 0);
        } catch (SecurityException e) {
            call.reject("the phone didn't allow changing the volume", "DENIED");
            return;
        }
        last = am.getStreamVolume(AudioManager.STREAM_MUSIC); // our own change: no echo back to the slider
        call.resolve(state());
    }
}
