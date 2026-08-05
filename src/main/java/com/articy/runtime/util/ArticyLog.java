package com.articy.runtime.util;

/**
 * Minimal logging facade for the runtime.
 *
 * <p>Replaces {@code java.util.logging}, which is absent from the stripped-down class library used
 * by the Clearwing transpiler that powers the console and UWP/Xbox backends. Everything the runtime
 * logged through {@code Logger} was a warning or an error destined for the console anyway, so a
 * direct {@code System.err} writer is a faithful substitute without dragging in a logging framework
 * — the runtime deliberately has no third-party dependencies.
 *
 * <p>Messages are prefixed with the originating class so output stays greppable, mirroring what the
 * {@code Logger.getLogger(Foo.class.getName())} instances used to produce.
 *
 * <p>A host application can install its own {@link Sink} to route runtime diagnostics into its
 * engine log (for example {@code Gdx.app.error}).
 */
public final class ArticyLog {

    /** Destination for log records. */
    public interface Sink {
        void log(String level, String source, String message, Throwable error);
    }

    private static final Sink DEFAULT_SINK = new Sink() {
        @Override
        public void log(String level, String source, String message, Throwable error) {
            System.err.println("[" + level + "] [" + source + "] " + message);
            if (error != null) {
                error.printStackTrace();
            }
        }
    };

    private static volatile Sink sink = DEFAULT_SINK;

    private final String source;

    private ArticyLog(String source) {
        this.source = source;
    }

    /** Creates a logger tagged with the simple name of {@code owner}. */
    public static ArticyLog of(Class<?> owner) {
        return new ArticyLog(owner.getSimpleName());
    }

    /** Redirects all runtime logging. Passing {@code null} restores the {@code System.err} sink. */
    public static void setSink(Sink newSink) {
        sink = newSink == null ? DEFAULT_SINK : newSink;
    }

    public void warning(String message) {
        sink.log("WARNING", source, message, null);
    }

    public void warning(String message, Throwable error) {
        sink.log("WARNING", source, message, error);
    }

    public void severe(String message) {
        sink.log("SEVERE", source, message, null);
    }

    public void severe(String message, Throwable error) {
        sink.log("SEVERE", source, message, error);
    }

    public void info(String message) {
        sink.log("INFO", source, message, null);
    }

    public void fine(String message) {
        sink.log("FINE", source, message, null);
    }
}
