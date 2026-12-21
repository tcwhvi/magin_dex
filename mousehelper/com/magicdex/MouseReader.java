package com.magicdex;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * MagicDex raw mouse reader (runs as app_process under the shell uid, which has
 * the input group and can read /dev/input/event*).
 *
 * The matched mouse nodes are EVIOCGRAB'ed: Android's input system no longer sees
 * the mouse, so the phone's system pointer never moves, never steals focus and
 * never conflicts with the physical keyboard's native path. We print one compact
 * report per SYN_REPORT on stdout:
 *
 *   R <dx> <dy> <wheel> <hwheel> <buttons>
 *
 * dx/dy: cumulative REL_X/REL_Y for this report; wheel/hwheel: REL_WHEEL/
 * REL_HWHEEL notches; buttons: bitmask 1=left 2=right 4=middle 8=side 16=extra.
 *
 * A node that also carries keyboard keys (a shared 2.4G receiver) is NOT grabbed:
 * grabbing it would kill the keyboard. Its mouse events are still read (Android
 * sees them too; the app swallows the system copies while this reader is alive).
 */
public final class MouseReader {
    private static final int EV_SYN = 0;
    private static final int EV_KEY = 1;
    private static final int EV_REL = 2;

    private static final int SYN_REPORT = 0;

    private static final int REL_X = 0;
    private static final int REL_Y = 1;
    private static final int REL_HWHEEL = 6;
    private static final int REL_WHEEL = 8;

    private static final int BTN_LEFT = 0x110;
    private static final int BTN_RIGHT = 0x111;
    private static final int BTN_MIDDLE = 0x112;
    private static final int BTN_SIDE = 0x113;
    private static final int BTN_EXTRA = 0x114;

    /** EVIOCGRAB = _IOW('E', 0x90, int). */
    private static final int EVIOCGRAB = 0x40044590;

    private static final Set<String> opened = new LinkedHashSet<>();
    private static final Object outLock = new Object();

    private static Object libcoreOs;
    private static Method ioctlInt;

    private static void emit(String line) {
        synchronized (outLock) {
            System.out.println(line);
            System.out.flush();
        }
    }

    /**
     * Exclusively grabs the device for this fd via libcore's Os.ioctlInt (the
     * Java-only app_process helper has no JNI; this is the same ioctl the kernel
     * expects). Closing the fd / process exit releases the grab automatically.
     */
    private static boolean grab(FileInputStream in, String path) {
        try {
            if (libcoreOs == null) {
                Class<?> libcore = Class.forName("libcore.io.Libcore");
                libcoreOs = libcore.getField("os").get(null);
                ioctlInt = libcoreOs.getClass().getMethod(
                        "ioctlInt", FileDescriptor.class, int.class);
            }
            ioctlInt.invoke(libcoreOs, in.getFD(), EVIOCGRAB);
            return true;
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            emit("D grab-failed " + path + " " + c);
            return false;
        }
    }

    private static final class Dev {
        String path;
        String name = "";
        boolean relX;
        boolean relY;
        boolean btnLeft;
        boolean keyboard;
    }

    /** Parse `getevent -pl` to find relative mice and hardware keyboards. */
    private static List<Dev> scan() {
        List<Dev> all = new ArrayList<>();
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", "getevent -pl"});
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            Dev cur = null;
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("add device")) {
                    if (cur != null) all.add(cur);
                    cur = new Dev();
                    int idx = line.indexOf('/');
                    cur.path = idx >= 0 ? line.substring(idx).trim() : null;
                    continue;
                }
                if (cur == null) continue;
                String t = line.trim();
                if (t.startsWith("name:")) {
                    cur.name = t.substring(5).trim().replace("\"", "");
                    continue;
                }
                // Capability lines wrap; scan every token on every line.
                for (String tok : t.split("\\s+")) {
                    if (tok.equals("REL_X")) cur.relX = true;
                    else if (tok.equals("REL_Y")) cur.relY = true;
                    else if (tok.equals("BTN_LEFT") || tok.equals("BTN_MOUSE")) cur.btnLeft = true;
                    else if (tok.matches("KEY_[A-Z0-9]") || tok.equals("KEY_ENTER")
                            || tok.equals("KEY_SPACE") || tok.equals("KEY_TAB")
                            || tok.equals("KEY_LEFTSHIFT") || tok.equals("KEY_LEFTCTRL")
                            || tok.equals("KEY_ESC")) {
                        cur.keyboard = true;
                    }
                }
            }
            if (cur != null) all.add(cur);
            r.close();
            p.waitFor();
        } catch (Throwable t) {
            emit("D scan-error " + t);
        }
        List<Dev> devices = new ArrayList<>();
        for (Dev d : all) {
            if (d.path == null) continue;
            boolean mouse = d.relX && d.relY && d.btnLeft;
            // 键盘节点只读旁听，用于给手机屏的输入法候选做按键活动检测（不 grab）。
            if (mouse || d.keyboard) devices.add(d);
        }
        return devices;
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static int s32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | (b[off + 3] << 24);
    }

    public static void main(String[] args) {
        emit("D start");
        while (true) {
            try {
                for (Dev d : scan()) {
                    if (opened.contains(d.path)) continue;
                    if (!new File(d.path).canRead()) {
                        emit("D cannot-read " + d.path);
                        continue;
                    }
                    opened.add(d.path);
                    final Dev dev = d;
                    Thread t = new Thread(new Runnable() {
                        public void run() {
                            readDevice(dev);
                        }
                    }, "mouse-" + dev.path);
                    t.setDaemon(true);
                    t.start();
                }
            } catch (Throwable t) {
                emit("D scan-error " + t);
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static void readDevice(Dev dev) {
        FileInputStream in = null;
        boolean grabbed = false;
        final boolean isMouse = dev.relX && dev.relY && dev.btnLeft;
        try {
            in = new FileInputStream(dev.path);
            // 键盘节点绝不 grab，保持物理键盘的原生输入路径；键鼠一体接收器也
            // 因为带键盘而不抓，复用本线程旁听按键。
            if (isMouse && !dev.keyboard) {
                grabbed = grab(in, dev.path);
            }
            emit("D open " + dev.path + " name=\"" + dev.name + "\" grab=" + grabbed
                    + " kb=" + dev.keyboard);
            byte[] buf = new byte[24];
            int dx = 0, dy = 0, wheel = 0, hwheel = 0;
            int buttons = 0;
            boolean dirty = false;
            while (true) {
                int got = 0;
                while (got < 24) {
                    int n = in.read(buf, got, 24 - got);
                    if (n < 0) return;
                    got += n;
                }
                // struct input_event { struct timeval time(16); __u16 type; __u16 code; __s32 value; }
                int type = u16(buf, 16);
                int code = u16(buf, 18);
                int value = s32(buf, 20);
                if (type == EV_REL) {
                    if (code == REL_X) { dx += value; dirty = true; }
                    else if (code == REL_Y) { dy += value; dirty = true; }
                    else if (code == REL_WHEEL) { wheel += value; dirty = true; }
                    else if (code == REL_HWHEEL) { hwheel += value; dirty = true; }
                } else if (type == EV_KEY) {
                    // 普通键盘按键（< BTN_MISC）按下时上报一次活动，供手机屏在
                    // 系统输入法候选词显示时续亮/点亮；autorepeat(value=2) 不重复报。
                    if (dev.keyboard && value == 1 && code < 0x100) {
                        emit("K");
                    }
                    int bit = 0;
                    if (code == BTN_LEFT) bit = 1;
                    else if (code == BTN_RIGHT) bit = 2;
                    else if (code == BTN_MIDDLE) bit = 4;
                    else if (code == BTN_SIDE) bit = 8;
                    else if (code == BTN_EXTRA) bit = 16;
                    if (bit != 0 && value != 2) { // ignore autorepeat
                        int old = buttons;
                        if (value == 1) buttons |= bit;
                        else if (value == 0) buttons &= ~bit;
                        if (buttons != old) dirty = true;
                    }
                } else if (type == EV_SYN && code == SYN_REPORT) {
                    if (dirty) {
                        emit("R " + dx + " " + dy + " " + wheel + " " + hwheel + " " + buttons);
                        dx = dy = wheel = hwheel = 0;
                        dirty = false;
                    }
                }
            }
        } catch (Throwable t) {
            emit("D lost " + dev.path + " " + t);
        } finally {
            opened.remove(dev.path);
            try { if (in != null) in.close(); } catch (IOException ignored) {}
        }
    }
}
