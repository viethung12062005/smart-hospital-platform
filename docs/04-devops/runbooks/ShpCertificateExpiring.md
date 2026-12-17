# Runbook: ShpCertificateExpiring / ShpCertificateNotReady

Owner: repository owner. Severity: warning (21d) / critical (7d or NotReady). Last reviewed: 2026-12-17.

Covers alerts: `ShpCertificateExpiringIn21Days`, `ShpCertificateExpiringIn7Days`, `ShpCertificateNotReady`.

## Impact

Public HTTPS routes (Envoy Gateway / Keycloak) or in-cluster TLS certificates (`shp-internal-ca`) will fail TLS handshakes if the certificate expires before renewal.

## Confirm (read only)

```bash
kubectl get certificates -A
kubectl get challenges,orders -A
kubectl -n cert-manager logs deploy/cert-manager --tail=100
```

## Fix

1. For public Let's Encrypt certificates: verify DNS points to the VM public IP, port 80 is reachable for HTTP-01 challenges, and the `ClusterIssuer/letsencrypt` status is `Ready=True`.
2. For in-cluster certificates (`shp-internal-ca`): verify the root CA Secret `shp-internal-root-ca` in the `cert-manager` namespace exists and `ClusterIssuer/shp-internal-ca` is `Ready=True`.
3. Trigger a manual renewal once the cause is fixed, with the cert-manager CLI (`cmctl`, not installed by the bootstrap):
   ```bash
   cmctl renew -n <namespace> <name>
   ```

## Verify

`kubectl get certificates -A` shows `READY=True` and `notAfter` is more than 30 days away.

## Rollback

Never delete the root CA Secret `shp-internal-root-ca` while workloads depend on it; rotate via dual-trust bundle instead.
