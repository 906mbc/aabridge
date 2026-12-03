package com.giga.aabridge.priv;

/** 特权通道门面。以后要换成 Shizuku，只改这里 new 的实现类。 */
public final class Priv {

    private static final CommandRunner RUNNER = new RootRunner();

    private Priv() {
    }

    public static CommandRunner runner() {
        return RUNNER;
    }

    public static CommandRunner.Result run(String... cmd) {
        return RUNNER.run(cmd);
    }

    public static CommandRunner.Result runLine(String commandLine) {
        return RUNNER.runLine(commandLine);
    }
}
