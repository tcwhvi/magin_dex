package tf;

import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.hardware.display.VirtualDisplay;
import android.os.Binder;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * MagicDex shell helper (runs as app_process under the shell uid).
 * Args: width height dpi appPid.
 *
 * Owns the virtual display directly, injects input events with proper MotionEvent
 * recycling, and exposes zero-fork Binder task operations (resize, focus, snapshot)
 * over IActivityTaskManager.
 *
 * Wire format (big endian):
 *   0    keycode     : [1B action][4B keycode][4B repeat][4B metaState]
 *   1    text        : [4B len][utf8 bytes]
 *   2    touch       : [1B action][8B pointerId][4B x][4B y][2B screenW][2B screenH]
 *                      [2B pressure][4B actionButton][4B buttons]
 *   3    scroll      : [4B x][4B y][2B screenW][2B screenH][2B hScroll][2B vScroll][4B buttons]
 *   17   resetVideo  : ignored
 *   0x60 refresh     : re-fetch the surface from the app and hand it to the display
 *   0x61 resizeTask  : [4B taskId][4B left][4B top][4B right][4B bottom]
 *   0x62 focusTask   : [4B taskId] (-1 = focus top visible task on virtual display)
 *   0x63 queryTasks  : [4B seq][4B targetDisplayId]
 */
public final class Helper {
    private static final int TYPE_INJECT_KEYCODE = 0;
    private static final int TYPE_INJECT_TEXT = 1;
    private static final int TYPE_INJECT_TOUCH_EVENT = 2;
    private static final int TYPE_INJECT_SCROLL_EVENT = 3;
    private static final int TYPE_RESET_VIDEO = 17;
    private static final int TYPE_SURFACE_REFRESH = 0x60;
    private static final int TYPE_RESIZE_TASK = 0x61;
    private static final int TYPE_FOCUS_TASK = 0x62;
    private static final int TYPE_QUERY_TASKS = 0x63;

    private static final int POINTER_ID_MOUSE = -1;
    private static final int POINTER_ID_PHYSICAL_MOUSE = -2;

    private static final int INJECT_MODE_ASYNC = 0;
    private static final int DEFAULT_DEVICE_ID = 0;
    /** ActivityTaskManager.RESIZE_MODE_FORCED (matches `am task resize`). */
    private static final int RESIZE_MODE_FORCED = 2;

    private static final Object outLock = new Object();

    private static Context systemContext;
    private static Object inputManager;
    private static Method injectInputEventMethod;
    private static Method setDisplayIdMethod;
    private static Method setActionButtonMethod;

    // -- IActivityTaskManager Binder bridge -----------------------------------------
    private static Object atmService;
    private static Method atmResizeTaskMethod;
    private static Method atmSetFocusedTaskMethod;
    private static Method atmGetTasksMethod;
    private static int atmGetTasksArity = 0;
    private static boolean atmQueryUnsupported = false;
    private static boolean atmResizeUnsupported = false;

    private static Field tiTaskIdField;
    private static Field tiDisplayIdField;
    private static Field tiIsVisibleField;
    private static Field tiIsMinimizedField;
    private static boolean tiIsMinimizedChecked = false;
    private static Field tiTopActivityField;
    private static Field tiBaseActivityField;
    private static Field tiBaseIntentField;
    private static Field tiConfigField;
    private static Field cfgWinCfgField;
    private static Method winCfgGetBoundsMethod;
    private static Method winCfgGetModeMethod;
    private static Method winCfgGetActTypeMethod;

    private static VirtualDisplay virtualDisplay;
    private static int displayId = -1;

    private static long lastTouchDown;
    private static final PointersState pointersState = new PointersState();
    private static final MotionEvent.PointerProperties[] pointerProperties =
            new MotionEvent.PointerProperties[PointersState.MAX_POINTERS];
    private static final MotionEvent.PointerCoords[] pointerCoords =
            new MotionEvent.PointerCoords[PointersState.MAX_POINTERS];
    private static final KeyCharacterMap charMap = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);

    private static void outPrintln(String line) {
        synchronized (outLock) {
            System.out.println(line);
            System.out.flush();
        }
    }

    private static void log(String s) {
        outPrintln("H " + s);
    }

    private static void prepareMainLooper() {
        android.os.Looper.prepare();
        synchronized (android.os.Looper.class) {
            try {
                Field field = android.os.Looper.class.getDeclaredField("sMainLooper");
                field.setAccessible(true);
                field.set(null, android.os.Looper.myLooper());
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }
    }

    public static void main(String[] args) {
        try {
            prepareMainLooper();
            int w = Integer.parseInt(args[0]);
            int h = Integer.parseInt(args[1]);
            int dpi = Integer.parseInt(args[2]);
            final int appPid = args.length > 3 ? Integer.parseInt(args[3]) : -1;
            for (int i = 0; i < PointersState.MAX_POINTERS; i++) {
                MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
                props.toolType = MotionEvent.TOOL_TYPE_FINGER;
                pointerProperties[i] = props;
                pointerCoords[i] = new MotionEvent.PointerCoords();
            }
            bootContext();
            initTaskManager();
            acquireProvider();
            Surface initial = fetchSurface();
            log("initial surface=" + (initial != null));
            virtualDisplay = createDisplay(initial, w, h, dpi);
            displayId = virtualDisplay.getDisplay().getDisplayId();
            outPrintln("MAGICDEX_DISPLAY " + displayId);
            initInput();
            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (virtualDisplay != null) virtualDisplay.release();
                    } catch (Throwable ignored) {
                    }
                }
            }));
            if (appPid > 0) {
                Thread wd = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        FileProcWatcher.watch(appPid);
                    }
                }, "app-watchdog");
                wd.setDaemon(true);
                wd.start();
            }
            if (initial == null) watchSurface();
            loop();
            try {
                if (virtualDisplay != null) virtualDisplay.release();
            } catch (Throwable ignored) {
            }
            log("exit");
        } catch (Throwable t) {
            outPrintln("MAGICDEX_DISPLAY -1");
            log("fatal " + t);
            t.printStackTrace();
        }
    }

    private static final class FileProcWatcher {
        static void watch(int appPid) {
            java.io.File proc = new java.io.File("/proc/" + appPid);
            while (true) {
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException e) {
                    return;
                }
                if (!proc.exists()) {
                    log("app process gone");
                    try {
                        if (virtualDisplay != null) virtualDisplay.release();
                    } catch (Throwable ignored) {
                    }
                    System.exit(0);
                }
            }
        }
    }

    /** While no surface is attached yet, poll the app until one shows up. */
    private static void watchSurface() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < 200; i++) {
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException e) {
                        return;
                    }
                    Surface s = fetchSurface();
                    if (s != null) {
                        log("surface appeared");
                        applySurface(s);
                        return;
                    }
                }
                log("no surface after 50s");
            }
        }, "surface-watch");
        t.setDaemon(true);
        t.start();
    }

    private static void applySurface(Surface s) {
        try {
            if (virtualDisplay != null) virtualDisplay.setSurface(s);
        } catch (Throwable t) {
            log("setSurface failed: " + t);
        }
    }

    // -- Booting a usable context in app_process ------------------------------------

    private static void bootContext() throws Exception {
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Constructor<?> ctor = atClass.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object at = ctor.newInstance();
        Field currentField = atClass.getDeclaredField("sCurrentActivityThread");
        currentField.setAccessible(true);
        currentField.set(null, at);
        Field systemThreadField = atClass.getDeclaredField("mSystemThread");
        systemThreadField.setAccessible(true);
        systemThreadField.setBoolean(at, true);
        try {
            Class<?> ccClass = Class.forName("android.app.ConfigurationController");
            Class<?> atiClass = Class.forName("android.app.ActivityThreadInternal");
            Constructor<?> ccCtor = ccClass.getDeclaredConstructor(atiClass);
            ccCtor.setAccessible(true);
            Object cc = ccCtor.newInstance(at);
            Field f = atClass.getDeclaredField("mConfigurationController");
            f.setAccessible(true);
            f.set(at, cc);
        } catch (Throwable t) {
            log("no ConfigurationController: " + t);
        }
        try {
            Class<?> abdClass = Class.forName("android.app.ActivityThread$AppBindData");
            Constructor<?> abdCtor = abdClass.getDeclaredConstructor();
            abdCtor.setAccessible(true);
            Object abd = abdCtor.newInstance();
            ApplicationInfo ai = new ApplicationInfo();
            ai.packageName = "com.android.shell";
            Field appInfoField = abdClass.getDeclaredField("appInfo");
            appInfoField.setAccessible(true);
            appInfoField.set(abd, ai);
            Field boundField = atClass.getDeclaredField("mBoundApplication");
            boundField.setAccessible(true);
            boundField.set(at, abd);
        } catch (Throwable t) {
            log("no AppBindData: " + t);
        }
        Method getSystemContext = atClass.getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        systemContext = (Context) getSystemContext.invoke(at);
        log("context=" + (systemContext != null));
    }

    // -- IActivityTaskManager Binder initialization & operations --------------------

    private static Field findField(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static void initTaskManager() {
        try {
            Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
            atmService = atmClass.getMethod("getService").invoke(null);
            if (atmService == null) return;
            Class<?> svcCls = atmService.getClass();
            try {
                atmResizeTaskMethod = svcCls.getMethod("resizeTask", int.class, Rect.class, int.class);
                atmResizeTaskMethod.setAccessible(true);
            } catch (NoSuchMethodException e) {
                atmResizeUnsupported = true;
            }
            try {
                atmSetFocusedTaskMethod = svcCls.getMethod("setFocusedRootTask", int.class);
                atmSetFocusedTaskMethod.setAccessible(true);
            } catch (NoSuchMethodException e) {
                try {
                    atmSetFocusedTaskMethod = svcCls.getMethod("setFocusedTask", int.class);
                    atmSetFocusedTaskMethod.setAccessible(true);
                } catch (NoSuchMethodException ignored) {
                }
            }
            for (Method m : svcCls.getMethods()) {
                if (!m.getName().equals("getTasks")) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 4 && p[0] == int.class && p[1] == boolean.class
                        && p[2] == boolean.class && p[3] == int.class) {
                    atmGetTasksMethod = m;
                    atmGetTasksArity = 4;
                    break;
                } else if (p.length == 3 && p[0] == int.class && p[1] == boolean.class
                        && p[2] == boolean.class && atmGetTasksArity < 3) {
                    atmGetTasksMethod = m;
                    atmGetTasksArity = 3;
                } else if (p.length == 1 && p[0] == int.class && atmGetTasksArity < 1) {
                    atmGetTasksMethod = m;
                    atmGetTasksArity = 1;
                }
            }
            if (atmGetTasksMethod == null) {
                atmQueryUnsupported = true;
            }
            log("atm ready resize=" + (atmResizeTaskMethod != null)
                    + " focus=" + (atmSetFocusedTaskMethod != null)
                    + " getTasks=" + atmGetTasksArity);
        } catch (Throwable t) {
            log("atm unavailable: " + t);
            atmQueryUnsupported = true;
            atmResizeUnsupported = true;
        }
    }

    private static void resizeTaskBinder(int taskId, int l, int t, int r, int b) {
        if (!atmResizeUnsupported && atmService != null && atmResizeTaskMethod != null) {
            try {
                atmResizeTaskMethod.invoke(atmService, taskId, new Rect(l, t, r, b), RESIZE_MODE_FORCED);
                return;
            } catch (Throwable err) {
                log("resizeTask binder err: " + err);
                atmResizeUnsupported = true;
            }
        }
        outPrintln("MAGICDEX_BINDER_FALLBACK resize " + taskId + " " + l + " " + t + " " + r + " " + b);
    }

    private static void focusTaskBinder(int taskId) {
        if (atmService != null && atmSetFocusedTaskMethod != null) {
            try {
                int target = taskId;
                if (target < 0 && displayId > 0 && !atmQueryUnsupported && atmGetTasksMethod != null) {
                    target = topVisibleTaskIdOnDisplay(displayId);
                }
                if (target >= 0) {
                    atmSetFocusedTaskMethod.invoke(atmService, target);
                    return;
                }
            } catch (Throwable err) {
                log("focusTask binder err: " + err);
            }
        }
        // Fallback when taskId < 0 (restoreInputFocus): harmless unknown key nudges display focus.
        if (taskId < 0) {
            injectKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_UNKNOWN, 0, 0);
            injectKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_UNKNOWN, 0, 0);
        } else {
            outPrintln("MAGICDEX_BINDER_FALLBACK focus " + taskId);
        }
    }

    private static List<?> fetchRawTasks(int targetDisplayId) throws Exception {
        if (atmGetTasksArity == 4) {
            return (List<?>) atmGetTasksMethod.invoke(atmService, 64, false, false, targetDisplayId);
        } else if (atmGetTasksArity == 3) {
            return (List<?>) atmGetTasksMethod.invoke(atmService, 64, false, false);
        } else {
            return (List<?>) atmGetTasksMethod.invoke(atmService, 64);
        }
    }

    private static void ensureTaskInfoFields(Class<?> tiCls) throws Exception {
        if (tiTaskIdField == null) {
            tiTaskIdField = findField(tiCls, "taskId");
            tiDisplayIdField = findField(tiCls, "displayId");
            tiIsVisibleField = findField(tiCls, "isVisible");
            if (tiIsVisibleField == null) tiIsVisibleField = findField(tiCls, "visible");
            tiTopActivityField = findField(tiCls, "topActivity");
            tiBaseActivityField = findField(tiCls, "baseActivity");
            tiBaseIntentField = findField(tiCls, "baseIntent");
            tiConfigField = findField(tiCls, "configuration");
        }
        if (!tiIsMinimizedChecked) {
            tiIsMinimizedChecked = true;
            tiIsMinimizedField = findField(tiCls, "isMinimized");
        }
    }

    private static int topVisibleTaskIdOnDisplay(int targetDisplayId) {
        try {
            List<?> raw = fetchRawTasks(targetDisplayId);
            if (raw == null || raw.isEmpty()) return -1;
            for (Object ti : raw) {
                if (ti == null) continue;
                ensureTaskInfoFields(ti.getClass());
                if (tiDisplayIdField != null && tiDisplayIdField.getInt(ti) != targetDisplayId) continue;
                boolean vis = tiIsVisibleField != null && tiIsVisibleField.getBoolean(ti);
                if (vis && tiTaskIdField != null) {
                    return tiTaskIdField.getInt(ti);
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static void queryTasksBinder(int seq, int targetDisplayId) {
        if (atmQueryUnsupported || atmService == null || atmGetTasksMethod == null) {
            outPrintln("MAGICDEX_TASKS_UNSUPPORTED");
            return;
        }
        try {
            List<?> list = fetchRawTasks(targetDisplayId);
            StringBuilder sb = new StringBuilder(256);
            if (list != null) {
                for (Object ti : list) {
                    if (ti == null) continue;
                    ensureTaskInfoFields(ti.getClass());
                    if (tiTaskIdField == null || tiDisplayIdField == null || tiConfigField == null) {
                        atmQueryUnsupported = true;
                        outPrintln("MAGICDEX_TASKS_UNSUPPORTED");
                        return;
                    }
                    int dId = tiDisplayIdField.getInt(ti);
                    if (dId != targetDisplayId) continue;
                    int tId = tiTaskIdField.getInt(ti);
                    boolean vis = tiIsVisibleField == null || tiIsVisibleField.getBoolean(ti);
                    boolean min = tiIsMinimizedField != null && tiIsMinimizedField.getBoolean(ti);

                    ComponentName comp = tiTopActivityField != null
                            ? (ComponentName) tiTopActivityField.get(ti) : null;
                    if (comp == null && tiBaseActivityField != null) {
                        comp = (ComponentName) tiBaseActivityField.get(ti);
                    }
                    if (comp == null && tiBaseIntentField != null) {
                        Intent base = (Intent) tiBaseIntentField.get(ti);
                        if (base != null) comp = base.getComponent();
                    }
                    if (comp == null) continue;

                    Configuration cfg = (Configuration) tiConfigField.get(ti);
                    if (cfg == null) continue;
                    if (cfgWinCfgField == null) {
                        cfgWinCfgField = findField(Configuration.class, "windowConfiguration");
                        if (cfgWinCfgField == null) {
                            atmQueryUnsupported = true;
                            outPrintln("MAGICDEX_TASKS_UNSUPPORTED");
                            return;
                        }
                    }
                    Object winCfg = cfgWinCfgField.get(cfg);
                    if (winCfg == null) continue;
                    if (winCfgGetBoundsMethod == null) {
                        Class<?> wcCls = winCfg.getClass();
                        winCfgGetBoundsMethod = wcCls.getMethod("getBounds");
                        winCfgGetModeMethod = wcCls.getMethod("getWindowingMode");
                        winCfgGetActTypeMethod = wcCls.getMethod("getActivityType");
                    }
                    Rect b = (Rect) winCfgGetBoundsMethod.invoke(winCfg);
                    int mode = ((Integer) winCfgGetModeMethod.invoke(winCfg)).intValue();
                    int actType = ((Integer) winCfgGetActTypeMethod.invoke(winCfg)).intValue();

                    int l = b != null ? b.left : 0;
                    int t = b != null ? b.top : 0;
                    int r = b != null ? b.right : 0;
                    int bot = b != null ? b.bottom : 0;
                    boolean freeform = (mode == 5);
                    boolean home = (actType == 2);

                    if (sb.length() > 0) sb.append(';');
                    sb.append(tId).append('|')
                            .append(comp.getPackageName()).append('|')
                            .append(comp.getShortClassName()).append('|')
                            .append(l).append(',').append(t).append(',').append(r).append(',').append(bot).append('|')
                            .append(vis ? '1' : '0').append('|')
                            .append(min ? '1' : '0').append('|')
                            .append(freeform ? '1' : '0').append('|')
                            .append(home ? '1' : '0');
                }
            }
            outPrintln("MAGICDEX_TASKS " + seq + " " + targetDisplayId + " " + sb.toString());
        } catch (Throwable t) {
            log("queryTasks binder err: " + t);
            atmQueryUnsupported = true;
            outPrintln("MAGICDEX_TASKS_UNSUPPORTED");
        }
    }

    private static final class ShellContext extends ContextWrapper {
        ShellContext(Context base) {
            super(base);
        }

        @Override
        public String getPackageName() {
            return "com.android.shell";
        }

        @Override
        public String getOpPackageName() {
            return "com.android.shell";
        }
    }

    // -- Virtual display -------------------------------------------------------------

    private static VirtualDisplay createDisplay(Surface surface, int w, int h, int dpi) throws Exception {
        Class<?> dmClass = Class.forName("android.hardware.display.DisplayManager");
        Constructor<?> ctor = dmClass.getDeclaredConstructor(Context.class);
        ctor.setAccessible(true);
        Object dm = ctor.newInstance(new ShellContext(systemContext));
        int flags = 1 /* PUBLIC */ | 2 /* PRESENTATION */ | 8 /* OWN_CONTENT_ONLY */
                | 64 /* SUPPORTS_TOUCH */ | 128 /* ROTATES_WITH_CONTENT */
                | 256 /* DESTROY_CONTENT_ON_REMOVAL */ | 1024 /* TRUSTED */
                | 2048 /* OWN_DISPLAY_GROUP */ | 4096 /* ALWAYS_UNLOCKED */
                | 8192 /* TOUCH_FEEDBACK_DISABLED */ | 16384 /* OWN_FOCUS */
                | 32768 /* DEVICE_DISPLAY_GROUP */;
        Method m = dmClass.getMethod("createVirtualDisplay", String.class, int.class, int.class, int.class, Surface.class, int.class);
        return (VirtualDisplay) m.invoke(dm, "magicdex", w, h, dpi, surface, flags);
    }

    // -- The app's surface bridge (ContentProviderExternal) ---------------------------

    private static Object provider;
    private static Method providerCallMethod;
    private static final Object attributionSource = new android.content.AttributionSource.Builder(2000)
            .setPackageName("com.android.shell").build();

    private static void acquireProvider() throws Exception {
        Class<?> amClass = Class.forName("android.app.ActivityManager");
        Object am = amClass.getMethod("getService").invoke(null);
        IBinder token = new Binder();
        Object holder;
        try {
            Method m = am.getClass().getMethod("getContentProviderExternal",
                    String.class, int.class, IBinder.class, String.class);
            holder = m.invoke(am, "com.magicdex.surfacebridge", 0, token, null);
        } catch (NoSuchMethodException e) {
            Method m = am.getClass().getMethod("getContentProviderExternal",
                    String.class, int.class, IBinder.class);
            holder = m.invoke(am, "com.magicdex.surfacebridge", 0, token);
        }
        if (holder == null) {
            log("provider holder null");
            return;
        }
        Field f = holder.getClass().getDeclaredField("provider");
        f.setAccessible(true);
        provider = f.get(holder);
        log("provider=" + (provider != null));
    }

    private static Surface fetchSurface() {
        if (provider == null) {
            return null;
        }
        try {
            if (providerCallMethod == null) {
                providerCallMethod = provider.getClass().getMethod("call",
                        android.content.AttributionSource.class, String.class, String.class, String.class,
                        android.os.Bundle.class);
            }
            android.os.Bundle res = (android.os.Bundle) providerCallMethod.invoke(provider, attributionSource,
                    "com.magicdex.surfacebridge", "getSurface", null, null);
            if (res == null || !res.getBoolean("ok")) {
                return null;
            }
            res.setClassLoader(Surface.class.getClassLoader());
            Surface s = (Surface) res.getParcelable("surface");
            return (s != null && s.isValid()) ? s : null;
        } catch (Throwable t) {
            log("fetchSurface: " + t + (t.getCause() != null ? " cause=" + t.getCause() : ""));
            return null;
        }
    }

    // -- Input injection -------------------------------------------------------------

    private static void initInput() throws Exception {
        inputManager = systemContext.getSystemService("input");
        Class<?> imClass = Class.forName("android.hardware.input.InputManager");
        injectInputEventMethod = imClass.getMethod("injectInputEvent", InputEvent.class, int.class);
        injectInputEventMethod.setAccessible(true);
        setDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
        setDisplayIdMethod.setAccessible(true);
        setActionButtonMethod = MotionEvent.class.getMethod("setActionButton", int.class);
        setActionButtonMethod.setAccessible(true);
        log("input ready");
    }

    private static boolean injectEvent(InputEvent ev) {
        try {
            if (displayId != 0) {
                setDisplayIdMethod.invoke(ev, displayId);
            }
            injectInputEventMethod.invoke(inputManager, ev, INJECT_MODE_ASYNC);
            return true;
        } catch (Throwable t) {
            log("inject: " + t);
            return false;
        }
    }

    private static boolean injectAndRecycle(MotionEvent ev) {
        try {
            return injectEvent(ev);
        } finally {
            ev.recycle();
        }
    }

    private static void injectKeyEvent(int action, int keyCode, int repeat, int metaState) {
        long now = SystemClock.uptimeMillis();
        KeyEvent event = new KeyEvent(now, now, action, keyCode, repeat, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                InputDevice.SOURCE_KEYBOARD);
        injectEvent(event);
    }

    private static void injectText(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            KeyEvent[] events = charMap.getEvents(new char[]{c});
            if (events == null) {
                continue;
            }
            for (KeyEvent e : events) {
                injectEvent(e);
            }
        }
    }

    private static void injectTouch(int action, long pointerId, int x, int y, float pressure, int actionButton, int buttons) {
        long now = SystemClock.uptimeMillis();
        int pointerIndex = pointersState.getPointerIndex(pointerId);
        if (pointerIndex == -1) {
            log("too many pointers");
            return;
        }
        Pointer pointer = pointersState.get(pointerIndex);
        pointer.setPoint(x, y);
        pointer.setPressure(pressure);

        int source;
        boolean activeSecondaryButtons = ((actionButton | buttons) & ~MotionEvent.BUTTON_PRIMARY) != 0;
        boolean physicalMouse = pointerId == POINTER_ID_PHYSICAL_MOUSE;
        if (physicalMouse || (pointerId == POINTER_ID_MOUSE && (action == MotionEvent.ACTION_HOVER_MOVE || activeSecondaryButtons))) {
            pointerProperties[pointerIndex].toolType = MotionEvent.TOOL_TYPE_MOUSE;
            source = InputDevice.SOURCE_MOUSE;
            pointer.setUp(buttons == 0);
        } else {
            pointerProperties[pointerIndex].toolType = MotionEvent.TOOL_TYPE_FINGER;
            source = InputDevice.SOURCE_TOUCHSCREEN;
            buttons = 0;
            pointer.setUp(action == MotionEvent.ACTION_UP);
        }

        int pointerCount = pointersState.update(pointerProperties, pointerCoords);
        if (pointerCount == 1) {
            if (action == MotionEvent.ACTION_DOWN) {
                lastTouchDown = now;
            }
        } else {
            if (action == MotionEvent.ACTION_UP) {
                action = MotionEvent.ACTION_POINTER_UP | (pointerIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            } else if (action == MotionEvent.ACTION_DOWN) {
                action = MotionEvent.ACTION_POINTER_DOWN | (pointerIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            }
        }

        if (source == InputDevice.SOURCE_MOUSE) {
            if (action == MotionEvent.ACTION_DOWN) {
                if (actionButton == buttons) {
                    MotionEvent downEvent = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_DOWN, pointerCount,
                            pointerProperties, pointerCoords, 0, buttons, 1f, 1f, DEFAULT_DEVICE_ID, 0, source, 0);
                    if (!injectAndRecycle(downEvent)) {
                        return;
                    }
                }
                MotionEvent pressEvent = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_BUTTON_PRESS, pointerCount,
                        pointerProperties, pointerCoords, 0, buttons, 1f, 1f, DEFAULT_DEVICE_ID, 0, source, 0);
                try {
                    setActionButtonMethod.invoke(pressEvent, actionButton);
                } catch (Throwable t) {
                    pressEvent.recycle();
                    log("setActionButton: " + t);
                    return;
                }
                injectAndRecycle(pressEvent);
                return;
            }
            if (action == MotionEvent.ACTION_UP) {
                MotionEvent releaseEvent = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_BUTTON_RELEASE, pointerCount,
                        pointerProperties, pointerCoords, 0, buttons, 1f, 1f, DEFAULT_DEVICE_ID, 0, source, 0);
                try {
                    setActionButtonMethod.invoke(releaseEvent, actionButton);
                } catch (Throwable t) {
                    releaseEvent.recycle();
                    log("setActionButton: " + t);
                    return;
                }
                if (!injectAndRecycle(releaseEvent)) {
                    return;
                }
                if (buttons == 0) {
                    MotionEvent upEvent = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_UP, pointerCount,
                            pointerProperties, pointerCoords, 0, buttons, 1f, 1f, DEFAULT_DEVICE_ID, 0, source, 0);
                    injectAndRecycle(upEvent);
                }
                return;
            }
        }

        MotionEvent event = MotionEvent.obtain(lastTouchDown, now, action, pointerCount, pointerProperties, pointerCoords,
                0, buttons, 1f, 1f, DEFAULT_DEVICE_ID, 0, source, 0);
        injectAndRecycle(event);
    }

    private static void injectScroll(int x, int y, float hScroll, float vScroll, int buttons) {
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties props = pointerProperties[0];
        props.id = 0;
        MotionEvent.PointerCoords coords = pointerCoords[0];
        coords.x = x;
        coords.y = y;
        coords.setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll);
        coords.setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll);
        MotionEvent event = MotionEvent.obtain(lastTouchDown, now, MotionEvent.ACTION_SCROLL, 1, pointerProperties, pointerCoords,
                0, buttons, 1f, 1f, DEFAULT_DEVICE_ID, 0, InputDevice.SOURCE_MOUSE, 0);
        injectAndRecycle(event);
    }

    // -- Main loop --------------------------------------------------------------------

    private static void loop() throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(FileDescriptor.in)));
        while (true) {
            int type = in.read();
            if (type < 0) {
                break;
            }
            switch (type) {
                case TYPE_INJECT_KEYCODE: {
                    int action = in.readByte();
                    int keycode = in.readInt();
                    int repeat = in.readInt();
                    int metaState = in.readInt();
                    injectKeyEvent(action, keycode, repeat, metaState);
                    break;
                }
                case TYPE_INJECT_TEXT: {
                    int len = in.readInt();
                    if (len < 0 || len > 16384) {
                        log("bad text len " + len);
                        return;
                    }
                    byte[] b = new byte[len];
                    in.readFully(b);
                    injectText(new String(b, "UTF-8"));
                    break;
                }
                case TYPE_INJECT_TOUCH_EVENT: {
                    int action = in.readByte();
                    long pointerId = in.readLong();
                    int x = in.readInt();
                    int y = in.readInt();
                    in.readShort();
                    in.readShort();
                    short rawPressure = in.readShort();
                    int pressureU = rawPressure & 0xffff;
                    float pressure = pressureU == 0xffff ? 1f : (pressureU / 0x1p16f);
                    int actionButton = in.readInt();
                    int buttons = in.readInt();
                    injectTouch(action, pointerId, x, y, pressure, actionButton, buttons);
                    break;
                }
                case TYPE_INJECT_SCROLL_EVENT: {
                    int x = in.readInt();
                    int y = in.readInt();
                    in.readShort();
                    in.readShort();
                    short rawH = in.readShort();
                    short rawV = in.readShort();
                    float hScroll = (rawH == 0x7fff ? 1f : rawH / 0x1p15f) * 16f;
                    float vScroll = (rawV == 0x7fff ? 1f : rawV / 0x1p15f) * 16f;
                    int buttons = in.readInt();
                    injectScroll(x, y, hScroll, vScroll, buttons);
                    break;
                }
                case TYPE_RESET_VIDEO:
                    break;
                case TYPE_SURFACE_REFRESH: {
                    Surface s = fetchSurface();
                    log("surface refresh -> " + (s != null));
                    applySurface(s);
                    break;
                }
                case TYPE_RESIZE_TASK: {
                    int taskId = in.readInt();
                    int l = in.readInt();
                    int t = in.readInt();
                    int r = in.readInt();
                    int b = in.readInt();
                    resizeTaskBinder(taskId, l, t, r, b);
                    break;
                }
                case TYPE_FOCUS_TASK: {
                    int taskId = in.readInt();
                    focusTaskBinder(taskId);
                    break;
                }
                case TYPE_QUERY_TASKS: {
                    int seq = in.readInt();
                    int targetDisplay = in.readInt();
                    queryTasksBinder(seq, targetDisplay);
                    break;
                }
                default:
                    log("unknown message " + type);
                    return;
            }
        }
    }

    // -- Pointer bookkeeping (ported from scrcpy's control/PointersState) ------------

    private static final class Pointer {
        private final long id;
        private final int localId;
        private int x;
        private int y;
        private float pressure;
        private boolean up;

        Pointer(long id, int localId) {
            this.id = id;
            this.localId = localId;
        }

        long getId() {
            return id;
        }

        int getLocalId() {
            return localId;
        }

        int getX() {
            return x;
        }

        int getY() {
            return y;
        }

        void setPoint(int x, int y) {
            this.x = x;
            this.y = y;
        }

        float getPressure() {
            return pressure;
        }

        void setPressure(float pressure) {
            this.pressure = pressure;
        }

        boolean isUp() {
            return up;
        }

        void setUp(boolean up) {
            this.up = up;
        }
    }

    private static final class PointersState {
        static final int MAX_POINTERS = 10;

        private final List<Pointer> pointers = new ArrayList<>();

        private int indexOf(long id) {
            for (int i = 0; i < pointers.size(); ++i) {
                if (pointers.get(i).getId() == id) {
                    return i;
                }
            }
            return -1;
        }

        private boolean isLocalIdAvailable(int localId) {
            for (int i = 0; i < pointers.size(); ++i) {
                if (pointers.get(i).getLocalId() == localId) {
                    return false;
                }
            }
            return true;
        }

        private int nextUnusedLocalId() {
            for (int localId = 0; localId < MAX_POINTERS; ++localId) {
                if (isLocalIdAvailable(localId)) {
                    return localId;
                }
            }
            return -1;
        }

        Pointer get(int index) {
            return pointers.get(index);
        }

        int getPointerIndex(long id) {
            int index = indexOf(id);
            if (index != -1) {
                return index;
            }
            if (pointers.size() >= MAX_POINTERS) {
                return -1;
            }
            int localId = nextUnusedLocalId();
            if (localId == -1) {
                return -1;
            }
            Pointer pointer = new Pointer(id, localId);
            pointers.add(pointer);
            return pointers.size() - 1;
        }

        int update(MotionEvent.PointerProperties[] props, MotionEvent.PointerCoords[] coords) {
            int count = pointers.size();
            for (int i = 0; i < count; ++i) {
                Pointer pointer = pointers.get(i);
                props[i].id = pointer.getLocalId();
                coords[i].x = pointer.getX();
                coords[i].y = pointer.getY();
                coords[i].pressure = pointer.getPressure();
            }
            cleanUp();
            return count;
        }

        private void cleanUp() {
            for (int i = pointers.size() - 1; i >= 0; --i) {
                if (pointers.get(i).isUp()) {
                    pointers.remove(i);
                }
            }
        }
    }
}
