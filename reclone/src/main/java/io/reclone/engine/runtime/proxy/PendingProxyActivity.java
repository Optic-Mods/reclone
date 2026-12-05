package io.reclone.engine.runtime.proxy;

/**
 * Base class of the spare proxy activities ("pending" activities).
 *
 * <p>Every activity a guest starts for itself is redirected onto one of these by
 * {@code ActivityStartInterceptor}, because the real component belongs to the installed app: the
 * system would either refuse the start ({@code not exported from uid ...}) or open the real app.
 *
 * <p>These extend {@link ProxyActivity} so the safety net is identical: if the launch rewrite did
 * not happen, the activity reports why and finishes instead of showing a blank window.
 */
public class PendingProxyActivity extends ProxyActivity {
}
