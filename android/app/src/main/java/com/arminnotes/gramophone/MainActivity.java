package com.arminnotes.gramophone;

import android.media.AudioManager;
import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        // app-local plugins must be registered before the bridge starts
        registerPlugin(MusicLibraryPlugin.class);
        registerPlugin(MediaControlsPlugin.class);
        registerPlugin(AnalysisPlugin.class);
        registerPlugin(SystemVolumePlugin.class);
        registerPlugin(DisplayRatePlugin.class);
        super.onCreate(savedInstanceState);
        // the volume buttons always mean the music, even while paused (not the ringer)
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
    }
}
