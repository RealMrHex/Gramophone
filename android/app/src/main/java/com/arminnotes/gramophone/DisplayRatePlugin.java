package com.arminnotes.gramophone;

import android.app.Activity;
import android.view.Display;
import android.view.Window;
import android.view.WindowManager;

import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * The screen's refresh rate while the app is in front. On a 120 Hz phone the WebView otherwise redraws the whole screen
 * up to 120 times a second for as long as anything moves (the spinning record never stops), which is most of the
 * heat during plain listening. The page asks for 60 Hz while you just listen and for the full rate while you touch it.
 *
 *  - set({ fps }): the lowest display mode at least `fps`, same resolution; fps 0 = no preference (the phone decides)
 */
@CapacitorPlugin(name = "DisplayRate")
public class DisplayRatePlugin extends Plugin {
    @PluginMethod
    public void set(PluginCall call) {
        float fps = call.getFloat("fps", 0f);
        Activity a = getActivity();
        a.runOnUiThread(() -> {
            Window w = a.getWindow();
            @SuppressWarnings("deprecation") Display d = a.getWindowManager().getDefaultDisplay();
            int id = 0;
            if (fps > 0 && d != null) {
                Display.Mode cur = d.getMode();
                float best = Float.MAX_VALUE;
                for (Display.Mode m : d.getSupportedModes()) {
                    if (m.getPhysicalWidth() != cur.getPhysicalWidth() || m.getPhysicalHeight() != cur.getPhysicalHeight()) continue;
                    float r = m.getRefreshRate();
                    if (r >= fps - 1 && r < best) { best = r; id = m.getModeId(); }
                }
            }
            WindowManager.LayoutParams lp = w.getAttributes();
            if (lp.preferredDisplayModeId != id) { lp.preferredDisplayModeId = id; w.setAttributes(lp); }
            call.resolve();
        });
    }
}
