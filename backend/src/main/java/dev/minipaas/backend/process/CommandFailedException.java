package dev.minipaas.backend.process;

/** A command could not be started, exited non-zero or timed out. */
public class CommandFailedException extends Exception {

    /** Exit code, or -1 if the process could not be started or timed out. */
    private final int exitCode;
    private final boolean timedOut;

    private CommandFailedException(String message, int exitCode, boolean timedOut, Throwable cause) {
        super(message, cause);
        this.exitCode = exitCode;
        this.timedOut = timedOut;
    }

    public static CommandFailedException exited(Command cmd, int exitCode) {
        return new CommandFailedException(name(cmd) + " exited with code " + exitCode, exitCode, false, null);
    }

    public static CommandFailedException timedOut(Command cmd) {
        return new CommandFailedException(name(cmd) + " timed out after " + cmd.timeout().toSeconds() + " s",
                -1, true, null);
    }

    public static CommandFailedException couldNotStart(Command cmd, Throwable cause) {
        return new CommandFailedException(name(cmd) + " could not be started: " + cause.getMessage(), -1, false,
                cause);
    }

    private static String name(Command cmd) {
        return "'" + cmd.args().getFirst() + "'";
    }

    public int exitCode() {
        return exitCode;
    }

    public boolean timedOut() {
        return timedOut;
    }
}
