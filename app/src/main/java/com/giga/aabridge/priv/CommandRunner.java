package com.giga.aabridge.priv;

/**
 * 特权命令通道。
 *
 * <p>Android 不允许普通 app 把第三方 Activity 启动到虚拟屏，也不允许它往虚拟屏注入触摸。
 * 这两件事必须由 shell / root 身份代发命令。通道做成接口，是为了：
 * <ul>
 *   <li>换 KernelSU / Shizuku / 无线调试 adb 时只换实现类；</li>
 *   <li>开发阶段可以直接用电脑 adb 命令模拟，不依赖手机是否已授权。</li>
 * </ul>
 */
public interface CommandRunner {

    String name();

    Result run(String... cmd);

    /** 执行一整行 shell（支持管道/引号），供 dumpsys 过滤这类复合命令使用。 */
    Result runLine(String commandLine);

    final class Result {
        public final int code;
        public final String out;
        public final String err;

        public Result(int code, String out, String err) {
            this.code = code;
            this.out = out;
            this.err = err;
        }

        public boolean ok() {
            return code == 0;
        }

        public String brief() {
            String s = (out == null ? "" : out.trim());
            if (s.isEmpty()) {
                s = (err == null ? "" : err.trim());
            }
            return s.length() > 200 ? s.substring(0, 200) : s;
        }
    }
}
