package com.markdave.skimrunner;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Turns this phone into a motion controller for another phone running SkimRunner (or FPV Motion Sim).
 * Java port of FPV Motion Sim's ControllerActivity: same grip, same maths, same UDP protocol and same saved Zero.
 * Pistol grip in the right hand: phone upright, screen facing right, back in the palm.
 * Tilt wrist forward = dive, tip the top right = bank/turn. Volume up/down held = full forward/backward thrust.
 */
public class ControllerActivity extends Activity implements SensorEventListener {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private float dp;
    private TextView status;
    private PadView pad;
    private SensorManager sensors;
    private SharedPreferences prefs;

    private volatile boolean run;
    private volatile DatagramSocket socket;
    private WifiManager.MulticastLock lock;
    private volatile InetAddress simAddr, manualIp;
    private volatile long lastBeaconMs;
    private volatile int resetCounter;

    // Tilt
    private final float[] g = new float[3];
    private boolean haveGravity, usingAccel, zeroPending = true;
    private float zeroPitch, zeroRoll;
    private volatile float pitchDeg, rollDeg;
    private volatile boolean volUp, volDown;

    /** Volume+ held = full forward, Volume- held = full backward, else the on-screen trigger bar. */
    private float thrust() { return volUp ? 1f : volDown ? -1f : pad.trigger; }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        dp = getResources().getDisplayMetrics().density;
        sensors = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        prefs = getSharedPreferences("pad", Context.MODE_PRIVATE);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(Color.rgb(8, 12, 20));
        col.setPadding(px(12), px(24), px(12), px(12));
        pad = new PadView(this);
        col.addView(pad, new LinearLayout.LayoutParams(-1, 0, 1f));
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER);
        row.setPadding(0, px(8), 0, px(8));
        row.addView(button("Zero / Level", () -> zeroPending = true));
        row.addView(button("Auto pilot", () -> resetCounter = (resetCounter + 1) & 0x7F));
        row.addView(button("Type sim IP", this::askIp));
        col.addView(row);
        status = new TextView(this);
        status.setTextSize(13f);
        status.setTextColor(Color.WHITE);
        status.setPadding(0, px(4), 0, px(4));
        col.addView(status);
        TextView help = new TextView(this);
        help.setTextSize(12f);
        help.setTextColor(Color.LTGRAY);
        help.setText("Right hand, phone upright, screen facing right, back in your palm (like the Motion 3 grip).\n"
                + "Tilt wrist forward = dive · tip the top right = bank & turn · Vol+ = forward · Vol− = backward.\n"
                + "Hold your normal resting angle and tap Zero / Level. It is remembered.");
        col.addView(help);
        setContentView(col);
        if (prefs.contains("zeroPitch")) {
            zeroPitch = prefs.getFloat("zeroPitch", 0f);
            zeroRoll = prefs.getFloat("zeroRoll", 0f);
            zeroPending = false;
        }
    }

    private int px(float v) { return (int) (v * dp); }

    private Button button(String label, Runnable onClick) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(13f);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.rgb(28, 40, 58));
        bg.setCornerRadius(8 * dp);
        b.setBackground(bg);
        b.setPadding(px(12), px(10), px(12), px(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMarginEnd(px(8));
        b.setLayoutParams(lp);
        b.setOnClickListener(v -> onClick.run());
        return b;
    }

    private void askIp() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_PHONE);
        InetAddress m = manualIp;
        input.setText(m != null ? m.getHostAddress() : "192.168.");
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Simulator phone IP")
                .setMessage("Shown on the simulator phone under Phone Controller.")
                .setView(input)
                .setPositiveButton("Use", (d, w) -> {
                    final String text = input.getText().toString().trim();
                    new Thread(() -> {
                        try { manualIp = InetAddress.getByName(text); } catch (Exception e) { manualIp = null; }
                    }).start();
                })
                .setNegativeButton("Cancel", null).show();
    }

    // ------------------------------------------------------------------ sensors
    @Override
    protected void onResume() {
        super.onResume();
        Sensor gravity = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY);
        usingAccel = gravity == null;
        Sensor s = gravity != null ? gravity : sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (s != null) sensors.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME);
        startNetwork();
        ui.post(statusTick);
    }

    @Override
    protected void onPause() {
        sensors.unregisterListener(this);
        stopNetwork();
        ui.removeCallbacks(statusTick);
        super.onPause();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) { volUp = true; return true; }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) { volDown = true; return true; }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) { volUp = false; return true; }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) { volDown = false; return true; }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (usingAccel && haveGravity) {
            for (int i = 0; i < 3; i++) g[i] += (e.values[i] - g[i]) * 0.2f;   // low-pass raw accelerometer
        } else {
            for (int i = 0; i < 3; i++) g[i] = e.values[i];
        }
        haveGravity = true;
        // Android axes: x = right edge, y = top edge, z = out of the screen.
        // Pistol grip (upright, screen facing right): y = up, x = forward, z = right.
        float rawPitch = (float) Math.toDegrees(Math.atan2(g[0], g[1]));
        float rawRoll = -(float) Math.toDegrees(Math.atan2(g[2], g[1]));
        if (zeroPending) {
            zeroPitch = rawPitch; zeroRoll = rawRoll; zeroPending = false;
            prefs.edit().putFloat("zeroPitch", zeroPitch).putFloat("zeroRoll", zeroRoll).apply();
        }
        pitchDeg = wrap(rawPitch - zeroPitch);
        rollDeg = wrap(rawRoll - zeroRoll);
    }

    private static float wrap(float a) { while (a > 180f) a -= 360f; while (a < -180f) a += 360f; return a; }

    // ------------------------------------------------------------------ network
    private void startNetwork() {
        try {
            WifiManager w = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            lock = w.createMulticastLock("skimrunner-ctrl");
            lock.setReferenceCounted(false);
            lock.acquire();
        } catch (Exception ignored) { }
        run = true;
        new Thread(() -> {
            try {
                DatagramSocket s = new DatagramSocket(null);
                s.setReuseAddress(true); s.setBroadcast(true); s.setSoTimeout(300);
                s.bind(new InetSocketAddress(MainActivity.PAD_PORT));
                socket = s;
            } catch (Exception e) { return; }
            new Thread(this::receiveLoop, "ctrl-rx").start();
            while (run) {
                DatagramSocket s = socket;
                if (s == null) break;
                InetAddress target = manualIp != null ? manualIp : simAddr;
                if (target != null) {
                    byte[] data = ByteBuffer.allocate(MainActivity.PAD_PACKET_SIZE)
                            .putInt(MainActivity.MAGIC_PAD).put((byte) 3)
                            .putFloat(thrust()).putFloat(pitchDeg).putFloat(rollDeg)
                            .putFloat(pad.joyX).putFloat(pad.joyY).put((byte) resetCounter).array();
                    try { s.send(new DatagramPacket(data, data.length, target, MainActivity.PAD_PORT)); } catch (Exception ignored) { }
                }
                try { Thread.sleep(16); } catch (InterruptedException e) { break; }
            }
        }, "ctrl-tx").start();
    }

    private void receiveLoop() {
        byte[] buf = new byte[16];
        Set<String> own = new HashSet<>(MainActivity.localIps());
        while (run) {
            DatagramSocket s = socket;
            if (s == null) break;
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try { s.receive(p); } catch (SocketTimeoutException e) { continue; } catch (Exception e) { break; }
            String from = p.getAddress().getHostAddress();
            if (p.getLength() < 5 || own.contains(from)) continue;
            if (ByteBuffer.wrap(buf, 0, p.getLength()).getInt() == MainActivity.MAGIC_SIM) {
                simAddr = p.getAddress();
                lastBeaconMs = System.currentTimeMillis();
            }
        }
    }

    private void stopNetwork() {
        run = false;
        DatagramSocket s = socket; socket = null;
        if (s != null) s.close();
        try { if (lock != null) lock.release(); } catch (Exception ignored) { }
    }

    private final Runnable statusTick = new Runnable() {
        @Override
        public void run() {
            boolean connected = System.currentTimeMillis() - lastBeaconMs < 3000;
            InetAddress sim = simAddr, man = manualIp;
            if (connected) status.setText("✓ Connected to simulator " + (sim != null ? sim.getHostAddress() : ""));
            else if (man != null) status.setText("Sending to " + man.getHostAddress() + " (no reply yet)");
            else status.setText("Searching for the simulator phone… Same Wi-Fi or hotspot, and SkimRunner open on it.");
            status.setTextColor(connected ? Color.rgb(120, 255, 150) : Color.rgb(255, 200, 80));
            pad.pitch = pitchDeg; pad.roll = rollDeg; pad.thrust = thrust();
            pad.invalidate();
            ui.postDelayed(this, 100);
        }
    };

    /** Top: mini joystick under the thumb (springs to center). Below: trigger bar (springs to 0). */
    private static class PadView extends View {
        volatile float joyX, joyY, trigger;
        float pitch, roll, thrust;

        private final float dp;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int joyPointer = -1, trigPointer = -1;
        private float trigStartY;

        PadView(Context c) {
            super(c);
            dp = getResources().getDisplayMetrics().density;
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(2 * dp);
            stroke.setColor(Color.argb(160, 255, 255, 255));
            text.setColor(Color.WHITE);
            text.setTextSize(15 * dp);
        }

        private float joyCx() { return getWidth() * 0.5f; }
        private float joyCy() { return getHeight() * 0.32f; }
        private float joyR() { return Math.min(getWidth() * 0.36f, getHeight() * 0.22f); }
        private float trigLeft() { return getWidth() * 0.3f; }
        private float trigRight() { return getWidth() * 0.7f; }
        private float trigTop() { return getHeight() * 0.64f; }
        private float trigBottom() { return getHeight() * 0.98f; }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent e) {
            int i = e.getActionIndex();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_POINTER_DOWN: {
                    float y = e.getY(i);
                    if (y < getHeight() * 0.58f && joyPointer < 0) joyPointer = e.getPointerId(i);
                    else if (y >= getHeight() * 0.58f && trigPointer < 0) { trigPointer = e.getPointerId(i); trigStartY = y; }
                    move(e);
                    break;
                }
                case MotionEvent.ACTION_MOVE:
                    move(e);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_POINTER_UP:
                case MotionEvent.ACTION_CANCEL: {
                    int id = e.getPointerId(i);
                    boolean all = e.getActionMasked() == MotionEvent.ACTION_CANCEL || e.getActionMasked() == MotionEvent.ACTION_UP;
                    if (all || id == joyPointer) { joyPointer = -1; joyX = 0f; joyY = 0f; }
                    if (all || id == trigPointer) { trigPointer = -1; trigger = 0f; }
                    break;
                }
            }
            invalidate();
            return true;
        }

        private void move(MotionEvent e) {
            for (int k = 0; k < e.getPointerCount(); k++) {
                int id = e.getPointerId(k);
                float x = e.getX(k), y = e.getY(k);
                if (id == joyPointer) {
                    float dx = (x - joyCx()) / joyR(), dy = (y - joyCy()) / joyR();
                    float len = (float) Math.hypot(dx, dy);
                    if (len > 1f) { dx /= len; dy /= len; }
                    joyX = dx; joyY = -dy;
                }
                if (id == trigPointer) {
                    // Slide the thumb up from where it landed: the further up, the more thrust.
                    trigger = Math.max(0f, Math.min(1f, (trigStartY - y) / ((trigBottom() - trigTop()) * 0.7f)));
                }
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            c.drawText(String.format(Locale.US, "PITCH %+4.0f°   ROLL %+4.0f°   THRUST %+4.0f%%", pitch, roll, thrust * 100), 12 * dp, 26 * dp, text);
            fill.setColor(Color.argb(45, 255, 255, 255));
            c.drawCircle(joyCx(), joyCy(), joyR(), fill);
            c.drawCircle(joyCx(), joyCy(), joyR(), stroke);
            fill.setColor(Color.argb(170, 56, 217, 245));
            c.drawCircle(joyCx() + joyX * joyR(), joyCy() - joyY * joyR(), joyR() * 0.33f, fill);
            c.drawText("ALT / SLIDE", joyCx() - 45 * dp, joyCy() - joyR() - 10 * dp, text);
            fill.setColor(Color.argb(45, 255, 255, 255));
            c.drawRoundRect(trigLeft(), trigTop(), trigRight(), trigBottom(), 14 * dp, 14 * dp, fill);
            c.drawRoundRect(trigLeft(), trigTop(), trigRight(), trigBottom(), 14 * dp, 14 * dp, stroke);
            float top = trigBottom() - trigger * (trigBottom() - trigTop());
            fill.setColor(Color.argb(200, 255, 176, 32));
            c.drawRoundRect(trigLeft(), top, trigRight(), trigBottom(), 14 * dp, 14 * dp, fill);
            c.drawText("TRIGGER (or Vol+ / Vol−)", trigLeft() - 20 * dp, trigTop() - 10 * dp, text);
            c.drawText("slide thumb up", trigLeft() + 6 * dp, trigBottom() - 12 * dp, text);
        }
    }
}
