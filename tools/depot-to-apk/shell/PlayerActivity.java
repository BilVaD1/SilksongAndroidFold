package dev.silksong.shell;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

import com.unity3d.player.IUnityPlayerLifecycleEvents;
import com.unity3d.player.UnityPlayerForActivityOrService;

// Hosts the Unity player in an Activity.
//
// Unity ships an activity that does this, as a .java file in the Android
// player module, and the build used to compile it. That is Unity's code, and
// compiling it put it in our dex -- so the APK carried Unity-authored classes.
// The whole point of this port is that it ships nothing Unity-made: the engine,
// the player classes and the game are all fetched or built on the device from
// the user's own copy. So the activity is ours, written against the player's
// public API rather than derived from theirs.
//
// The API is small and entirely public: construct the player with a Context
// and a lifecycle-events callback, hand its FrameLayout to setContentView,
// and forward the Activity lifecycle to the matching player methods.
//
// Two details are not free choices:
//
//   - The field must be called mUnityPlayer. The engine's native side looks it
//     up on the activity by name, and Unity's own source carries a comment
//     saying as much. Renaming it compiles perfectly and fails at runtime.
//
//   - com.unity3d.player.* is not in this APK. These types resolve at runtime
//     from the dex the app builds on the device out of the player module it
//     downloads (see SilksongApp and UnityDex). They are on the compile
//     classpath here and nowhere in the shipped dex, which is exactly the
//     distinction that matters.
public class PlayerActivity extends Activity implements IUnityPlayerLifecycleEvents
{
    // Name fixed by the engine's native code. Do not rename.
    protected UnityPlayerForActivityOrService mUnityPlayer;
    private SecondaryDisplay secondaryDisplay;
    // The player's view sits in a root of ours rather than being the content
    // view itself, so that the on-screen controls can be drawn over it and,
    // half folded, the panel can sit beside it.
    private FrameLayout root;
    private TouchControlsView controls;
    private TabletopMode tabletop;
    private boolean controlsHiddenForPad;
    private InGameControlsEditor editor;
    // The engine paused by us for the in-game editor, not by the lifecycle.
    private boolean pausedForEdit;
    private boolean resumed;
    // Half folded upright (see TabletopMode): the orientation the engine asked
    // for is kept here and given back when the device is opened flat.
    private boolean upright;
    private int engineOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
    private final PadRumble padRumble = new PadRumble();

    @Override protected void onCreate(Bundle savedInstanceState)
    {
        super.onCreate(savedInstanceState);
        // Constructing the player is what starts the engine: it loads the
        // native libraries and brings up the render surface. Everything that
        // has to be in place first -- the staged libraries, the data package -- 
        // is done by GameActivity before it calls up into here.
        secondaryDisplay = new SecondaryDisplay(this);
        java.util.Map<String, String> settings = ShellSettings.read(this);
        // Before the player: the engine can only use a second display it
        // finds when it starts (see TabletopMode.createPanelDisplay).
        boolean tabletopWanted = ShellSettings.bool(settings, ShellSettings.TABLETOP, false)
            && ShellSettings.bool(settings, ShellSettings.DUAL_SCREEN, true)
            && TabletopMode.supported(this);
        android.hardware.display.VirtualDisplay panelDisplay =
            tabletopWanted ? TabletopMode.createPanelDisplay(this) : null;
        mUnityPlayer = new UnityPlayerForActivityOrService(this, this);
        FrameLayout game = mUnityPlayer.getFrameLayout();
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.addView(game, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        if (ShellSettings.bool(settings, ShellSettings.TOUCH_CONTROLS, false))
        {
            controls = new TouchControlsView(this);
            controls.setKeySink(this::injectKey);
            root.addView(controls, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                if (r - l != or - ol || b - t != ob - ot) root.post(this::loadControls);
            });
            editor = new InGameControlsEditor(this, root, controls, new InGameControlsEditor.Host()
            {
                @Override public void onEditingChanged(boolean editing)
                {
                    // Nothing can hurt Hornet while the controls are being moved.
                    if (mUnityPlayer == null) return;
                    if (editing && !pausedForEdit)
                    {
                        pausedForEdit = true;
                        mUnityPlayer.onPause();
                    }
                    else if (!editing && pausedForEdit)
                    {
                        pausedForEdit = false;
                        if (resumed) mUnityPlayer.onResume();
                    }
                }

                @Override public void reload() { loadControls(); }
            });
        }
        if (panelDisplay != null)
        {
            tabletop = new TabletopMode(this, root, game, secondaryDisplay, panelDisplay, new TabletopMode.Host()
            {
                @Override public void onTabletopChanged(boolean active) { loadControls(); }

                @Override public void setUprightAllowed(boolean allowed) { setUpright(allowed); }
            });
            if (controls != null) controls.setPassthrough(new PanelPassthrough());
        }

        setContentView(root);
        game.requestFocus();
    }

    /** The controls for the current posture, re-read so the editor's changes apply. */
    private void loadControls()
    {
        if (controls == null || root.getWidth() <= 0 || root.getHeight() <= 0) return;
        // Mid-edit (the window changed shape, say): keep what was moved so far.
        if (editor != null && editor.isEditing() && controls.getLayout() != null)
            controls.getLayout().save(this);
        TabletopGeometry geo = tabletop != null ? tabletop.geometry() : null;
        int w = root.getWidth(), h = root.getHeight();
        controls.setLayout(ControlsLayout.load(this,
            geo != null ? ControlsLayout.PROFILE_TABLETOP : ControlsLayout.PROFILE_NORMAL,
            w, h, geo));
    }

    /**
     * Unity sets the orientation itself, from native code through this
     * method (ResolutionConfigurator pins it to landscape either way up).
     * While half folded upright that request is remembered rather than
     * applied, and applied once the device is flat again.
     */
    @Override public void setRequestedOrientation(int requestedOrientation)
    {
        engineOrientation = requestedOrientation;
        if (!upright) super.setRequestedOrientation(requestedOrientation);
    }

    private void setUpright(boolean allowed)
    {
        if (upright == allowed) return;
        if (allowed) engineOrientation = getRequestedOrientation();
        upright = allowed;
        super.setRequestedOrientation(allowed
            ? ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR : engineOrientation);
    }

    private void injectKey(int keyCode, boolean down)
    {
        if (mUnityPlayer == null) return;
        long now = SystemClock.uptimeMillis();
        KeyEvent event = new KeyEvent(now, now, down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP,
            keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
            KeyEvent.FLAG_SOFT_KEYBOARD | KeyEvent.FLAG_KEEP_TOUCH_MODE, InputDevice.SOURCE_KEYBOARD);
        mUnityPlayer.injectEvent(event);
    }

    /** Fingers the controls had to take, handed on to the half-folded panel. */
    private final class PanelPassthrough implements TouchControlsView.Passthrough
    {
        @Override public boolean claims(float x, float y)
        {
            return tabletop != null && tabletop.isActive() && tabletop.panelRect().contains(x, y);
        }

        @Override public void touch(int id, int phase, float x, float y, long time)
        {
            RectF r = tabletop.panelRect();
            if (r.isEmpty()) return;
            secondaryDisplay.forwardPointer(id, phase,
                (x - r.left) / r.width(), (y - r.top) / r.height(), time);
        }

        @Override public void cancel(int id)
        {
            secondaryDisplay.forwardPointer(id, 4, 0f, 0f, SystemClock.uptimeMillis());
        }
    }

    /**
     * Called by DualScreenV2 through JNI: -1 when there is no foldable panel
     * (the second screen, if any, is a real one), 1 while the half-folded
     * panel is on screen, 0 while it is folded away.
     */
    public int getPanelState()
    {
        return tabletop != null ? tabletop.panelState() : -1;
    }

    /** Called by the resolution patch (AndroidWindow) through JNI, from Unity's thread. */
    public int[] getGameViewSize()
    {
        return tabletop != null ? tabletop.gameViewSize() : new int[] { 0, 0 };
    }

    // A physical controller in use: get the touch controls out of the way
    // until the screen is touched again.
    private void noticePad(android.view.InputEvent event)
    {
        if (controls == null || controlsHiddenForPad) return;
        if (editor != null && editor.isEditing()) return;
        int source = event.getSource();
        if ((source & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
            || (source & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK)
        {
            controlsHiddenForPad = true;
            controls.releaseAll();
            controls.setVisibility(View.GONE);
            if (editor != null) editor.setButtonVisible(false);
        }
    }

    // Controller events are watched on their way in rather than in onKeyDown:
    // the player's view takes most of them first, and onKeyDown only sees the
    // ones it leaves.
    @Override public boolean dispatchKeyEvent(KeyEvent event)
    {
        // Back while editing the controls is "Done", not a key for the game.
        if (editor != null && editor.isEditing() && event.getKeyCode() == KeyEvent.KEYCODE_BACK)
        {
            if (event.getAction() == KeyEvent.ACTION_UP) editor.finish(true);
            return true;
        }
        // A controller's key repeats never reach the player: see isControllerRepeat.
        if (isControllerRepeat(event.getAction(), event.getRepeatCount(), event.getSource(), event.getKeyCode()))
            return true;
        padRumble.notice(event);
        noticePad(event);
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event)
    {
        padRumble.notice(event);
        noticePad(event);
        return super.dispatchGenericMotionEvent(event);
    }

    /**
     * Called by AndroidRumble through JNI, from Unity's thread: the game's two
     * motor values for the controller in use. False when there is no
     * controller that can rumble, so the caller can use the phone instead.
     */
    public boolean playPadRumble(float large, float small)
    {
        return padRumble.play(large, small);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event)
    {
        if (controlsHiddenForPad && event.getActionMasked() == MotionEvent.ACTION_DOWN)
        {
            controlsHiddenForPad = false;
            controls.setVisibility(View.VISIBLE);
            if (editor != null) editor.setButtonVisible(true);
        }
        return super.dispatchTouchEvent(event);
    }

    @Override protected void onDestroy()
    {
        // Before super: the player tears down the native side, and the
        // Activity is still fully alive for that.
        if (secondaryDisplay != null) secondaryDisplay.onDestroy();
        if (mUnityPlayer != null) mUnityPlayer.destroy();
        // After the player: it must not be drawing to the panel when that goes.
        if (tabletop != null) tabletop.onDestroy();
        super.onDestroy();
    }

    @Override protected void onStart()
    {
        super.onStart();
        if (secondaryDisplay != null) secondaryDisplay.onStart();
        if (mUnityPlayer != null) mUnityPlayer.onStart();
    }

    @Override protected void onStop()
    {
        if (secondaryDisplay != null) secondaryDisplay.onStop();
        super.onStop();
        if (mUnityPlayer != null) mUnityPlayer.onStop();
    }

    // Called by the dual-screen patch through JNI, from Unity's thread.
    public void setSecondaryDisplayEnabled(boolean enabled)
    {
        secondaryDisplay.setEnabled(enabled);
    }

    public double[] pollSecondaryDisplayTouches()
    {
        return secondaryDisplay.poll();
    }

    @Override protected void onResume()
    {
        super.onResume();
        resumed = true;
        if (mUnityPlayer != null) mUnityPlayer.onResume();
        if (tabletop != null) tabletop.onResume();
        // Back from the editor, or from anywhere the layout could have changed.
        loadControls();
    }

    @Override protected void onPause()
    {
        super.onPause();
        resumed = false;
        // Leaving mid-edit keeps the edits. The engine is already paused if
        // the editor was open, and is not to be paused a second time.
        boolean alreadyPaused = pausedForEdit;
        if (editor != null) editor.finish(true);
        if (mUnityPlayer != null && !alreadyPaused) mUnityPlayer.onPause();
        if (tabletop != null) tabletop.onPause();
        if (controls != null) controls.releaseAll();
    }

    @Override protected void onNewIntent(Intent intent)
    {
        super.onNewIntent(intent);
        // The player reads the launch intent back off the activity, so this
        // has to be the current one before it is told about the change.
        setIntent(intent);
        if (mUnityPlayer != null) mUnityPlayer.newIntent(intent);
    }

    @Override public void onConfigurationChanged(Configuration newConfig)
    {
        super.onConfigurationChanged(newConfig);
        if (mUnityPlayer != null) mUnityPlayer.configurationChanged(newConfig);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus)
    {
        super.onWindowFocusChanged(hasFocus);
        if (mUnityPlayer != null) mUnityPlayer.windowFocusChanged(hasFocus);
    }

    @Override public void onRequestPermissionsResult(
        int requestCode, String[] permissions, int[] grantResults)
    {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (mUnityPlayer != null)
            mUnityPlayer.permissionResponse(this, requestCode, permissions, grantResults);
    }

    // Input. The render surface receives most events on its own, but events
    // that arrive at the Activity instead have to be handed over explicitly -- 
    // gamepad buttons and sticks in particular, which is the difference
    // between a controller working and appearing dead.

    // A controller's key repeats never reach the player (issue #17).
    //
    // Android repeats a held key: 400 ms after the press, then every 50 ms, a
    // fresh ACTION_DOWN stamped with the moment it was generated. Nothing here
    // wants them -- the game only asks whether a button is held, and InControl
    // makes its own repeats for menus -- and they do real harm. Unity's Input
    // System drops any pad event older than the last one it applied, and a
    // repeat generated just before the button is let go can reach it first
    // and look newer. The release is then thrown away: the button reads held
    // until the pad next reports anything, a tap turns into a charge slash,
    // and the next press is swallowed because the button is "already down".
    // On an AYN Thor, 15 of 42 releases timed just after a repeat stuck, and
    // none of those timed between repeats.
    //
    // Dropped in dispatchKeyEvent (above) rather than in onKeyDown: that sees
    // every key event for the window, including the ones the render surface
    // takes on its own and the ones SecondaryDisplay forwards from the second
    // screen. Keyboards keep theirs.
    static boolean isControllerRepeat(int action, int repeatCount, int source, int keyCode)
    {
        if (action != KeyEvent.ACTION_DOWN || repeatCount == 0) return false;
        boolean controller =
            (source & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (source & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        boolean gamepadButton =
            (keyCode >= KeyEvent.KEYCODE_BUTTON_A && keyCode <= KeyEvent.KEYCODE_BUTTON_MODE) ||
            (keyCode >= KeyEvent.KEYCODE_BUTTON_1 && keyCode <= KeyEvent.KEYCODE_BUTTON_16);
        return controller || gamepadButton;
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event)
    {
        return injected(event) || super.onKeyDown(keyCode, event);
    }

    @Override public boolean onKeyUp(int keyCode, KeyEvent event)
    {
        return injected(event) || super.onKeyUp(keyCode, event);
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event)
    {
        return injected(event) || super.onGenericMotionEvent(event);
    }

    @Override public boolean onTouchEvent(MotionEvent event)
    {
        return injected(event) || super.onTouchEvent(event);
    }

    private boolean injected(android.view.InputEvent event)
    {
        return mUnityPlayer != null && mUnityPlayer.injectEvent(event);
    }

    // IUnityPlayerLifecycleEvents. The engine calls these when it unloads or
    // quits itself, which is not the same as the Activity being destroyed.
    @Override public void onUnityPlayerUnloaded()
    {
        // Unloaded but not finished: the process stays, so drop to the
        // background rather than leaving a blank window in front of the user.
        moveTaskToBack(true);
    }

    @Override public void onUnityPlayerQuitted()
    {
        // The engine has finished shutting down. Nothing to add: the process
        // is on its way out and the Activity teardown is already running.
    }
}
