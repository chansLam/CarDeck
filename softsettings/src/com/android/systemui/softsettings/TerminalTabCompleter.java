package com.android.systemui.softsettings;

import android.text.TextUtils;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-Java shell Tab completion engine for CarDeck's built-in terminal (used when the head-unit
 * soft keyboard / fallback shell lacks native PTY Tab completion, and also powers quick Tab
 * completions in the command input bar).
 *
 * <p>Supports:
 * <ul>
 *   <li>Command name completion (shell builtins + executable binaries in {@code PATH}) when completing
 *       the first token of a command or after a pipe/separator ({@code |}, {@code ;}, {@code &&}, {@code ||})</li>
 *   <li>File and directory path completion (absolute paths, relative paths against {@code cwd},
 *       {@code ~} expansion, trailing {@code /} for directories)</li>
 *   <li>Longest common prefix (LCP) insertion + full candidate list when multiple matches exist</li>
 * </ul>
 */
final class TerminalTabCompleter {

    static final class CompletionResult {
        final String completedLine;
        final List<String> candidates;
        final boolean changed;

        CompletionResult(String completedLine, List<String> candidates, boolean changed) {
            this.completedLine = completedLine;
            this.candidates = candidates;
            this.changed = changed;
        }
    }

    private static final String[] SHELL_BUILTINS = {
            "alias", "bg", "break", "cd", "clear", "command", "continue", "echo",
            "eval", "exec", "exit", "export", "false", "fg", "help", "history",
            "jobs", "kill", "local", "pwd", "read", "readonly", "return", "set",
            "shift", "source", "su", "test", "times", "trap", "true", "type",
            "ulimit", "umask", "unalias", "unset", "wait"
    };

    private static final String DEFAULT_PATH = "/sbin:/system/bin:/system/xbin:/vendor/bin:/bin";
    private static final String[] WELL_KNOWN_ROOT_DIRS = {
            "bin", "cache", "data", "dev", "etc", "mnt", "odm", "oem",
            "proc", "product", "sbin", "sdcard", "storage", "sys", "system", "vendor"
    };

    private static final String[] WELL_KNOWN_BINARIES = {
            "am", "awk", "basename", "busybox", "cat", "chmod", "chown", "cmp", "cp",
            "cut", "date", "dd", "df", "dirname", "dmesg", "du", "dumpsys", "env",
            "expr", "find", "free", "getenforce", "getprop", "grep", "gzip", "head",
            "hostname", "id", "ifconfig", "input", "insmod", "ip", "iptables", "killall",
            "ln", "logcat", "ls", "lsmod", "lsof", "md5sum", "mkdir", "mktemp", "mount",
            "mv", "nc", "netcfg", "netstat", "nohup", "od", "pidof", "ping", "pkill",
            "pm", "printenv", "printf", "ps", "readlink", "realpath", "reboot", "rm",
            "rmdir", "route", "screencap", "sed", "seq", "service", "setprop", "settings",
            "sh", "sha256sum", "sleep", "sort", "ss", "stat", "strings", "svc", "sync",
            "sysctl", "tail", "tar", "tee", "top", "touch", "toybox", "tr", "tty",
            "umount", "uname", "uniq", "uptime", "vi", "wc", "which", "whoami", "wm",
            "xargs", "yes"
    };

    private TerminalTabCompleter() {
    }

    static CompletionResult complete(String line, File cwd, String pathEnv) {
        String safeLine = line == null ? "" : line;
        int tokenStart = findLastTokenStart(safeLine);
        String prefix = safeLine.substring(0, tokenStart);
        String token = safeLine.substring(tokenStart);

        boolean commandPosition = isCommandPosition(prefix) && !token.contains("/");
        List<String> matches;
        String basePrefix = "";

        if (commandPosition) {
            matches = matchCommands(token, pathEnv);
        } else {
            int slash = token.lastIndexOf('/');
            String dirPart = slash >= 0 ? token.substring(0, slash + 1) : "";
            String namePrefix = slash >= 0 ? token.substring(slash + 1) : token;
            basePrefix = dirPart;
            File searchDir = resolveSearchDir(dirPart, cwd);
            matches = matchDirectoryEntries(searchDir, namePrefix);
        }

        if (matches.isEmpty()) {
            return new CompletionResult(safeLine, Collections.<String>emptyList(), false);
        }

        if (matches.size() == 1) {
            String chosen = basePrefix + matches.get(0);
            String trailing = chosen.endsWith("/") ? "" : " ";
            String out = prefix + chosen + trailing;
            return new CompletionResult(out, matches, !out.equals(safeLine));
        }

        String lcp = longestCommonPrefix(matches);
        String out = prefix + basePrefix + lcp;
        return new CompletionResult(out, matches, !out.equals(safeLine));
    }

    static int findLastTokenStart(String line) {
        int i = line.length() - 1;
        while (i >= 0) {
            char c = line.charAt(i);
            if (c == ' ' || c == '\t' || c == ';' || c == '|' || c == '&') {
                return i + 1;
            }
            i--;
        }
        return 0;
    }

    private static boolean isCommandPosition(String beforeToken) {
        String trimmed = beforeToken.trim();
        if (trimmed.isEmpty()) return true;
        char last = trimmed.charAt(trimmed.length() - 1);
        return last == '|' || last == ';' || last == '&';
    }

    private static List<String> matchCommands(String tokenPrefix, String pathEnv) {
        Set<String> seen = new LinkedHashSet<String>();
        for (String builtin : SHELL_BUILTINS) {
            if (builtin.startsWith(tokenPrefix)) {
                seen.add(builtin);
            }
        }
        String effectivePath = TextUtils.isEmpty(pathEnv) ? DEFAULT_PATH : pathEnv;
        String[] dirs = effectivePath.split(java.util.regex.Pattern.quote(File.pathSeparator));
        for (String dirPath : dirs) {
            if (TextUtils.isEmpty(dirPath)) continue;
            File dir = new File(dirPath);
            if (!dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) {
                // On Android 10+, /system/bin is execute-only (listFiles() == null) even though
                // individual binaries exist and can be executed. Probe well-known Android commands.
                for (String cmd : WELL_KNOWN_BINARIES) {
                    if (!cmd.startsWith(tokenPrefix) || seen.contains(cmd)) continue;
                    File probe = new File(dir, cmd);
                    if (probe.exists() && !probe.isDirectory()) {
                        seen.add(cmd);
                    }
                }
                continue;
            }
            for (File f : files) {
                String name = f.getName();
                if (!name.startsWith(tokenPrefix)) continue;
                if (!f.isDirectory()) {
                    seen.add(name);
                }
            }
        }
        List<String> sorted = new ArrayList<String>(seen);
        Collections.sort(sorted);
        return sorted;
    }

    private static File resolveSearchDir(String dirPart, File cwd) {
        File base = (cwd != null && cwd.isDirectory()) ? cwd : new File("/");
        if (TextUtils.isEmpty(dirPart)) {
            return base;
        }
        if (dirPart.startsWith("/")) {
            return new File(dirPart);
        }
        if (dirPart.equals("~/") || dirPart.startsWith("~/")) {
            String home = System.getenv("HOME");
            File homeDir = !TextUtils.isEmpty(home) ? new File(home) : new File("/sdcard");
            String rest = dirPart.substring(2);
            return rest.isEmpty() ? homeDir : new File(homeDir, rest);
        }
        return new File(base, dirPart);
    }

    private static List<String> matchDirectoryEntries(File dir, String namePrefix) {
        if (dir == null || !dir.isDirectory()) {
            return Collections.emptyList();
        }
        File[] children = dir.listFiles();
        boolean includeDot = namePrefix.startsWith(".");
        List<String> out = new ArrayList<String>();
        if (children == null || children.length == 0) {
            if ("/".equals(dir.getPath())) {
                for (String known : WELL_KNOWN_ROOT_DIRS) {
                    if (!known.startsWith(namePrefix)) continue;
                    File probe = new File(dir, known);
                    if (probe.exists()) {
                        out.add(probe.isDirectory() ? (known + "/") : known);
                    }
                }
                Collections.sort(out);
            }
            return out;
        }
        for (File child : children) {
            String name = child.getName();
            if (!includeDot && name.startsWith(".")) continue;
            if (!name.startsWith(namePrefix)) continue;
            out.add(child.isDirectory() ? (name + "/") : name);
        }
        Collections.sort(out);
        return out;
    }

    static String longestCommonPrefix(List<String> items) {
        if (items == null || items.isEmpty()) return "";
        String prefix = items.get(0);
        for (int i = 1; i < items.size(); i++) {
            String s = items.get(i);
            int max = Math.min(prefix.length(), s.length());
            int j = 0;
            while (j < max && prefix.charAt(j) == s.charAt(j)) {
                j++;
            }
            prefix = prefix.substring(0, j);
            if (prefix.isEmpty()) break;
        }
        return prefix;
    }

    /** Formats a candidate list into compact columns for display in the terminal transcript. */
    static String formatCandidates(List<String> candidates) {
        if (candidates == null || candidates.isEmpty()) return "";
        int maxShow = Math.min(candidates.size(), 40);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < maxShow; i++) {
            if (i > 0) sb.append(i % 4 == 0 ? "\n" : "  ");
            sb.append(candidates.get(i));
        }
        if (candidates.size() > maxShow) {
            sb.append("\n... 共 ").append(candidates.size()).append(" 项");
        }
        return sb.toString();
    }

    /** Resolves a `cd <arg>` target directory against {@code cwd}. */
    static File resolveCdTarget(File cwd, String rawArg) {
        File base = (cwd != null && cwd.isDirectory()) ? cwd : new File("/");
        String arg = rawArg == null ? "" : rawArg.trim();
        if (arg.isEmpty() || "~".equals(arg)) {
            File sd = new File("/sdcard");
            return sd.isDirectory() ? sd : new File("/");
        }
        if ((arg.startsWith("\"") && arg.endsWith("\"") && arg.length() >= 2)
                || (arg.startsWith("'") && arg.endsWith("'") && arg.length() >= 2)) {
            arg = arg.substring(1, arg.length() - 1);
        }
        File candidate;
        if (arg.startsWith("/")) {
            candidate = new File(arg);
        } else if (arg.startsWith("~/")) {
            candidate = new File(new File("/sdcard"), arg.substring(2));
        } else {
            candidate = new File(base, arg);
        }
        try {
            return candidate.getCanonicalFile();
        } catch (Throwable ignored) {
            return candidate;
        }
    }

    /** Splits a pipe-safe shell snippet into lines without dropping empty prompt lines. */
    static List<String> trimHistory(List<String> history, int maxItems) {
        if (history == null || history.size() <= maxItems) {
            return history == null ? new ArrayList<String>() : history;
        }
        return new ArrayList<String>(history.subList(history.size() - maxItems, history.size()));
    }

    static List<String> builtInNamesForTest() {
        return Arrays.asList(SHELL_BUILTINS);
    }
}
