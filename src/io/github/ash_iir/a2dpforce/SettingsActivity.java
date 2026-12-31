package io.github.ash_iir.a2dpforce;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Device picker for A2dpForce.
 *
 * Lists Bluetooth devices (paired, A2DP-connected, and currently presented as
 * an A2DP audio output) and lets the user choose which one media audio should
 * be pinned to while Android Auto is connected. The choice is stored locally
 * and handed to hooked apps through {@link SettingsProvider}; the hook also
 * honours the {@code persist.a2dpforce.mac} system property as an override
 * for script/root users.
 *
 * UI is built programmatically to keep the no-Gradle build simple.
 */
public class SettingsActivity extends Activity {

    private static final int REQ_BLUETOOTH_CONNECT = 1;

    private LinearLayout listContainer;
    private TextView statusView;
    private final Map<String, Device> devices = new LinkedHashMap<>();

    private static class Device {
        String name;
        String mac;
        final StringBuilder tags = new StringBuilder();

        void tag(String t) {
            if (tags.indexOf(t) < 0) {
                if (tags.length() > 0) tags.append(" · ");
                tags.append(t);
            }
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("A2dpForce — output device");
        title.setTextSize(20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView info = new TextView(this);
        info.setText("Choose which Bluetooth device media audio (YouTube Music, "
                + "YouTube, ...) should play on while Android Auto is connected. "
                + "The choice applies within a few seconds to already-playing audio.");
        info.setTextSize(14);
        root.addView(info);

        statusView = new TextView(this);
        statusView.setTextSize(14);
        statusView.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(statusView);

        ScrollView scroll = new ScrollView(this);
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        if (Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT},
                    REQ_BLUETOOTH_CONNECT);
        }
        refresh();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BLUETOOTH_CONNECT) {
            refresh();
        }
    }

    private Device deviceFor(String mac, String name) {
        String key = (mac == null || mac.length() == 0) ? ("name:" + name) : mac;
        Device d = devices.get(key);
        if (d == null) {
            d = new Device();
            d.mac = mac == null ? "" : mac;
            d.name = name == null || name.length() == 0 ? d.mac : name;
            devices.put(key, d);
        } else if ((d.name == null || d.name.length() == 0) && name != null && name.length() > 0) {
            d.name = name;
        }
        return d;
    }

    private String safeName(BluetoothDevice d) {
        try {
            String n = d.getName();
            return n == null ? "" : n;
        } catch (Throwable t) {
            return "";
        }
    }

    private String safeAddress(BluetoothDevice d) {
        try {
            String a = d.getAddress();
            return a == null ? "" : a;
        } catch (Throwable t) {
            return "";
        }
    }

    private void collect() {
        devices.clear();

        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) return;

        // Paired devices.
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    Device dev = deviceFor(safeAddress(d), safeName(d));
                    dev.tag("Paired");
                }
            }
        } catch (Throwable ignored) {
            // Without BLUETOOTH_CONNECT the bonded list is not readable yet.
        }

        // Devices currently presented as A2DP audio outputs.
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    if (d.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) continue;
                    String name = d.getProductName() == null ? "" : d.getProductName().toString();
                    Device dev = deviceFor(d.getAddress(), name);
                    dev.tag("Active audio output");
                }
            }
        } catch (Throwable ignored) {
        }

        // A2DP-connected devices (async profile proxy), then rebuild the list.
        try {
            boolean requested = adapter.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
                @Override
                public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    try {
                        for (Object o : proxy.getConnectedDevices()) {
                            BluetoothDevice d = (BluetoothDevice) o;
                            Device dev = deviceFor(safeAddress(d), safeName(d));
                            dev.tag("Connected");
                        }
                    } catch (Throwable ignored) {
                    }
                    try {
                        adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy);
                    } catch (Throwable ignored) {
                    }
                    runOnUiThread(new Runnable() {
                        @Override public void run() { render(); }
                    });
                }

                @Override
                public void onServiceDisconnected(int profile) {
                }
            }, BluetoothProfile.A2DP);
            if (!requested) {
                // fall through to the synchronous lists only
            }
        } catch (Throwable ignored) {
        }
    }

    private void refresh() {
        collect();
        render();
    }

    private void render() {
        listContainer.removeAllViews();
        String savedMac = SettingsProvider.savedMac(this);
        String savedName = SettingsProvider.savedName(this);

        if (savedMac.length() == 0) {
            statusView.setText("Selected: Automatic (first connected A2DP device)");
        } else {
            statusView.setText("Selected: " + (savedName.length() > 0 ? savedName : savedMac)
                    + " (" + savedMac + ")");
        }

        // Automatic option.
        Button auto = new Button(this);
        auto.setText((savedMac.length() == 0 ? "✓ " : "") + "Automatic — first connected A2DP device");
        auto.setAllCaps(false);
        auto.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                SettingsProvider.clear(SettingsActivity.this);
                Toast.makeText(SettingsActivity.this,
                        "Automatic: first connected A2DP device will be used", Toast.LENGTH_SHORT).show();
                render();
            }
        });
        listContainer.addView(auto);

        if (devices.isEmpty()) {
            TextView none = new TextView(this);
            none.setText("\nNo Bluetooth devices found. Pair a Bluetooth "
                    + "speaker/headset first, turn it on, then reopen this screen. "
                    + "On Android 12+ grant the Bluetooth permission when asked so "
                    + "device names/MACs can be listed.");
            none.setTextColor(Color.GRAY);
            listContainer.addView(none);
            return;
        }

        for (final Device d : devices.values()) {
            Button b = new Button(this);
            boolean selected = savedMac.length() > 0 && savedMac.equalsIgnoreCase(d.mac);
            String label = (selected ? "✓ " : "") + d.name
                    + (d.mac.length() > 0 ? "\n" + d.mac : "\n(address hidden — permission needed)")
                    + (d.tags.length() > 0 ? "\n" + d.tags : "");
            b.setText(label);
            b.setAllCaps(false);
            if (d.mac.length() == 0) {
                b.setEnabled(false);
            } else {
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        SettingsProvider.save(SettingsActivity.this, d.mac, d.name);
                        Toast.makeText(SettingsActivity.this,
                                "Media audio will go to " + d.name, Toast.LENGTH_SHORT).show();
                        render();
                    }
                });
            }
            listContainer.addView(b);
        }

        TextView note = new TextView(this);
        note.setText("\nTip: keep the chosen device connected. If Android Auto "
                + "takes the Bluetooth slot, the module asks the system to make "
                + "your chosen device active again (needs System UI in scope).");
        note.setTextColor(Color.GRAY);
        note.setTextSize(13);
        listContainer.addView(note);
    }
}
