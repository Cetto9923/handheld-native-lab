package org.ffrs.diagnostic;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.pm.ActivityInfo;
import java.util.ArrayList;
import android.media.AudioManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.os.Handler;
import android.os.Looper;
import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.RectF;
import android.hardware.input.InputManager;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.ViewGroup;
import android.content.Intent;
import android.net.Uri;
import android.os.Environment;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.Spinner;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.List;

/**
 * Game window form only.
 *
 * The Activity owns a SurfaceView and hands the platform window of that
 * SurfaceView to the native holder. Nothing is rendered into it, no input is
 * consumed and no guest module runs here: this Activity exists so the runtime
 * can obtain a real, presentable window. The measured window geometry is
 * logged next to the geometry the native side reads back from the window, so
 * both can be compared against the existing display snapshot parameters.
 */
public final class GameActivity extends Activity implements SurfaceHolder.Callback, Runnable, DataBundleInstaller.Listener {
    private static final String TAG = "FFRS-GameWindow";
    private SurfaceView surface_view;
    private DisplaySnapshot display_snapshot;
    private boolean resumed;
    private boolean padConnected;
    private long padButtons, axisButtons;
    private int padLx, padLy, padRx, padRy;
    private int menuConfirmKey = -1, menuStickX, menuStickY;
    // Virtual (on-screen) pad state; merged with the physical pad in publishPad().
    private long touchButtons;
    private int touchLx, touchLy, touchRx, touchRy;
    private TouchPad touchPad;
    private AlertDialog cheatDialog, saveCardsDialog;
    private InputManager inputManager;
    private FrameLayout rootLayout;
    private LinearLayout setupView;
    private TextView setupText;
    private DataBundleInstaller dataInstaller;
    private Button importButton, storageButton, recoverButton, cancelButton;
    // The directory the guest actually writes its saves into. Kept so the
    // export action can hand the files to the player.
    // The guest remains alive across Activity recreation in this process.
    private static File liveSaveRoot;
    private static final int PICK_DATA_BUNDLE = 4701;
    private boolean guestStarted, guestStartFailed, surfaceReady;
    private int guestTerminalState;
    private final Handler guestWatchHandler = new Handler(Looper.getMainLooper());
    private final Runnable guestWatch = new GuestWatch(this);
    private boolean fpsVisible;
    private boolean reverseLandscape;
    private String fpsLabel = "FPS …";
    private final FrameRateSampler frameRate = new FrameRateSampler();
    private final Runnable fpsUpdate = new FpsUpdate(this);

    static final class FrameRateSampler {
        private long previousFrames = -1, previousMillis;
        void reset() { previousFrames = -1; }
        double sample(long frames, long millis) {
            long deltaFrames = frames - previousFrames;
            long deltaMillis = millis - previousMillis;
            boolean valid = previousFrames >= 0 && frames >= previousFrames && deltaMillis > 0;
            previousFrames = frames;
            previousMillis = millis;
            return valid ? deltaFrames * 1000.0 / deltaMillis : Double.NaN;
        }
    }

    private static final class FpsUpdate implements Runnable {
        private final GameActivity owner;
        FpsUpdate(GameActivity owner) { this.owner = owner; }
        @Override public void run() {
            if (!owner.fpsVisible || !owner.resumed) return;
            double fps = owner.frameRate.sample(GameWindowNative.presentedFrames(), SystemClock.elapsedRealtime());
            owner.fpsLabel = Double.isNaN(fps) ? "FPS …"
                    : String.format(java.util.Locale.ROOT, "FPS %.1f", fps);
            if (owner.touchPad != null) owner.touchPad.invalidate();
            owner.guestWatchHandler.postDelayed(this, 1000);
        }
    }

    private void startFpsMonitor() {
        guestWatchHandler.removeCallbacks(fpsUpdate);
        frameRate.reset();
        if (fpsVisible && resumed) guestWatchHandler.post(fpsUpdate);
    }

    private void toggleFpsOverlay() {
        fpsVisible = !fpsVisible;
        getPreferences(MODE_PRIVATE).edit().putBoolean("show_fps", fpsVisible).apply();
        startFpsMonitor();
        if (touchPad != null) touchPad.invalidate();
        Log.i(TAG, "fps_overlay enabled=" + fpsVisible);
    }

    private void restoreScreenOrientation() {
        reverseLandscape = getPreferences(MODE_PRIVATE).getBoolean("reverse_landscape", false);
        applyScreenOrientation();
    }

    private void applyScreenOrientation() {
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR);
        // SurfaceView content is rotated in the final native presentation blit.
        // Rotate the common UI parent so its SurfaceView hole and overlay stay aligned.
        // Android applies the inverse parent transform to touch input.
        GameWindowNative.setReverseLandscape(reverseLandscape);
        if (rootLayout != null) rootLayout.setRotation(reverseLandscape ? 180f : 0f);
    }

    private void rotateScreen() {
        reverseLandscape = !reverseLandscape;
        getPreferences(MODE_PRIVATE).edit().putBoolean("reverse_landscape", reverseLandscape).apply();
        applyScreenOrientation();
        Log.i(TAG, "screen_orientation reverse_landscape=" + reverseLandscape);
    }
    private final TouchPadShortcut padShortcut = new TouchPadShortcut();
    private final Runnable padShortcutDispatch = new PadShortcutDispatch(this);
    private static final GuestStartState GUEST_START = new GuestStartState();
    private static WeakReference<GameActivity> currentActivity = new WeakReference<GameActivity>(null);
    private static WeakReference<GameActivity> surfaceOwner = new WeakReference<GameActivity>(null);
    private DeviceProfile selectedDeviceProfile;
    private boolean target30RenderPolicy;
    private static int runningRenderHeight;
    private AudioManager audioManager;
    private final AudioDeviceCallback audioCallback = new GameAudioDeviceCallback();
    private static final class GameAudioDeviceCallback extends AudioDeviceCallback {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] devices) { GameWindowNative.audioDevicesChanged(); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] devices) { GameWindowNative.audioDevicesChanged(); }
    }

    private void publishPad() {
        boolean touchOn = touchPad != null && touchPad.shown;
        if (touchPad != null && touchPad.menuOpen) {
            GameWindowNative.setPadState(padConnected || touchOn, 0L, 0, 0, 0, 0);
            return;
        }
        GameWindowNative.setPadState(padConnected || touchOn, padButtons | axisButtons | touchButtons | padShortcut.buttons,
                touchLx != 0 ? touchLx : padLx, touchLy != 0 ? touchLy : padLy,
                touchRx != 0 ? touchRx : padRx, touchRy != 0 ? touchRy : padRy);
    }

    private void discoverPad() {
        padConnected = false;
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice device = InputDevice.getDevice(id);
            if (device != null && ((device.getSources() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                    || (device.getSources() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK)) {
                padConnected = true;
                Log.i(TAG, "game_input device=" + device.getName() + " id=" + id);
                break;
            }
        }
        if (!padConnected) {
            padShortcut.reset();
            guestWatchHandler.removeCallbacks(padShortcutDispatch);
        }
        updateTouchPadVisibility();
        publishPad();
    }

    /** Marker files/touch-pad: "1" always show the virtual pad, "0" never show it, absent = auto (shown only without a physical pad). */
    private int touchPadMarker() {
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) return -1;
            File f = new File(dir, "touch-pad");
            if (!f.exists()) return -1;
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try { int c = in.read(); return c == '1' ? 1 : c == '0' ? 0 : -1; } finally { in.close(); }
        } catch (Exception e) {
            return -1;
        }
    }

    private void updateTouchPadVisibility() {
        if (touchPad == null) return;
        int marker = touchPadMarker();
        boolean show = marker == 1 || (marker < 0 && !padConnected);
        touchPad.setShown(show);
        Log.i(TAG, "game_input touch_pad=" + (show ? "shown" : "hidden") + " marker=" + marker + " physical_pad=" + padConnected);
    }

    /** Flip the virtual pad and remember the choice in files/touch-pad ('1' / '0'). */
    void userToggleTouchPad() {
        if (touchPad == null) return;
        boolean now = !touchPad.shown;
        touchPad.setShown(now);
        try {
            File dir = getExternalFilesDir(null);
            if (dir != null) {
                java.io.FileOutputStream o = new java.io.FileOutputStream(new File(dir, "touch-pad"));
                o.write(now ? '1' : '0');
                o.close();
            }
        } catch (Exception e) {
            Log.w(TAG, "game_input touch_pad marker write failed: " + e.getMessage());
        }
        publishPad();
        Log.i(TAG, "game_input touch_pad=" + (now ? "shown" : "hidden") + " by_user=1");
    }

    private final PadDeviceListener deviceListener = new PadDeviceListener(this);
    // Static named class: d8 in this build setup rejects anonymous / inner listener classes here.
    private static final class PadDeviceListener implements InputManager.InputDeviceListener {
        private final GameActivity owner;
        PadDeviceListener(GameActivity owner) { this.owner = owner; }
        @Override public void onInputDeviceAdded(int id) { owner.discoverPad(); }
        @Override public void onInputDeviceRemoved(int id) { owner.discoverPad(); }
        @Override public void onInputDeviceChanged(int id) { owner.discoverPad(); }
    }

    /** Reserve a short window for the physical +/- chord before forwarding a single key. */
    private static final class TouchPadShortcut {
        static final long PLUS = 1L << 10, MINUS = 1L << 11, BOTH = PLUS | MINUS;
        static final long CHORD_MS = 160, TAP_MS = 160;
        long held, buttons, pending, deadline = Long.MAX_VALUE;
        boolean consumed;

        boolean key(int bit, boolean down, long now) {
            flush(now);
            long button = 1L << bit;
            if (down) {
                if ((held & button) != 0) return false;
                held |= button;
                if (consumed) return false;
                if (held == BOTH && buttons == 0 && pending != 0) {
                    consumed = true;
                    pending = 0;
                    deadline = Long.MAX_VALUE;
                    return true;
                }
                if (buttons != 0) buttons |= button;
                else {
                    pending |= button;
                    deadline = now + CHORD_MS;
                }
            } else {
                if ((held & button) == 0) return false;
                held &= ~button;
                if (consumed) {
                    if (held == 0) consumed = false;
                    return false;
                }
                // Keep a released single key observable while the game has a long frame.
                pending &= ~button;
                buttons |= button;
                deadline = now + TAP_MS;
            }
            return false;
        }

        void flush(long now) {
            if (now < deadline) return;
            buttons = held;
            pending = 0;
            deadline = Long.MAX_VALUE;
        }

        void reset() {
            held = buttons = pending = 0;
            deadline = Long.MAX_VALUE;
            consumed = false;
        }
    }

    private static final class PadShortcutDispatch implements Runnable {
        private final GameActivity owner;
        PadShortcutDispatch(GameActivity owner) { this.owner = owner; }
        @Override public void run() {
            owner.padShortcut.flush(android.os.SystemClock.uptimeMillis());
            owner.publishPad();
        }
    }

    /** Map RG477M gamepad events to game button bits, matching physical face-button labels. */
    private static int buttonBit(int key) {
        switch (key) {
            case KeyEvent.KEYCODE_BUTTON_A: return 0;
            case KeyEvent.KEYCODE_BUTTON_B: return 1;
            case KeyEvent.KEYCODE_BUTTON_Y: return 3;
            case KeyEvent.KEYCODE_BUTTON_X: return 2;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return 4;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return 5;
            case KeyEvent.KEYCODE_BUTTON_L1: return 6;
            case KeyEvent.KEYCODE_BUTTON_R1: return 7;
            case KeyEvent.KEYCODE_BUTTON_L2: return 8;
            case KeyEvent.KEYCODE_BUTTON_R2: return 9;
            case KeyEvent.KEYCODE_BUTTON_START: return 10;
            case KeyEvent.KEYCODE_BUTTON_SELECT: return 11;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 12;
            case KeyEvent.KEYCODE_DPAD_UP: return 13;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 14;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 15;
            default: return -1;
        }
    }

    private void clearPhysicalInputs() {
        padButtons = axisButtons = 0;
        padLx = padLy = padRx = padRy = 0;
        menuConfirmKey = -1;
        menuStickX = 0;
        menuStickY = 0;
    }

    private void toggleMenuFromShortcut() {
        if (touchPad == null) return;
        clearPhysicalInputs();
        if (touchPad.menuOpen) touchPad.closeMenu();
        else touchPad.openMenu();
        publishPad();
    }

    private static int menuAxisDir(float v) {
        return v >= 0.5f ? 1 : v <= -0.5f ? -1 : 0;
    }

    private boolean handleOverlayMenuKey(KeyEvent event) {
        if (event.isSystem()) return super.dispatchKeyEvent(event);
        int code = event.getKeyCode();
        int action = event.getAction();
        if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
                || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (action == KeyEvent.ACTION_DOWN) {
                int dx = code == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : 0;
                int dy = code == KeyEvent.KEYCODE_DPAD_UP ? -1 : code == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : 0;
                touchPad.moveMenuSelection(dx, dy);
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_BUTTON_A || code == KeyEvent.KEYCODE_DPAD_CENTER
                || code == KeyEvent.KEYCODE_ENTER) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) menuConfirmKey = code;
            } else if (action == KeyEvent.ACTION_UP && menuConfirmKey == code) {
                clearPhysicalInputs();
                touchPad.activateSelectedMenuItem();
                publishPad();
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_BUTTON_B || code == KeyEvent.KEYCODE_BACK) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) menuConfirmKey = code;
            } else if (action == KeyEvent.ACTION_UP && (menuConfirmKey == code || code == KeyEvent.KEYCODE_BACK)) {
                clearPhysicalInputs();
                touchPad.closeMenu();
                publishPad();
            }
            return true;
        }
        if (buttonBit(code) >= 0) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (!guestStarted && dataInstaller != null && dataInstaller.managed) return super.dispatchKeyEvent(event);
        int bit = buttonBit(event.getKeyCode());
        if (bit == 10 || bit == 11) {
            if (event.getAction() != KeyEvent.ACTION_DOWN && event.getAction() != KeyEvent.ACTION_UP)
                return super.dispatchKeyEvent(event);
            long now = android.os.SystemClock.uptimeMillis();
            boolean toggle = padShortcut.key(bit, event.getAction() == KeyEvent.ACTION_DOWN, now);
            guestWatchHandler.removeCallbacks(padShortcutDispatch);
            if (padShortcut.deadline != Long.MAX_VALUE)
                guestWatchHandler.postDelayed(padShortcutDispatch, Math.max(0, padShortcut.deadline - now));
            publishPad();
            if (toggle) {
                toggleMenuFromShortcut();
                Log.i(TAG, "game_input pad_shortcut toggled menu=" + (touchPad != null && touchPad.menuOpen)
                        + " buttons=" + padShortcut.buttons);
            }
            return true;
        }
        if (touchPad != null && touchPad.menuOpen) return handleOverlayMenuKey(event);
        if (bit < 0) return super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN) padButtons |= 1L << bit;
        else if (event.getAction() == KeyEvent.ACTION_UP) padButtons &= ~(1L << bit);
        else return super.dispatchKeyEvent(event);
        publishPad();
        Log.i(TAG, "game_input key=" + event.getKeyCode() + " action=" + event.getAction() + " nvn_bit=" + bit);
        return true;
    }

    private static int stick(MotionEvent event, int axis) {
        float value = event.getAxisValue(axis);
        InputDevice device = event.getDevice();
        InputDevice.MotionRange range = device == null ? null : device.getMotionRange(axis, event.getSource());
        if (range != null && Math.abs(value) <= range.getFlat()) value = 0;
        else if (range == null && Math.abs(value) < 0.1f) value = 0;
        return Math.round(Math.max(-1f, Math.min(1f, value)) * 32767f);
    }

    private static boolean hasAxis(InputDevice device, int source, int axis) {
        return device != null && device.getMotionRange(axis, source) != null;
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        if ((event.getSource() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK
                || event.getAction() != MotionEvent.ACTION_MOVE) return super.onGenericMotionEvent(event);
        if (touchPad != null && touchPad.menuOpen) {
            int hatX = menuAxisDir(event.getAxisValue(MotionEvent.AXIS_HAT_X));
            int hatY = menuAxisDir(event.getAxisValue(MotionEvent.AXIS_HAT_Y));
            int ax = menuAxisDir(event.getAxisValue(MotionEvent.AXIS_X));
            int ay = menuAxisDir(event.getAxisValue(MotionEvent.AXIS_Y));
            int nx = hatX != 0 ? hatX : ax;
            int ny = hatY != 0 ? hatY : ay;
            if (nx != menuStickX) {
                if (nx != 0) touchPad.moveMenuSelection(nx, 0);
                menuStickX = nx;
            }
            if (ny != menuStickY) {
                if (ny != 0) touchPad.moveMenuSelection(0, ny);
                menuStickY = ny;
            }
            publishPad();
            return true;
        }
        InputDevice dev = event.getDevice();
        int src = event.getSource();
        // Pads disagree on which axes carry the right stick and the analog triggers:
        //   Xbox-style (Android default): right stick Z/RZ, triggers LTRIGGER/RTRIGGER (or BRAKE/GAS)
        //   PlayStation-style:            right stick RX/RY, triggers Z/RZ (or BRAKE/GAS)
        // Choose by the axes this device actually reports.
        int rxAxis, ryAxis, ltAxis, rtAxis;
        if (hasAxis(dev, src, MotionEvent.AXIS_RX) && hasAxis(dev, src, MotionEvent.AXIS_RY)) {
            rxAxis = MotionEvent.AXIS_RX; ryAxis = MotionEvent.AXIS_RY;
            if (hasAxis(dev, src, MotionEvent.AXIS_Z) && hasAxis(dev, src, MotionEvent.AXIS_RZ)) { ltAxis = MotionEvent.AXIS_Z; rtAxis = MotionEvent.AXIS_RZ; }
            else if (hasAxis(dev, src, MotionEvent.AXIS_BRAKE) && hasAxis(dev, src, MotionEvent.AXIS_GAS)) { ltAxis = MotionEvent.AXIS_BRAKE; rtAxis = MotionEvent.AXIS_GAS; }
            else { ltAxis = MotionEvent.AXIS_LTRIGGER; rtAxis = MotionEvent.AXIS_RTRIGGER; }
        } else {
            rxAxis = MotionEvent.AXIS_Z; ryAxis = MotionEvent.AXIS_RZ;
            if (hasAxis(dev, src, MotionEvent.AXIS_LTRIGGER) && hasAxis(dev, src, MotionEvent.AXIS_RTRIGGER)) { ltAxis = MotionEvent.AXIS_LTRIGGER; rtAxis = MotionEvent.AXIS_RTRIGGER; }
            else if (hasAxis(dev, src, MotionEvent.AXIS_BRAKE) && hasAxis(dev, src, MotionEvent.AXIS_GAS)) { ltAxis = MotionEvent.AXIS_BRAKE; rtAxis = MotionEvent.AXIS_GAS; }
            else { ltAxis = MotionEvent.AXIS_LTRIGGER; rtAxis = MotionEvent.AXIS_RTRIGGER; }
        }
        padLx = stick(event, MotionEvent.AXIS_X); padLy = -stick(event, MotionEvent.AXIS_Y);
        padRx = stick(event, rxAxis); padRy = -stick(event, ryAxis);
        axisButtons = 0;
        float hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X), hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        if (hatX < -0.5f) axisButtons |= 1L << 12;
        if (hatY < -0.5f) axisButtons |= 1L << 13;
        if (hatX > 0.5f) axisButtons |= 1L << 14;
        if (hatY > 0.5f) axisButtons |= 1L << 15;
        // A key event for the same trigger ORs into the same bit, so reporting both is harmless.
        if (event.getAxisValue(ltAxis) > 0.5f) axisButtons |= 1L << 8;
        if (event.getAxisValue(rtAxis) > 0.5f) axisButtons |= 1L << 9;
        publishPad();
        return true;
    }

    /**
     * On-screen pad drawn over the SurfaceView. Emits the same button bits as buttonBit().
     * The function menu controls pad visibility and opens the layout editor.
     * Layout and visibility choices are saved in files/touch-pad.cfg.
     */
    private static final class TouchPad extends View {
        private static final int T_BTN = 0, T_STICK = 1, T_DPAD = 2;
        private static final class Ctl {
            final String name; final int type; final int bit; final float hw, hh;   // half extents at scale 1, in u units
            float fx, fy, scale = 1f; boolean visible = true;                        // centre as fraction of the view, size factor
            Ctl(String n, int t, int b, float hw, float hh) { name = n; type = t; bit = b; this.hw = hw; this.hh = hh; }
        }
        private final GameActivity owner;
        boolean shown;
        private boolean editing, menuOpen;
        private float opacity = 1f;
        private int selected = -1, dragMode, menuSelected;   // dragMode: 1 opacity, 2 size, 3 move
        private float dragDx, dragDy;
        private final RectF panel = new RectF(), opTrack = new RectF(), scTrack = new RectF();
        private final RectF menuBtn = new RectF();
        private final RectF btnReset = new RectF(), btnDone = new RectF(), btnVisibility = new RectF(), btnSelectedVisibility = new RectF();
        private final RectF menuPanel = new RectF();
        private final RectF[] menuItems = new RectF[12];
        private int lsId = -1, rsId = -1, menuId = -1;
        private int r3Id = -1, l3Id = -1;
        private float u, vw, vh, lsKx, lsKy, rsKx, rsKy;
        private final Ctl[] ctls = new Ctl[15];
        private long pressed;
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

        TouchPad(GameActivity owner) {
            super(owner);
            this.owner = owner;
            line.setStyle(Paint.Style.STROKE); line.setStrokeWidth(3f);
            fill.setStyle(Paint.Style.FILL);
            text.setTextAlign(Paint.Align.CENTER);
            ctls[0] = new Ctl("A", T_BTN, 0, 0.60f, 0.60f);
            ctls[1] = new Ctl("B", T_BTN, 1, 0.60f, 0.60f);
            ctls[2] = new Ctl("X", T_BTN, 2, 0.60f, 0.60f);
            ctls[3] = new Ctl("Y", T_BTN, 3, 0.60f, 0.60f);
            ctls[4] = new Ctl("L1", T_BTN, 6, 1.6f, 0.6f);
            ctls[5] = new Ctl("L2", T_BTN, 8, 1.6f, 0.6f);
            ctls[6] = new Ctl("R1", T_BTN, 7, 1.6f, 0.6f);
            ctls[7] = new Ctl("R2", T_BTN, 9, 1.6f, 0.6f);
            ctls[8] = new Ctl("-", T_BTN, 11, 1.1f, 0.55f);
            ctls[9] = new Ctl("+", T_BTN, 10, 1.1f, 0.55f);
            ctls[10] = new Ctl("DPAD", T_DPAD, -1, 1.6f, 1.6f);
            ctls[11] = new Ctl("LS", T_STICK, -1, 1.9f, 1.9f);
            ctls[12] = new Ctl("RS", T_STICK, -1, 1.5f, 1.5f);
            ctls[13] = new Ctl("R3", T_BTN, 5, 0.8f, 0.55f);
            ctls[14] = new Ctl("L3", T_BTN, 4, 0.8f, 0.55f);
            for (int i = 0; i < menuItems.length; i++) menuItems[i] = new RectF();
            setFocusable(false);
        }

        void setShown(boolean s) {
            shown = s;
            if (!s) { editing = false; clearInput(); }
            invalidate();
        }

        private void clearInput() {
            lsId = rsId = r3Id = l3Id = -1; pressed = 0; dragMode = 0;
            boolean hadInput = owner.touchButtons != 0 || owner.touchLx != 0 ||
                    owner.touchLy != 0 || owner.touchRx != 0 || owner.touchRy != 0;
            owner.touchButtons = 0; owner.touchLx = owner.touchLy = owner.touchRx = owner.touchRy = 0;
            if (hadInput) owner.publishPad();
        }

        private float cxOf(Ctl c) { return c.fx * vw; }
        private float cyOf(Ctl c) { return c.fy * vh; }
        private float hwOf(Ctl c) { return c.hw * u * c.scale; }
        private float hhOf(Ctl c) { return c.hh * u * c.scale; }
        private void place(int i, float px, float py, float sc) { ctls[i].fx = px / vw; ctls[i].fy = py / vh; ctls[i].scale = sc; }

        private void defaults() {
            float w = vw, h = vh;
            float density = getResources().getDisplayMetrics().density;
            float minDp = density > 0f ? Math.min(w, h) / density : 600f;
            // Scale controls up on phones (smaller physical dp) while keeping the compact tablet layout.
            float boost = Math.max(1.0f, Math.min(1.30f, 1.0f + (560f - minDp) / 600f));
            float t = (boost - 1.0f) / 0.30f; // 0 on tablets, ~1 on phones

            float fx = w - (3.40f + 0.30f * t) * u, fy = h - (3.00f + 0.25f * t) * u;
            float d = (1.22f + 0.24f * t) * u;
            float abxyScale = 0.92f * (1.0f + 0.24f * t);
            place(0, fx, fy + d, abxyScale); place(1, fx + d, fy, abxyScale);
            place(2, fx - d, fy, abxyScale); place(3, fx, fy - d, abxyScale);

            float shoulderX = (1.25f + 0.32f * t) * u;
            float r1Y = h * (0.480f - 0.045f * t), r2Y = h * (0.415f - 0.070f * t);
            float shoulderScale = 0.55f * (1.0f + 0.32f * t);
            place(4, shoulderX, r1Y, shoulderScale); place(5, shoulderX, r2Y, shoulderScale);
            place(6, w - shoulderX, r1Y, shoulderScale); place(7, w - shoulderX, r2Y, shoulderScale);

            float sysScale = 0.55f * (1.0f + 0.30f * t);
            float sysX = (0.85f + 0.22f * t) * u, sysY = h - (0.55f + 0.08f * t) * u;
            place(8, w / 2f - sysX, sysY, sysScale); place(9, w / 2f + sysX, sysY, sysScale);

            // Aligned compact layout: keep shoulders clear of top HUD and both sticks aligned with L3/R3.
            place(10, (1.95f + 0.22f * t) * u, h * (0.635f - 0.040f * t), 0.85f * (1.0f + 0.22f * t));
            float lsY = h - (2.55f + 0.30f * t) * u;
            place(11, (3.10f + 0.45f * t) * u, lsY, 0.68f * (1.0f + 0.22f * t));
            place(12, w - (1.85f + 0.35f * t) * u, h * (0.595f - 0.085f * t), 0.75f * (1.0f + 0.22f * t));
            place(13, w - (4.10f + 0.45f * t) * u, r1Y, 0.72f * (1.0f + 0.25f * t));
            place(14, (5.45f + 0.85f * t) * u, lsY, 0.72f * (1.0f + 0.25f * t));
            for (Ctl c : ctls) c.visible = true;
            opacity = 1f;
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            vw = w; vh = h; u = Math.min(w, h) / 15f;
            defaults();
            loadConfig();
            // The menu remains reachable even when the virtual pad is hidden.
            menuBtn.set(w / 2f - 0.7f * u, 0.05f * u, w / 2f + 0.7f * u, 0.6f * u);
            float pw = Math.min(0.46f * w, 18f * u), ph = 8.2f * u;
            panel.set(w / 2f - pw / 2f, h / 2f - ph / 2f, w / 2f + pw / 2f, h / 2f + ph / 2f);
            opTrack.set(panel.left + 4.2f * u, panel.top + 2.6f * u - 0.15f * u, panel.right - 1.0f * u, panel.top + 2.6f * u + 0.15f * u);
            scTrack.set(opTrack.left, panel.top + 4.3f * u - 0.15f * u, opTrack.right, panel.top + 4.3f * u + 0.15f * u);
            float left = panel.left + 0.7f * u, right = panel.right - 0.7f * u;
            float gap = 0.4f * u, mid = panel.centerX();
            float top = panel.top + 5.15f * u, bh = 0.8f * u;
            btnSelectedVisibility.set(left, top, mid - gap / 2f, top + bh);
            btnVisibility.set(mid + gap / 2f, top, right, top + bh);
            top += 1.05f * u;
            btnReset.set(left, top, mid - gap / 2f, top + bh);
            btnDone.set(mid + gap / 2f, top, right, top + bh);
            float mw = Math.min(0.76f * w, 18f * u), mh = Math.min(10.5f * u, 0.80f * h);
            menuPanel.set(w / 2f - mw / 2f, h / 2f - mh / 2f, w / 2f + mw / 2f, h / 2f + mh / 2f);
            // Drawing and hit testing share the same two-column rectangles.
            int rows = (menuItems.length + 1) / 2;
            float spacing = (mh - 1.6f * u) / rows;
            float iw = (mw - 2.0f * u) / 2f;
            float ih = spacing - 0.3f * u;
            for (int i = 0; i < menuItems.length; i++) {
                float ix = menuPanel.left + 0.7f * u + (i % 2) * (iw + 0.6f * u);
                float iy = menuPanel.top + 0.6f * u + (i / 2) * spacing;
                menuItems[i].set(ix, iy, ix + iw, iy + ih);
            }
        }

        // ---------------- persistence ----------------
        private File cfgFile() { File d = owner.getExternalFilesDir(null); return d == null ? null : new File(d, "touch-pad.cfg"); }

        private void saveConfig() {
            try {
                File f = cfgFile(); if (f == null) return;
                StringBuilder sb = new StringBuilder("opacity ").append(opacity).append('\n');
                for (Ctl c : ctls) sb.append(c.name).append(' ').append(c.fx).append(' ').append(c.fy).append(' ').append(c.scale).append(' ').append(c.visible ? 1 : 0).append('\n');
                java.io.FileOutputStream o = new java.io.FileOutputStream(f); o.write(sb.toString().getBytes("UTF-8")); o.close();
            } catch (Exception e) { Log.w(TAG, "touch_pad cfg save failed: " + e.getMessage()); }
        }

        private void loadConfig() {
            try {
                File f = cfgFile(); if (f == null || !f.exists()) return;
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
                String ln;
                while ((ln = r.readLine()) != null) {
                    String[] t = ln.trim().split("\\s+");
                    if (t.length == 2 && t[0].equals("opacity")) { opacity = Math.max(0.15f, Math.min(1f, Float.parseFloat(t[1]))); continue; }
                    if (t.length != 4 && t.length != 5) continue;
                    for (Ctl c : ctls) if (c.name.equals(t[0])) {
                        c.fx = Math.max(0f, Math.min(1f, Float.parseFloat(t[1])));
                        c.fy = Math.max(0f, Math.min(1f, Float.parseFloat(t[2])));
                        c.scale = Math.max(0.5f, Math.min(2f, Float.parseFloat(t[3])));
                        if (t.length == 5) c.visible = !t[4].equals("0");
                    }
                }
                r.close();
            } catch (Exception e) { Log.w(TAG, "touch_pad cfg load failed: " + e.getMessage()); }
        }

        private void resetDefaults() {
            defaults();
            File f = cfgFile(); if (f != null) f.delete();
            selected = -1; invalidate();
        }

        // ---------------- menu mode ----------------
        /** Opens the function menu from its own button or the controller shortcut. */
        private void openMenu() {
            clearInput();
            menuOpen = true;
            menuSelected = 0;
            Log.i(TAG, "game_input touch_pad menu=on");
            invalidate();
        }

        private void closeMenu() {
            menuOpen = false;
            Log.i(TAG, "game_input touch_pad menu=off");
            invalidate();
        }

        // ---------------- edit mode ----------------
        /** Enters the layout editor from the function menu. */
        void enterEdit() {
            shown = true; editing = true; selected = -1; dragMode = 0;
            menuOpen = false;
            clearInput();
            Log.i(TAG, "game_input touch_pad edit=on");
            invalidate();
        }

        private void exitEdit() {
            editing = false; dragMode = 0; selected = -1;
            saveConfig();
            Log.i(TAG, "game_input touch_pad edit=off opacity=" + opacity);
            invalidate();
        }

        private void editVisibility() {
            String[] names = new String[ctls.length];
            boolean[] chosen = new boolean[ctls.length];
            for (int i = 0; i < ctls.length; i++) {
                names[i] = ctls[i].name;
                chosen[i] = ctls[i].visible;
            }
            CheatMenu.showDialog(new android.app.AlertDialog.Builder(owner)
                    .setTitle("显示的虚拟按键")
                    .setMultiChoiceItems(names, chosen, (dialog, which, checked) -> chosen[which] = checked)
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确定", (dialog, which) -> {
                        clearInput();
                        for (int i = 0; i < ctls.length; i++) ctls[i].visible = chosen[i];
                        saveConfig();
                        invalidate();
                    }));
        }

        /**
         * Touch handling while the function menu is open.
         *
         * The three entries are save export, the cheat editor and the layout
         * editor. A tap outside the panel closes the menu.
         */
        private boolean onMenuTouch(MotionEvent e) {
            int act = e.getActionMasked();
            if (act != MotionEvent.ACTION_DOWN) return true;
            float x = e.getX(), y = e.getY();
            if (!menuPanel.contains(x, y)) { closeMenu(); return true; }
            for (int i = 0; i < menuItems.length; i++) {
                if (!menuItems[i].contains(x, y)) continue;
                activateMenuItem(i);
                return true;
            }
            return true;
        }

        void moveMenuSelection(int dx, int dy) {
            int count = menuItems.length;
            if (count <= 0) return;
            if (menuSelected < 0 || menuSelected >= count) menuSelected = 0;
            int cols = 2;
            int rows = (count + cols - 1) / cols;
            int row = menuSelected / cols;
            int col = menuSelected % cols;
            if (dx != 0) {
                int step = dx > 0 ? 1 : -1;
                col = (col + step + cols) % cols;
                if (row * cols + col >= count) col = count - 1 - row * cols;
            }
            if (dy != 0) {
                int step = dy > 0 ? 1 : -1;
                do {
                    row = (row + step + rows) % rows;
                } while (row * cols + col >= count);
            }
            menuSelected = row * cols + col;
            invalidate();
        }

        private void activateMenuItem(int i) {
            menuSelected = i;
            menuOpen = false;
            // The menu is raised from inside the editor, so leave the
            // editor before the action runs and keep the pad usable.
            if (editing) exitEdit();
            invalidate();
            if (i == 0) owner.exportSaves();
            else if (i == 1) owner.openCheatDialog();
            else if (i == 2) owner.restoreSave();
            else if (i == 3) owner.quickSave();
            else if (i == 4) owner.quickLoad();
            else if (i == 5) enterEdit();
            else if (i == 6) owner.userToggleTouchPad();
            else if (i == 7) owner.startActivity(new Intent(owner, ReportActivity.class));
            else if (i == 8) owner.toggleFpsOverlay();
            else if (i == 9) owner.rotateScreen();
            else if (i == 10) owner.openDisplaySettings();
            else editVisibility();
        }

        void activateSelectedMenuItem() {
            int i = menuSelected >= 0 && menuSelected < menuItems.length ? menuSelected : 0;
            activateMenuItem(i);
        }

        private boolean hit(Ctl c, float x, float y) {
            float cx = cxOf(c), cy = cyOf(c);
            if (c.type == T_BTN) return Math.abs(x - cx) <= hwOf(c) && Math.abs(y - cy) <= hhOf(c);
            return Math.hypot(x - cx, y - cy) <= hwOf(c);
        }

        private float track(RectF t, float x) { return Math.max(0f, Math.min(1f, (x - t.left) / t.width())); }

        private boolean onEditTouch(MotionEvent e) {
            int act = e.getActionMasked(); float x = e.getX(), y = e.getY();
            if (act == MotionEvent.ACTION_DOWN) {
                if (panel.contains(x, y)) {
                    if (btnDone.contains(x, y)) { exitEdit(); return true; }
                    if (btnReset.contains(x, y)) { resetDefaults(); return true; }
                    if (btnSelectedVisibility.contains(x, y) && selected >= 0) { ctls[selected].visible = !ctls[selected].visible; invalidate(); return true; }
                    if (btnVisibility.contains(x, y)) { editVisibility(); return true; }
                    RectF o = new RectF(opTrack); o.inset(-0.4f * u, -0.6f * u);
                    RectF sc = new RectF(scTrack); sc.inset(-0.4f * u, -0.6f * u);
                    if (o.contains(x, y)) { dragMode = 1; opacity = 0.15f + 0.85f * track(opTrack, x); invalidate(); return true; }
                    if (sc.contains(x, y) && selected >= 0) { dragMode = 2; ctls[selected].scale = 0.5f + 1.5f * track(scTrack, x); invalidate(); return true; }
                    return true;
                }
                for (int i = ctls.length - 1; i >= 0; i--) if (hit(ctls[i], x, y)) {
                    selected = i; dragMode = 3; dragDx = x - cxOf(ctls[i]); dragDy = y - cyOf(ctls[i]); invalidate(); return true;
                }
                selected = -1; invalidate(); return true;
            }
            if (act == MotionEvent.ACTION_MOVE) {
                if (dragMode == 1) opacity = 0.15f + 0.85f * track(opTrack, x);
                else if (dragMode == 2 && selected >= 0) ctls[selected].scale = 0.5f + 1.5f * track(scTrack, x);
                else if (dragMode == 3 && selected >= 0) {
                    Ctl c = ctls[selected];
                    c.fx = Math.max(0f, Math.min(1f, (x - dragDx) / vw)); c.fy = Math.max(0f, Math.min(1f, (y - dragDy) / vh));
                }
                invalidate(); return true;
            }
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) dragMode = 0;
            return true;
        }

        // ---------------- touch ----------------
        @Override public boolean onTouchEvent(MotionEvent e) {
            int act = e.getActionMasked(), idx = e.getActionIndex();
            // The function menu swallows every touch while it is open, so a
            // tap outside it closes the menu instead of reaching the game.
            if (menuOpen) return onMenuTouch(e);
            if ((act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_POINTER_DOWN)
                    && menuId < 0 && menuBtn.contains(e.getX(idx), e.getY(idx))) {
                menuId = e.getPointerId(idx);
                invalidate();
                return true;
            }
            if ((act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_POINTER_UP || act == MotionEvent.ACTION_CANCEL)
                    && menuId >= 0 && e.getPointerId(idx) == menuId) {
                menuId = -1;
                if (act != MotionEvent.ACTION_CANCEL) openMenu();
                invalidate();
                return true;
            }
            if (!shown) return false;
            if (editing) return onEditTouch(e);
            if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_POINTER_DOWN) {
                int pid = e.getPointerId(idx); float x = e.getX(idx), y = e.getY(idx);
                Ctl ls = ctls[11], rs = ctls[12];
                if (r3Id < 0 && ctls[13].visible && hit(ctls[13], x, y)) r3Id = pid;
                else if (l3Id < 0 && ctls[14].visible && hit(ctls[14], x, y)) l3Id = pid;
                else if (lsId < 0 && ls.visible && Math.hypot(x - cxOf(ls), y - cyOf(ls)) < hwOf(ls) * 1.6f) lsId = pid;
                else if (rsId < 0 && rs.visible && Math.hypot(x - cxOf(rs), y - cyOf(rs)) < hwOf(rs) * 1.6f) rsId = pid;
            }
            boolean up = act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_POINTER_UP, cancel = act == MotionEvent.ACTION_CANCEL;
            if (up) { int pid = e.getPointerId(idx); if (pid == lsId) lsId = -1; if (pid == rsId) rsId = -1; if (pid == r3Id) r3Id = -1; if (pid == l3Id) l3Id = -1; }
            long buttons = 0; int lx = 0, ly = 0, rx = 0, ry = 0;
            Ctl ls = ctls[11], rs = ctls[12], dp = ctls[10];
            lsKx = cxOf(ls); lsKy = cyOf(ls); rsKx = cxOf(rs); rsKy = cyOf(rs);
            if (cancel) { lsId = rsId = r3Id = l3Id = -1; }
            else {
                for (int i = 0; i < e.getPointerCount(); i++) {
                    if (up && i == idx) continue;
                    int pid = e.getPointerId(i); float x = e.getX(i), y = e.getY(i);
                    if (pid == r3Id) {
                        buttons |= 1L << ctls[13].bit;
                    } else if (pid == l3Id) {
                        buttons |= 1L << ctls[14].bit;
                    } else if (pid == lsId) {
                        float r = hwOf(ls), nx = (x - cxOf(ls)) / r, ny = (y - cyOf(ls)) / r, len = (float) Math.hypot(nx, ny);
                        if (len > 1f) { nx /= len; ny /= len; len = 1f; }
                        if (len > 0.15f) { lx = Math.round(nx * 32767f); ly = Math.round(-ny * 32767f); }
                        lsKx = cxOf(ls) + nx * r; lsKy = cyOf(ls) + ny * r;
                    } else if (pid == rsId) {
                        float r = hwOf(rs), nx = (x - cxOf(rs)) / r, ny = (y - cyOf(rs)) / r, len = (float) Math.hypot(nx, ny);
                        if (len > 1f) { nx /= len; ny /= len; len = 1f; }
                        if (len > 0.15f) { rx = Math.round(nx * 32767f); ry = Math.round(-ny * 32767f); }
                        rsKx = cxOf(rs) + nx * r; rsKy = cyOf(rs) + ny * r;
                    } else {
                        for (int k = 0; k < 10; k++) if (ctls[k].visible && hit(ctls[k], x, y)) buttons |= 1L << ctls[k].bit;
                        float dx = x - cxOf(dp), dy = y - cyOf(dp), dist = (float) Math.hypot(dx, dy), R = hwOf(dp);
                        if (dp.visible && dist < R * 1.1f && dist > R * 0.18f) {
                            if (Math.abs(dx) > Math.abs(dy)) buttons |= dx < 0 ? 1L << 12 : 1L << 14;
                            else buttons |= dy < 0 ? 1L << 13 : 1L << 15;
                        }
                    }
                }
            }
            pressed = buttons;
            if (buttons != owner.touchButtons || lx != owner.touchLx || ly != owner.touchLy || rx != owner.touchRx || ry != owner.touchRy) {
                owner.touchButtons = buttons; owner.touchLx = lx; owner.touchLy = ly; owner.touchRx = rx; owner.touchRy = ry;
                owner.publishPad();
                Log.i(TAG, "game_input touch buttons=0x" + Long.toHexString(buttons) + " L=" + lx + "," + ly + " R=" + rx + "," + ry);
            }
            invalidate();
            return true;
        }

        // ---------------- drawing ----------------
        private int col(int alpha) { return (Math.max(0, Math.min(255, Math.round(alpha * opacity))) << 24) | 0xFFFFFF; }

        @Override protected void onDraw(Canvas c) {
            line.setColor(0x50FFFFFF); text.setColor(0x80FFFFFF); text.setTextSize(0.4f * u);
            // Function menu button, always visible so the menu is reachable
            // even while the pad itself is hidden.
            fill.setColor(menuOpen ? 0x50FFFFFF : 0x20FFFFFF);
            c.drawRoundRect(menuBtn, menuBtn.height() / 3f, menuBtn.height() / 3f, fill);
            c.drawRoundRect(menuBtn, menuBtn.height() / 3f, menuBtn.height() / 3f, line);
            c.drawText("≡", menuBtn.centerX(), menuBtn.centerY() + text.getTextSize() / 3f, text);
            if (shown) {
                text.setTextSize(0.65f * u);
                for (int i = 0; i < ctls.length; i++) if (editing || ctls[i].visible) drawCtl(c, i);
                if (editing) drawPanel(c);
            }
            if (owner.fpsVisible) {
                text.setTextSize(0.26f * u);
                float width = text.measureText(owner.fpsLabel) + 0.24f * u;
                fill.setColor(0xB0000000);
                c.drawRoundRect(0.18f * u, 0.18f * u, 0.18f * u + width, 0.70f * u, 0.08f * u, 0.08f * u, fill);
                text.setColor(0xFFFFFFFF);
                text.setTextAlign(Paint.Align.LEFT);
                c.drawText(owner.fpsLabel, 0.30f * u, 0.53f * u, text);
                text.setTextAlign(Paint.Align.CENTER);
            }
            if (menuOpen) drawMenu(c);
        }

        private void drawCtl(Canvas c, int i) {
            Ctl k = ctls[i]; float cx = cxOf(k), cy = cyOf(k), hw = hwOf(k), hh = hhOf(k);
            if (editing && !k.visible) c.saveLayerAlpha(cx - hw - 8, cy - hh - 8, cx + hw + 8, cy + hh + 8, 75);
            line.setColor(col(0xB0)); text.setColor(col(0xD0)); text.setTextSize(0.65f * u * Math.min(1.4f, k.scale));
            if (k.type == T_BTN) {
                boolean on = (pressed & (1L << k.bit)) != 0;
                RectF r = new RectF(cx - hw, cy - hh, cx + hw, cy + hh);
                fill.setColor(col(on ? 0x70 : 0x28));
                c.drawRoundRect(r, hh / 1.5f, hh / 1.5f, fill); c.drawRoundRect(r, hh / 1.5f, hh / 1.5f, line);
                c.drawText(k.name, cx, cy + text.getTextSize() / 3f, text);
            } else if (k.type == T_STICK) {
                fill.setColor(col(0x20)); c.drawCircle(cx, cy, hw, fill); c.drawCircle(cx, cy, hw, line);
                float kx = i == 11 ? lsKx : rsKx, ky = i == 11 ? lsKy : rsKy;
                if (editing || (i == 11 ? lsId : rsId) < 0) { kx = cx; ky = cy; }
                fill.setColor(col(0x80)); c.drawCircle(kx, ky, hw * 0.4f, fill);
            } else {
                String[] arrow = {"<", "^", ">", "v"}; float[][] off = {{-1, 0}, {0, -1}, {1, 0}, {0, 1}};
                for (int a = 0; a < 4; a++) {
                    boolean on = (pressed & (1L << (12 + a))) != 0;
                    float ax = cx + off[a][0] * hw * 0.6f, ay = cy + off[a][1] * hw * 0.6f, hs = hw * 0.3f;
                    RectF r = new RectF(ax - hs, ay - hs, ax + hs, ay + hs);
                    fill.setColor(col(on ? 0x70 : 0x28));
                    c.drawRoundRect(r, hs / 2f, hs / 2f, fill); c.drawRoundRect(r, hs / 2f, hs / 2f, line);
                    c.drawText(arrow[a], r.centerX(), r.centerY() + text.getTextSize() / 3f, text);
                }
            }
            if (editing && i == selected) {
                Paint.Style st = line.getStyle(); float sw = line.getStrokeWidth();
                line.setColor(0xFFFFD040); line.setStrokeWidth(5f);
                if (k.type == T_BTN) c.drawRect(cx - hw - 6, cy - hh - 6, cx + hw + 6, cy + hh + 6, line);
                else c.drawCircle(cx, cy, hw + 6, line);
                line.setStrokeWidth(sw); line.setStyle(st);
            }
            if (editing && !k.visible) c.restore();
        }

        /** The function menu: save export, cheat editor, layout editor. */
        private void drawMenu(Canvas c) {
            fill.setColor(0xE0101418); c.drawRoundRect(menuPanel, u * 0.5f, u * 0.5f, fill);
            line.setColor(0xA0FFFFFF); c.drawRoundRect(menuPanel, u * 0.5f, u * 0.5f, line);
            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(0xFFFFFFFF); text.setTextSize(0.52f * u);
            String[] labels = {
                    "导出存档",        // export save
                    "金手指",          // cheat
                    "还原存档",        // restore save
                    "备份存档",        // quick save
                    "恢复备份",        // quick load
                    "编辑按键布局",    // layout editor
                    shown ? "隐藏虚拟按键" : "显示虚拟按键",
                    "导出诊断报告",
                    owner.fpsVisible ? "关闭帧率显示" : "开启帧率显示",
                    "旋转屏幕180°",
                    "画质与帧率",
                    "按键显示设置"
            };
            float baseStroke = line.getStrokeWidth();
            for (int i = 0; i < menuItems.length; i++) {
                RectF r = menuItems[i];
                boolean focused = i == menuSelected;
                fill.setColor(focused ? 0x803B82F6 : 0x40FFFFFF); c.drawRoundRect(r, u * 0.3f, u * 0.3f, fill);
                line.setColor(focused ? 0xFFFFD040 : 0xA0FFFFFF);
                if (focused) line.setStrokeWidth(Math.max(baseStroke, 0.08f * u));
                c.drawRoundRect(r, u * 0.3f, u * 0.3f, line);
                if (focused) line.setStrokeWidth(baseStroke);
                text.setColor(0xFFFFFFFF); text.setTextSize(0.48f * u);
                c.drawText(labels[i], r.centerX(), r.centerY() + 0.16f * u, text);
            }
            text.setTextSize(0.36f * u); text.setColor(0xB0FFFFFF);
            c.drawText("方向键+A 选择 · B/+−或空白处取消", menuPanel.centerX(), menuPanel.bottom - 0.5f * u, text);
        }

        private void drawPanel(Canvas c) {
            fill.setColor(0xD8101418); c.drawRoundRect(panel, u * 0.5f, u * 0.5f, fill);
            line.setColor(0xA0FFFFFF); c.drawRoundRect(panel, u * 0.5f, u * 0.5f, line);
            text.setColor(0xFFFFFFFF); text.setTextSize(0.5f * u);
            c.drawText("拖动按键移动位置，点选后调大小", panel.centerX(), panel.top + 1.0f * u, text);
            text.setTextSize(0.38f * u); text.setColor(0x90FFFFFF);
            c.drawText("点选按键后可隐藏，列表可恢复", panel.centerX(), panel.top + 1.75f * u, text);
            text.setTextSize(0.5f * u); text.setColor(0xFFFFFFFF);
            Paint.Align al = text.getTextAlign(); text.setTextAlign(Paint.Align.LEFT);
            c.drawText("\u900f\u660e\u5ea6", panel.left + 1.0f * u, opTrack.centerY() + 0.18f * u, text);
            c.drawText(selected >= 0 ? "\u5927\u5c0f " + ctls[selected].name : "\u5927\u5c0f", panel.left + 1.0f * u, scTrack.centerY() + 0.18f * u, text);
            text.setTextAlign(al);
            drawSlider(c, opTrack, (opacity - 0.15f) / 0.85f, true);
            drawSlider(c, scTrack, selected >= 0 ? (ctls[selected].scale - 0.5f) / 1.5f : 0f, selected >= 0);
            RectF[] actions = {btnSelectedVisibility, btnVisibility, btnReset, btnDone};
            String[] labels = {selected < 0 ? "先点选按键" : (ctls[selected].visible ? "隐藏 " : "显示 ") + ctls[selected].name,
                    "按键显示设置", "恢复默认", "完成"};
            for (int i = 0; i < actions.length; i++) {
                RectF r = actions[i]; boolean enabled = i != 0 || selected >= 0;
                fill.setColor(enabled ? 0x40FFFFFF : 0x20FFFFFF); c.drawRoundRect(r, u * 0.25f, u * 0.25f, fill);
                line.setColor(enabled ? 0xA0FFFFFF : 0x50FFFFFF); c.drawRoundRect(r, u * 0.25f, u * 0.25f, line);
                text.setColor(enabled ? 0xFFFFFFFF : 0x70FFFFFF); text.setTextSize(0.40f * u);
                c.drawText(labels[i], r.centerX(), r.centerY() + 0.14f * u, text);
            }
        }

        private void drawSlider(Canvas c, RectF t, float v, boolean enabled) {
            v = Math.max(0f, Math.min(1f, v));
            fill.setColor(enabled ? 0x60FFFFFF : 0x20FFFFFF); c.drawRoundRect(t, t.height() / 2f, t.height() / 2f, fill);
            fill.setColor(enabled ? 0xFFFFD040 : 0x40FFFFFF);
            c.drawCircle(t.left + t.width() * v, t.centerY(), 0.45f * u, fill);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        Log.i(TAG, "lifecycle onResume");
        resumed = true;
        startFpsMonitor();
        discoverPad();
        if (!guestStarted && dataInstaller != null) dataInstaller.rescanDirectory();
        if (!guestStarted) recheckGame();
        GameWindowNative.setFocusState(hasWindowFocus() ? 1 : 2);
    }

    // ---- Thermal frame rate fallback: removed 2026-11-28 ------------------------------
    // Dropping the target to 40 fps on a 60 Hz panel produces 3:2 pulldown judder, which reads
    // as stutter/flicker on screen even though the engine renders identical frames (verified:
    // 9 consecutive captures, screen-brightness range 0.23, zero drops). A lower target is not
    // smoother here, it is uneven. The frame target stays whatever the user picked.

    @Override protected void onPause() {
        Log.i(TAG, "lifecycle onPause");
        resumed = false;
        guestWatchHandler.removeCallbacks(fpsUpdate);
        guestWatchHandler.removeCallbacks(padShortcutDispatch);
        padShortcut.reset();
        clearPhysicalInputs();
        if (currentActivity.get() == this) {
            if (touchPad != null) touchPad.clearInput();
            publishPad();
            GameWindowNative.setFocusState(3);
        }
        super.onPause();
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        restoreScreenOrientation();
        fpsVisible = getPreferences(MODE_PRIVATE).getBoolean("show_fps", false);
        try (java.io.InputStream key = getAssets().open("ffrs_save_key.bin")) {
            Log.i(TAG, "cheat packaged asset ready=" + SaveCheater.initializeKey(key));
        } catch (java.io.IOException e) {
            Log.e(TAG, "cheat packaged asset could not be read", e);
        }
        currentActivity = new WeakReference<GameActivity>(this);
        int startState = GUEST_START.get();
        guestStarted = startState == GuestStartState.STARTING || startState == GuestStartState.STARTED;
        guestStartFailed = startState == GuestStartState.FAILED;
        dataInstaller = DataBundleInstaller.get(this);
        dataInstaller.attach(this);
        audioManager = (AudioManager)getSystemService(AUDIO_SERVICE);
        if (audioManager != null) audioManager.registerAudioDeviceCallback(audioCallback, new Handler(Looper.getMainLooper()));
        selectedDeviceProfile = deviceProfile();
        File policyDir = getExternalFilesDir(null);
        if (policyDir != null && (guestStarted ? runningRenderHeight : selectedRenderHeight()) == 0) {
            try (java.io.FileInputStream marker =
                         new java.io.FileInputStream(new File(policyDir, "gfx-render-policy"))) {
                target30RenderPolicy = marker.read() == '1';
            } catch (java.io.IOException ignored) { }
        }
        ensureDefaultMarkers();
        if (!guestStarted) GameWindowNative.setDisplaySettings(selectedFrameRate(), selectedRenderHeight());
        configureWindow();
        surface_view = new SurfaceView(this);
        if (target30RenderPolicy) {
            surface_view.addOnLayoutChangeListener((view, left, top, right, bottom,
                    oldLeft, oldTop, oldRight, oldBottom) -> {
                int[] size = DeviceProfile.target30SurfaceSize(right - left, bottom - top);
                if (size != null) {
                    surface_view.getHolder().setFixedSize(size[0], size[1]);
                    Log.i(TAG, "target30_output surface=" + size[0] + "x" + size[1]
                            + " game_area=1920x1080 borders=preserve_aspect");
                }
            });
        }
        /* The surface format decides whether the compositor reads an alpha
         * channel out of the frame the Vulkan presenter copies into it. The
         * game's final frame carries alpha zero over the whole 3D world and
         * uses alpha only for the HUD pass, so a surface with a real alpha
         * channel makes the compositor blend the world away and only the
         * mini-map survives.
         *
         * The tablet profile asks for an opaque surface: PixelFormat.OPAQUE
         * lets the platform pick a format with no alpha bits, and
         * RGBX_8888 is the explicit opaque-colour variant of RGBA_8888.
         * The community port of this game (d2r-mobile, revision
         * f1e4b081af8ea65d95f0bf490a568cb657c3917e, MIT) does not call
         * setFormat at all and lets the surface keep its default opaque
         * format, and it creates the swapchain with
         * VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR.
         *
         * The handheld keeps RGBA_8888, the format it has always used. */
        // Opaque on every profile. The game's final frame carries alpha zero over the whole 3D world (the HUD pass is
        // the only one that writes alpha), and the RG477M's driver reports only VK_COMPOSITE_ALPHA_INHERIT, so the
        // swapchain cannot state "ignore alpha": the compositor takes the alpha mode from this Surface. RGBA_8888 left
        // the world invisible whenever the window was composited with alpha (entering a small/freeform window and
        // coming back, or returning from another app) while the game kept presenting. RGBX_8888 is the opaque variant
        // of the same layout; files/gfx-surface-rgba restores the old format for an A/B.
        boolean opaqueSurface = true;
        try (java.io.FileInputStream marker = new java.io.FileInputStream(
                new java.io.File(getExternalFilesDir(null), "gfx-surface-rgba"))) {
            opaqueSurface = marker.read() != '1';
        } catch (java.io.IOException ignored) {
        }
        if (opaqueSurface || (selectedDeviceProfile != null && selectedDeviceProfile.usesDockedRendering())) {
            surface_view.getHolder().setFormat(PixelFormat.RGBX_8888);
        } else {
            surface_view.getHolder().setFormat(PixelFormat.RGBA_8888);
        }
        FrameLayout root = new FrameLayout(this);
        rootLayout = root;
        root.addView(surface_view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        touchPad = new TouchPad(this);
        root.addView(touchPad, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        buildSetupView();
        setContentView(root);
        applyScreenOrientation();
        refreshSetup();
        inputManager = (InputManager)getSystemService(Context.INPUT_SERVICE);
        if (inputManager != null) inputManager.registerInputDeviceListener(deviceListener, new Handler(Looper.getMainLooper()));
        surface_view.getHolder().addCallback(this);
        if (startState == GuestStartState.STARTED) startGuestWatch();
    }

    /**
     * Returns the directory the guest writes its saves into.
     *
     * An explicit save root wins. Otherwise the native side derives one from
     * the directory that holds the guest log, exactly like
     * guest_boot_jni.cpp does, so the export looks in the same place.
     */
    private File resolveLiveSaveRoot(String saveRoot, File files) {
        if (saveRoot != null && !saveRoot.isEmpty()) {
            File explicitRoot = new File(saveRoot);
            if (explicitRoot.isDirectory()) return explicitRoot;
        }
        if (files == null) return null;
        File derived = new File(files, "codex-local-save");
        return derived.isDirectory() ? derived : null;
    }

    /**
     * Opens the cheat editor.
     *
     * The editor rewrites the live save slot in place: it decrypts the
     * SVHD container, patches the unit roster and the guest/party caps and
     * writes the file back. The guest keeps running; it reads the edited
     * values the next time the roster is loaded. The running session cannot
     * be changed safely yet: the roster the game holds is a runtime structure
     * in the guest memory, not the tagged save body, and that layout is not
     * mapped (see the guest memory scan).
     */
    void openCheatDialog() {
        String directory = resolveGameDir();
        CheatMenu.show(this, directory == null ? null : new File(directory, "main.nso"),
                this::openSaveCheatDialog,
                SaveCheater.readSnapshot() != null || SaveCheater.available());
    }

    private void openSaveCheatDialog() {
        final boolean offline = SaveCheater.available();
        final SaveCheater.ReadSnapshot snapshot = offline ? null : SaveCheater.readSnapshot();
        if (!offline && snapshot == null) {
            showFlowMessage("金手指", "请先读取存档再打开数值修改。");
            return;
        }
        final File slot = offline ? primarySaveSlot() : null;
        if (offline && slot == null) {
            showFlowMessage("请先保存游戏", "在游戏内保存一次，再打开金手指。修改完成后，返回标题画面读取该存档生效。");
            return;
        }
        final int queuedSlot = snapshot == null ? -1 : snapshot.slot;
        final SaveCheater.Result info = offline ? SaveCheater.inspect(slot) : snapshot.info;
        if (!info.ok) {
            toast("读取存档失败：" + info.message);
            return;
        }

        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(32, 24, 32, 24);
        scroll.addView(box);

        TextView infoView = new TextView(this);
        infoView.setText("存档角色数：" + info.units.size());
        infoView.setTextSize(13f);
        box.addView(infoView);

        // Say what the edit does before the player makes it: the running
        // game keeps its own copy of the roster in the guest memory, so the
        // edited save is only read by the next load.
        TextView timingView = new TextView(this);
        timingView.setText(offline ? "建议在标题画面修改。保存后重新读取存档生效。"
                : String.format(java.util.Locale.ROOT, "返回标题读取存档 %02d 时生效一次。", queuedSlot));
        timingView.setTextSize(12f);
        box.addView(timingView);

        // Which unit the fields below belong to.
        TextView pickerLabel = new TextView(this);
        pickerLabel.setText("选择角色");
        pickerLabel.setTextSize(13f);
        box.addView(pickerLabel);

        final Spinner picker = new Spinner(this);
        final List<SaveCheater.Unit> roster = info.units;
        // The names come from a table that the guest memory scan produced, so
        // they can be refreshed without rebuilding the app.
        final java.util.Map<Integer, String> nameMap = unitNames();
        final SaveCheater.Result originalInfo = offline ? SaveCheater.original(slot) : info;
        final java.util.Map<Integer, SaveCheater.Unit> originalById = new java.util.HashMap<>();
        for (SaveCheater.Unit u : originalInfo.units) originalById.put(u.unitId, u);
        String[] names = new String[roster.size()];
        for (int i = 0; i < roster.size(); i++) {
            SaveCheater.Unit u = roster.get(i);
            String label = nameMap.get(u.unitId);
            names[i] = (label != null ? label : "角色" + u.unitId)
                    + "  当前生命 " + u.hitPoint + (offline ? "/" + u.maxHitPoint : "")
                    + "  当前魔法 " + u.magicPoint + (offline ? "/" + u.maxMagicPoint : "")
                    + "  经验 " + u.experience;
        }
        android.widget.ArrayAdapter<String> adapter =
                new android.widget.ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, names);
        picker.setAdapter(adapter);
        box.addView(picker);

        Button preset = new Button(this);
        preset.setText("所选角色一键满状态");
        preset.setOnClickListener(new CheatPreset(this, slot, queuedSlot, picker, roster));
        box.addView(preset);

        Button all = new Button(this);
        all.setText("全体角色一键满状态");
        all.setOnClickListener(new CheatAll(this, slot, queuedSlot));
        box.addView(all);

        TextView presetHint = new TextView(this);
        presetHint.setText(offline ? "满状态预设：等级99、生命99999、魔法999、经验9999999。"
                : "预设会尝试修改多项存档字段。上限与等级的实际效果待验证。");
        presetHint.setTextSize(12f);
        box.addView(presetHint);

        Button details = new Button(this);
        details.setText("自定义数值 ▾");
        box.addView(details);
        LinearLayout custom = new LinearLayout(this);
        custom.setOrientation(LinearLayout.VERTICAL);
        custom.setVisibility(View.GONE);
        box.addView(custom);
        details.setOnClickListener(new CheatDetails(custom));

        final EditText hpField = new EditText(this);
        final EditText maxHpField = new EditText(this);
        final EditText mpField = new EditText(this);
        final EditText maxMpField = new EditText(this);
        final EditText expField = new EditText(this);
        final EditText levelField = new EditText(this);
        addCheatField(custom, "生命值（当前）", hpField, 0);
        addCheatField(custom, offline ? "生命上限" : "存档生命上限字段（待验证）", maxHpField, 0);
        addCheatField(custom, "魔法值（当前）", mpField, 0);
        addCheatField(custom, offline ? "魔法上限" : "存档魔法上限字段（待验证）", maxMpField, 0);
        addCheatField(custom, "经验", expField, 0);
        addCheatField(custom, offline ? "等级" : "存档等级字段（待验证）", levelField, 1);

        TextView originalView = new TextView(this);
        originalView.setTextSize(12f);
        custom.addView(originalView);
        final CheatFields fields = new CheatFields(this, hpField, maxHpField, mpField, maxMpField, expField, levelField, !offline);
        fields.setOriginalView(originalView);
        fields.setOriginals(originalById);
        picker.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= roster.size()) return;
                fields.fill(roster.get(position));
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });
        if (!roster.isEmpty()) fields.fill(roster.get(0));

        Button apply = new Button(this);
        apply.setText(offline ? "保存所选角色的自定义数值" : "预约下次读档时修改");
        apply.setOnClickListener(new CheatApply(this, slot, queuedSlot, fields, picker, roster));
        custom.addView(apply);

        if (offline) {
            Button restore = new Button(this);
            restore.setText("恢复修改前的原始存档");
            restore.setOnClickListener(new CheatRestore(this, slot));
            box.addView(restore);
        }

        cheatDialog = new android.app.AlertDialog.Builder(this)
                .setTitle("金手指 · 存档修改")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .create();
        cheatDialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        cheatDialog.show();
        CheatMenu.enableGamepad(cheatDialog);
    }

    private static final class CheatDetails implements View.OnClickListener {
        private final View custom;
        CheatDetails(View custom) { this.custom = custom; }
        @Override public void onClick(View view) {
            boolean expand = custom.getVisibility() != View.VISIBLE;
            custom.setVisibility(expand ? View.VISIBLE : View.GONE);
            ((Button) view).setText(expand ? "收起自定义数值 ▴" : "自定义数值 ▾");
        }
    }

    private void showFlowMessage(String title, String message) {
        CheatMenu.showDialog(new AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setPositiveButton("知道了", null));
    }

    private static final String RELOAD_STEPS =
            "下一步\n1. 在游戏系统菜单返回标题画面。\n2. 选择读取存档，载入对应的存档。";

    private void showCheatResult(SaveCheater.Result result) {
        if (!result.ok) {
            showFlowMessage("修改未完成", result.message);
            return;
        }
        if (cheatDialog != null) cheatDialog.dismiss();
        if (result.queued) {
            showFlowMessage(result.message, RELOAD_STEPS);
            return;
        }
        showFlowMessage("修改已保存，请读档生效", "存档已更新。\n\n" + RELOAD_STEPS);
    }

    /**
     * Looks for the live unit values in the guest memory.
     *
     * Editing the save file only changes what the next load reads; the running
     * game keeps its own copy. This walks the guest memory and reports the
     * neighbourhood of every unit id so the live layout can be recognised, and
     * whether the serialized roster blob is in memory as well.
     */
    private static final class CheatScan implements View.OnClickListener {
        private final GameActivity owner;
        private final File slot;
        private final List<SaveCheater.Unit> roster;
        CheatScan(GameActivity o, File s, List<SaveCheater.Unit> r) { owner = o; slot = s; roster = r; }
        @Override public void onClick(View v) {
            new Thread(new ScanTask(owner, slot, roster), "ffrs-cheat-scan").start();
            owner.toast("正在扫描 guest 内存，稍候…");
        }
    }

    /**
     * Puts the untouched copy of the slot back over the edited one.
     *
     * The backup is the copy the first cheat edit left behind, so this undoes
     * every cheat at once and leaves the save exactly as it was found.
     */
    private static final class CheatRestore implements View.OnClickListener {
        private final GameActivity owner;
        private final File slot;
        CheatRestore(GameActivity o, File s) { owner = o; slot = s; }
        @Override public void onClick(View v) {
            if (!SaveCheater.hasOriginal(slot)) {
                owner.toast("没有原存档备份，无法恢复");
                return;
            }
            SaveCheater.Result r = SaveCheater.restore(slot);
            owner.showCheatResult(r);
            Log.i(TAG, "cheat restored ok=" + r.ok + " " + r.message);
        }
    }

    /** The memory walk; it must not run on the UI thread. */
    private static final class ScanTask implements Runnable {
        private final GameActivity owner;
        private final File slot;
        private final List<SaveCheater.Unit> roster;
        ScanTask(GameActivity o, File s, List<SaveCheater.Unit> r) { owner = o; slot = s; roster = r; }

        @Override public void run() {
            Log.i(TAG, "guest scan start");
            try {
                File dir = owner.getExternalFilesDir(null);
                if (dir == null) { owner.toast("没有可写目录"); return; }
                File unitOut = new File(dir, "guest-unit-scan.txt");
                File strOut = new File(dir, "guest-strings.txt");
                Collector collector = new Collector(owner, slot, roster, unitOut, strOut);
                GuestMemory.walk(collector);
                collector.close();
                owner.toast("扫描完成: " + unitOut.getAbsolutePath());
                Log.i(TAG, "guest scan report: " + unitOut.getAbsolutePath());
            } catch (Throwable t) {
                Log.e(TAG, "guest scan failed", t);
                owner.toast("扫描失败: " + t);
            }
        }
    }

    /**
     * Collects the answers in one pass over the guest memory.
     *
     * The guest holds gigabytes of resident pages, so one walk per question
     * would take minutes. The unit ids are looked up in an open addressed
     * table to keep the walk free of allocations.
     */
    private static final class Collector implements GuestMemory.ChunkSink {
        private static final int SLOTS = 512;
        private static final int BLOCK = 64 * 1024;
        private static final int MAX_LINES = 200000;
        private static final int MAX_HITS = 12;
        private static final int LIVE_SLOTS = 512;
        private static final int MAX_LIVE_HITS = 4;

        private final GameActivity owner;
        private final List<SaveCheater.Unit> roster;
        private final int[] slotValue = new int[SLOTS];
        private final int[] slotOwner = new int[SLOTS];
        private final int[] hitCount = new int[64];
        // The roster values of the save, as an open addressed table: the
        // guest memory holds the same numbers in its own runtime structure.
        private final int[] liveValue = new int[LIVE_SLOTS];
        private final String[] liveLabel = new String[LIVE_SLOTS];
        private final int[] liveHits = new int[LIVE_SLOTS];
        private final java.io.PrintWriter units;
        private final java.io.PrintWriter strings;
        private final byte[] rosterFrag;
        private final byte[][] hintNeedles;
        private int stringLines = 0;

        /** The character names the game shows; both are confirmed on screen. */
        private static final String[] NAME_HINTS = {"拉斯韦尔", "雷因"};

        Collector(GameActivity o, File slot, List<SaveCheater.Unit> r, File unitFile, File stringFile) throws Exception {
            owner = o; roster = r;
            units = new java.io.PrintWriter(new java.io.OutputStreamWriter(new java.io.FileOutputStream(unitFile), "UTF-8"));
            strings = new java.io.PrintWriter(new java.io.OutputStreamWriter(new java.io.FileOutputStream(stringFile), "UTF-8"));
            for (int i = 0; i < r.size() && i < 64; i++) {
                int v = r.get(i).unitId;
                int h = hash(v);
                while (slotValue[h] != 0) h = (h + 1) & (SLOTS - 1);
                slotValue[h] = v + 1;
                slotOwner[h] = i;
            }
            byte[] plain = SaveCheater.plaintext(slot);
            if (plain != null && !r.isEmpty() && r.get(0).hitPointOffset > 16) {
                int at = r.get(0).hitPointOffset - 16;
                rosterFrag = new byte[32];
                System.arraycopy(plain, at, rosterFrag, 0, 32);
            } else {
                rosterFrag = null;
            }
            hintNeedles = new byte[NAME_HINTS.length][];
            for (int i = 0; i < NAME_HINTS.length; i++) hintNeedles[i] = utf16(NAME_HINTS[i]);
            for (int i = 0; i < r.size() && i < 64; i++) {
                SaveCheater.Unit u = r.get(i);
                registerLive(u.hitPoint, "unit=" + u.unitId + " hp");
                registerLive(u.magicPoint, "unit=" + u.unitId + " mp");
                registerLive(u.experience, "unit=" + u.unitId + " exp");
                registerLive(Float.floatToRawIntBits((float) u.hitPoint), "unit=" + u.unitId + " hp(float)");
                registerLive(Float.floatToRawIntBits((float) u.magicPoint), "unit=" + u.unitId + " mp(float)");
                registerLive(Float.floatToRawIntBits((float) u.experience), "unit=" + u.unitId + " exp(float)");
            }
            units.println("slot=" + slot.getName() + " units=" + r.size());
            for (SaveCheater.Unit u : r) {
                units.println("file unit " + u.unitId + " hp=" + u.hitPoint + "/" + u.maxHitPoint
                        + " mp=" + u.magicPoint + "/" + u.maxMagicPoint
                        + " exp=" + u.experience + " level=" + u.level);
            }
        }

        private static int hash(int v) { return (v * 0x9E3779B1 >>> 13) & (SLOTS - 1); }

        @Override public void onChunk(long address, byte[] data, int length) {
            scanIds(address, data, length);
            scanLiveValues(address, data, length);
            scanFragment(address, data, length);
            scanNames(address, data, length);
            for (int off = 0; off < length; off += BLOCK) {
                int len = Math.min(BLOCK, length - off);
                if (hasCjk(data, off, len)) dump(address, data, off, len);
            }
        }

        /** Where the unit ids live in the guest memory. */
        private void scanIds(long address, byte[] data, int length) {
            for (int i = 0; i + 4 <= length; i++) {
                int v = (data[i] & 0xff) | ((data[i + 1] & 0xff) << 8)
                        | ((data[i + 2] & 0xff) << 16) | ((data[i + 3] & 0xff) << 24);
                int h = hash(v);
                while (slotValue[h] != 0) {
                    if (slotValue[h] - 1 == v) {
                        int who = slotOwner[h];
                        if (hitCount[who] < MAX_HITS) {
                            hitCount[who]++;
                            units.println("hit unit=" + roster.get(who).unitId + " @" + String.format("%012x", address + i));
                            int from = Math.max(0, i - 32);
                            units.println("   ints:" + ints(data, from, Math.min(96, length - from)));
                            units.println("   text:" + text(data, from, Math.min(192, length - from)));
                        }
                        break;
                    }
                    h = (h + 1) & (SLOTS - 1);
                }
            }
        }

        /** Adds one roster value to the live value table. */
        private void registerLive(int value, String label) {
            if (value == 0 || value == Integer.MAX_VALUE) return;
            int h = hash(value);
            while (liveValue[h] != 0) {
                if (liveValue[h] - 1 == value) return;   // keep the first label
                h = (h + 1) & (LIVE_SLOTS - 1);
            }
            liveValue[h] = value + 1;
            liveLabel[h] = label;
        }

        /**
         * Where the roster values live in the guest memory.
         *
         * The save body is a tagged serialization, so its offsets say nothing
         * about the runtime structure the game works with. The values are the
         * only handle on that structure: the same numbers per unit, at a
         * fixed stride, mark the live roster. Only aligned words are read, so
         * a reported address is the address of the value itself.
         */
        private void scanLiveValues(long address, byte[] data, int length) {
            for (int i = 0; i + 4 <= length; i += 4) {
                if (((address + i) & 3) != 0) continue;
                int v = (data[i] & 0xff) | ((data[i + 1] & 0xff) << 8)
                        | ((data[i + 2] & 0xff) << 16) | ((data[i + 3] & 0xff) << 24);
                int h = hash(v);
                while (liveValue[h] != 0) {
                    if (liveValue[h] - 1 == v) {
                        if (liveHits[h] < MAX_LIVE_HITS) {
                            liveHits[h]++;
                            int from = Math.max(0, i - 16);
                            units.println("livevalue " + liveLabel[h] + " @"
                                    + String.format("%012x", address + i)
                                    + " ints:" + ints(data, from, Math.min(64, length - from)));
                        }
                        break;
                    }
                    h = (h + 1) & (LIVE_SLOTS - 1);
                }
            }
        }

        /**
         * The character names the game draws.
         *
         * A name that is found on screen is in the guest memory as well, and
         * its neighbourhood is the text table it lives in.
         */
        private void scanNames(long address, byte[] data, int length) {
            for (int h = 0; h < hintNeedles.length; h++) {
                int at = indexOf(data, length, hintNeedles[h]);
                if (at < 0) continue;
                units.println("name '" + NAME_HINTS[h] + "' @" + String.format("%012x", address + at));
                int from = Math.max(0, at - 4096);
                units.println("   window:" + text(data, from, Math.min(8192, length - from)));
            }
        }

        /** The first position of the needle in the chunk, or -1. */
        private static int indexOf(byte[] hay, int len, byte[] needle) {
            int last = len - needle.length;
            for (int i = 0; i <= last; i++) {
                if (hay[i] != needle[0]) continue;
                boolean same = true;
                for (int j = 1; j < needle.length; j++) {
                    if (hay[i + j] != needle[j]) { same = false; break; }
                }
                if (same) return i;
            }
            return -1;
        }

        /** The serialized roster of the save file, if the guest keeps a copy. */
        private void scanFragment(long address, byte[] data, int length) {
            if (rosterFrag == null) return;
            for (int i = 0; i + rosterFrag.length <= length; i++) {
                if (data[i] != rosterFrag[0]) continue;
                boolean same = true;
                for (int j = 1; j < rosterFrag.length; j++) {
                    if (data[i + j] != rosterFrag[j]) { same = false; break; }
                }
                if (same) units.println("rosterblob @" + String.format("%012x", address + i));
            }
        }

        /** True when the block holds a run of three or more Chinese characters. */
        private boolean hasCjk(byte[] b, int off, int len) {
            int run = 0;
            for (int i = off; i + 1 < off + len; i += 2) {
                int c = (b[i] & 0xff) | ((b[i + 1] & 0xff) << 8);
                if (c >= 0x4e00 && c <= 0x9fff) { run++; if (run >= 3) return true; }
                else run = 0;
            }
            return false;
        }

        /**
         * Writes every text run of the block with its address.
         *
         * The localization table keeps a key next to every translated string,
         * so a block that holds Chinese text also holds the keys that point
         * at the character names.
         */
        private void dump(long base, byte[] b, int off, int len) {
            int end = off + len;
            int i = off;
            while (i + 1 < end && stringLines < MAX_LINES) {
                if (!isText((b[i] & 0xff) | ((b[i + 1] & 0xff) << 8))) { i += 2; continue; }
                int start = i;
                StringBuilder sb = new StringBuilder();
                int cjk = 0;
                while (i + 1 < end) {
                    int c = (b[i] & 0xff) | ((b[i + 1] & 0xff) << 8);
                    if (!isText(c)) break;
                    sb.append((char) c);
                    if (c >= 0x4e00 && c <= 0x9fff) cjk++;
                    i += 2;
                    if (sb.length() >= 160) break;
                }
                if (sb.length() < 2) continue;
                // Only real text is worth keeping: random bytes read as UTF-16
                // produce a flood of short runs that hide the text table.
                boolean chinese = cjk >= 2;
                boolean identifier = cjk == 0 && isIdentifier(sb);
                if (!chinese && !identifier) continue;
                strings.println(String.format("%012x", base + start) + "\t" + sb);
                stringLines++;
            }
        }

        private static boolean isText(int c) {
            return c >= 0x20 && c != 0x7f && c != 0xffff && !(c >= 0xd800 && c <= 0xdfff);
        }

        /** True when the run looks like a key rather than random bytes. */
        private static boolean isIdentifier(StringBuilder sb) {
            if (sb.length() < 6) return false;
            boolean letter = false;
            for (int i = 0; i < sb.length(); i++) {
                char c = sb.charAt(i);
                if (c >= 'a' && c <= 'z') { letter = true; continue; }
                if (c >= 'A' && c <= 'Z') continue;
                if (c >= '0' && c <= '9') continue;
                if (c == '_' || c == '.' || c == '/' || c == ':' || c == '-' || c == '#') continue;
                return false;
            }
            return letter;
        }

        /** The UTF-16LE bytes of a string. */
        private static byte[] utf16(String s) {
            byte[] out = new byte[s.length() * 2];
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                out[i * 2] = (byte) (c & 0xff);
                out[i * 2 + 1] = (byte) ((c >> 8) & 0xff);
            }
            return out;
        }

        /** The printable UTF-16LE runs inside a byte window. */
        private static String text(byte[] b, int off, int len) {
            StringBuilder sb = new StringBuilder();
            StringBuilder run = new StringBuilder();
            for (int i = off; i + 1 < off + len; i += 2) {
                char c = (char) ((b[i] & 0xff) | ((b[i + 1] & 0xff) << 8));
                if (c >= 0x20 && c != 0x7f && c != 0xffff && !Character.isSurrogate(c)) run.append(c);
                else { if (run.length() >= 2) sb.append('[').append(run).append(']'); run.setLength(0); }
            }
            if (run.length() >= 2) sb.append('[').append(run).append(']');
            return sb.toString();
        }

        /** The bytes as little endian int32 values. */
        private static String ints(byte[] b, int off, int len) {
            StringBuilder s = new StringBuilder();
            for (int i = off; i + 4 <= off + len; i += 4) {
                int v = (b[i] & 0xff) | ((b[i + 1] & 0xff) << 8) | ((b[i + 2] & 0xff) << 16) | ((b[i + 3] & 0xff) << 24);
                s.append(' ').append(v);
            }
            return s.toString();
        }

        void close() {
            // The hits per roster value say whether the live runtime layout
            // was found at all: a value without a hit was changed since the
            // save was written, or it is not kept as a plain number.
            units.println("livevalue summary (hits per roster value):");
            for (int h = 0; h < LIVE_SLOTS; h++) {
                if (liveValue[h] == 0) continue;
                units.println("   " + liveLabel[h] + " hits=" + liveHits[h]);
            }
            units.flush(); units.close();
            strings.flush(); strings.close();
            Log.i(TAG, "guest scan done strings=" + stringLines);
        }
    }

    /**
     * The cheat value fields of the dialog, filled from the selected unit.
     */
    private static final class CheatFields {
        private final GameActivity owner;
        private final EditText hp, maxHp, mp, maxMp, exp, level;
        private final boolean startEmpty;
        CheatFields(GameActivity o, EditText hp, EditText maxHp, EditText mp,
                    EditText maxMp, EditText exp, EditText level, boolean startEmpty) {
            owner = o; this.startEmpty = startEmpty; this.hp = hp; this.maxHp = maxHp; this.mp = mp;
            this.maxMp = maxMp; this.exp = exp; this.level = level;
        }
        private TextView originalView;
        private java.util.Map<Integer, SaveCheater.Unit> originalById = new java.util.HashMap<>();
        void setOriginalView(TextView v) { originalView = v; }
        void setOriginals(java.util.Map<Integer, SaveCheater.Unit> m) { originalById = m; }
        /** Loads the unit's current values into the fields. */
        void fill(SaveCheater.Unit u) {
            hp.setText(startEmpty ? "" : String.valueOf(u.hitPoint));
            maxHp.setText(startEmpty ? "" : String.valueOf(u.maxHitPoint));
            mp.setText(startEmpty ? "" : String.valueOf(u.magicPoint));
            maxMp.setText(startEmpty ? "" : String.valueOf(u.maxMagicPoint));
            exp.setText(startEmpty ? "" : String.valueOf(u.experience));
            level.setText(startEmpty ? "" : String.valueOf(u.level));
            if (originalView == null) return;
            SaveCheater.Unit o = originalById.get(u.unitId);
            originalView.setText(o == null
                    ? "原值: 无记录"
                    : "原值  生命 " + o.hitPoint + (startEmpty ? "" : "/" + o.maxHitPoint)
                      + "  魔法 " + o.magicPoint + (startEmpty ? "" : "/" + o.maxMagicPoint)
                      + "  经验 " + o.experience + (startEmpty ? "" : "  等级 " + o.level));
        }
        Integer hpValue() { return parseField(hp); }
        Integer maxHpValue() { return parseField(maxHp); }
        Integer mpValue() { return parseField(mp); }
        Integer maxMpValue() { return parseField(maxMp); }
        Integer expValue() { return parseField(exp); }
        Integer levelValue() { return parseField(level); }
    }

    /** The unit the picker currently points at. */
    private static Integer selectedUnit(Spinner picker, List<SaveCheater.Unit> roster) {
        int pos = picker.getSelectedItemPosition();
        if (pos < 0 || pos >= roster.size()) return null;
        return roster.get(pos).unitId;
    }

    /**
     * Named listeners (not anonymous/inner): the dex step of this build setup
     * trips an internal error on a lambda or an anonymous class that captures
     * a local variable.
     */
    private static SaveCheater.Result submitCheat(File slot, int queuedSlot,
            Integer hp, Integer maxHp, Integer mp, Integer maxMp, Integer exp, Integer level,
            Integer unit) {
        return queuedSlot >= 0
                ? SaveCheater.queueMenuReadEdit(queuedSlot, hp, maxHp, mp, maxMp, exp, level, unit)
                : SaveCheater.apply(slot, hp, maxHp, mp, maxMp, exp, level, unit);
    }

    private static final class CheatApply implements View.OnClickListener {
        private final GameActivity owner;
        private final File slot;
        private final int queuedSlot;
        private final CheatFields fields;
        private final Spinner picker;
        private final List<SaveCheater.Unit> roster;
        CheatApply(GameActivity o, File s, int queuedSlot, CheatFields fields, Spinner picker, List<SaveCheater.Unit> roster) {
            owner = o; slot = s; this.queuedSlot = queuedSlot; this.fields = fields; this.picker = picker; this.roster = roster;
        }
        @Override public void onClick(View v) {
            Integer hpValue = fields.hpValue(), maxHpValue = fields.maxHpValue();
            Integer mpValue = fields.mpValue(), maxMpValue = fields.maxMpValue();
            Integer expValue = fields.expValue(), levelValue = fields.levelValue();
            if (hpValue == null && maxHpValue == null && mpValue == null
                    && maxMpValue == null && expValue == null && levelValue == null) {
                owner.toast("没有填写任何数值");
                return;
            }
            Integer unit = selectedUnit(picker, roster);
            SaveCheater.Result r = submitCheat(slot, queuedSlot, hpValue, maxHpValue, mpValue,
                    maxMpValue, expValue, levelValue, unit);
            owner.showCheatResult(r);
            Log.i(TAG, "cheat applied unit=" + unit + ": " + r.message + " " + r.edits);
        }
    }

    /** Maxes out only the unit the picker points at. */
    private static final class CheatPreset implements View.OnClickListener {
        private final GameActivity owner;
        private final File slot;
        private final int queuedSlot;
        private final Spinner picker;
        private final List<SaveCheater.Unit> roster;
        CheatPreset(GameActivity o, File s, int queuedSlot, Spinner picker, List<SaveCheater.Unit> roster) {
            owner = o; slot = s; this.queuedSlot = queuedSlot; this.picker = picker; this.roster = roster;
        }
        @Override public void onClick(View v) {
            Integer unit = selectedUnit(picker, roster);
            SaveCheater.Result r = submitCheat(slot, queuedSlot, 99999, 99999, 999, 999, 9999999, 99, unit);
            owner.showCheatResult(r);
            Log.i(TAG, "cheat preset unit=" + unit + ": " + r.message + " " + r.edits);
        }
    }

    /** Maxes out every unit in the roster. */
    private static final class CheatAll implements View.OnClickListener {
        private final GameActivity owner;
        private final File slot;
        private final int queuedSlot;
        CheatAll(GameActivity o, File s, int queuedSlot) { owner = o; slot = s; this.queuedSlot = queuedSlot; }
        @Override public void onClick(View v) {
            SaveCheater.Result r = submitCheat(slot, queuedSlot, 99999, 99999, 999, 999, 9999999, 99, null);
            owner.showCheatResult(r);
            Log.i(TAG, "cheat all applied: " + r.message + " " + r.edits);
        }
    }

    /** Adds a labelled numeric input to the cheat dialog. */
    private void addCheatField(LinearLayout box, String label, EditText field, int initial) {
        TextView caption = new TextView(this);
        caption.setText(label);
        caption.setTextSize(13f);
        box.addView(caption);
        field.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED);
        if (initial > 0) field.setText(String.valueOf(initial));
        box.addView(field);
    }

    /** Parses an optional integer; an empty or invalid field means "leave alone". */
    private static Integer parseField(EditText field) {
        String s = field.getText().toString().trim();
        if (s.isEmpty()) return null;
        try { return Integer.valueOf(s); } catch (NumberFormatException e) { return null; }
    }

    /**
     * The character names of the units, when a name table was written.
     *
     * The table is a plain text file with one "id<TAB>name" pair per line.
     * It comes out of the guest memory scan, so the names can be refreshed
     * without rebuilding the app.
     */
    private java.util.Map<Integer, String> unitNames() {
        java.util.Map<Integer, String> map = new java.util.HashMap<>(UnitNames.table());
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) return map;
            File f = new File(dir, "unit-names.txt");
            if (!f.isFile()) return map;
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.io.FileInputStream(f), "UTF-8"));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    int tab = line.indexOf('\t');
                    if (tab <= 0) continue;
                    try {
                        int id = Integer.parseInt(line.substring(0, tab).trim());
                        String name = line.substring(tab + 1).trim();
                        if (!name.isEmpty()) map.put(id, name);
                    } catch (NumberFormatException ignored) { }
                }
            } finally { r.close(); }
        } catch (Exception e) {
            Log.w(TAG, "unit names unreadable: " + e.getMessage());
        }
        return map;
    }

    /**
     * Runs the guest memory scan from the function menu.
     *
     * The scan reads hundreds of megabytes of guest memory, so it runs on its
     * own thread and the report lands in the app files directory.
     */
    void startGuestScan() {
        File slot = primarySaveSlot();
        if (slot == null) { toast("找不到存档文件"); return; }
        SaveCheater.Result info = SaveCheater.inspect(slot);
        if (!info.ok || info.units.isEmpty()) { toast("存档里没有单位数据"); return; }
        new Thread(new ScanTask(this, slot, info.units), "ffrs-cheat-scan").start();
        toast("正在扫描 guest 内存，稍候…");
    }

    /** Copy a debug run's starting progress through the app's own storage access. */
    private static void seedRegressionSave(File original, File destination) throws java.io.IOException {
        if (original == null || original.getCanonicalFile().equals(destination.getCanonicalFile()))
            throw new java.io.IOException("regression save source unavailable");
        File[] sourceFiles = original.listFiles(), existing = destination.listFiles();
        if (sourceFiles == null || existing == null || existing.length != 0)
            throw new java.io.IOException("regression seed requires an empty destination");
        int count = 0;
        for (File file : sourceFiles) {
            if (!file.isFile()) continue;
            String checksum = NativeDataBundle.fileSha(file, null);
            File copied = new File(destination, file.getName());
            copyFile(file, copied);
            if (!checksum.equals(NativeDataBundle.fileSha(copied, null)))
                throw new java.io.IOException("regression save checksum mismatch");
            Log.i(TAG, "isolated save seed file=" + file.getName()
                    + " bytes=" + copied.length() + " sha256=" + checksum);
            count++;
        }
        if (count == 0) throw new java.io.IOException("no regression save files found");
    }

    /** The save slot the game is currently using. */
    private File primarySaveSlot() {
        File root = liveSaveRoot;
        if (root == null) return null;
        File slot = new File(root, "GameSaveData0");
        return slot.exists() ? slot : null;
    }

    /** Shows a short message without stealing the game focus. */
    void toast(final String message) {
        new Handler(Looper.getMainLooper()).post(new ToastTask(this, message));
    }

    /** Named task: the dex step of this build setup trips on an anonymous class that captures a local. */
    private static final class ToastTask implements Runnable {
        private final GameActivity owner;
        private final String message;
        ToastTask(GameActivity o, String m) { owner = o; message = m; }
        @Override public void run() {
            android.widget.Toast.makeText(owner, message, android.widget.Toast.LENGTH_LONG).show();
        }
    }

    /**
     * Copies the guest saves into the public Download collection.
     *
     * The runtime keeps the save directory private, so the platform file
     * manager shows it as empty and a player cannot hand the file over.
     * The export gives the player a plain file they can send.
     */
    /**
     * Snapshots the live save directory.
     *
     * The guest writes its own slots, so this captures the state the game has
     * written down, not the current frame: it is the safety net for a crash or
     * a bad edit, and the way back to a known good point.
     */
    void quickSave() {
        File root = liveSaveRoot;
        File[] files = root == null ? null : root.listFiles();
        if (files == null || files.length == 0) {
            showFlowMessage("备份未完成", "还没有可备份的存档。请先在游戏内保存进度。");
            return;
        }
        File dest = nextSnapshotDir();
        if (dest == null) {
            showFlowMessage("备份未完成", "无法创建备份目录，请检查可用存储空间后重试。");
            return;
        }
        int count = 0;
        long bytes = 0, savedAt = 0;
        try {
            for (File f : files) {
                if (!f.isFile()) continue;
                if (f.getName().endsWith(".cheat.tmp") || f.getName().endsWith(".orig")) continue;
                copyFile(f, new File(dest, f.getName()));
                bytes += f.length();
                savedAt = Math.max(savedAt, f.lastModified());
                count++;
            }
            if (count == 0) throw new java.io.IOException("没有找到存档文件");
            writeText(new File(dest, "meta.txt"), snapshotNote(dest));
            File completed = new File(dest.getParentFile(), dest.getName().substring(".saving-".length()));
            if (!dest.renameTo(completed)) throw new java.io.IOException("无法完成备份目录写入");
            captureThumbnail(new File(completed, "thumb.png"));
            showFlowMessage("存档已备份", "备份时间：" + timeStamp(completed.lastModified())
                    + "\n最近存档写入：" + timeStamp(savedAt)
                    + "\n共 " + count + " 个文件。\n\n备份内容为游戏内最近保存的进度。需要恢复时，打开菜单中的“恢复备份”。");
            Log.i(TAG, "quick save: " + completed.getName() + " " + count + " files " + bytes + " bytes");
        } catch (Exception e) {
            Log.w(TAG, "quick save failed: " + e.getMessage());
            showFlowMessage("备份未完成", "本次备份未完成，请检查存储空间后重试。\n" + e.getMessage());
        }
    }

    /** The folder the next snapshot goes into. */
    private File nextSnapshotDir() {
        File dir = quickSaveDir();
        if (dir == null) return null;
        int n = 1;
        File[] kids = dir.listFiles();
        if (kids != null) {
            for (File f : kids) {
                if (!f.isDirectory() || !f.getName().startsWith("save-")) continue;
                try { n = Math.max(n, Integer.parseInt(f.getName().substring(5)) + 1); }
                catch (NumberFormatException ignored) { }
            }
        }
        File target = new File(dir, String.format(".saving-save-%03d", n));
        while (target.exists()) {
            n++;
            target = new File(dir, String.format(".saving-save-%03d", n));
        }
        return target.mkdirs() ? target : null;
    }

    /** The snapshots, newest first. */
    private java.util.List<File> snapshots() {
        java.util.List<File> out = new java.util.ArrayList<>();
        File dir = quickSaveDir();
        if (dir == null) return out;
        File[] kids = dir.listFiles();
        if (kids == null) return out;
        java.util.Arrays.sort(kids);
        for (File f : kids) if (f.isDirectory() && f.getName().startsWith("save-")) out.add(f);
        java.util.Collections.reverse(out);
        return out;
    }

    /** The note of a snapshot: when it was taken and what the party looked like. */
    private String snapshotNote(File snap) {
        StringBuilder sb = new StringBuilder();
        sb.append("time=").append(timeStamp(snap.lastModified())).append('\n');
        File slot = primarySaveSlot();
        if (slot != null) {
            SaveCheater.Result info = SaveCheater.inspect(slot);
            if (info.ok) {
                java.util.Map<Integer, String> names = unitNames();
                for (SaveCheater.Unit u : info.units) {
                    String name = names.get(u.unitId);
                    sb.append("unit ").append(u.unitId);
                    if (name != null) sb.append(' ').append(name);
                    sb.append(' ').append(u.hitPoint).append('/').append(u.maxHitPoint)
                      .append(' ').append(u.magicPoint).append('/').append(u.maxMagicPoint)
                      .append(' ').append(u.experience).append('\n');
                }
            }
        }
        return sb.toString();
    }

    /**
     * Grabs the current frame of the game surface.
     *
     * The picture of the game at the moment the save was taken is the only
     * thumbnail available without the game writing one itself.
     */
    private void captureThumbnail(final File dest) {
        final int w = surface_view.getWidth(), h = surface_view.getHeight();
        if (w <= 0 || h <= 0) return;
        final android.graphics.Bitmap shot =
                android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
        try {
            android.view.PixelCopy.request(surface_view, shot, new ThumbCopy(dest, shot),
                    new Handler(Looper.getMainLooper()));
        } catch (Exception e) {
            shot.recycle();
            Log.w(TAG, "thumbnail request failed: " + e.getMessage());
        }
    }

    /** Writes the grabbed frame into the snapshot folder. */
    private static final class ThumbCopy implements android.view.PixelCopy.OnPixelCopyFinishedListener {
        private final File dest;
        private final android.graphics.Bitmap source;
        ThumbCopy(File d, android.graphics.Bitmap s) { dest = d; source = s; }
        @Override public void onPixelCopyFinished(int result) {
            if (result != android.view.PixelCopy.SUCCESS) {
                Log.w(TAG, "thumbnail copy failed: " + result);
                source.recycle();
                return;
            }
            try {
                java.io.FileOutputStream os = new java.io.FileOutputStream(dest);
                android.graphics.Bitmap small = android.graphics.Bitmap.createScaledBitmap(
                        source, 480, 307, true);
                small.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, os);
                os.close();
                small.recycle();
            } catch (Exception e) {
                Log.w(TAG, "thumbnail write failed: " + e.getMessage());
            } finally { source.recycle(); }
        }
    }

    /**
     * Puts the quick save back over the live slots.
     *
     * The guest keeps its own copy of the roster, so the restored values show
     * up after the save is loaded again in game.
     */
    void quickLoad() {
        openSaveCards();
    }

    /**
     * The save cards.
     *
     * Every snapshot is a card with the picture of the game at that moment,
     * the time it was taken and the party that was in the save. Tap a card to
     * read that save back, long press to throw it away.
     */
    void openSaveCards() {
        final java.util.List<File> snaps = snapshots();
        if (snaps.isEmpty()) {
            showFlowMessage("还没有备份", "请先在游戏内保存进度，再打开菜单选择“备份存档”。");
            return;
        }
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(24, 24, 24, 24);
        scroll.addView(box);

        final File latest = snaps.get(0);
        Button quickBtn = new Button(this);
        quickBtn.setText("恢复最新备份（" + latest.getName() + " · " + timeStamp(latest.lastModified()) + "）");
        quickBtn.setTextSize(14f);
        quickBtn.setTextColor(0xFF00E676);
        quickBtn.setOnClickListener(new SaveCardClick(this, latest));
        box.addView(quickBtn);

        TextView hint = new TextView(this);
        hint.setText("先在游戏系统菜单返回标题，再选择要恢复的备份。恢复完成后选择读取存档。\n备份内容为游戏内最近保存的进度。下方按时间倒序排列，点击恢复，长按删除。");
        hint.setTextSize(12f);
        hint.setPadding(0, 16, 0, 12);
        box.addView(hint);

        for (int i = 0; i < snaps.size(); i++) {
            box.addView(saveCard(snaps.get(i), i == 0));
        }
        saveCardsDialog = CheatMenu.showDialog(new android.app.AlertDialog.Builder(this)
                .setTitle("恢复存档备份")
                .setView(scroll)
                .setPositiveButton("关闭", null));
    }

    /** One card of the save list. */
    private View saveCard(final File snap, boolean isLatest) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(8, 12, 8, 12);
        android.widget.ImageView shot = new android.widget.ImageView(this);
        android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeFile(
                new File(snap, "thumb.png").getAbsolutePath());
        if (bmp != null) shot.setImageBitmap(bmp);
        row.addView(shot, new LinearLayout.LayoutParams(480, 307));
        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        text.setPadding(24, 0, 0, 0);
        TextView title = new TextView(this);
        title.setText(snap.getName() + "  " + timeStamp(snap.lastModified()) + (isLatest ? " ★ 最新" : ""));
        title.setTextSize(16f);
        if (isLatest) title.setTextColor(0xFF00E676);
        text.addView(title);

        TextView slotNotice = new TextView(this);
        slotNotice.setText("恢复后请在标题画面读取对应存档");
        slotNotice.setTextSize(11f);
        slotNotice.setTextColor(0xFF80D8FF);
        text.addView(slotNotice);

        TextView note = new TextView(this);
        note.setText(cardNote(snap));
        note.setTextSize(12f);
        text.addView(note);
        row.addView(text);
        row.setOnClickListener(new SaveCardClick(this, snap));
        row.setOnLongClickListener(new SaveCardLongClick(this, snap));
        return row;
    }

    /** The party line under the title of a card. */
    private String cardNote(File snap) {
        File meta = new File(snap, "meta.txt");
        if (!meta.isFile()) return "";
        StringBuilder sb = new StringBuilder();
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.io.FileInputStream(meta), "UTF-8"));
            try {
                String line;
                int shown = 0;
                while ((line = r.readLine()) != null) {
                    if (!line.startsWith("unit ")) continue;
                    if (shown++ >= 6) break;
                    sb.append(line.substring(5)).append('\n');
                }
            } finally { r.close(); }
        } catch (Exception e) {
            Log.w(TAG, "snapshot meta unreadable: " + e.getMessage());
        }
        return sb.toString().trim();
    }

    /**
     * Reads a snapshot back into the game.
     *
     * The slots are written back first, so the save on disk is the snapshot.
     * The running game keeps its own copy of the roster, so the values show
     * up after the save is loaded again in game.
     */
    void loadSnapshot(File snap) {
        File root = liveSaveRoot;
        File[] files = snap == null ? null : snap.listFiles();
        if (root == null || files == null) {
            showFlowMessage("恢复未完成", "找不到存档或备份目录，请重试。");
            return;
        }
        int count = 0;
        try {
            for (File f : files) {
                if (!f.isFile()) continue;
                String name = f.getName();
                if (name.equals("thumb.png") || name.equals("meta.txt")) continue;
                copyFile(f, new File(root, name));
                count++;
            }
            if (count == 0) throw new java.io.IOException("备份中没有存档文件");
            if (saveCardsDialog != null) saveCardsDialog.dismiss();
            showFlowMessage("备份已恢复，请读档生效", "已恢复 " + count + " 个存档文件。\n\n" + RELOAD_STEPS);
            Log.i(TAG, "quick load: " + snap.getName() + " " + count + " files");
        } catch (Exception e) {
            Log.w(TAG, "quick load failed: " + e.getMessage());
            showFlowMessage("恢复未完成", "已恢复 " + count + " 个文件，请重新选择该备份重试。\n" + e.getMessage());
        }
    }

    /** Reads the snapshot of a card back into the game. */
    private static final class SaveCardClick implements View.OnClickListener {
        private final GameActivity owner;
        private final File snap;
        SaveCardClick(GameActivity o, File s) { owner = o; snap = s; }
        @Override public void onClick(View v) { owner.loadSnapshot(snap); }
    }

    /** Throws a save card away. */
    private static final class SaveCardLongClick implements View.OnLongClickListener {
        private final GameActivity owner;
        private final File snap;
        SaveCardLongClick(GameActivity o, File s) { owner = o; snap = s; }
        @Override public boolean onLongClick(View v) {
            deleteTree(snap);
            owner.toast("已删除 " + snap.getName());
            Log.i(TAG, "snapshot deleted: " + snap.getName());
            return true;
        }
    }

    /** Copies one file. */
    private static void copyFile(File from, File to) throws java.io.IOException {
        long size = from.length(), modified = from.lastModified();
        File stage = File.createTempFile(".ffrs-copy-", ".tmp", to.getParentFile());
        try {
            try (java.io.InputStream in = new java.io.FileInputStream(from);
                 java.io.FileOutputStream out = new java.io.FileOutputStream(stage)) {
                byte[] buffer = new byte[65536];
                int n;
                while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
                out.getFD().sync();
            }
            if (stage.length() != size || from.length() != size || from.lastModified() != modified)
                throw new java.io.IOException("存档正在更新，请在游戏内保存完成后重试");
            stage.setLastModified(modified);
            if (!stage.renameTo(to)) throw new java.io.IOException("无法写入目标存档");
        } finally {
            if (stage.exists()) stage.delete();
        }
    }

    /** Removes a folder and everything in it. */
    private static void deleteTree(File dir) {
        File[] kids = dir.listFiles();
        if (kids != null) for (File f : kids) deleteTree(f);
        dir.delete();
    }

    /** Writes a text file. */
    private static void writeText(File file, String text) {
        try {
            java.io.FileOutputStream os = new java.io.FileOutputStream(file);
            os.write(text.getBytes("UTF-8"));
            os.close();
        } catch (Exception e) {
            Log.w(TAG, "text write failed: " + e.getMessage());
        }
    }

    /** A time in a form a player can read. */
    private static String timeStamp(long when) {
        return new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.CHINA)
                .format(new java.util.Date(when));
    }

    /** Where the quick save snapshot lives. */
    private File quickSaveDir() {
        File dir = getExternalFilesDir(null);
        if (dir == null) return null;
        File q = new File(dir, "ffrs-quicksave");
        if (!q.isDirectory() && !q.mkdirs()) return null;
        return q;
    }

    /**
     * Restores the save slot from the backup taken before the first cheat edit.
     *
     * The guest keeps running with its own copy of the roster, so the game
     * has to be restarted before the restored values show up in game.
     */
    void restoreSave() {
        File root = liveSaveRoot;
        if (root == null) {
            File dir = getExternalFilesDir(null);
            if (dir != null) {
                File candidate = new File(dir, "codex-local-save");
                if (candidate.isDirectory()) root = candidate;
            }
        }
        if (root == null) {
            File slot = primarySaveSlot();
            if (slot != null) root = slot.getParentFile();
        }
        if (root == null) {
            Log.w(TAG, "save_restore skipped: no live save root");
            toast("找不到存档目录，请等游戏进入标题画面后再试");
            return;
        }

        final File saveRoot = root;
        final List<File> backups = SaveRestorer.listBackupDirectories();
        final File cheatBak = new File(saveRoot, "GameSaveData0.bak");
        final boolean hasCheatBak = cheatBak.isFile();

        if (backups.isEmpty() && !hasCheatBak) {
            toast("在 Download 目录未找到导出的备份 (FFRS-save-*)");
            return;
        }

        List<String> items = new ArrayList<String>();
        final List<File> targets = new ArrayList<File>();

        for (File b : backups) {
            items.add("备份目录: " + b.getName());
            targets.add(b);
        }
        if (hasCheatBak) {
            items.add("金手指本地单文件备份 (GameSaveData0.bak)");
            targets.add(cheatBak);
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle("选择要恢复的存档");
        builder.setItems(items.toArray(new CharSequence[0]), new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                File chosen = targets.get(which);
                if (chosen.equals(cheatBak)) {
                    File slot = primarySaveSlot();
                    if (slot != null) {
                        SaveCheater.Result r = SaveCheater.restore(slot);
                        toast(r.ok ? (r.message + "，请重启游戏生效") : ("还原失败：" + r.message));
                    }
                } else {
                    toast("正在恢复存档…");
                    new Thread(new SaveRestoreTask(GameActivity.this, chosen, saveRoot), "ffrs-save-restore").start();
                }
            }
        });
        builder.setNegativeButton("取消", null);
        CheatMenu.showDialog(builder);
    }

    private void exportSaves() {
        File root = liveSaveRoot;
        if (root == null) {
            Log.w(TAG, "save_export skipped: no live save root");
            toast("找不到存档目录，请等游戏进入标题画面后再试");
            if (setupText != null) setupText.setText("Save export: no save directory found yet.");
            return;
        }
        toast("正在导出存档…");
        new Thread(new SaveExportTask(this, root), "ffrs-save-export").start();
    }

    /**
     * Runs the save export off the UI thread and reports the outcome.
     *
     * A named class instead of an anonymous one: the dex shape of an
     * anonymous class that captures a local variable trips an internal
     * error in the build tool's dex step.
     */
    private static final class SaveExportTask implements Runnable {
        private final GameActivity owner;
        private final File root;
        SaveExportTask(GameActivity owner, File root) { this.owner = owner; this.root = root; }
        @Override public void run() {
            final SaveExporter.Result result = SaveExporter.export(owner, root);
            new Handler(Looper.getMainLooper()).post(new SaveExportReport(owner, result));
        }
    }

    /** Reports the export outcome on the UI thread. */
    private static final class SaveExportReport implements Runnable {
        private final GameActivity owner;
        private final SaveExporter.Result result;
        SaveExportReport(GameActivity owner, SaveExporter.Result result) {
            this.owner = owner; this.result = result;
        }
        @Override public void run() {
            Log.i(TAG, "save_export " + result.describe());
            if (owner.setupText != null) owner.setupText.setText("Save export: " + result.describe());
            // The player needs the path: the game screen has no setup text view.
            owner.toast(result.ok()
                    ? "存档已导出到 " + result.directory.getAbsolutePath()
                            + "\n共 " + result.fileCount + " 个文件，" + result.totalBytes + " 字节"
                    : "导出失败：" + result.error);
        }
    }

    private static final class SaveRestoreTask implements Runnable {
        private final GameActivity owner;
        private final File backupDir;
        private final File targetDir;
        SaveRestoreTask(GameActivity owner, File backupDir, File targetDir) {
            this.owner = owner; this.backupDir = backupDir; this.targetDir = targetDir;
        }
        @Override public void run() {
            final SaveRestorer.Result result = SaveRestorer.restore(owner, backupDir, targetDir);
            new Handler(Looper.getMainLooper()).post(new SaveRestoreReport(owner, result));
        }
    }

    private static final class SaveRestoreReport implements Runnable {
        private final GameActivity owner;
        private final SaveRestorer.Result result;
        SaveRestoreReport(GameActivity owner, SaveRestorer.Result result) {
            this.owner = owner; this.result = result;
        }
        @Override public void run() {
            Log.i(TAG, "save_restore " + result.describe());
            if (owner.setupText != null) owner.setupText.setText("Save restore: " + result.describe());
            if (result.ok()) {
                owner.toast("存档恢复成功！\n共恢复 " + result.fileCount + " 个文件，请重启游戏生效");
            } else {
                owner.toast("恢复失败：" + result.error);
            }
        }
    }

    private DeviceProfile deviceProfile() {
        String override = "";
        File dir = getExternalFilesDir(null);
        if (dir != null) {
            try (java.util.Scanner input = new java.util.Scanner(new File(dir, "device-profile"))) {
                if (input.hasNext()) override = input.next();
            } catch (java.io.FileNotFoundException ignored) { }
        }
        String soc = Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : Build.HARDWARE;
        int smallestWidthDp = getResources().getConfiguration().smallestScreenWidthDp;
        Display display = getWindowManager().getDefaultDisplay();
        Display.Mode mode = display == null ? null : display.getMode();
        int formFactorWidthDp = DeviceProfile.formFactorWidthDp(
                mode == null ? 0 : mode.getPhysicalWidth(),
                mode == null ? 0 : mode.getPhysicalHeight(),
                DisplayMetrics.DENSITY_DEVICE_STABLE, smallestWidthDp);
        DeviceProfile profile = DeviceProfile.select(soc, Build.MODEL, formFactorWidthDp, override);
        Log.i(TAG, "device_profile id=" + profile.id + " soc=" + soc
                + " override=" + (override.isEmpty() ? "none" : override)
                + " smallest_width_dp=" + smallestWidthDp
                + " form_factor_width_dp=" + formFactorWidthDp
                + " target_short_edge=" + profile.targetShortEdge
                + " target_fps=" + profile.targetFps
                + " display_short_edge=" + (mode == null ? 0 : Math.min(mode.getPhysicalWidth(), mode.getPhysicalHeight()))
                + " display_hz=" + (mode == null ? 0 : mode.getRefreshRate())
                + " gpu=see_vulkan_device_log"
                + " render_tier=" + profile.renderTierWidth() + "x" + profile.renderTierHeight()
                + " render_short_edge=" + profile.targetShortEdge
                + " operation_mode=" + (profile.usesDockedRendering() ? "docked" : "handheld"));
        return profile;
    }

    private static final int[] FRAME_RATE_CHOICES = {0, 30, 40, 60};
    private static final int[] RENDER_HEIGHT_CHOICES = {0, 720, 1080};

    private int selectedFrameRate() {
        return getPreferences(MODE_PRIVATE).getInt("frame_rate_limit", 0);
    }

    private int selectedRenderHeight() {
        return getPreferences(MODE_PRIVATE).getInt("render_height", 0);
    }

    private static android.widget.RadioGroup displayOptions(GameActivity activity,
            android.widget.LinearLayout panel, String title, String[] labels, int[] choices, int selected) {
        android.widget.TextView heading = new android.widget.TextView(activity);
        heading.setText(title);
        panel.addView(heading);
        android.widget.RadioGroup options = new android.widget.RadioGroup(activity);
        for (int i = 0; i < labels.length; i++) {
            android.widget.RadioButton option = new android.widget.RadioButton(activity);
            option.setId(View.generateViewId());
            option.setText(labels[i]);
            option.setTag(choices[i]);
            options.addView(option);
            if (choices[i] == selected || i == 0) options.check(option.getId());
        }
        panel.addView(options);
        return options;
    }

    private void openDisplaySettings() {
        android.widget.LinearLayout panel = new android.widget.LinearLayout(this);
        panel.setOrientation(android.widget.LinearLayout.VERTICAL);
        int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        panel.setPadding(padding, padding / 2, padding, 0);
        android.widget.RadioGroup rates = displayOptions(this, panel, "帧率上限",
                new String[]{"沿用原设置", "30 FPS", "40 FPS", "60 FPS"},
                FRAME_RATE_CHOICES, selectedFrameRate());
        android.widget.RadioGroup quality = displayOptions(this, panel, "画面输出档位（重开游戏后生效）",
                new String[]{"沿用原设置", "720p 输出", "1080p 输出"},
                RENDER_HEIGHT_CHOICES, selectedRenderHeight());
        TextView resolutionNote = new TextView(this);
        resolutionNote.setText("内部渲染分辨率由游戏决定。");
        panel.addView(resolutionNote);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(panel);
        CheatMenu.showDialog(new android.app.AlertDialog.Builder(this)
                .setTitle("画质与帧率")
                .setView(scroll)
                .setNegativeButton("取消", null)
                .setPositiveButton("应用", (dialog, which) -> {
                    int fps = (int) rates.findViewById(rates.getCheckedRadioButtonId()).getTag();
                    int height = (int) quality.findViewById(quality.getCheckedRadioButtonId()).getTag();
                    int previousFps = selectedFrameRate();
                    if (!getPreferences(MODE_PRIVATE).edit().putInt("frame_rate_limit", fps)
                            .putInt("render_height", height).commit()) {
                        toast("画质与帧率设置保存失败");
                        return;
                    }
                    GameWindowNative.setDisplaySettings(fps, guestStarted ? runningRenderHeight : height);
                    if (fps != previousFps) {
                        configureWindow();
                        if (surface_view != null) applySurfaceFrameRate(surface_view.getHolder().getSurface(), true);
                    }
                    if (guestStarted && height != runningRenderHeight) {
                        CheatMenu.showDialog(new android.app.AlertDialog.Builder(this).setTitle("重开游戏后应用画质")
                                .setMessage("请先在游戏内保存进度。保存后退出并重新打开应用。")
                                .setNegativeButton("稍后退出", null)
                                .setPositiveButton("退出游戏", (confirm, action) -> {
                                    finishAndRemoveTask();
                                    android.os.Process.killProcess(android.os.Process.myPid());
                                }));
                    }
                }));
    }

    // An explicit choice wins over the historical marker, for both display
    // scheduling and the native limiter.
    private int requestedGameFps() {
        int selected = selectedFrameRate();
        if (selected > 0) return selected;
        File dir = getExternalFilesDir(null);
        if (dir != null) {
            try (java.util.Scanner input = new java.util.Scanner(new File(dir, "gfx-target-fps"))) {
                if (input.hasNextInt()) {
                    int value = input.nextInt();
                    if (value >= 0) return value;
                }
            } catch (java.io.FileNotFoundException ignored) {
            }
        }
        return 0;
    }

    /**
     * Display rate requested by files/gfx-display-hz (0 = let the frame-rate rules decide).
     * A 40 FPS frame is 25 ms; on a 60 Hz panel that lands between the 33.3/16.7 ms grid slots,
     * so a title that holds ~25 ms alternates and reads as judder. The 120 Hz mode presents it
     * every third refresh. This only picks a display mode: it changes neither the render
     * resolution nor the game's own frame pacing.
     */
    private int requestedDisplayHz() {
        File dir = getExternalFilesDir(null);
        if (dir == null) return 0;
        try (java.util.Scanner input = new java.util.Scanner(new File(dir, "gfx-display-hz"))) {
            if (input.hasNextInt()) {
                int value = input.nextInt();
                if (value >= 0 && value <= 240) return value;
            }
        } catch (java.io.FileNotFoundException ignored) {
        }
        return 0;
    }

    private static void migrateDefaultFramePacing(File dir) {
        File migrated = new File(dir, "gfx-unlocked-default-v1");
        if (migrated.exists()) return;
        File target = new File(dir, "gfx-target-fps");
        int previous = 0;
        try (java.util.Scanner input = new java.util.Scanner(target)) {
            if (input.hasNextInt()) previous = input.nextInt();
        } catch (java.io.FileNotFoundException error) {
            if (target.exists()) return;
        }
        // Migrate the shipped presets once. Subsequent user overrides retain
        // their normal meaning, including an explicitly chosen 30 FPS cap.
        if (!target.exists() || previous == 30 || previous == 60) {
            try (java.io.FileOutputStream output = new java.io.FileOutputStream(target)) {
                output.write("0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                output.getFD().sync();
            } catch (java.io.IOException error) {
                Log.w(TAG, "frame pacing default migration failed", error);
                return;
            }
        }
        writeMarkerIfMissing(migrated, "1\n");
    }

    private void ensureDefaultMarkers() {
        File dir = getExternalFilesDir(null);
        if (dir == null) return;
        writeMarkerIfMissing(new File(dir, "gfx-legacy-waitall"), "0\n");
        writeMarkerIfMissing(new File(dir, "gfx-readback-cached"), "1\n");
        migrateDefaultFramePacing(dir);
        writeMarkerIfMissing(new File(dir, "gfx-target-fps"), "0\n");
        // "auto" leaves the decision to the engine, which is the only
        // place that knows the GPU: on the Honor tablet (Adreno 735) reusing
        // the open depth/stencil pass flickers the moon halo, so the engine
        // keeps that path off there and on everywhere else. A marker the
        // player wrote by hand ("1" or "0") is left alone.
        writeMarkerIfMissing(new File(dir, "gfx-depth-aspect"), "auto\n");
        writeMarkerIfMissing(new File(dir, "gfx-async-pipelines"), "0\n");
        writeMarkerIfMissing(new File(dir, "gfx-fence-spin-us"), "0\n");
        writeMarkerIfMissing(new File(dir, "gfx-audio-paced-transport"), "1\n");
        writeMarkerIfMissing(new File(dir, "gfx-codex-audio-dump"), "0\n");
        writeMarkerIfMissing(new File(dir, "gfx-codex-frame-metrics"), "0\n");
        /* The frame rate declaration to the platform is on by default. The
         * marker lets it be turned off on the device, without a new build. */
        writeMarkerIfMissing(new File(dir, "gfx-surface-frame-rate"), "1\n");
    }

    /**
     * Tell the platform the rate the game really produces.
     *
     * The three argument form asks for a refresh rate change only when it
     * can be done seamlessly; it exists from Android 12 on. On Android 11
     * the two argument form is used, which the platform documents as the
     * same request. The call returns nothing: it stays a request, and the
     * platform decides what it can give.
     */
    private void declareSurfaceFrameRate(Surface surface, int declareHz) {
        if (declareHz <= 0) return;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                surface.setFrameRate(declareHz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                        Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
                Log.i(TAG, "surface_frame_rate_declaration: hz=" + declareHz
                        + " compatibility=default strategy=only_if_seamless");
            } else if (Build.VERSION.SDK_INT >= 30) {
                surface.setFrameRate(declareHz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
                Log.i(TAG, "surface_frame_rate_declaration: hz=" + declareHz
                        + " compatibility=default strategy=default");
            } else {
                Log.i(TAG, "surface_frame_rate_declaration: hz=" + declareHz + " skipped api=" + Build.VERSION.SDK_INT);
            }
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "surface_frame_rate_declaration rejected", e);
        }
    }

    /**
     * Whether the app may declare its frame rate to the platform.
     *
     * A marker in the app's own file directory turns the declaration off, so
     * the two ways can be compared on a device without a new build. The
     * marker holds "0" to turn it off; anything else leaves it on.
     */
    private boolean surfaceFrameRateDeclarationEnabled() {
        File dir = getExternalFilesDir(null);
        if (dir == null) return true;
        try (java.io.FileInputStream marker =
                     new java.io.FileInputStream(new File(dir, "gfx-surface-frame-rate"))) {
            return marker.read() != '0';
        } catch (java.io.FileNotFoundException ignored) {
            return true;
        } catch (java.io.IOException ignored) {
            return true;
        }
    }

    private static void writeMarkerIfMissing(File file, String content) {
        if (file.exists()) return;
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(file)) {
            fos.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    private float requestedDisplayHz = 60.0f;

    /** Full screen window so the SurfaceView covers the whole display. */
    private void configureWindow() {
        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (surface_view != null) surface_view.setKeepScreenOn(true);
        try {
            int cur = android.provider.Settings.System.getInt(getContentResolver(),
                    android.provider.Settings.System.SCREEN_BRIGHTNESS, 128);
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.screenBrightness = Math.max(0.05f, Math.min(1.0f, cur / 255.0f));
            int target = requestedGameFps();
            // A rate request is a request, not a hint. Asking this surface for
            // 60 Hz on a 120 Hz panel was measured at 51.8 ms per frame
            // (19.3 present/s): the 33.3 ms frame budget lands on the 16.7 ms
            // grid and the producer misses the buffer release. Asking for the
            // panel rate explicitly (120 Hz) measured the same 19.3 present/s,
            // while the same build without any rate request held 33.3 ms per
            // frame (30.00 present/s). So for a 30 FPS target the window takes
            // the panel rate as it is; only the higher targets, which need a
            // rate of their own, ask for one.
            requestedDisplayHz = 0.0f;
            lp.preferredDisplayModeId = 0;
            lp.preferredRefreshRate = 0.0f;
            Display display = getWindowManager().getDefaultDisplay();
            int displayHz = requestedDisplayHz();
            boolean displayForced = displayHz > 0 && display != null;
            if (displayForced) {
                // Marker-driven: exact or nearest supported rate at the panel's own resolution.
                Display.Mode current = display.getMode();
                float best = Float.MAX_VALUE;
                for (Display.Mode mode : display.getSupportedModes()) {
                    if (mode.getPhysicalWidth() != current.getPhysicalWidth()
                            || mode.getPhysicalHeight() != current.getPhysicalHeight()) continue;
                    float distance = Math.abs(mode.getRefreshRate() - displayHz);
                    if (distance < best) {
                        best = distance;
                        requestedDisplayHz = mode.getRefreshRate();
                        lp.preferredDisplayModeId = mode.getModeId();
                    }
                }
                lp.preferredRefreshRate = requestedDisplayHz;
            }
            if (!displayForced && (target == 0 || target > 30) && display != null) {
                Display.Mode current = display.getMode();
                boolean compatibleOnly = selectedFrameRate() > 0;
                File dataDir = getExternalFilesDir(null);
                if (selectedDeviceProfile.usesDockedRendering() && target > 0 && dataDir != null) {
                    try (java.io.FileInputStream marker = new java.io.FileInputStream(new File(dataDir, "gfx-display-compatible"))) {
                        compatibleOnly |= marker.read() == '1';
                    } catch (java.io.IOException ignored) { }
                }
                if (compatibleOnly) {
                    boolean found = false;
                    for (Display.Mode mode : display.getSupportedModes()) {
                        float multiple = mode.getRefreshRate() / target;
                        if (mode.getPhysicalWidth() == current.getPhysicalWidth()
                                && mode.getPhysicalHeight() == current.getPhysicalHeight()
                                && multiple >= 1.0f && Math.abs(multiple - Math.round(multiple)) < 0.01f) found = true;
                    }
                    compatibleOnly = found;
                }
                for (Display.Mode mode : display.getSupportedModes()) {
                    float multiple = target > 0 ? mode.getRefreshRate() / target : 0;
                    if (mode.getPhysicalWidth() == current.getPhysicalWidth()
                            && mode.getPhysicalHeight() == current.getPhysicalHeight()
                            && (!compatibleOnly || (multiple >= 1.0f && Math.abs(multiple - Math.round(multiple)) < 0.01f))
                            && mode.getRefreshRate() > requestedDisplayHz) {
                        requestedDisplayHz = mode.getRefreshRate();
                        lp.preferredDisplayModeId = mode.getModeId();
                    }
                }
                lp.preferredRefreshRate = requestedDisplayHz;
            }
            Log.i(TAG, "display_request: target_fps=" + target
                    + " requested_hz=" + requestedDisplayHz
                    + " mode_id=" + lp.preferredDisplayModeId);
            window.setAttributes(lp);
        } catch (Throwable ignored) {
        }
        // Touch the decor view first: the window insets controller only exists
        // once the decor view is installed and attached.
        View decor = window.getDecorView();
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
        } else {
            window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                    WindowManager.LayoutParams.FLAG_FULLSCREEN);
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        GameWindowNative.setFocusState(resumed ? (hasFocus ? 1 : 2) : 3);
        if (!hasFocus) return;
        if (!guestStarted) recheckGame();
        Window window = getWindow();
        View decor = window.getDecorView();
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = decor.getWindowInsetsController();
            if (controller == null) controller = window.getInsetsController();
            if (controller == null) {
                Log.w(TAG, "window insets controller is not available yet");
                return;
            }
            controller.hide(WindowInsets.Type.systemBars());
            controller.setSystemBarsBehavior(
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        } else {
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    private void applySurfaceFrameRate(Surface surface, boolean resetPreviousRequest) {
        if (surface == null || !surface.isValid()) return;
        if (Build.VERSION.SDK_INT >= 30 && requestedDisplayHz > 0.0f) {
            try {
                surface.setFrameRate(requestedDisplayHz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
                Log.i(TAG, "surface_frame_rate_request: hz=" + requestedDisplayHz);
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "surface_frame_rate_request rejected", e);
            }
        }
        /* A profile that runs below the panel rate asks for no display mode:
         * the window keeps the panel rate and the engine paces the frames.
         * The platform is told the rate the game really produces, so the
         * scheduler places the frames instead of guessing. The request stays
         * a request; the platform decides what it can give. */
        int declareHz = selectedDeviceProfile == null ? 0
                : selectedDeviceProfile.surfaceFrameRateRequest((int) requestedDisplayHz, requestedGameFps());
        boolean declares = selectedDeviceProfile != null
                && selectedDeviceProfile.declaresSurfaceFrameRate();
        boolean canDeclare = declareHz > 0 && requestedDisplayHz <= 0.0f && declares;
        boolean declarationEnabled = canDeclare && surfaceFrameRateDeclarationEnabled();
        if (canDeclare) {
            if (declarationEnabled) {
                declareSurfaceFrameRate(surface, declareHz);
            } else {
                Log.i(TAG, "surface_frame_rate_declaration: hz=" + declareHz + " skipped marker=off");
            }
        } else if (declareHz > 0) {
            Log.i(TAG, "surface_frame_rate_declaration: hz=" + declareHz + " skipped"
                    + " display_mode_hz=" + requestedDisplayHz + " tier_declares=" + declares);
        }
        if (resetPreviousRequest && Build.VERSION.SDK_INT >= 30 && requestedDisplayHz <= 0.0f
                && !declarationEnabled) {
            try {
                surface.setFrameRate(0.0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "surface_frame_rate reset rejected", e);
            }
        }
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        Surface surface = holder.getSurface();
        if (surface == null || !surface.isValid()) {
            Log.e(TAG, "surface_created without a valid Surface; no window is published");
            return;
        }
        applySurfaceFrameRate(surface, false);
        display_snapshot = captureDisplaySnapshot();
        long[] window = GameWindowNative.setSurface(surface);
        if (window == null) {
            Log.e(TAG, "surface_created: native window call returned null");
            return;
        }
        surfaceOwner = new WeakReference<GameActivity>(this);
        DisplaySnapshot snapshot = display_snapshot;
        Log.i(TAG, "window_form"
                + " display_width_px=" + snapshot.width_px
                + " display_height_px=" + snapshot.height_px
                + " content_width_px=" + snapshot.content_width_px
                + " content_height_px=" + snapshot.content_height_px
                + " surface_width_px=" + surface_view.getWidth()
                + " surface_height_px=" + surface_view.getHeight()
                + " inset_left_px=" + snapshot.inset_left_px
                + " inset_top_px=" + snapshot.inset_top_px
                + " inset_right_px=" + snapshot.inset_right_px
                + " inset_bottom_px=" + snapshot.inset_bottom_px
                + " size_source=" + snapshot.size_source
                + " insets_source=" + snapshot.insets_source
                + " density_dpi=" + snapshot.density_dpi
                + " refresh_rate_hz=" + snapshot.refresh_rate_hz
                + " rotation=" + snapshot.rotation
                + " native_present=" + window[0]
                + " native_pointer=0x" + Long.toHexString(window[1])
                + " native_width_px=" + window[2]
                + " native_height_px=" + window[3]
                + " native_format=" + window[4]
                + " native_generation=" + window[5]
                + " error=" + snapshot.error);
        // The Vulkan presentation probe runs off the UI thread: the driver
        // calls must not happen on the thread that owns the SurfaceView.
        // It is opt-in, because it paints the screen with the probe's own
        // colour and would hide whatever the guest presents.
        if (getIntent() != null && getIntent().getBooleanExtra("run_probe", false)) {
            Thread probe = new Thread(new VulkanProbeTask(), "ffrs-vk-probe");
            probe.start();
        }
        // The guest runs in this process, because the window is a
        // process-local platform handle. It starts after the window is
        // published, so the display bridge finds a real window.
        surfaceReady = true;
        if (getIntent() == null || getIntent().getBooleanExtra("run_guest", true)) {
            if (!guestStarted) startGuest();
        }
    }

    /** Legacy location, only writable through adb; kept so existing adb installs keep working. */
    private static final String DEFAULT_GAME_DIR =
            "/data/local/tmp/ffrs-60fps";
    private static final String RG477M_GAME_DIR =
            "/data/local/tmp/ffrs-rg477m-efd1123620814764ae32529c18081259";

    private static final String[] REQUIRED_PAKS = {
            "FFRS-Switch.pak",
            "FFRS-Switch.ucas",
            "FFRS-Switch.utoc",
            "global.ucas",
            "global.utoc"
    };

    static java.util.List<String> findMissingPaks(File gameDir) {
        java.util.ArrayList<String> missing = new java.util.ArrayList<String>();
        if (gameDir == null) return missing;
        File paksDir = new File(gameDir, "romfs/FFRS/Content/Paks");
        for (String name : REQUIRED_PAKS) {
            File f = new File(paksDir, name);
            if (!f.isFile() || f.length() == 0) {
                missing.add(name);
            }
        }
        return missing;
    }

    private static boolean hasGame(File dir) {
        if (dir == null) return false;
        File nso = new File(dir, "main.nso");
        File rom = new File(dir, "romfs");
        if (!nso.canRead() || (!rom.isDirectory() && !rom.canRead())) return false;
        return findMissingPaks(dir).isEmpty();
    }

    /** Bounded shallow scan searching for directories named "FFRS" (case-insensitive) under roots. */
    private static void shallowScanForFfrs(File dir, int depth, int maxDepth, java.util.List<File> results, int[] counter, int maxEntries) {
        if (dir == null || depth > maxDepth || counter[0] >= maxEntries) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (counter[0] >= maxEntries) break;
            if (child == null || !child.isDirectory()) continue;
            counter[0]++;
            String name = child.getName();
            if (name.startsWith(".") || name.equalsIgnoreCase("Android") || name.equalsIgnoreCase("DCIM")
                    || name.equalsIgnoreCase("Pictures") || name.equalsIgnoreCase("Movies")
                    || name.equalsIgnoreCase("Music") || name.equalsIgnoreCase("Alarms")
                    || name.equalsIgnoreCase("Podcasts") || name.equalsIgnoreCase("Ringtones")
                    || name.equalsIgnoreCase("Notifications") || name.equalsIgnoreCase("Recordings")
                    || name.equalsIgnoreCase("MIUI") || name.equalsIgnoreCase("ColorOS")
                    || name.equalsIgnoreCase("Huawei") || name.equalsIgnoreCase("Honor")) {
                continue;
            }
            if (name.equalsIgnoreCase("FFRS")) {
                if (!results.contains(child)) results.add(child);
            } else if (depth < maxDepth) {
                shallowScanForFfrs(child, depth + 1, maxDepth, results, counter, maxEntries);
            }
        }
    }

    /** Candidate game folders, best first. The user puts the whole FFRS folder (main.nso + romfs) on the storage. */
    private File[] candidateGameDirs() {
        java.util.LinkedHashSet<File> list = new java.util.LinkedHashSet<File>();
        // Public roots come from Android, not a device model or a fixed SD UUID.
        java.util.LinkedHashSet<File> roots = new java.util.LinkedHashSet<File>();
        roots.add(Environment.getExternalStorageDirectory());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.os.storage.StorageManager manager =
                    (android.os.storage.StorageManager) getSystemService(STORAGE_SERVICE);
            if (manager != null) {
                for (android.os.storage.StorageVolume volume : manager.getStorageVolumes()) {
                    File root = volume.getDirectory();
                    if (root != null && (Environment.MEDIA_MOUNTED.equals(volume.getState())
                            || Environment.MEDIA_MOUNTED_READ_ONLY.equals(volume.getState()))) {
                        roots.add(root);
                    }
                }
            }
        }
        // Also discover storage volume roots across all Android versions via getExternalFilesDirs.
        for (File ext : getExternalFilesDirs(null)) {
            if (ext != null) {
                String path = ext.getAbsolutePath();
                int idx = path.indexOf("/Android/data");
                if (idx > 0) {
                    File r = new File(path.substring(0, idx));
                    if (r.isDirectory() && r.canRead()) roots.add(r);
                }
            }
        }
        // Direct examination of mounted storage locations (e.g. SD cards, USB OTG).
        File storageRoot = new File("/storage");
        if (storageRoot.isDirectory()) {
            File[] subs = storageRoot.listFiles();
            if (subs != null) {
                for (File s : subs) {
                    if (s != null && s.isDirectory() && s.canRead()) {
                        String name = s.getName();
                        if (!name.equals("self") && !name.equals("knox")) {
                            roots.add(s);
                        }
                    }
                }
            }
        }
        File mntMediaRw = new File("/mnt/media_rw");
        if (mntMediaRw.isDirectory()) {
            File[] subs = mntMediaRw.listFiles();
            if (subs != null) {
                for (File s : subs) {
                    if (s != null && s.isDirectory() && s.canRead()) {
                        roots.add(s);
                    }
                }
            }
        }

        // Bounded common paths: standard directory structures on internal/external volumes.
        String[] common = {
            "FFRS", "ffrs",
            "HandheldNativeLab/data", "HandheldNativeLab",
            "Games/FFRS", "games/FFRS", "Games/ffrs", "games/ffrs",
            "Download/FFRS", "download/FFRS", "Download/ffrs", "download/ffrs",
            "Documents/FFRS", "documents/FFRS", "Documents/ffrs", "documents/ffrs",
            "ROMs/FFRS", "roms/FFRS", "ROMs/ffrs", "roms/ffrs",
            "Switch/FFRS", "switch/FFRS", "Switch/ffrs", "switch/ffrs",
            "ROMs/Switch/FFRS", "roms/switch/FFRS"
        };
        for (File root : roots) {
            for (String child : common) list.add(new File(root, child));
            list.add(root); // Data copied directly to a removable volume root.
        }

        // App-specific external storage: works out-of-the-box without MANAGE_EXTERNAL_STORAGE permission.
        for (File ext : getExternalFilesDirs(null)) {
            if (ext != null) {
                list.add(new File(ext, "game"));
                list.add(new File(ext, "FFRS"));
                list.add(new File(ext, "ffrs"));
                list.add(ext);
            }
        }

        // Bounded shallow scan for FFRS directories located 1-2 levels down from roots.
        java.util.ArrayList<File> shallowFound = new java.util.ArrayList<File>();
        int[] counter = new int[]{0};
        for (File root : roots) {
            shallowScanForFfrs(root, 1, 2, shallowFound, counter, 64);
        }
        for (File f : shallowFound) list.add(f);

        // Retain development and baseline RG477M candidate directories.
        list.add(new File(RG477M_GAME_DIR));
        list.add(new File(DEFAULT_GAME_DIR));
        File tmp = new File("/data/local/tmp");
        if (tmp.isDirectory()) {
            File[] subs = tmp.listFiles();
            if (subs != null) {
                for (File s : subs) {
                    if (s != null && s.isDirectory() && s.getName().startsWith("ffrs-") && !list.contains(s)) {
                        list.add(s);
                    }
                }
            }
        }
        return list.toArray(new File[0]);
    }

    private String resolveGameDir() {
        String fromIntent = getIntent() == null ? null : getIntent().getStringExtra("game_dir");
        if (fromIntent != null && !fromIntent.isEmpty()) {
            Log.i(TAG, "resolveGameDir: intent override game_dir=" + fromIntent);
            return fromIntent;
        }
        if (dataInstaller != null && dataInstaller.managed) {
            String dir = dataInstaller.root == null ? null : dataInstaller.root.getAbsolutePath();
            if (dir != null) {
                Log.i(TAG, "resolveGameDir: managed installer root=" + dir);
                return dir;
            }
        }
        for (File d : candidateGameDirs()) {
            if (hasGame(d)) {
                String resolved = d.getAbsolutePath();
                Log.i(TAG, "resolveGameDir: autodiscovered game_dir=" + resolved);
                return resolved;
            }
        }
        Log.w(TAG, "resolveGameDir: no valid game directory found in candidates");
        return null;
    }

    private boolean allFilesAccess() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager();
    }

    private void buildSetupView() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(0xFF101418);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, pad);
        TextView t = new TextView(this);
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(18f);
        t.setGravity(Gravity.CENTER);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(t);
        box.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        Button grant = new Button(this);
        grant.setText("\u6388\u4e88\u6587\u4ef6\u8bbf\u95ee\u6743\u9650");
        grant.setOnClickListener(new SetupClick(this, 0));
        Button retry = new Button(this);
        retry.setText("\u91cd\u65b0\u68c0\u67e5\u6e38\u620f\u6570\u636e");
        retry.setOnClickListener(new SetupClick(this, 1));
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.topMargin = pad / 2;
        if (dataInstaller != null && dataInstaller.managed) {
            if (dataInstaller.directoryMode) {
                importButton = setupButton("允许读取游戏目录", 0, box);
                recoverButton = setupButton("重新查找并检查目录", 6, box);
            } else {
                importButton = setupButton("选择同目录的数据包", 2, box);
                storageButton = setupButton("切换导入位置", 3, box);
                recoverButton = setupButton("验证并恢复已导入版本", 4, box);
            }
            cancelButton = setupButton(dataInstaller.directoryMode ? "取消检查" : "取消导入", 5, box);
        } else {
            box.addView(grant, bp);
            box.addView(retry, bp);
        }
        // Always available: the player needs a way to hand the saves over
        // without a computer, whatever state the data check is in.
        setupButton("导出存档到 Download", 7, box);
        setupButton("从 Download 恢复存档", 8, box);
        box.setVisibility(View.GONE);
        box.setClickable(true);
        setupView = box;
        setupText = t;
        rootLayout.addView(box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private Button setupButton(String label, int action, LinearLayout box) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(new SetupClick(this, action));
        box.addView(button, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return button;
    }

    @Override public void onDataStateChanged() {
        if (isFinishing() || isDestroyed() || guestStarted) return;
        refreshSetup();
        if (!dataInstaller.busy && dataInstaller.root != null) recheckGame();
    }

    private void chooseDataBundle() {
        if (dataInstaller.busy) return;
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        pick.addCategory(Intent.CATEGORY_OPENABLE);
        pick.setType("*/*");
        pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivityForResult(pick, PICK_DATA_BUNDLE); }
        catch (android.content.ActivityNotFoundException e) {
            setupText.setText("此设备没有系统文件选择器，请先启用系统文件管理器。数据未改动。");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_DATA_BUNDLE && result == RESULT_OK && data != null && data.getData() != null)
            dataInstaller.install(data.getData());
    }

    /** Named listener (not anonymous/inner): d8 in this build setup rejects those. */
    private static final class SetupClick implements View.OnClickListener {
        private final GameActivity owner; private final int action;
        SetupClick(GameActivity o, int a) { owner = o; action = a; }
        @Override public void onClick(View v) {
            if (action == 0) owner.requestFileAccess();
            else if (action == 1) owner.recheckGame();
            else if (action == 2) owner.chooseDataBundle();
            else if (action == 3) owner.dataInstaller.cycleStorage();
            else if (action == 4) owner.dataInstaller.recover();
            else if (action == 5) owner.dataInstaller.cancel();
            else if (action == 6) owner.dataInstaller.rescanDirectory();
            else if (action == 7) owner.exportSaves();
            else if (action == 8) owner.restoreSave();
        }
    }

    void requestFileAccess() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } else {
                requestPermissions(new String[] { "android.permission.READ_EXTERNAL_STORAGE" }, 1);
            }
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)); }
            catch (Exception e2) { Log.w(TAG, "file access settings unavailable: " + e2.getMessage()); }
        }
    }

    void recheckGame() {
        if (guestStarted) return;
        startGuest();
    }

    private void refreshSetup() {
        if (setupView == null) return;
        if (guestStarted) { setupView.setVisibility(View.GONE); return; }
        if (dataInstaller != null && dataInstaller.managed) {
            setupText.setText("Handheld Native Lab · Preview\n\n" + dataInstaller.message
                    + "\n\n" + dataInstaller.storageText());
            importButton.setEnabled(!dataInstaller.busy);
            if (storageButton != null) storageButton.setEnabled(!dataInstaller.busy);
            recoverButton.setEnabled(!dataInstaller.busy);
            cancelButton.setVisibility(dataInstaller.busy ? View.VISIBLE : View.GONE);
            setupView.setVisibility(View.VISIBLE);
            return;
        }
        File ext = getExternalFilesDir(null);
        StringBuilder sb = new StringBuilder();
        sb.append("【最终幻想：共鸣 · 数据安装与自动发现】\n\n");

        File[] candidates = candidateGameDirs();
        java.util.ArrayList<File> partialDirs = new java.util.ArrayList<File>();
        for (File d : candidates) {
            if (d == null) continue;
            boolean nso = new File(d, "main.nso").canRead();
            boolean rom = new File(d, "romfs").isDirectory();
            if (nso || rom) partialDirs.add(d);
        }

        if (!partialDirs.isEmpty()) {
            for (File d : partialDirs) {
                boolean nso = new File(d, "main.nso").canRead();
                boolean rom = new File(d, "romfs").isDirectory();
                java.util.List<String> missing = findMissingPaks(d);
                if (nso && rom && !missing.isEmpty()) {
                    sb.append("⚠️ 【数据包不完整】发现目录：").append(d.getAbsolutePath()).append("\n");
                    sb.append("缺少以下关键 Pak 文件（位于 romfs/FFRS/Content/Paks/）：\n");
                    for (String name : missing) {
                        sb.append("   ❌ ").append(name).append("\n");
                    }
                    sb.append("请将缺失文件放入对应目录后，点击下方「重新检查游戏数据」。\n\n");
                } else if (!nso || !rom) {
                    sb.append("⚠️ 【发现部分文件】").append(d.getAbsolutePath())
                            .append("\n  main.nso: ").append(nso ? "✓ 正常" : "❌ 未找到")
                            .append("\n  romfs: ").append(rom ? "✓ 正常" : "❌ 未找到")
                            .append("\n请确保 FFRS 文件夹内同时包含 main.nso 与完整的 romfs/ 目录。\n\n");
                }
            }
        } else {
            sb.append("未在设备常见路径中检测到完整游戏数据。\n\n");
        }

        if (!allFilesAccess()) {
            sb.append("⚠️ 【尚未授予所有文件访问权限】\n");
            sb.append("Android 11+ 系统限制访问共享存储。\n");
            sb.append("若将游戏放在手机内置存储或外置存储卡，请点击下方「授予文件访问权限」按钮，在系统设置中允许本应用管理所有文件。\n\n");
        } else {
            sb.append("✓ 已获取「所有文件访问」权限。\n\n");
        }

        sb.append("【支持的数据放置路径】（拷入其一即可自动识别）：\n");
        sb.append("1. 内部存储根目录：\n   ").append(Environment.getExternalStorageDirectory().getAbsolutePath()).append("/FFRS\n");
        sb.append("2. 常用游戏目录：\n   ").append(Environment.getExternalStorageDirectory().getAbsolutePath()).append("/Games/FFRS\n");
        sb.append("3. 外置存储卡 / USB OTG：\n   <外置存储根目录>/FFRS 或 <外置存储根目录>/Games/FFRS\n");
        if (ext != null) {
            sb.append("4. 应用专属目录（免权限）：\n   ").append(ext.getAbsolutePath()).append("/game\n");
        }

        sb.append("\n检查时间：").append(new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date())).append("\n");
        sb.append("已检查候选路径：\n");
        int count = 0;
        for (File d : candidates) {
            if (d == null) continue;
            boolean nso = new File(d, "main.nso").canRead(), rom = new File(d, "romfs").isDirectory();
            sb.append(" • ").append(d.getAbsolutePath()).append(" [nso:").append(nso ? "✓" : "✗").append(" rom:").append(rom ? "✓" : "✗");
            if (nso && rom) {
                java.util.List<String> missing = findMissingPaks(d);
                if (!missing.isEmpty()) sb.append(" 缺Pak:").append(missing.size()).append("个");
                else sb.append(" 完整✓");
            }
            sb.append("]\n");
            if (++count >= 8 && partialDirs.isEmpty()) {
                sb.append(" • ... 其余 ").append(candidates.length - count).append(" 个候选路径\n");
                break;
            }
        }
        setupText.setText(sb.toString());
        setupView.setVisibility(View.VISIBLE);
    }
    /** Explicit Android port resource policy; logs/queries report actual owned budgets. */
    // Real startup exceeded the former 1 GiB diagnostic ceiling. RG477M
    // reports 12 GiB RAM with >8 GiB available; reserve a bounded 3 GiB
    // logical guest backing budget, reported truthfully through QueryMemoryInfo.
    private static final long GUEST_QUOTA_BYTES = 3221225472L;
    private static final long GUEST_STACK_BYTES = 2097152L;
    // Runtime page/ticket metadata: 16 MiB exhausted during real startup.
    // This is a bounded host bookkeeping pool, separate from guest backing quota.
    private static final long GUEST_RESOURCE_BYTES = 67108864L;

    /** Starts the owned guest on its own thread inside this app process. */
    private void startGuest() {
        if (dataInstaller != null && dataInstaller.managed && dataInstaller.busy) { refreshSetup(); return; }
        if (guestStarted || (getIntent() != null
                && !getIntent().getBooleanExtra("run_guest", true))) return;
        // Surface callbacks may arrive after onPause. A Surface alone does
        // not mean an interactive Activity owns a presentable window yet.
        android.os.PowerManager power =
                (android.os.PowerManager)getSystemService(POWER_SERVICE);
        Surface surface = surface_view == null ? null : surface_view.getHolder().getSurface();
        boolean interactive = power != null && power.isInteractive();
        boolean valid = surfaceReady && surface != null && surface.isValid()
                && surface_view.getWidth() > 0 && surface_view.getHeight() > 0;
        if (!resumed || !hasWindowFocus() || !interactive || !valid) {
            Log.i(TAG, "guest_start deferred resumed=" + resumed + " focused=" + hasWindowFocus()
                    + " interactive=" + interactive + " surfaceReady=" + surfaceReady
                    + " validSurface=" + valid);
            return;
        }
        String game_dir = resolveGameDir();
        if (game_dir == null) {
            Log.e(TAG, "guest_image_unreadable: no game folder found; showing setup screen");
            refreshSetup();
            return;
        }
        java.util.List<String> missingPaks = findMissingPaks(new File(game_dir));
        if (!missingPaks.isEmpty()) {
            Log.e(TAG, "guest_paks_missing in " + game_dir + ": " + missingPaks);
            refreshSetup();
            return;
        }
        String image = game_dir + "/main.nso";
        String romfs = game_dir + "/romfs";
        if (!new java.io.File(image).canRead()) {
            Log.e(TAG, "guest_image_unreadable path=" + image);
            refreshSetup();
            return;
        }
        if (!GUEST_START.begin()) {
            int state = GUEST_START.get();
            guestStarted = state == GuestStartState.STARTING || state == GuestStartState.STARTED;
            guestStartFailed = state == GuestStartState.FAILED;
            refreshSetup();
            return;
        }
        guestStarted = true;
        boolean managed = dataInstaller != null && dataInstaller.managed && dataInstaller.root != null
                && dataInstaller.root.getAbsolutePath().equals(game_dir);
        File files = managed ? dataInstaller.runtimeRoot : getExternalFilesDir(null);
        if (!CheatMenu.prepare(this, new File(image), files)) {
            GUEST_START.finish(false);
            guestStarted = false;
            guestStartFailed = true;
            refreshSetup();
            return;
        }
        String saveRoot = managed ? new File(getFilesDir(), "saves").getAbsolutePath() : null;
        boolean isolatedSave = getIntent() != null
                && getIntent().getBooleanExtra("isolated_regression_save", false);
        try {
            saveRoot = RegressionSaveRoot.select(saveRoot, isolatedSave,
                    (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0,
                    getFilesDir(), getIntent() == null ? null
                            : getIntent().getStringExtra("isolated_regression_resume"));
            if (isolatedSave && getIntent().getBooleanExtra("isolated_regression_seed", false)) {
                File original = resolveLiveSaveRoot(managed
                        ? new File(getFilesDir(), "saves").getAbsolutePath() : null, files);
                seedRegressionSave(original, new File(saveRoot));
                Log.i(TAG, "isolated regression save seeded root=" + saveRoot);
            }
        } catch (java.io.IOException | SecurityException e) {
            Log.e(TAG, "isolated regression save unavailable; guest start aborted", e);
            return;
        }
        if (isolatedSave) Log.i(TAG, "isolated regression save root=" + saveRoot);
        /* The guest derives its own save directory from the log directory when
         * no explicit root was given, so the export must look in the same
         * place the native side used. */
        liveSaveRoot = resolveLiveSaveRoot(saveRoot, files);
        Log.i(TAG, "live_save_root=" + (liveSaveRoot == null ? "null" : liveSaveRoot.getAbsolutePath()));
        guestStarted = true;
        Log.i(TAG, "guest_start hide_setup_view");
        if (setupView != null) setupView.setVisibility(View.GONE);
        Log.i(TAG, "guest_start setup_view_hidden");
        Log.i(TAG, "game_dir=" + game_dir);
        String op_mode = getIntent() == null ? null : getIntent().getStringExtra("operation_mode");
        /* The device profile names the rendering tier, and the guest applies that
         * tier only through its operation mode. Keep the marker in step with the
         * profile on every launch: a stale "1" from an old intent made the RG477M
         * handheld profile run docked and pick a 1024x576 DRS target instead of
         * the handheld one, which cost the airship scene about 25% of its frames. */
        if ((op_mode == null || op_mode.isEmpty()) && selectedDeviceProfile != null) {
            op_mode = selectedDeviceProfile.usesDockedRendering() ? "1" : "0";
        }
        if (op_mode != null && !op_mode.isEmpty() && files != null) {
            try {
                java.io.FileOutputStream fos = new java.io.FileOutputStream(new File(files, "oe-operation-mode"));
                fos.write(op_mode.getBytes());
                fos.close();
                Log.i(TAG, "operation_mode configured from intent: " + op_mode);
            } catch (Throwable t) {
                Log.w(TAG, "failed to persist operation_mode: " + t.getMessage());
            }
        }
        GameWindowNative.setProfileTargetFps(requestedGameFps(),
                selectedDeviceProfile.usesDockedRendering());
        runningRenderHeight = selectedRenderHeight();
        GameWindowNative.setDisplaySettings(selectedFrameRate(), runningRenderHeight);
        String log_path = files == null ? null : new File(files, "guest_boot.log").getAbsolutePath();
        Thread guest = new Thread(new GuestBootTask(image, romfs, log_path, saveRoot, getAssets(), files), "ffrs-guest");
        guest.start();
    }

    /** A named task, so the dexer sees a plain class and not an anonymous one. */
    private static final class GuestBootTask implements Runnable {
        private final String image;
        private final String romfs;
        private final String log_path, saveRoot;
        private final AssetManager assets;
        private final File runtime;
        GuestBootTask(String image, String romfs, String log_path, String saveRoot,
                      AssetManager assets, File runtime) {
            this.image = image;
            this.romfs = romfs;
            this.log_path = log_path;
            this.saveRoot = saveRoot;
            this.assets = assets;
            this.runtime = runtime;
        }
        @Override public void run() {
            long thread = -1;
            try {
                try (java.io.InputStream seed = assets.open("pipeline-warm-list.bin")) {
                    NativeDataBundle.stageApkPipelineWarmSeed(seed, runtime);
                } catch (java.io.FileNotFoundException missing) {
                    Log.i(TAG, "APK pipeline warm seed absent");
                } catch (java.io.IOException | SecurityException error) {
                    Log.w(TAG, "APK pipeline warm seed unavailable; continuing guest startup", error);
                }
                thread = saveRoot == null ? GameWindowNative.nativeStartGuest(image, romfs, log_path,
                        GUEST_QUOTA_BYTES, GUEST_STACK_BYTES, GUEST_RESOURCE_BYTES, new String[0])
                        : GameWindowNative.nativeStartInstalledGuest(image, romfs, log_path,
                        GUEST_QUOTA_BYTES, GUEST_STACK_BYTES, GUEST_RESOURCE_BYTES, new String[0], saveRoot);
            } catch (RuntimeException | LinkageError | OutOfMemoryError error) {
                Log.e(TAG, "guest_start native call failed", error);
            }
            Log.i(TAG, "guest_start thread=" + thread + " guest_in_app_process=true"
                    + " transcript=" + log_path);
            GUEST_START.finish(thread != -1);
            new Handler(Looper.getMainLooper()).post(new GuestStartChanged());
        }
    }

    /** Resolve the current Activity when the worker finishes, not the one it started with. */
    private static final class GuestStartChanged implements Runnable {
        @Override public void run() {
            GameActivity activity = currentActivity.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
            int state = GUEST_START.get();
            activity.guestStarted = state == GuestStartState.STARTING || state == GuestStartState.STARTED;
            activity.guestStartFailed = state == GuestStartState.FAILED;
            activity.refreshSetup();
            if (state == GuestStartState.STARTED) activity.startGuestWatch();
        }
    }

    private void startGuestWatch() {
        guestWatchHandler.removeCallbacks(guestWatch);
        guestWatchHandler.post(guestWatch);
    }

    private static final class GuestWatch implements Runnable {
        private final WeakReference<GameActivity> activity;
        GuestWatch(GameActivity owner) { activity = new WeakReference<GameActivity>(owner); }
        @Override public void run() {
            GameActivity owner = activity.get();
            if (owner == null || currentActivity.get() != owner || owner.isFinishing() || owner.isDestroyed()) return;
            int state = GameWindowNative.nativeGuestThreadState();
            if (state == 2 || state == 3) {
                owner.guestTerminalState = state;
                owner.refreshSetup();
            } else if (owner.guestStarted) owner.guestWatchHandler.postDelayed(this, 500);
        }
    }

    /** A named task, so the dexer sees a plain class and not an anonymous one. */
    private static final class VulkanProbeTask implements Runnable {
        @Override public void run() {
            int rc = GameWindowNative.nativeRunVulkanProbe();
            Log.i(TAG, "vulkan_probe rc=" + rc + " (host probe, not a game frame)");
        }
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (currentActivity.get() != this) return;
        Log.i(TAG, "surface_changed format=" + format
                + " width_px=" + width + " height_px=" + height);
        // A rotation can resize the existing Surface without replacing its pointer.
        // Publish a new generation so Vulkan rebuilds with the current aspect ratio.
        long[] window = GameWindowNative.setSurface(holder.getSurface());
        if (window != null) {
            Log.i(TAG, "window_readback present=" + window[0]
                    + " pointer=0x" + Long.toHexString(window[1])
                    + " width_px=" + window[2] + " height_px=" + window[3]
                    + " format=" + window[4] + " generation=" + window[5]);
        }
        if (!guestStarted) startGuest();
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        Log.i(TAG, "surface_destroyed entering");
        surfaceReady = false;
        if (surfaceOwner.get() == this) {
            GameWindowNative.clearSurface();
            surfaceOwner.clear();
            Log.i(TAG, "surface_destroyed native_window_cleared");
        }
    }

    private final Handler exitHandler = new Handler(Looper.getMainLooper());
    @Override public void run() {
        if (isFinishing() || isDestroyed()) return;
        if (GameWindowNative.hostExitReady(false)) finish();
        else exitHandler.postDelayed(this, 50);
    }
    @Override public void onBackPressed() {
        if (!guestStarted) {
            if (dataInstaller != null && dataInstaller.busy) dataInstaller.cancel();
            else finish();
            return;
        }
        if (GameWindowNative.hostExitReady(true)) finish();
        else { exitHandler.removeCallbacks(this); exitHandler.postDelayed(this, 50); }
    }

    @SuppressWarnings("deprecation")
    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (guestStarted && ((level >= TRIM_MEMORY_RUNNING_MODERATE && level < TRIM_MEMORY_UI_HIDDEN)
                || level >= TRIM_MEMORY_BACKGROUND)) {
            int severity = (level >= TRIM_MEMORY_RUNNING_CRITICAL && level < TRIM_MEMORY_UI_HIDDEN)
                    || level >= TRIM_MEMORY_MODERATE ? 2 : 1;
            GameWindowNative.requestMemoryTrim(severity);
            Log.i(TAG, "memory pressure trim level=" + level + " severity=" + severity);
        }
    }

    @SuppressWarnings("deprecation")
    @Override public void onLowMemory() {
        super.onLowMemory();
        if (guestStarted) GameWindowNative.requestMemoryTrim(2);
    }

    @Override protected void onStop() {
        Log.i(TAG, "lifecycle onStop");
        super.onStop();
    }

    @Override protected void onDestroy() {
        Log.i(TAG, "lifecycle onDestroy");
        exitHandler.removeCallbacks(this);
        guestWatchHandler.removeCallbacks(guestWatch);
        guestWatchHandler.removeCallbacks(fpsUpdate);
        if (dataInstaller != null) dataInstaller.detach(this);
        if (audioManager != null) audioManager.unregisterAudioDeviceCallback(audioCallback);
        if (surfaceOwner.get() == this) {
            GameWindowNative.clearSurface();
            surfaceOwner.clear();
        }
        if (currentActivity.get() == this) currentActivity.clear();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private DisplaySnapshot captureDisplaySnapshot() {
        // Measured on the UI thread with the same parameters the diagnostic
        // carrier already uses, so the two can be compared directly.
        DisplaySnapshot snapshot = new DisplaySnapshot();
        snapshot.captured_elapsed_realtime_ns = SystemClock.elapsedRealtimeNanos();
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        snapshot.density_dpi = metrics.densityDpi;
        snapshot.density = metrics.density;
        View content = findViewById(android.R.id.content);
        if (content != null) {
            snapshot.content_width_px = content.getWidth();
            snapshot.content_height_px = content.getHeight();
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                android.view.WindowMetrics window = getWindowManager().getCurrentWindowMetrics();
                Rect bounds = window.getBounds();
                snapshot.width_px = bounds.width();
                snapshot.height_px = bounds.height();
                snapshot.size_source = "WindowManager.currentWindowMetrics.bounds";
                Insets insets = window.getWindowInsets().getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                snapshot.inset_left_px = insets.left;
                snapshot.inset_top_px = insets.top;
                snapshot.inset_right_px = insets.right;
                snapshot.inset_bottom_px = insets.bottom;
                snapshot.insets_source = DisplaySnapshot.MODERN_INSETS_SOURCE;
                snapshot.insets_measured = true;
            } else {
                View decor = getWindow().getDecorView();
                snapshot.width_px = decor.getWidth();
                snapshot.height_px = decor.getHeight();
                snapshot.size_source = "Window.decorView.measured_bounds";
            }
        } catch (RuntimeException failure) {
            snapshot.error = "Window measurement: " + failure.toString();
        }
        try {
            Display display = Build.VERSION.SDK_INT >= 30
                    ? getDisplay() : getWindowManager().getDefaultDisplay();
            if (display != null) {
                snapshot.display_id = display.getDisplayId();
                snapshot.rotation = display.getRotation();
                snapshot.refresh_rate_hz = display.getRefreshRate();
                snapshot.current_mode_id = display.getMode().getModeId();
            }
        } catch (RuntimeException failure) {
            snapshot.error += " Display measurement: " + failure.toString();
        }
        return snapshot;
    }
}
