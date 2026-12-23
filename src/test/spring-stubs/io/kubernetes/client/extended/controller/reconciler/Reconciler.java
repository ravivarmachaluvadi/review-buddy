package io.kubernetes.client.extended.controller.reconciler;

/** As in the Kubernetes client: its controller calls reconcile whenever a watched object changes. */
public interface Reconciler {
    Result reconcile(Request request);
}
