// SPDX-License-Identifier: Apache-2.0
package dev.nyxroot.manager;

import java.util.HashSet;
import java.util.Set;

final class RootBridge {
    static {
        System.loadLibrary("nyxroot_manager");
        System.loadLibrary("nyxroot_exploit");
    }

    private RootBridge() {}

    static native String nativeExec(String cmd);
    static native String nativeAllowed();
    static native boolean nativeToggle(int uid, String pkg, boolean allow);
    static native boolean nativePing();
    static native int nativeRunExploit(String logPath, int sleepUs, String daemonDir);

    static Set<Integer> parseAllowed(String res) {
        Set<Integer> set = new HashSet<>();
        if (res == null) return set;
        String[] lines = res.split("\n");
        if (lines.length == 0 || !"OK".equals(lines[0])) return set;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            int sp = line.indexOf(' ');
            String uid = sp < 0 ? line : line.substring(0, sp);
            try {
                set.add(Integer.parseInt(uid));
            } catch (NumberFormatException ignored) {
            }
        }
        return set;
    }
}
