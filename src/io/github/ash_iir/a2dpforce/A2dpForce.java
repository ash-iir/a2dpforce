package io.github.ash_iir.a2dpforce;

import android.app.AndroidAppHelper;
import android.app.Application;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.database.Cursor;
import android.media.AudioTrack;
import android.os.SystemClock;

import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Keeps media audio on the Bluetooth A2DP sink while Android Auto is projecting.
 *
 * WHY THE OBVIOUS APPROACH FAILS (measured, not assumed):
 *   setPreferredDevice() alone does NOT work. It returns true and the track still
 *   lands on REMOTE_SUBMIX. AudioPolicyManager::getDeviceForStrategy really does
 *   honour explicit session routes ("use it in priority over default routing
 *   rules", AOSP android-9.0.0_r35:5074) -- but the track never gets that far.
 *
 * WHAT ACTUALLY INTERCEPTS IT:
 *   Android Auto registers a dynamic AudioPolicy mix (dumpsys media.audio_policy):
 *
 *     Audio Policy Mix 2:
 *       - mix type:    MIX_TYPE_PLAYERS
 *       - Route Flags: MIX_ROUTE_FLAG_LOOP_BACK
 *       - device type: AUDIO_DEVICE_OUT_REMOTE_SUBMIX
 *       - Criterion 0: Usage: AUDIO_USAGE_MEDIA
 *                      Rule:  RULE_MATCH_ATTRIBUTE_USAGE
 *
 *   That match runs inside getOutputForAttr, BEFORE device selection. It keys on
 *   the audio ATTRIBUTE, not the device, so no device preference can beat it.
 *
 * THE FIX:
 *   Retag the track's usage from USAGE_MEDIA to USAGE_GAME. AA's criterion stops
 *   matching, the track falls through to ordinary device routing, and stage 2 pins
 *   it to the A2DP sink. USAGE_GAME still maps to STREAM_MUSIC, so volume keys are
 *   unaffected. AA keeps its own REMOTE_SUBMIX path for navigation guidance.
 *
 * Verified on SM-G955F / Android 9, AA connected, DSPA810P (aptX 44100):
 *   Spotify track  usage=USAGE_GAME content=CONTENT_TYPE_MUSIC
 *   AudioOut_3D    0x80 BLUETOOTH_A2DP  44100Hz  1 active   <- music
 *   AudioOut_65    0x8000 REMOTE_SUBMIX 48000Hz             <- AA guidance
 */
public class A2dpForce implements IXposedHookLoadPackage {

    private static final String TAG = "A2dpForce";

    /**
     * Which sink to pin to, in priority order:
     *   1. {@code persist.a2dpforce.mac} system property (root/script override,
     *      e.g. {@code setprop persist.a2dpforce.mac AA:BB:CC:DD:EE:FF});
     *   2. the device the user picked in the A2dpForce settings screen,
     *      read cross-process via {@link SettingsProvider};
     *   3. empty = first A2DP output found, and the active-device recovery
     *      in {@link #tryActivateTarget()} stays off.
     * Cached for a few seconds: the provider query is IPC.
     */
    private static String cachedTargetMac = "";
    private static long targetMacCheckedAt = 0L;

    private static String targetMac() {
        long now = SystemClock.uptimeMillis();
        if (now - targetMacCheckedAt < 5000L) return cachedTargetMac;
        targetMacCheckedAt = now;
        cachedTargetMac = resolveTargetMac();
        return cachedTargetMac;
    }

    private static String resolveTargetMac() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object v = XposedHelpers.callStaticMethod(sp, "get", "persist.a2dpforce.mac", "");
            String prop = v == null ? "" : v.toString().trim();
            if (prop.length() > 0) return prop;
        } catch (Throwable ignored) {
        }
        Cursor cursor = null;
        try {
            Application app = AndroidAppHelper.currentApplication();
            if (app != null) {
                cursor = app.getContentResolver().query(
                        SettingsProvider.CONTENT_URI, null, null, null, null);
                if (cursor != null && cursor.moveToFirst()) {
                    String mac = cursor.getString(0);
                    return mac == null ? "" : mac.trim();
                }
            }
        } catch (Throwable ignored) {
            // Provider unreachable (e.g. very early in process start): fall
            // back to automatic selection rather than failing audio routing.
        } finally {
            if (cursor != null) {
                try { cursor.close(); } catch (Throwable ignored) { }
            }
        }
        return "";
    }

    /** Kill switch: setprop persist.a2dpforce.disable 1  -> module goes inert. */
    private static final String PROP_DISABLE = "persist.a2dpforce.disable";

    /** getDevices() allocates; this runs per AudioTrack construction. */
    private static final long SINK_CACHE_MS = 2000L;

    private static long sinkCheckedAt = 0L;
    private static AudioDeviceInfo cachedSink = null;

    private static long lastLogMs = 0L;
    private static long lastRetagMs = 0L;
    private static int lastDeviceId = -1;

    /** Most recent AudioTrack; the periodic pinner re-pins it so a track created
     *  while no A2DP sink existed still reroutes once the sink appears — no
     *  manual pause/resume needed. */
    private static java.lang.ref.WeakReference<AudioTrack> lastTrack = new java.lang.ref.WeakReference<>(null);

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        XposedBridge.log(TAG + ": active in " + lpparam.packageName);

        // Periodic automation: every 10s, (a) if the A2DP sink is missing, ask the
        // BT stack to make the target the active device (works in processes that
        // hold BLUETOOTH_CONNECT, e.g. SystemUI / gearhead; harmlessly fails in
        // media apps without it), and (b) re-pin the latest track once a sink
        // exists so playback reroutes live without pause/resume.
        try {
            final android.os.Handler handler =
                    new android.os.Handler(android.os.Looper.getMainLooper());
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        if (sink() != null) {
                            AudioTrack t = lastTrack.get();
                            if (t != null) pin(t);
                        }
                        // sink() itself triggers tryActivateTarget() when null.
                    } catch (Throwable ignored) { }
                    handler.postDelayed(this, 10000L);
                }
            }, 5000L);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": periodic automation failed to start: " + t);
        }

        // --- Stage 1: escape Android Auto's dynamic policy mix ---------------
        // Only engages when an A2DP sink is actually connected. With no amp
        // present there is nothing to pin to, so leaving attributes untouched
        // keeps ordinary phone audio completely stock.
        XposedBridge.hookAllConstructors(AudioTrack.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (param.thisObject instanceof AudioTrack) {
                        lastTrack = new java.lang.ref.WeakReference<>((AudioTrack) param.thisObject);
                    }
                    if (sink() == null) {
                        throttled(lastRetagMs, "MEDIA track seen but no A2DP sink available");
                        return;         // no amp -> stay out of the way
                    }
                    for (int i = 0; i < param.args.length; i++) {
                        if (!(param.args[i] instanceof AudioAttributes)) continue;
                        AudioAttributes a = (AudioAttributes) param.args[i];
                        if (a.getUsage() != AudioAttributes.USAGE_MEDIA) continue;
                        // Android 17 gearhead captures BOTH USAGE_MEDIA and USAGE_GAME
                        // (dumpsys media.audio_policy Mix 1), so GAME does NOT escape.
                        // USAGE_ASSISTANCE_ACCESSIBILITY is in neither AA mix and
                        // aliases to STREAM_MUSIC (dumpsys audio), so volume keys work.
                        AudioAttributes retagged = new AudioAttributes.Builder(a)
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                                .build();
                        // Preserve any hidden flags the public Builder copy would mask
                        // off. (Measured: incoming attrs carry flags=0 in practice, so
                        // this is currently a no-op -- kept as cheap insurance.)
                        //
                        // Known cost of retagging, NOT fixable here: a stock USAGE_MEDIA
                        // track ends up with FLAG_DEEP_BUFFER (0x200) while a retagged
                        // one shows 0x0. That flag is derived by AudioTrack from the
                        // usage AFTER construction, not passed in -- USAGE_GAME and
                        // USAGE_UNKNOWN were both measured at 0x0. Likely immaterial for
                        // A2DP, which uses large buffers regardless, but it is a real
                        // difference from stock playback.
                        copyRawFlags(a, retagged);
                        param.args[i] = retagged;
                        throttled(lastRetagMs, "retagged USAGE_MEDIA -> USAGE_ASSISTANCE_ACCESSIBILITY"
                                + " (flags=" + rawFlags(a) + ")");
                        lastRetagMs = SystemClock.uptimeMillis();
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + ": retag failed: " + t);
                }
            }
        });

        // --- Stage 2: pin the now-unmatched track to the A2DP sink -----------
        // ExoPlayer rebuilds its AudioTrack on format changes and seeks, so
        // pinning once is not enough -- play() runs for every new instance.
        XposedHelpers.findAndHookMethod(AudioTrack.class, "play", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                pin((AudioTrack) param.thisObject);
            }
        });
    }

    private static void pin(AudioTrack track) {
        try {
            if (track == null) return;
            AudioDeviceInfo s = sink();
            if (s == null) return;

            boolean ok = track.setPreferredDevice(s);

            if (!ok || s.getId() != lastDeviceId
                    || SystemClock.uptimeMillis() - lastLogMs > 10000L) {
                lastLogMs = SystemClock.uptimeMillis();
                lastDeviceId = s.getId();
                XposedBridge.log(TAG + ": setPreferredDevice(id=" + s.getId()
                        + ", addr=" + s.getAddress() + ") -> " + ok);
            }

            // Breadcrumb: if the policy layer ever wins again (e.g. an Android Auto
            // update changes its mix criteria), say so loudly instead of silently
            // playing through the head unit.
            verifyRouting(track, s);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": pin failed: " + t);   // never kill the host app
        }
    }

    /** Checks a moment later where the track actually landed. */
    private static void verifyRouting(final AudioTrack track, final AudioDeviceInfo want) {
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                new Runnable() {
                    @Override public void run() {
                        try {
                            AudioDeviceInfo got = track.getRoutedDevice();
                            if (got == null) return;
                            if (got.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                                XposedBridge.log(TAG + ": WARNING routed to type="
                                        + got.getType() + " not A2DP -- policy override,"
                                        + " retag may no longer be escaping the AA mix");
                            }
                        } catch (Throwable ignored) { }
                    }
                }, 1500L);
        } catch (Throwable ignored) { }
    }

    /** Cached A2DP lookup; also the master on/off gate. */
    private static AudioDeviceInfo sink() {
        long now = SystemClock.uptimeMillis();
        if (now - sinkCheckedAt < SINK_CACHE_MS) return cachedSink;
        sinkCheckedAt = now;
        cachedSink = disabled() ? null : findA2dpSink();
        if (cachedSink == null && !disabled()) {
            // Android Auto steals the A2DP active-device slot for the car when it
            // connects, which makes the real sink vanish from AudioManager entirely.
            // Ask the BT stack to make the target the active A2DP device again; the
            // next lookup (after the stack settles) should then find it.
            tryActivateTarget();
        }
        return cachedSink;
    }

    private static long lastActivateMs = 0L;

    private static void tryActivateTarget() {
        long now = SystemClock.uptimeMillis();
        if (now - lastActivateMs < 15000L) return;
        lastActivateMs = now;
        try {
            Application app = AndroidAppHelper.currentApplication();
            if (app == null) return;
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) return;
            boolean proxyRequested = adapter.getProfileProxy(app,
                    new BluetoothProfile.ServiceListener() {
                        @Override public void onServiceConnected(int p, BluetoothProfile pr) {
                            try {
                                List<BluetoothDevice> devs = pr.getConnectedDevices();
                                String mac = targetMac();
                                for (BluetoothDevice d : (mac.length() == 0 ? java.util.Collections.<BluetoothDevice>emptyList() : devs)) {
                                    if (mac.equalsIgnoreCase(d.getAddress())) {
                                        // setActiveDevice is hidden in the stub jar: call reflectively
                                        Object ok = pr.getClass()
                                                .getMethod("setActiveDevice", BluetoothDevice.class)
                                                .invoke(pr, d);
                                        XposedBridge.log(TAG + ": setActiveDevice(target) -> " + ok);
                                    }
                                }
                                adapter.closeProfileProxy(BluetoothProfile.A2DP, pr);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + ": setActiveDevice failed: " + t);
                            }
                        }
                        @Override public void onServiceDisconnected(int p) { }
                    }, BluetoothProfile.A2DP);
            if (!proxyRequested) {
                XposedBridge.log(TAG + ": getProfileProxy(A2DP) returned false");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": tryActivateTarget failed: " + t);
        }
    }

    private static boolean disabled() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object v = XposedHelpers.callStaticMethod(sp, "get", PROP_DISABLE, "0");
            return "1".equals(v);
        } catch (Throwable t) {
            return false;   // fail open: a broken prop read must not disable audio
        }
    }

    private static AudioDeviceInfo findA2dpSink() {
        Application app = AndroidAppHelper.currentApplication();
        if (app == null) return null;
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return null;

        AudioDeviceInfo firstA2dp = null;
        String mac = targetMac();
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (d.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) continue;
            if (firstA2dp == null) firstA2dp = d;
            if (mac.length() > 0 && mac.equalsIgnoreCase(d.getAddress())) {
                return d;
            }
        }
        // getAddress() can come back empty without BLUETOOTH permission in the host
        // app, so fall back to the only A2DP sink rather than giving up.
        return firstA2dp;
    }

    /** AudioAttributes.mFlags, including hidden flags the public getter masks off. */
    private static int rawFlags(AudioAttributes a) {
        try {
            return XposedHelpers.getIntField(a, "mFlags");
        } catch (Throwable t) {
            return a.getFlags();
        }
    }

    private static void copyRawFlags(AudioAttributes from, AudioAttributes to) {
        try {
            XposedHelpers.setIntField(to, "mFlags", XposedHelpers.getIntField(from, "mFlags"));
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": could not preserve raw flags: " + t);
        }
    }

    private static void throttled(long last, String msg) {
        if (SystemClock.uptimeMillis() - last > 10000L) {
            XposedBridge.log(TAG + ": " + msg);
        }
    }
}
