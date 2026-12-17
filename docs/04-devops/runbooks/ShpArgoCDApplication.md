# Runbook: ShpArgoCDApplicationDegraded / ShpArgoCDApplicationOutOfSync

Owner: repository owner. Severity: warning (OutOfSync) / critical (Degraded). Last reviewed: 2026-12-17.

Covers alerts: `ShpArgoCDApplicationDegraded`, `ShpArgoCDApplicationOutOfSync`.

## Impact

Desired GitOps state in `shp-gitops` does not match the cluster (`OutOfSync`), or one or more Kubernetes resources managed by Argo CD failed health checks (`Degraded`).

## Confirm (read only)

```bash
kubectl -n argocd get applications.argocd.argoproj.io
kubectl -n argocd describe application <app-name>
```

## Fix

1. Check the diff or failing resource condition in `kubectl -n argocd describe application <app-name>`.
2. If a workload pod is failing, inspect pod events and logs in its target namespace (`shp-apps`, `shp-data`, `shp-brokers`, `shp-iam`, `observability`).
3. If `shp-gitops` has a bad commit, revert the commit in git via a PR rather than editing live cluster resources manually.
4. Once fixed in git, wait for auto-sync (3 minutes) or trigger a refresh:
   ```bash
   kubectl -n argocd annotate application <app-name> argocd.argoproj.io/refresh=hard --overwrite
   ```

## Verify

`kubectl -n argocd get applications.argocd.argoproj.io` reports `Synced` and `Healthy`.

## Rollback

Revert the offending commit in `shp-gitops` `main` and allow Argo CD to reconcile back to the previous revision.
