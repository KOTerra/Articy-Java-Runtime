package com.articy.runtime.logic;

/**
 * Callback invoked when a global variable's value actually changes on a <em>live</em>
 * {@link ArticyVariableManager}.
 *
 * <p>This mirrors what both official Articy runtimes expose to hosts:
 * <ul>
 *   <li><b>Unreal</b> ({@code ArticyGlobalVariables.h}) broadcasts {@code OnVariableChanged} from
 *       {@code UArticyVariable::Setter}, but <em>only when {@code storeLevel == 0}</em> — i.e. never
 *       during shadow/forecast exploration, only for real committed writes.</li>
 *   <li><b>Unity</b> ({@code BaseGlobalVariables.Notifications}) lets a host register per
 *       {@code "Namespace.Variable"} target or globally.</li>
 * </ul>
 *
 * <p>Accordingly, {@link ArticyVariableManager} fires this only for writes that (a) change the value
 * and (b) happen on a manager that is <em>not</em> a shadow state
 * (see {@link ArticyVariableManager#isInShadowState()}). Speculative writes performed while forecasting
 * branches never reach listeners.
 *
 * <p>The primary method is the single abstract method, so a Java 8 lambda can be used as a listener.
 */
@FunctionalInterface
public interface IVariableChangeListener {

    /**
     * Called after a committed (non-shadow) write changed a variable's value.
     *
     * @param set      the variable set / namespace (e.g. {@code "GameState"}).
     * @param variable the variable name (e.g. {@code "playerLevel"}).
     * @param oldValue the value before the write (may be {@code null}).
     * @param newValue the value after the write (may be {@code null}).
     */
    void onVariableChanged(String set, String variable, Object oldValue, Object newValue);

    /**
     * Called once after {@link ArticyVariableManager#restoreState(java.util.Map)} bulk-loads a state
     * (e.g. loading a save game) on a live manager. No per-variable {@link #onVariableChanged} events
     * are fired for a bulk restore; this single hook lets a host refresh all of its variable-derived
     * UI/state in one pass instead of reacting to potentially dozens of individual changes.
     *
     * <p>Default is a no-op so lambda listeners that only care about individual writes need not
     * implement it.
     *
     * @param manager the manager whose state was just restored.
     */
    default void onStateRestored(ArticyVariableManager manager) {
        // no-op by default
    }
}
