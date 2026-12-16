# Runbook: VMDown (external probe)

Owner: repository owner. Severity: critical. Last reviewed: 2026-12-17. Not yet exercised on a running VM.

This is raised by the scheduled workflow `external-probe` (issue labelled `vm-down` and GitHub's failed-run email), not by
Alertmanager, which runs on the VM and is silent when the VM is down.

## Impact

The public gateway, sign-in or the TLS certificate fails its check from outside the VM.

## Confirm (read only)

The failed step of the workflow run names the check. From your own machine, with the public host name:

```bash
SHP_HOST=api.example.org   # replace with the public host name
curl -fsS -o /dev/null -w '%{http_code}\n' "https://$SHP_HOST/healthz"
curl -fsS -o /dev/null -w '%{http_code}\n' "https://$SHP_HOST/idp/realms/shp/.well-known/openid-configuration"
```

## Fix

| Finding | Action |
|---|---|
| Nothing answers | Check the instance state in the OCI console; start the VM if it is stopped, then run `shp-up` |
| LearnGuard holds ports 80 and 443 | Switch back as described in [oci-k3d-runtime.md](../oci-k3d-runtime.md); do not touch LearnGuard resources |
| Only sign-in fails | Check the Keycloak pods in namespace `shp-iam` |
| Certificate has less than 14 days left | Check cert-manager and its issuer |
| Data is damaged or the disk is lost | Restore from the off-VM backup (restore runbook, task ENV-04) |

`shp-up` and `shp-down` are task ENV-08 and do not exist yet; until then use `k3d cluster start shp`.

## Verify

Start the workflow by hand (`gh workflow run external-probe.yml`); it passes. Close the issue.

## Who to tell

The repository owner. Tell clinic users if the outage lasts longer than 30 minutes.

## Monthly check

GitHub disables scheduled workflows after 60 days without repository activity. Once a month, check that the workflow still
has recent runs.
