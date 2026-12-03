package com.giga.aabridge.priv;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * KernelSU / Magisk 的 {@code su -c} 实现。
 *
 * <p>不预先探测 root：首次调用会触发 KernelSU 的授权弹窗，用户点「允许」后即长期有效。
 * su 的位置在不同 root 实现里不一样，按常见路径依次尝试，成功的那个会被记住。
 */
public final class RootRunner implements CommandRunner {

    private static final String[] SU_CANDIDATES = {
            "su", "/system/bin/su", "/data/adb/ksu/bin/su"
    };

    private String working;

    @Override
    public String name() {
        return working == null ? "root(未确认)" : "root:" + working;
    }

    @Override
    public Result run(String... cmd) {
        if (cmd == null || cmd.length == 0) {
            return new Result(-1, "", "空命令");
        }
        return runLine(String.join(" ", cmd));
    }

    @Override
    public Result runLine(String line) {
        String[] candidates = working == null ? SU_CANDIDATES : new String[]{working};
        String lastErr = "";
        for (String su : candidates) {
            Process p = null;
            try {
                p = Runtime.getRuntime().exec(new String[]{su, "-c", line});
                String out = read(p.getInputStream());
                String err = read(p.getErrorStream());
                boolean finished = p.waitFor(10, TimeUnit.SECONDS);
                if (!finished) {
                    p.destroyForcibly();
                    lastErr = su + " 执行超时";
                    continue;
                }
                int code = p.exitValue();
                // su 不存在 / 未授权时通常立刻以非零退出，换下一个候选。
                if (code == 0) {
                    working = su;
                    return new Result(code, out, err);
                }
                lastErr = su + " -> " + (err.isEmpty() ? out : err).trim();
            } catch (Throwable t) {
                lastErr = su + " -> " + t;
            } finally {
                if (p != null) {
                    p.destroy();
                }
            }
        }
        return new Result(-1, "", lastErr);
    }

    private static String read(InputStream in) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String s;
            while ((s = r.readLine()) != null) {
                sb.append(s).append('\n');
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }
}
